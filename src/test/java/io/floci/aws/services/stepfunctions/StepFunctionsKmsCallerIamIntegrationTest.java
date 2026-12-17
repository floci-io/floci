package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.ActivityDoesNotExistException;
import software.amazon.awssdk.services.sfn.model.CreateStateMachineResponse;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionResponse;
import software.amazon.awssdk.services.sfn.model.EncryptionConfiguration;
import software.amazon.awssdk.services.sfn.model.EncryptionType;
import software.amazon.awssdk.services.sfn.model.IncludedData;
import software.amazon.awssdk.services.sfn.model.KmsAccessDeniedException;
import software.amazon.awssdk.services.sfn.model.StartSyncExecutionResponse;
import software.amazon.awssdk.services.sfn.model.StateMachineDoesNotExistException;
import software.amazon.awssdk.services.sfn.model.StateMachineType;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Step Functions calls KMS as the caller of an operation on data encrypted with a customer managed key: "When an IAM
 * role or user calls the Step Functions API, the Step Functions service calls AWS KMS on behalf of the API caller. In
 * this case, you must grant AWS KMS permission to the API caller." The operations and actions are the two tables of
 * the Step Functions guide's "Data at rest encryption" page.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class StepFunctionsKmsCallerIamIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DEFINITION = """
            {"StartAt":"Done","States":{"Done":{"Type":"Pass","End":true}}}""";
    private static final String NEW_DEFINITION = """
            {"StartAt":"New","States":{"New":{"Type":"Pass","End":true}}}""";
    private static final List<String> KEY_ACTIONS = List.of("kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt");
    private static final String INPUT = "{\"secret\":\"value\"}";

    @TestHTTPResource
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** The execution role, which may use every key, so only the caller's permissions decide. */
    private String role;

    @BeforeEach
    void createRole() {
        String name = "states-kms-caller-" + UUID.randomUUID();
        IamClient iam = IamClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder()).credentialsProvider(credentials("test", "test"))
                .build();
        cleanup.register(iam::close);
        role = iam.createRole(request -> request.roleName(name)
                .assumeRolePolicyDocument(StepFunctionsTestClient.STATES_TRUST)).role().arn();
        cleanup.register(() -> iam.deleteRole(request -> request.roleName(name)));
        iam.putRolePolicy(request -> request.roleName(name).policyName("keys")
                .policyDocument(StepFunctionsTestClient.allow("*", "kms:Decrypt", "kms:GenerateDataKey")));
        cleanup.register(() -> iam.deleteRolePolicy(request -> request.roleName(name).policyName("keys")));
    }

    @ParameterizedTest
    @CsvSource({
            "CreateStateMachine,kms:DescribeKey", "CreateStateMachine,kms:GenerateDataKey",
            "UpdateStateMachine,kms:DescribeKey", "UpdateStateMachine,kms:GenerateDataKey",
            "DescribeStateMachine,kms:Decrypt", "DescribeStateMachineForExecution,kms:Decrypt",
            "DescribeExecution,kms:Decrypt", "GetExecutionHistory,kms:Decrypt", "StartSyncExecution,kms:Decrypt",
            "CreateActivity,kms:DescribeKey", "GetActivityTask,kms:Decrypt"
    })
    void aCallerNeedsTheKeyPermissionTheGuideGivesTheOperation(String operation, String action) throws Exception {
        Fixture fixture = new Fixture("caller");
        SignedIamUsers.User refused = user(allow(KEY_ACTIONS.stream()
                .filter(other -> !other.equals(action)).toList(), fixture.key));
        SfnClient refusedClient = client(refused);

        KmsAccessDeniedException denied = assertThrows(KmsAccessDeniedException.class,
                () -> fixture.call(refusedClient, operation));

        assertEquals(400, denied.statusCode());
        assertEquals("KmsAccessDeniedException", denied.awsErrorDetails().errorCode());
        String message = denied.awsErrorDetails().errorMessage();
        String expected = "User: arn:aws:iam::000000000000:user/" + refused.name() + " is not authorized to perform: "
                + action + " on resource: " + fixture.key + " because no identity-based policy allows the " + action
                + " action (Service: Kms, Status Code: 400, Request ID: ";
        assertTrue(message.matches(Pattern.quote(expected) + "[0-9a-f-]{36}\\) \\(SDK Attempt Count: 1\\)"), message);
        fixture.assertUnchanged(operation);

        fixture.call(client(user(allow(KEY_ACTIONS, fixture.key))), operation);
    }

    /** KMS is asked for DescribeKey first, so a caller with neither permission is refused on that one. */
    @ParameterizedTest
    @ValueSource(strings = {"CreateStateMachine", "UpdateStateMachine"})
    void aWriteIsRefusedOnDescribeKeyFirst(String operation) throws Exception {
        Fixture fixture = new Fixture("order");
        SfnClient caller = client(user());

        KmsAccessDeniedException denied = assertThrows(KmsAccessDeniedException.class,
                () -> fixture.call(caller, operation));

        assertTrue(denied.awsErrorDetails().errorMessage().contains("perform: kms:DescribeKey on resource"),
                denied.awsErrorDetails().errorMessage());
    }

    /**
     * "some API actions have an option (METADATA_ONLY) to return only metadata, removing the requirement for AWS KMS
     * permissions", which leaves the encrypted data out of the response.
     */
    @Test
    void metadataAloneNeedsNoKeyPermissionAndCarriesNoData() throws Exception {
        Fixture fixture = new Fixture("metadata");
        SfnClient caller = client(user());

        assertEquals(fixture.standard, caller.describeStateMachine(request -> request
                .stateMachineArn(fixture.standard).includedData(IncludedData.METADATA_ONLY)).stateMachineArn());
        assertEquals(fixture.standard, caller.describeStateMachineForExecution(request -> request
                .executionArn(fixture.execution).includedData(IncludedData.METADATA_ONLY)).stateMachineArn());
        DescribeExecutionResponse execution = caller.describeExecution(request -> request
                .executionArn(fixture.execution).includedData(IncludedData.METADATA_ONLY));
        assertEquals(fixture.execution, execution.executionArn());
        assertNull(execution.input());
        assertNull(execution.output());
        StartSyncExecutionResponse sync = caller.startSyncExecution(request -> request
                .stateMachineArn(fixture.express).input(INPUT).includedData(IncludedData.METADATA_ONLY));
        assertEquals("SUCCEEDED", sync.statusAsString());
        assertNull(sync.input());
        assertNull(sync.output());

        SfnClient owner = client("test", "test");
        assertEquals(INPUT, owner.describeExecution(request -> request.executionArn(fixture.execution)).input());
        assertEquals(INPUT, owner.startSyncExecution(request -> request
                .stateMachineArn(fixture.express).input(INPUT)).output());
    }

    @Test
    void aHistoryWithoutExecutionDataStillNeedsTheKey() throws Exception {
        Fixture fixture = new Fixture("history");
        SfnClient caller = client(user());

        assertThrows(KmsAccessDeniedException.class, () -> caller.getExecutionHistory(request -> request
                .executionArn(fixture.execution).includeExecutionData(false)));
    }

    /**
     * The requests come through Step Functions in the key's Region and carry the ARN of the state machine or activity
     * as their encryption context, the unqualified one for a version too.
     */
    @Test
    void conditionsOnTheServiceAndTheEncryptionContextAreRead() throws Exception {
        Fixture fixture = new Fixture("conditions");
        String stateMachineContext = "kms:EncryptionContext:aws:states:stateMachineArn";
        String activityContext = "kms:EncryptionContext:aws:states:activityArn";

        SfnClient ofStateMachine = client(user(allowIf(fixture.key, Map.of(
                "kms:ViaService", "states.us-east-1.amazonaws.com", stateMachineContext, fixture.standard))));
        assertNotNull(ofStateMachine.describeStateMachine(request -> request
                .stateMachineArn(fixture.standard)).definition());
        assertNotNull(ofStateMachine.describeStateMachine(request -> request
                .stateMachineArn(fixture.standardVersion)).definition());
        assertNotNull(ofStateMachine.describeExecution(request -> request
                .executionArn(fixture.execution)).input());
        assertThrows(KmsAccessDeniedException.class, () -> ofStateMachine.startSyncExecution(request -> request
                .stateMachineArn(fixture.express)));
        assertThrows(KmsAccessDeniedException.class, () -> fixture.call(ofStateMachine, "GetActivityTask"));

        SfnClient ofActivity = client(user(allowIf(fixture.key, Map.of(activityContext, fixture.activity))));
        fixture.call(ofActivity, "GetActivityTask");
        assertThrows(KmsAccessDeniedException.class, () -> fixture.call(ofActivity, "DescribeStateMachine"));

        SfnClient elsewhere = client(user(allowIf(fixture.key, Map.of(
                "kms:ViaService", "s3.us-east-1.amazonaws.com"))));
        assertThrows(KmsAccessDeniedException.class, () -> fixture.call(elsewhere, "DescribeStateMachine"));
    }

    @Test
    void theKeysOwnPolicyRefusesACallerItsPoliciesAllow() throws Exception {
        Fixture fixture = new Fixture("key-policy");
        SignedIamUsers.User user = user(allow(KEY_ACTIONS, fixture.key));
        fixture.kms.putKeyPolicy(request -> request.keyId(fixture.key).policyName("default").policy("""
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::000000000000:root"},"Action":"kms:*",
                  "Resource":"*"},
                 {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::000000000000:user/%s"},"Action":"kms:Decrypt",
                  "Resource":"*"}]}""".formatted(user.name())));
        SfnClient caller = client(user);

        KmsAccessDeniedException denied = assertThrows(KmsAccessDeniedException.class,
                () -> fixture.call(caller, "DescribeStateMachine"));

        assertTrue(denied.awsErrorDetails().errorMessage().contains(
                "with an explicit deny in a resource-based policy"), denied.awsErrorDetails().errorMessage());
    }

    /** An update is checked on the key it leaves the state machine encrypted with, and none under an AWS owned key. */
    @Test
    void anUpdateIsCheckedOnTheKeyItNames() throws Exception {
        Fixture fixture = new Fixture("rekey");
        String other = fixture.createKey();
        SfnClient caller = client(user(allow(KEY_ACTIONS, fixture.key)));

        assertThrows(KmsAccessDeniedException.class, () -> caller.updateStateMachine(request -> request
                .stateMachineArn(fixture.standard).definition(NEW_DEFINITION)
                .encryptionConfiguration(encryptedWith(other))));
        assertEquals(fixture.key, caller.describeStateMachine(request -> request.stateMachineArn(fixture.standard))
                .encryptionConfiguration().kmsKeyId());

        SfnClient withoutKeys = client(user());
        withoutKeys.updateStateMachine(request -> request.stateMachineArn(fixture.standard).definition(NEW_DEFINITION)
                .encryptionConfiguration(configuration -> configuration.type(EncryptionType.AWS_OWNED_KEY)));
        assertEquals(NEW_DEFINITION, withoutKeys.describeStateMachine(request -> request
                .stateMachineArn(fixture.standard)).definition());
        // What ran under the key stays encrypted with it.
        assertThrows(KmsAccessDeniedException.class, () -> withoutKeys.describeExecution(request -> request
                .executionArn(fixture.execution)));
    }

    /** The key an alias named when the data was written stays the one its readers need. */
    @Test
    void anAliasPointedAtAnotherKeyLeavesTheDataOnItsOwn() throws Exception {
        Fixture fixture = new Fixture("alias");
        String other = fixture.createKey();
        String alias = "alias/" + fixture.name;
        fixture.kms.createAlias(request -> request.aliasName(alias).targetKeyId(fixture.key));
        cleanup.register(() -> fixture.kms.deleteAlias(request -> request.aliasName(alias)));
        String machine = fixture.createStateMachine(fixture.name + "-by-alias", StateMachineType.STANDARD, alias)
                .stateMachineArn();
        assertEquals(fixture.key, fixture.admin.describeStateMachine(request -> request.stateMachineArn(machine))
                .encryptionConfiguration().kmsKeyId());
        fixture.kms.updateAlias(request -> request.aliasName(alias).targetKeyId(other));

        SfnClient ofOther = client(user(allow(KEY_ACTIONS, other)));
        assertThrows(KmsAccessDeniedException.class, () -> ofOther.describeStateMachine(request -> request
                .stateMachineArn(machine)));
        SfnClient ofKey = client(user(allow(KEY_ACTIONS, fixture.key)));
        assertEquals(DEFINITION, ofKey.describeStateMachine(request -> request.stateMachineArn(machine)).definition());
    }

    @Test
    void dataUnderAnAwsOwnedKeyNeedsNoKeyPermission() throws Exception {
        String name = "owned-" + UUID.randomUUID();
        SfnClient caller = client(user());
        String machine = caller.createStateMachine(request -> request.name(name).roleArn(role).definition(DEFINITION))
                .stateMachineArn();
        SfnClient admin = client("test", "test");
        cleanup.register(() -> admin.deleteStateMachine(request -> request.stateMachineArn(machine)));
        assertEquals(DEFINITION, caller.describeStateMachine(request -> request.stateMachineArn(machine)).definition());
        String activity = caller.createActivity(request -> request.name(name)).activityArn();
        cleanup.register(() -> admin.deleteActivity(request -> request.activityArn(activity)));
        assertEquals(name, caller.describeActivity(request -> request.activityArn(activity)).name());
    }

    /** DescribeActivity is not one of the guide's operations: it reports the key to a caller without it. */
    @Test
    void anActivityReportsTheKeyItWasCreatedWith() throws Exception {
        Fixture fixture = new Fixture("activity");

        EncryptionConfiguration described = client(user()).describeActivity(request -> request
                .activityArn(fixture.activity)).encryptionConfiguration();

        assertEquals(EncryptionType.CUSTOMER_MANAGED_KMS_KEY, described.type());
        assertEquals(fixture.key, described.kmsKeyId());
    }

    /** A key with state machines of both types, an execution and an activity encrypted with it. */
    private final class Fixture {

        private final String name;
        private final SfnClient admin = client("test", "test");
        private final KmsClient kms = KmsClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder()).credentialsProvider(credentials("test", "test"))
                .build();
        private final String key;
        private final String standard;
        private final String standardVersion;
        private final String express;
        private final String activity;
        private final String execution;
        private boolean taskScheduled;

        private Fixture(String prefix) {
            name = prefix + "-" + UUID.randomUUID();
            cleanup.register(kms::close);
            key = createKey();
            CreateStateMachineResponse created = createStateMachine(name, StateMachineType.STANDARD, key);
            standard = created.stateMachineArn();
            standardVersion = created.stateMachineVersionArn();
            express = createStateMachine(name + "-express", StateMachineType.EXPRESS, key).stateMachineArn();
            activity = admin.createActivity(request -> request.name(name).encryptionConfiguration(encryptedWith(key)))
                    .activityArn();
            cleanup.register(() -> admin.deleteActivity(request -> request.activityArn(activity)));
            execution = admin.startExecution(request -> request.stateMachineArn(standard).input(INPUT)).executionArn();
        }

        private String createKey() {
            String arn = kms.createKey().keyMetadata().arn();
            cleanup.register(() -> kms.scheduleKeyDeletion(request -> request.keyId(arn).pendingWindowInDays(7)));
            return arn;
        }

        private CreateStateMachineResponse createStateMachine(String machineName, StateMachineType type, String keyId) {
            CreateStateMachineResponse created = admin.createStateMachine(request -> request.name(machineName)
                    .roleArn(role).type(type).definition(DEFINITION).publish(true)
                    .encryptionConfiguration(encryptedWith(keyId)));
            cleanup.register(() -> admin.deleteStateMachine(request -> request
                    .stateMachineArn(created.stateMachineArn())));
            return created;
        }

        /** Schedules a task for the activity's workers, in a state machine under an AWS owned key. */
        private void scheduleTask() {
            String definition = """
                    {"StartAt":"Work","States":{"Work":{"Type":"Task","Resource":"%s","TimeoutSeconds":60,
                     "End":true}}}""".formatted(activity);
            String worked = admin.createStateMachine(request -> request.name(name + "-task").roleArn(role)
                    .definition(definition)).stateMachineArn();
            cleanup.register(() -> admin.deleteStateMachine(request -> request.stateMachineArn(worked)));
            String running = admin.startExecution(request -> request.stateMachineArn(worked)).executionArn();
            cleanup.register(() -> admin.stopExecution(request -> request.executionArn(running)));
        }

        private void call(SfnClient caller, String operation) {
            switch (operation) {
                case "CreateStateMachine" -> {
                    String created = caller.createStateMachine(request -> request.name(name + "-new").roleArn(role)
                            .definition(DEFINITION).encryptionConfiguration(encryptedWith(key))).stateMachineArn();
                    cleanup.register(() -> admin.deleteStateMachine(request -> request.stateMachineArn(created)));
                }
                case "UpdateStateMachine" -> caller.updateStateMachine(request -> request.stateMachineArn(standard)
                        .definition(NEW_DEFINITION));
                case "DescribeStateMachine" -> assertNotNull(caller.describeStateMachine(request -> request
                        .stateMachineArn(standard)).definition());
                case "DescribeStateMachineForExecution" -> assertNotNull(caller.describeStateMachineForExecution(
                        request -> request.executionArn(execution)).definition());
                case "DescribeExecution" -> assertEquals(INPUT, caller.describeExecution(request -> request
                        .executionArn(execution)).input());
                case "GetExecutionHistory" -> assertEquals(INPUT, caller.getExecutionHistory(request -> request
                        .executionArn(execution)).events().getFirst().executionStartedEventDetails().input());
                case "StartSyncExecution" -> assertEquals(INPUT, caller.startSyncExecution(request -> request
                        .stateMachineArn(express).input(INPUT)).output());
                case "CreateActivity" -> {
                    String created = caller.createActivity(request -> request.name(name + "-new")
                            .encryptionConfiguration(encryptedWith(key))).activityArn();
                    cleanup.register(() -> admin.deleteActivity(request -> request.activityArn(created)));
                }
                case "GetActivityTask" -> {
                    if (!taskScheduled) {
                        taskScheduled = true;
                        scheduleTask();
                    }
                    assertNotNull(caller.getActivityTask(request -> request.activityArn(activity)).taskToken());
                }
                default -> throw new IllegalArgumentException(operation);
            }
        }

        /** A refused write leaves nothing behind; a refused GetActivityTask leaves its task to the next worker. */
        private void assertUnchanged(String operation) {
            switch (operation) {
                case "CreateStateMachine" -> assertThrows(StateMachineDoesNotExistException.class,
                        () -> admin.describeStateMachine(request -> request.stateMachineArn(standard + "-new")));
                case "UpdateStateMachine" -> assertEquals(DEFINITION, admin.describeStateMachine(request -> request
                        .stateMachineArn(standard)).definition());
                case "CreateActivity" -> assertThrows(ActivityDoesNotExistException.class,
                        () -> admin.describeActivity(request -> request.activityArn(activity + "-new")));
                default -> {
                }
            }
        }
    }

    private static EncryptionConfiguration encryptedWith(String key) {
        return EncryptionConfiguration.builder().type(EncryptionType.CUSTOMER_MANAGED_KMS_KEY).kmsKeyId(key).build();
    }

    private static Map<String, Object> allow(List<String> actions, String key) {
        return Map.of("Effect", "Allow", "Action", actions, "Resource", key);
    }

    private static Map<String, Object> allowIf(String key, Map<String, String> conditions) {
        return Map.of("Effect", "Allow", "Action", "kms:Decrypt", "Resource", key,
                "Condition", Map.of("StringEquals", conditions));
    }

    /** A user allowed everything in Step Functions, and what {@code keyStatements} add. */
    @SafeVarargs
    private SignedIamUsers.User user(Map<String, Object>... keyStatements) throws Exception {
        List<Map<String, Object>> statements = new ArrayList<>(List.of(
                Map.of("Effect", "Allow", "Action", List.of("states:*", "iam:PassRole"), "Resource", "*")));
        statements.addAll(List.of(keyStatements));
        SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "sfn-kms-", "caller",
                MAPPER.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", statements)));
        cleanup.register(() -> {
            try {
                user.close();
            } catch (Exception error) {
                throw new AssertionError("user cleanup failed", error);
            }
        });
        return user;
    }

    private SfnClient client(SignedIamUsers.User user) {
        return client(user.accessKeyId(), user.secretAccessKey());
    }

    /** Without the {@code sync-} host prefix StartSyncExecution has, which names no host under the test's endpoint. */
    private SfnClient client(String accessKeyId, String secretAccessKey) {
        SfnClient client = SfnClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(configuration -> configuration.putAdvancedOption(
                        SdkAdvancedClientOption.DISABLE_HOST_PREFIX_INJECTION, true))
                .credentialsProvider(credentials(accessKeyId, secretAccessKey)).build();
        cleanup.register(client::close);
        return client;
    }

    private static StaticCredentialsProvider credentials(String accessKeyId, String secretAccessKey) {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKeyId, secretAccessKey));
    }
}

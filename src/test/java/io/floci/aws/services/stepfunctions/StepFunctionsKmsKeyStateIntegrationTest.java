package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionResponse;
import software.amazon.awssdk.services.sfn.model.EncryptionConfiguration;
import software.amazon.awssdk.services.sfn.model.EncryptionType;
import software.amazon.awssdk.services.sfn.model.ExecutionStatus;
import software.amazon.awssdk.services.sfn.model.HistoryEvent;
import software.amazon.awssdk.services.sfn.model.HistoryEventType;
import software.amazon.awssdk.services.sfn.model.IncludedData;
import software.amazon.awssdk.services.sfn.model.InvalidEncryptionConfigurationException;
import software.amazon.awssdk.services.sfn.model.KmsInvalidStateException;
import software.amazon.awssdk.services.sfn.model.KmsKeyState;
import software.amazon.awssdk.services.sfn.model.StateMachineType;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A customer managed key KMS refuses to use, whoever asks, refuses what Step Functions would use it for, with IAM
 * enforcement off as on. The guide: "If a AWS KMS key is disabled in AWS KMS, any related running executions will
 * fail. New executions cannot be started. You can no longer decrypt the data encrypted under that disabled AWS KMS key
 * until it is re-enabled."
 */
@QuarkusTest
class StepFunctionsKmsKeyStateIntegrationTest {

    private static final String DEFINITION = """
            {"StartAt":"Done","States":{"Done":{"Type":"Pass","End":true}}}""";
    private static final String ROLE = "arn:aws:iam::000000000000:role/key-state";

    @TestHTTPResource
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final StaticCredentialsProvider credentials = StaticCredentialsProvider.create(
            AwsBasicCredentials.create("test", "test"));
    private SfnClient sfn;
    private KmsClient kms;
    private String key;

    @BeforeEach
    void createKey() {
        sfn = SfnClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder()).credentialsProvider(credentials)
                .overrideConfiguration(config -> config.putAdvancedOption(
                        SdkAdvancedClientOption.DISABLE_HOST_PREFIX_INJECTION, true))
                .build();
        cleanup.register(sfn::close);
        kms = kmsClient(Region.US_EAST_1);
        key = newKey(KeySpec.SYMMETRIC_DEFAULT);
    }

    /**
     * The model gives {@code InvalidEncryptionConfiguration} for "the KMS key is not symmetric or inactive", and a key
     * KMS holds nothing under encrypts nothing either.
     */
    @Test
    void aKeyKmsDoesNotUseIsNotAValidConfiguration() {
        String missing = "alias/missing-" + UUID.randomUUID();
        String notFound = "Alias arn:aws:kms:us-east-1:000000000000:" + missing + " is not found.";
        assertInvalidConfiguration(() -> createMachine(missing, StateMachineType.STANDARD, DEFINITION), notFound);
        assertInvalidConfiguration(() -> createActivity(missing), notFound);

        String asymmetric = newKey(KeySpec.RSA_2048);
        assertInvalidConfiguration(() -> createMachine(asymmetric, StateMachineType.STANDARD, DEFINITION),
                "You cannot generate a data key with an asymmetric CMK");

        String plain = createMachine(null, StateMachineType.STANDARD, DEFINITION);
        kms.disableKey(request -> request.keyId(key));
        String disabled = key + " is disabled.";
        assertInvalidConfiguration(() -> createMachine(key, StateMachineType.STANDARD, DEFINITION), disabled);
        assertInvalidConfiguration(() -> sfn.updateStateMachine(request -> request.stateMachineArn(plain)
                .definition(DEFINITION).encryptionConfiguration(encryptedWith(key))), disabled);
        assertInvalidConfiguration(() -> createActivity(key), disabled);
    }

    /** "New executions cannot be started", and data under the key is not read until it is enabled again. */
    @Test
    void aDisabledKeyStopsNewExecutionsAndReadsOfItsDataUntilItIsEnabled() {
        String machine = createMachine(key, StateMachineType.STANDARD, DEFINITION);
        String execution = sfn.startExecution(request -> request.stateMachineArn(machine)).executionArn();
        kms.disableKey(request -> request.keyId(key));
        String disabled = key + " is disabled.";

        assertInvalidState(() -> sfn.startExecution(request -> request.stateMachineArn(machine)),
                KmsKeyState.DISABLED, disabled);
        assertInvalidState(() -> sfn.describeStateMachine(request -> request.stateMachineArn(machine)),
                KmsKeyState.DISABLED, disabled);
        assertInvalidState(() -> sfn.describeExecution(request -> request.executionArn(execution)),
                KmsKeyState.DISABLED, disabled);
        assertInvalidState(() -> sfn.describeStateMachineForExecution(request -> request.executionArn(execution)),
                KmsKeyState.DISABLED, disabled);
        assertInvalidState(() -> sfn.getExecutionHistory(request -> request.executionArn(execution)),
                KmsKeyState.DISABLED, disabled);
        assertEquals(execution, sfn.describeExecution(request -> request.executionArn(execution)
                .includedData(IncludedData.METADATA_ONLY)).executionArn());
        assertEquals(machine, sfn.describeStateMachine(request -> request.stateMachineArn(machine)
                .includedData(IncludedData.METADATA_ONLY)).stateMachineArn());

        kms.enableKey(request -> request.keyId(key));
        assertTrue(sfn.startExecution(request -> request.stateMachineArn(machine)).executionArn()
                .startsWith(machine.replace(":stateMachine:", ":execution:")));
    }

    @Test
    void aKeyPendingDeletionIsReportedAsSuch() {
        String machine = createMachine(key, StateMachineType.STANDARD, DEFINITION);
        kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7));
        try {
            assertInvalidState(() -> sfn.startExecution(request -> request.stateMachineArn(machine)),
                    KmsKeyState.PENDING_DELETION, key + " is pending deletion.");
        } finally {
            kms.cancelKeyDeletion(request -> request.keyId(key));
        }
    }

    /** Step Functions' model has no state of its own for a primary key that waits for its replicas' deletion. */
    @Test
    void aPrimaryKeyPendingReplicaDeletionIsReportedAsPendingDeletion() {
        String primary = kms.createKey(request -> request.multiRegion(true)).keyMetadata().arn();
        String replica = kms.replicateKey(request -> request.keyId(primary).replicaRegion("us-west-2"))
                .replicaKeyMetadata().arn();
        KmsClient west = kmsClient(Region.US_WEST_2);
        cleanup.register(() -> west.scheduleKeyDeletion(request -> request.keyId(replica).pendingWindowInDays(7)));
        String machine = createMachine(primary, StateMachineType.STANDARD, DEFINITION);

        kms.scheduleKeyDeletion(request -> request.keyId(primary).pendingWindowInDays(7));

        assertInvalidState(() -> sfn.startExecution(request -> request.stateMachineArn(machine)),
                KmsKeyState.PENDING_DELETION, primary + " is pending replica deletion.");
    }

    /** A synchronous start runs an execution under the key, whatever data its caller asks to see. */
    @Test
    void aSynchronousStartNeedsTheKeyEvenWithoutItsData() {
        String machine = createMachine(key, StateMachineType.EXPRESS, DEFINITION);
        kms.disableKey(request -> request.keyId(key));

        assertInvalidState(() -> sfn.startSyncExecution(request -> request.stateMachineArn(machine)
                .includedData(IncludedData.METADATA_ONLY)), KmsKeyState.DISABLED, key + " is disabled.");
    }

    /**
     * "Step Functions will encrypt the error and cause fields using the AWS KMS key", and "a caller can stop an
     * execution without using any AWS KMS permissions in the execution role if the caller provides a null value for
     * both error and cause fields because no data needs to be encrypted". A task's output goes into the execution's
     * history, which "will be encrypted with the key applied to the State Machine".
     */
    @Test
    void taskResultsAndStopsCarryingDataNeedTheKey() {
        String activity = createActivity(null);
        String machine = createMachine(key, StateMachineType.STANDARD, """
                {"StartAt":"Work","States":{"Work":{"Type":"Task","Resource":"%s","End":true}}}"""
                .formatted(activity));
        String execution = sfn.startExecution(request -> request.stateMachineArn(machine)).executionArn();
        String token = sfn.getActivityTask(request -> request.activityArn(activity)).taskToken();
        kms.disableKey(request -> request.keyId(key));
        String disabled = key + " is disabled.";

        assertInvalidState(() -> sfn.sendTaskSuccess(request -> request.taskToken(token).output("{}")),
                KmsKeyState.DISABLED, disabled);
        assertInvalidState(() -> sfn.sendTaskFailure(request -> request.taskToken(token).error("Failed")),
                KmsKeyState.DISABLED, disabled);
        assertInvalidState(() -> sfn.stopExecution(request -> request.executionArn(execution).cause("stopped")),
                KmsKeyState.DISABLED, disabled);

        sfn.sendTaskFailure(request -> request.taskToken(token));
        sfn.stopExecution(request -> request.executionArn(execution));
        // An execution that has ended takes nothing more from a stop, so there is nothing to encrypt.
        sfn.stopExecution(request -> request.executionArn(execution).cause("stopped again"));
    }

    /**
     * Step Functions stops the child of a {@code .sync} task whose parent ends first, which no caller asks for, so the
     * child's key is not the caller's to use: a child under a disabled key ends all the same.
     */
    @Test
    void aParentEndsItsChildWhateverTheChildsKey() {
        String child = createMachine(key, StateMachineType.STANDARD, """
                {"StartAt":"Hold","States":{"Hold":{"Type":"Wait","Seconds":300,"End":true}}}""");
        String parent = createMachine(null, StateMachineType.STANDARD, """
                {"StartAt":"Run","States":{"Run":{"Type":"Task",
                "Resource":"arn:aws:states:::states:startExecution.sync:2",
                "Parameters":{"StateMachineArn":"%s"},"End":true}}}""".formatted(child));
        String parentExecution = sfn.startExecution(request -> request.stateMachineArn(parent)).executionArn();
        String childExecution = await().until(() -> sfn.listExecutions(request -> request.stateMachineArn(child))
                .executions(), started -> !started.isEmpty()).get(0).executionArn();
        kms.disableKey(request -> request.keyId(key));

        sfn.stopExecution(request -> request.executionArn(parentExecution));

        await().until(() -> sfn.describeExecution(request -> request.executionArn(childExecution)
                .includedData(IncludedData.METADATA_ONLY)).status(), ExecutionStatus.ABORTED::equals);
    }

    @Test
    void anActivityUnderADisabledKeyGivesNoTask() {
        String activity = createActivity(key);
        kms.disableKey(request -> request.keyId(key));

        assertInvalidState(() -> sfn.getActivityTask(request -> request.activityArn(activity)),
                KmsKeyState.DISABLED, key + " is disabled.");
    }

    /**
     * A task of an activity whose key KMS refuses fails the execution, as the guide says of a disabled key, with
     * {@code States.Runtime}, which the Catch on {@code States.ALL} does not take.
     */
    @Test
    void aTaskOfAnActivityUnderADisabledKeyFailsTheExecution() {
        String execution = startUnderADisabledActivityKey("""
                {"StartAt":"Work","States":{
                  "Work":{"Type":"Task","Resource":"%s","TimeoutSeconds":60,"End":true,
                    "Catch":[{"ErrorEquals":["States.ALL"],"Next":"Caught"}]},
                  "Caught":{"Type":"Pass","End":true}}}""");

        String cause = assertFailedWithRuntime(execution);
        assertTrue(cause.startsWith(key + " is disabled. (Service: Kms, Status Code: 400"), cause);
        List<HistoryEvent> events = sfn.getExecutionHistory(request -> request.executionArn(execution)).events();
        assertEquals("States.Runtime", events.stream()
                .filter(event -> event.type() == HistoryEventType.ACTIVITY_SCHEDULE_FAILED).findFirst().orElseThrow()
                .activityScheduleFailedEventDetails().error());
        assertTrue(events.stream().noneMatch(event -> event.type() == HistoryEventType.PASS_STATE_ENTERED),
                events.toString());
    }

    /** The refused key is the execution's to fail on, not an item's, so no failure tolerance of a Map takes it. */
    @Test
    void aDistributedMapDoesNotTolerateAnActivityUnderADisabledKey() {
        String execution = startUnderADisabledActivityKey("""
                {"StartAt":"Each","States":{
                  "Each":{"Type":"Map","ItemsPath":"$.items","ToleratedFailurePercentage":100,"Next":"After",
                    "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"STANDARD"},
                      "StartAt":"Work","States":{
                        "Work":{"Type":"Task","Resource":"%s","TimeoutSeconds":60,"End":true}}}},
                  "After":{"Type":"Pass","End":true}}}""");

        String cause = assertFailedWithRuntime(execution);
        assertTrue(cause.contains(key + " is disabled. (Service: Kms, Status Code: 400"), cause);
        List<HistoryEvent> events = sfn.getExecutionHistory(request -> request.executionArn(execution)).events();
        assertTrue(events.stream().noneMatch(event -> event.type() == HistoryEventType.PASS_STATE_ENTERED),
                events.toString());
    }

    /** Starts {@code definition}, its activity's ARN in place of %s, once the activity's key is disabled. */
    private String startUnderADisabledActivityKey(String definition) {
        String activity = createActivity(key);
        String machine = createMachine(null, StateMachineType.STANDARD, definition.formatted(activity));
        kms.disableKey(request -> request.keyId(key));
        return sfn.startExecution(request -> request.stateMachineArn(machine).input("{\"items\":[1]}"))
                .executionArn();
    }

    /** The execution's cause, once it has failed with {@code States.Runtime}. */
    private String assertFailedWithRuntime(String execution) {
        DescribeExecutionResponse ended = await().until(() -> sfn.describeExecution(request -> request
                .executionArn(execution)), described -> described.status() != ExecutionStatus.RUNNING);
        assertEquals(ExecutionStatus.FAILED, ended.status());
        assertEquals("States.Runtime", ended.error());
        return ended.cause();
    }

    private KmsClient kmsClient(Region region) {
        KmsClient client = KmsClient.builder().endpointOverride(endpoint).region(region)
                .httpClientBuilder(UrlConnectionHttpClient.builder()).credentialsProvider(credentials).build();
        cleanup.register(client::close);
        return client;
    }

    private String newKey(KeySpec spec) {
        String arn = kms.createKey(request -> request.keySpec(spec).keyUsage(KeyUsageType.ENCRYPT_DECRYPT))
                .keyMetadata().arn();
        cleanup.register(() -> kms.scheduleKeyDeletion(request -> request.keyId(arn).pendingWindowInDays(7)));
        return arn;
    }

    /** A state machine encrypted with {@code keyId}, or with an AWS owned key for none. */
    private String createMachine(String keyId, StateMachineType type, String definition) {
        String arn = sfn.createStateMachine(request -> request.name("key-state-" + UUID.randomUUID())
                .definition(definition).roleArn(ROLE).type(type).encryptionConfiguration(encryptedWith(keyId)))
                .stateMachineArn();
        cleanup.register(() -> sfn.deleteStateMachine(request -> request.stateMachineArn(arn)));
        return arn;
    }

    private String createActivity(String keyId) {
        String arn = sfn.createActivity(request -> request.name("key-state-" + UUID.randomUUID())
                .encryptionConfiguration(encryptedWith(keyId))).activityArn();
        cleanup.register(() -> sfn.deleteActivity(request -> request.activityArn(arn)));
        return arn;
    }

    private static EncryptionConfiguration encryptedWith(String keyId) {
        return keyId == null ? EncryptionConfiguration.builder().type(EncryptionType.AWS_OWNED_KEY).build()
                : EncryptionConfiguration.builder().type(EncryptionType.CUSTOMER_MANAGED_KMS_KEY).kmsKeyId(keyId)
                .build();
    }

    /** Refused with KMS's message, as Step Functions relays it. */
    private static void assertInvalidConfiguration(Executable call, String kmsMessage) {
        InvalidEncryptionConfigurationException refused = assertThrows(InvalidEncryptionConfigurationException.class,
                call);
        assertEquals(400, refused.statusCode());
        assertTrue(refused.awsErrorDetails().errorMessage().startsWith(kmsMessage + " (Service: Kms, Status Code: 400"),
                refused.awsErrorDetails().errorMessage());
    }

    private static void assertInvalidState(Executable call, KmsKeyState state, String kmsMessage) {
        KmsInvalidStateException refused = assertThrows(KmsInvalidStateException.class, call);
        assertEquals(400, refused.statusCode());
        assertEquals(state, refused.kmsKeyState());
        assertTrue(refused.awsErrorDetails().errorMessage().startsWith(kmsMessage + " (Service: Kms, Status Code: 400"),
                refused.awsErrorDetails().errorMessage());
    }
}

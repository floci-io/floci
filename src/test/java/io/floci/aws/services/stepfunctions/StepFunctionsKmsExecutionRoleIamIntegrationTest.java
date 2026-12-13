package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.floci.aws.testing.StepFunctionsTestClient.policy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An execution's role uses the customer managed keys of its state machine and of the activities it runs: "For an
 * execution to successfully complete when using customer managed key encryption, the execution role needs to be granted
 * kms:GenerateDataKey and kms:Decrypt permissions for AWS KMS keys used by the state machine." The account itself calls
 * Step Functions, so only the role's permissions decide.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StepFunctionsKmsExecutionRoleIamIntegrationTest {

    private static final String ACCOUNT = "418273645091";
    private static final String DEFINITION = """
            {"StartAt":"Done","States":{"Done":{"Type":"Pass","End":true}}}""";
    private static final int SECONDS = 20;

    @TestHTTPResource
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private StepFunctionsTestClient states;
    private String key;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createKey() {
        states = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        String created = kms("CreateKey", Map.of()).jsonPath().getString("KeyMetadata.Arn");
        cleanup.register(() -> kms("ScheduleKeyDeletion", Map.of("KeyId", created, "PendingWindowInDays", 7)));
        key = created;
    }

    /**
     * "To successfully start an execution for Standard workflows and Asynchronous Express workflows with customer
     * managed keys, your execution role requires kms:Decrypt and kms:GenerateDataKey permissions. The execution role
     * for Synchronous Express execution requires kms:Decrypt."
     */
    @ParameterizedTest
    @CsvSource({
            "STANDARD,StartExecution,kms:Decrypt,kms:GenerateDataKey",
            "STANDARD,StartExecution,kms:GenerateDataKey,kms:Decrypt",
            "EXPRESS,StartExecution,kms:Decrypt,kms:GenerateDataKey",
            "EXPRESS,StartExecution,kms:GenerateDataKey,kms:Decrypt",
            "EXPRESS,StartSyncExecution,kms:Decrypt,"
    })
    void aRoleWithoutAPermissionTheGuideGivesStartsNothing(String type, String operation, String missing,
                                                           String granted) {
        String refusedRole = role(allow(key, granted == null ? "kms:GenerateDataKey" : granted));
        String refused = encryptedMachine(type, refusedRole);

        Response response = start(operation, refused);

        assertEquals(400, response.statusCode());
        assertTrue(response.jsonPath().getString("__type").endsWith("KmsAccessDeniedException"), response.asString());
        String message = response.jsonPath().getString("message");
        assertTrue(message.startsWith("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/"
                + refusedRole.substring(refusedRole.lastIndexOf('/') + 1) + " is not authorized to perform: " + missing
                + " on resource: " + key + " because no identity-based policy allows the " + missing
                + " action (Service: Kms, Status Code: 400, Request ID: "), message);
        if ("STANDARD".equals(type)) {
            assertEquals(List.of(), states.request(ACCOUNT, "ListExecutions", Map.of("stateMachineArn", refused))
                    .jsonPath().getList("executions"));
        }

        String allowed = encryptedMachine(type, role(granted == null
                ? allow(key, missing) : allow(key, missing, granted)));
        assertEquals(200, start(operation, allowed).statusCode());
    }

    /** A grant can be limited to a state machine, which a role's requests name as their encryption context. */
    @Test
    void aRolesRequestsCarryTheStateMachineAndNoViaServiceKey() {
        String context = "kms:EncryptionContext:aws:states:stateMachineArn";
        String role = role(allowIf("StringLike", Map.of(context, "arn:aws:states:*:stateMachine:granted-*")));
        String granted = states.createMachine(ACCOUNT, "granted-", DEFINITION, "STANDARD", role);
        encrypt(granted);
        assertEquals(200, start("StartExecution", granted).statusCode());
        assertEquals(400, start("StartExecution", encryptedMachine("STANDARD", role)).statusCode());

        // "Adding kms:ViaService condition to an execution role can prevent a new execution from starting".
        String viaService = encryptedMachine("STANDARD", role(allowIf("StringEquals", Map.of(
                "kms:ViaService", "states.us-east-1.amazonaws.com"))));
        assertEquals(400, start("StartExecution", viaService).statusCode());
    }

    /** The role is the caller of its own requests to KMS, whose account {@code kms:CallerAccount} names. */
    @Test
    void aGrantLimitedToTheRolesAccountHolds() {
        assertEquals(200, start("StartExecution", encryptedMachine("STANDARD", role(
                allowIf("StringEquals", Map.of("kms:CallerAccount", ACCOUNT))))).statusCode());
        assertEquals(400, start("StartExecution", encryptedMachine("STANDARD", role(
                allowIf("StringEquals", Map.of("kms:CallerAccount", "999999999999"))))).statusCode());
    }

    /** An AWS managed key lets its account use it through its service alone, and the role calls KMS itself. */
    @Test
    void aRoleNeedsPermissionOnAnAwsManagedKeyToo() {
        key = "alias/aws/sqs";

        Response response = start("StartExecution", encryptedMachine("STANDARD", role(allow("*", "sqs:*"))));

        assertEquals(400, response.statusCode());
        assertTrue(response.jsonPath().getString("message").contains("is not authorized to perform: kms:Decrypt"),
                response.asString());
    }

    @Test
    void theKeysOwnPolicyRefusesARoleItsPoliciesAllow() {
        String role = role(allow(key, "kms:Decrypt", "kms:GenerateDataKey"));
        kms("PutKeyPolicy", Map.of("KeyId", key, "PolicyName", "default", "Policy", policy(List.of(
                Map.of("Effect", "Allow", "Principal", Map.of("AWS", "arn:aws:iam::" + ACCOUNT + ":root"),
                        "Action", "kms:*", "Resource", "*"),
                Map.of("Effect", "Deny", "Principal", Map.of("AWS", role), "Action", "kms:GenerateDataKey",
                        "Resource", "*")))));

        Response response = start("StartExecution", encryptedMachine("STANDARD", role));

        assertEquals(400, response.statusCode());
        String message = response.jsonPath().getString("message");
        assertTrue(message.contains("with an explicit deny in a resource-based policy"), message);
    }

    @Test
    void anAwsOwnedKeyNeedsNoPermissionOfTheRole() throws Exception {
        String machine = states.createMachine(ACCOUNT, "owned-", DEFINITION, "STANDARD", role(allow("*", "sqs:*")));

        String execution = states.start(ACCOUNT, machine, "{}");

        assertEquals("SUCCEEDED", states.terminal(ACCOUNT, execution, SECONDS).jsonPath().getString("status"));
    }

    /**
     * "When customer managed key encryption is enabled on an Activity Task, the state machine execution role will
     * require kms:GenerateDataKey and kms:Decrypt permission for the activity key."
     */
    @ParameterizedTest
    @CsvSource({"kms:Decrypt,kms:GenerateDataKey", "kms:GenerateDataKey,kms:Decrypt"})
    void aTaskOfAnActivityWhoseKeyTheRoleMayNotUseIsNotScheduled(String missing, String granted) throws Exception {
        String activity = activity();
        String definition = """
                {"StartAt":"Work","States":{"Work":{"Type":"Task","Resource":"%s","TimeoutSeconds":60,"End":true}}}"""
                .formatted(activity);

        String refused = states.start(ACCOUNT, states.createMachine(ACCOUNT, "activity-", definition, "STANDARD",
                role(allow(key, granted))), "{}");

        Response ended = states.terminal(ACCOUNT, refused, SECONDS);
        assertEquals("FAILED", ended.jsonPath().getString("status"));
        assertEquals("States.Permissions", ended.jsonPath().getString("error"));
        List<JsonNode> events = states.eventsOfType(ACCOUNT, refused, "ActivityScheduleFailed");
        assertEquals(1, events.size());
        JsonNode details = events.getFirst().path("activityScheduleFailedEventDetails");
        assertEquals("States.Permissions", details.path("error").asString());
        assertTrue(details.path("cause").asString().contains("is not authorized to perform: " + missing
                + " on resource: " + key), details.toString());
        assertEquals(List.of(), states.eventsOfType(ACCOUNT, refused, "ActivityFailed"));

        states.start(ACCOUNT, states.createMachine(ACCOUNT, "activity-", definition, "STANDARD",
                role(allowIf("StringEquals", Map.of("kms:EncryptionContext:aws:states:activityArn", activity)))), "{}");
        assertNotNull(states.request(ACCOUNT, "GetActivityTask", Map.of("activityArn", activity))
                .jsonPath().getString("taskToken"));
    }

    /** A nested execution runs as its own state machine's role, whose refusal fails the task that starts it. */
    @Test
    void aNestedExecutionsOwnRoleIsChecked() throws Exception {
        String child = encryptedMachine("STANDARD", role(allow(key, "kms:Decrypt")));
        String parent = states.createMachine(ACCOUNT, "parent-", """
                {"StartAt":"Start","States":{"Start":{"Type":"Task","Resource":"arn:aws:states:::states:startExecution",
                 "Parameters":{"StateMachineArn":"%s"},"End":true}}}""".formatted(child), "STANDARD",
                role(allow("*", "states:StartExecution", "kms:Decrypt", "kms:GenerateDataKey")));

        Response ended = states.terminal(ACCOUNT, states.start(ACCOUNT, parent, "{}"), SECONDS);

        assertEquals("FAILED", ended.jsonPath().getString("status"));
        assertEquals("StepFunctions.KmsAccessDeniedException", ended.jsonPath().getString("error"));
    }

    private Response start(String operation, String machine) {
        return states.request(ACCOUNT, operation, Map.of("stateMachineArn", machine, "input", "{}"));
    }

    private String encryptedMachine(String type, String role) {
        String machine = states.createMachine(ACCOUNT, "kms-role-", DEFINITION, type, role);
        encrypt(machine);
        return machine;
    }

    private void encrypt(String machine) {
        states.request(ACCOUNT, "UpdateStateMachine", Map.of("stateMachineArn", machine, "definition", DEFINITION,
                "encryptionConfiguration", encryptedWithKey())).then().statusCode(200);
    }

    private String activity() {
        Response created = states.request(ACCOUNT, "CreateActivity", Map.of("name", "kms-role-" + UUID.randomUUID(),
                "encryptionConfiguration", encryptedWithKey()));
        created.then().statusCode(200);
        String activity = created.jsonPath().getString("activityArn");
        cleanup.register(() -> states.request(ACCOUNT, "DeleteActivity", Map.of("activityArn", activity)));
        return activity;
    }

    private Map<String, Object> encryptedWithKey() {
        return Map.of("type", "CUSTOMER_MANAGED_KMS_KEY", "kmsKeyId", key);
    }

    private String role(String policy) {
        return states.role(ACCOUNT, "kms-role-", STATES_TRUST, policy);
    }

    private String allowIf(String operator, Map<String, String> conditions) {
        return policy(List.of(Map.of("Effect", "Allow", "Action", List.of("kms:Decrypt", "kms:GenerateDataKey"),
                "Resource", key, "Condition", Map.of(operator, conditions))));
    }

    private Response kms(String operation, Map<String, ?> body) {
        Response response = states.json(ACCOUNT, "kms", "TrentService." + operation, "application/x-amz-json-1.1",
                body);
        response.then().statusCode(200);
        return response;
    }
}

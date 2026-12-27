package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.notNullValue;

/**
 * A dead-letter queue redrive is checked as the actions the Amazon SQS developer guide's table of minimum permissions
 * gives each task, each on the queue it names: "Add the sqs:StartMessageMoveTask, sqs:ReceiveMessage,
 * sqs:DeleteMessage, and sqs:GetQueueAttributes of the dead-letter queue", "Add the sqs:SendMessage of the destination
 * queue", and "Add the sqs:ListMessageMoveTasks and sqs:GetQueueAttributes of the dead-letter queue". AWS's own
 * fidelity check, verified against two sandboxed accounts
 * (behavioral/iam__sqs__sts/check_start_message_move_task_requires_composite_source_and_destination_permissions.py in
 * aws/aws-emulator-evaluation-suite), refuses a caller granted sqs:StartMessageMoveTask alone on the dead-letter queue,
 * naming sqs:ReceiveMessage on it, and lets the same call through once the five are granted, sqs:SendMessage on the
 * destination queue alone. The grants name each queue's ARN, so an allowed call is one checked on those queues.
 * Cancelling needs the same actions of the dead-letter queue, which CancelMessageMoveTask's request names only by the
 * task's handle: the queue is the task's {@code SourceArn}, as ListMessageMoveTasks describes the task.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SqsMessageMoveTaskEnforcementIntegrationTest {

    private static final String ACCOUNT_ID = "000000000000";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void startMessageMoveTaskAloneOnTheDeadLetterQueueIsRefusedOnItsReceiveMessage() {
        Queues queues = queues();
        String caller = userWithPolicy(allow("sqs:StartMessageMoveTask", queues.deadLetter()));

        startMessageMoveTask(caller, queues)
                .statusCode(400)
                .body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: sqs:ReceiveMessage"));
    }

    @Test
    void theGuidesGrantStartsTheTaskWithSendMessageAloneOnTheDestination() {
        Queues queues = queues();
        String caller = userWithPolicy(allow("sqs:StartMessageMoveTask", queues.deadLetter()) + ","
                + allow("sqs:ReceiveMessage", queues.deadLetter()) + ","
                + allow("sqs:DeleteMessage", queues.deadLetter()) + ","
                + allow("sqs:GetQueueAttributes", queues.deadLetter()) + ","
                + allow("sqs:SendMessage", queues.destination()));

        startMessageMoveTask(caller, queues)
                .statusCode(200)
                .body("TaskHandle", notNullValue());
    }

    @Test
    void theDestinationIsCheckedAsSendMessage() {
        Queues queues = queues();
        String caller = userWithPolicy(allow("sqs:StartMessageMoveTask", queues.deadLetter()) + ","
                + allow("sqs:ReceiveMessage", queues.deadLetter()) + ","
                + allow("sqs:DeleteMessage", queues.deadLetter()) + ","
                + allow("sqs:GetQueueAttributes", queues.deadLetter()) + ","
                + allow("sqs:StartMessageMoveTask", queues.destination()));

        startMessageMoveTask(caller, queues)
                .statusCode(400)
                .body(containsString("not authorized to perform: sqs:SendMessage"));
    }

    @Test
    void listMessageMoveTasksNeedsGetQueueAttributesOfTheDeadLetterQueue() {
        Queues queues = queues();
        String listing = userWithPolicy(allow("sqs:ListMessageMoveTasks", queues.deadLetter()));
        String reading = userWithPolicy(allow("sqs:ListMessageMoveTasks", queues.deadLetter()) + ","
                + allow("sqs:GetQueueAttributes", queues.deadLetter()));

        sqs(listing, "ListMessageMoveTasks", """
                {"SourceArn": "%s"}""".formatted(queues.deadLetter()))
                .statusCode(400)
                .body(containsString("not authorized to perform: sqs:GetQueueAttributes"));
        sqs(reading, "ListMessageMoveTasks", """
                {"SourceArn": "%s"}""".formatted(queues.deadLetter()))
                .statusCode(200);
    }

    @Test
    void cancellingATaskAloneOnItsDeadLetterQueueIsRefusedOnItsReceiveMessage() {
        Queues queues = queues();
        String handle = startedTask(queues);
        String caller = userWithPolicy(allow("sqs:CancelMessageMoveTask", queues.deadLetter()));

        cancel(caller, handle)
                .statusCode(400)
                .body(containsString("not authorized to perform: sqs:ReceiveMessage"));
    }

    @Test
    void theGuidesGrantOnTheTasksDeadLetterQueueCancelsIt() {
        Queues queues = queues();
        String handle = startedTask(queues);
        String caller = userWithPolicy(redriveGrant(queues.deadLetter()));

        cancel(caller, handle).statusCode(200);
    }

    @Test
    void theGrantOnAnotherQueueDoesNotCancelTheTask() {
        Queues queues = queues();
        String handle = startedTask(queues);
        String caller = userWithPolicy(redriveGrant(queues.destination()));

        cancel(caller, handle)
                .statusCode(400)
                .body(containsString("not authorized to perform: sqs:CancelMessageMoveTask"));
    }

    @Test
    void aHandleNamingNoTaskIsRefusedToACallerWithoutTheActionBeforeTheTaskIsLookedUp() {
        String caller = userWithPolicy(allow("sqs:ListQueues", "*"));

        cancel(caller, "bm8tc3VjaC10YXNr")
                .statusCode(400)
                .body(containsString("not authorized to perform: sqs:CancelMessageMoveTask"));
    }

    private String startedTask(Queues queues) {
        return startMessageMoveTask(ACCOUNT_ID, queues).statusCode(200).extract().path("TaskHandle");
    }

    private static String redriveGrant(String queue) {
        return allow("sqs:CancelMessageMoveTask", queue) + "," + allow("sqs:ReceiveMessage", queue) + ","
                + allow("sqs:DeleteMessage", queue) + "," + allow("sqs:GetQueueAttributes", queue);
    }

    private static ValidatableResponse cancel(String accessKeyId, String handle) {
        return sqs(accessKeyId, "CancelMessageMoveTask", """
                {"TaskHandle": "%s"}""".formatted(handle));
    }

    /** A dead-letter queue, a queue whose redrive policy targets it, and a destination queue, by their ARNs. */
    private record Queues(String deadLetter, String destination) {
    }

    private Queues queues() {
        String deadLetter = queueArn(createQueue("move-dlq-", "{}"));
        createQueue("move-source-", """
                {"Attributes": {"RedrivePolicy": "{\\"deadLetterTargetArn\\":\\"%s\\",\\"maxReceiveCount\\":2}"}}"""
                .formatted(deadLetter));
        return new Queues(deadLetter, queueArn(createQueue("move-destination-", "{}")));
    }

    private String createQueue(String prefix, String attributes) {
        String name = prefix + UUID.randomUUID().toString().substring(0, 8);
        String body = attributes.equals("{}") ? """
                {"QueueName": "%s"}""".formatted(name)
                : attributes.replaceFirst("^\\{", "{\"QueueName\": \"" + name + "\", ");
        String queueUrl = sqs(ACCOUNT_ID, "CreateQueue", body).statusCode(200).extract().path("QueueUrl");
        cleanup.register(() -> sqs(ACCOUNT_ID, "DeleteQueue", """
                {"QueueUrl": "%s"}""".formatted(queueUrl)).statusCode(200));
        return queueUrl;
    }

    private static String queueArn(String queueUrl) {
        return sqs(ACCOUNT_ID, "GetQueueAttributes", """
                {"QueueUrl": "%s", "AttributeNames": ["QueueArn"]}""".formatted(queueUrl))
                .statusCode(200).extract().path("Attributes.QueueArn");
    }

    private static String allow(String action, String resource) {
        return """
                {"Effect":"Allow","Action":"%s","Resource":"%s"}""".formatted(action, resource);
    }

    private String userWithPolicy(String statements) {
        String userName = "mover-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT_ID, "iam"),
                userName).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "only",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return accessKeyId;
    }

    private static ValidatableResponse startMessageMoveTask(String accessKeyId, Queues queues) {
        return sqs(accessKeyId, "StartMessageMoveTask", """
                {"SourceArn": "%s", "DestinationArn": "%s"}""".formatted(queues.deadLetter(), queues.destination()));
    }

    private static ValidatableResponse sqs(String accessKeyId, String operation, String body) {
        return given()
                .header("Authorization", auth(accessKeyId, "sqs"))
                .header("X-Amz-Target", "AmazonSQS." + operation)
                .contentType("application/x-amz-json-1.0")
                .body(body)
        .when()
                .post("/")
        .then();
    }
}

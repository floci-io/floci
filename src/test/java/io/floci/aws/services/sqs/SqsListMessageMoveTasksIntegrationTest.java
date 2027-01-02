package io.floci.aws.services.sqs;

import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.SqsSdkQueues;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.ListMessageMoveTasksResultEntry;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.SqsRedrivePolicies.redrivePolicy;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** What ListMessageMoveTasks returns, over the JSON protocol of current SDKs and the Query protocol of older ones. */
@QuarkusTest
class SqsListMessageMoveTasksIntegrationTest {

    /** The element older SDKs read each task from: the list is flattened, so it has no {@code member} elements. */
    private static final String QUERY_ENTRY =
            "ListMessageMoveTasksResponse.ListMessageMoveTasksResult.ListMessageMoveTasksResultEntry";

    @Inject
    MutableClock clock;

    private final String unique = UUID.randomUUID().toString();
    private SqsSdkQueues queues;
    private SqsClient sqs;
    private String deadLetterUrl;
    private String deadLetterArn;
    private String destinationArn;

    @BeforeEach
    void createQueues() {
        queues = new SqsSdkQueues();
        sqs = queues.client();
        deadLetterUrl = queues.create("dlq-" + unique, Map.of());
        deadLetterArn = queues.arn(deadLetterUrl);
        destinationArn = queues.arn(queues.create("destination-" + unique, Map.of()));
        queues.create("source-" + unique, Map.of(QueueAttributeName.REDRIVE_POLICY, redrivePolicy(deadLetterArn)));
    }

    @AfterEach
    void deleteQueues() {
        queues.close();
    }

    @Test
    void aRunningTaskHasItsHandleAndRate() {
        String handle = startTaskThatKeepsRunning();
        try {
            ListMessageMoveTasksResultEntry task = listed(null).getFirst();
            assertEquals("RUNNING", task.status());
            assertEquals(handle, task.taskHandle());
            assertEquals(1, task.maxNumberOfMessagesPerSecond());

            XmlPath xml = listedOverQuery(null);
            assertEquals("RUNNING", xml.getString(QUERY_ENTRY + ".Status"));
            assertEquals(handle, xml.getString(QUERY_ENTRY + ".TaskHandle"));
            assertEquals("1", xml.getString(QUERY_ENTRY + ".MaxNumberOfMessagesPerSecond"));
        } finally {
            sqs.cancelMessageMoveTask(r -> r.taskHandle(handle));
        }
    }

    @Test
    void aFinishedTaskStartedWithoutARateHasNeitherHandleNorRate() {
        startTask();
        awaitCompleted(1);

        ListMessageMoveTasksResultEntry task = listed(null).getFirst();
        assertEquals(deadLetterArn, task.sourceArn());
        assertEquals(destinationArn, task.destinationArn());
        assertNull(task.taskHandle());
        assertNull(task.maxNumberOfMessagesPerSecond());

        XmlPath xml = listedOverQuery(null);
        assertEquals("COMPLETED", xml.getString(QUERY_ENTRY + ".Status"));
        assertEquals(deadLetterArn, xml.getString(QUERY_ENTRY + ".SourceArn"));
        assertEquals(0, xml.getInt(QUERY_ENTRY + ".TaskHandle.size()"));
        assertEquals(0, xml.getInt(QUERY_ENTRY + ".MaxNumberOfMessagesPerSecond.size()"));
    }

    @Test
    void onlyTheMostRecentTaskIsListedWithoutMaxResults() {
        startTask();
        awaitCompleted(1);
        // A second task on the same queue is refused for a second after the first one started.
        clock.advance(Duration.ofSeconds(1));
        startTask();
        awaitCompleted(2);

        List<ListMessageMoveTasksResultEntry> all = listed(10);
        assertEquals(2, all.size());
        assertEquals(List.of(all.getFirst()), listed(null));

        assertEquals(2, listedOverQuery(10).getInt(QUERY_ENTRY + ".size()"));
        XmlPath latest = listedOverQuery(null);
        assertEquals(1, latest.getInt(QUERY_ENTRY + ".size()"));
        assertEquals(all.getFirst().startedTimestamp(), latest.getLong(QUERY_ENTRY + ".StartedTimestamp"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 11})
    void maxResultsOutsideOneToTenIsRefused(int maxResults) {
        String message = "Value for parameter MaxResults is invalid. Reason: You must enter a number that's between 1 "
                + "and 10.";

        assertAwsError("InvalidParameterValue", 400, message, () -> listed(maxResults));

        listOverQuery(maxResults).statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    @Test
    void aSourceArnOfNoQueueIsRefused() {
        String missingArn = deadLetterArn + "-missing";
        String message = "The resource that you specified for the SourceArn parameter doesn't exist.";

        assertAwsError("ResourceNotFoundException", 404, message,
                () -> sqs.listMessageMoveTasks(r -> r.sourceArn(missingArn)));

        listOverQuery(missingArn, null).statusCode(404)
                .body("ErrorResponse.Error.Code", equalTo("ResourceNotFoundException"))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    @Test
    void aQueueWithoutTasksListsNone() {
        assertEquals(List.of(), listed(null));
        assertEquals(0, listedOverQuery(null).getInt(QUERY_ENTRY + ".size()"));
        // Also a queue that is no dead-letter queue, as the destination is here.
        assertEquals(List.of(), sqs.listMessageMoveTasks(r -> r.sourceArn(destinationArn)).results());
    }

    /** Moves 100 messages at one per second, so the task is still running when a slow test run lists it. */
    private String startTaskThatKeepsRunning() {
        List<SendMessageBatchRequestEntry> batch = IntStream.range(0, 10)
                .mapToObj(i -> SendMessageBatchRequestEntry.builder().id("m" + i).messageBody("message").build())
                .toList();
        for (int i = 0; i < 10; i++) {
            sqs.sendMessageBatch(r -> r.queueUrl(deadLetterUrl).entries(batch));
        }
        return sqs.startMessageMoveTask(r -> r.sourceArn(deadLetterArn).destinationArn(destinationArn)
                .maxNumberOfMessagesPerSecond(1)).taskHandle();
    }

    private void startTask() {
        sqs.startMessageMoveTask(r -> r.sourceArn(deadLetterArn).destinationArn(destinationArn));
    }

    private void awaitCompleted(int tasks) {
        await().atMost(Duration.ofSeconds(10)).until(() -> listed(10).stream()
                .filter(task -> "COMPLETED".equals(task.status())).count() == tasks);
    }

    private List<ListMessageMoveTasksResultEntry> listed(Integer maxResults) {
        return sqs.listMessageMoveTasks(r -> r.sourceArn(deadLetterArn).maxResults(maxResults)).results();
    }

    private XmlPath listedOverQuery(Integer maxResults) {
        return listOverQuery(maxResults).statusCode(200).extract().xmlPath();
    }

    private ValidatableResponse listOverQuery(Integer maxResults) {
        return listOverQuery(deadLetterArn, maxResults);
    }

    private ValidatableResponse listOverQuery(String sourceArn, Integer maxResults) {
        Map<String, String> params = maxResults == null
                ? Map.of("Action", "ListMessageMoveTasks", "SourceArn", sourceArn)
                : Map.of("Action", "ListMessageMoveTasks", "SourceArn", sourceArn,
                        "MaxResults", maxResults.toString());
        return given().formParams(params).when().post("/").then();
    }
}

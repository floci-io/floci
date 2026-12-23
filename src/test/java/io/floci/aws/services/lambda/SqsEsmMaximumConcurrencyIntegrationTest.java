package io.floci.aws.services.lambda;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** MaximumConcurrency on an SQS event source, against real queues and a function that runs until released. */
@QuarkusTest
class SqsEsmMaximumConcurrencyIntegrationTest {

    private static final String FUNCTION = "esm-maximum-concurrency-fn";
    private static final String SQS_CONTENT_TYPE = "application/x-www-form-urlencoded";

    @InjectMock
    LambdaExecutorService executorService;

    @Inject
    SqsEventSourcePoller poller;

    @Inject
    EsmStore esmStore;

    private final List<String> started = new CopyOnWriteArrayList<>();
    private final Map<String, Integer> running = new ConcurrentHashMap<>();
    private final AtomicInteger mostAtOnce = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);
    private String queueUrl;
    private String mappingId;

    @BeforeEach
    void createFunction() {
        when(executorService.invoke(any(LambdaFunction.class), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(inv -> {
                    JsonNode event = JacksonConfig.jsonMapper().readTree(inv.<byte[]>getArgument(1));
                    String body = event.get("Records").get(0).get("body").asString();
                    running.put(body, 1);
                    mostAtOnce.accumulateAndGet(running.size(), Math::max);
                    started.add(body);
                    release.await(20, TimeUnit.SECONDS);
                    running.remove(body);
                    return new InvokeResult();
                });
        given()
            .contentType("application/json")
            .body("""
                {"FunctionName":"%s","Runtime":"nodejs22.x","Handler":"index.handler",
                 "Role":"arn:aws:iam::000000000000:role/lambda-role","Code":{"ZipFile":"%s"}}
                """.formatted(FUNCTION, LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => {};")))
        .when()
            .post("/2015-03-31/functions")
        .then()
            .statusCode(201);
    }

    @AfterEach
    void cleanUp() {
        release.countDown();
        if (mappingId != null) {
            given().delete("/2015-03-31/event-source-mappings/" + mappingId);
        }
        if (queueUrl != null) {
            sqs("DeleteQueue", Map.of("QueueUrl", queueUrl));
        }
        given().delete("/2015-03-31/functions/" + FUNCTION);
    }

    @Test
    void aStandardQueueIsDeliveredUpToTheConfiguredBatchesAtOnce() throws Exception {
        createQueue("esm-maximum-concurrency", Map.of());
        for (int i = 1; i <= 5; i++) {
            send("m" + i, Map.of());
        }
        createMapping("esm-maximum-concurrency", 3);

        await().atMost(Duration.ofSeconds(10)).until(() -> started.size() == 3);
        // Every slot is taken: one more poll, awaited to its end, leaves the other two on the queue.
        pollOnce();
        assertEquals(3, started.size());
        assertEquals("2", queueAttribute("ApproximateNumberOfMessages"));
        assertEquals("3", queueAttribute("ApproximateNumberOfMessagesNotVisible"));

        release.countDown();
        await().atMost(Duration.ofSeconds(10)).until(() -> started.size() == 5 && running.isEmpty());
        assertEquals(3, mostAtOnce.get());
    }

    @Test
    void aFifoQueueDeliversOneBatchPerMessageGroupAtOnce() throws Exception {
        createQueue("esm-maximum-concurrency.fifo",
                Map.of("Attribute.1.Name", "FifoQueue", "Attribute.1.Value", "true"));
        for (String body : List.of("a1", "a2", "b1", "b2")) {
            send(body, Map.of("MessageGroupId", body.substring(0, 1), "MessageDeduplicationId", body));
        }
        createMapping("esm-maximum-concurrency.fifo", 4);

        await().atMost(Duration.ofSeconds(10)).until(() -> started.size() == 2);
        // Slots are free, but both groups are in flight: one more poll, awaited to its end, starts nothing.
        pollOnce();
        assertEquals(List.of("a1", "b1"), started.stream().sorted().toList());
        assertEquals("2", queueAttribute("ApproximateNumberOfMessagesNotVisible"));

        release.countDown();
        await().atMost(Duration.ofSeconds(10)).until(() -> started.size() == 4 && running.isEmpty());
        assertEquals(List.of("a2", "b2"), started.subList(2, 4).stream().sorted().toList());
    }

    /** Drives one poll of the mapping and waits for every batch it starts to be delivered. */
    private void pollOnce() throws Exception {
        EventSourceMapping esm = esmStore.getForAccount("000000000000", mappingId).orElseThrow();
        poller.pollAndInvoke(esm).get(10, TimeUnit.SECONDS);
    }

    private String queueAttribute(String name) {
        return given()
            .contentType(SQS_CONTENT_TYPE)
            .formParam("Action", "GetQueueAttributes")
            .formParam("QueueUrl", queueUrl)
            .formParam("AttributeName.1", name)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath()
            .getString("GetQueueAttributesResponse.GetQueueAttributesResult.Attribute.Value");
    }

    private void createQueue(String name, Map<String, String> attributes) {
        queueUrl = given()
            .contentType(SQS_CONTENT_TYPE)
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", name)
            .formParams(attributes)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    private void send(String body, Map<String, String> fifoParams) {
        sqs("SendMessage", Map.of("QueueUrl", queueUrl, "MessageBody", body), fifoParams);
    }

    @SafeVarargs
    private static void sqs(String action, Map<String, String>... params) {
        Map<String, String> all = new ConcurrentHashMap<>();
        for (Map<String, String> some : params) {
            all.putAll(some);
        }
        given()
            .contentType(SQS_CONTENT_TYPE)
            .formParam("Action", action)
            .formParams(all)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private void createMapping(String queueName, int maximumConcurrency) {
        mappingId = given()
            .contentType("application/json")
            .body("""
                {"FunctionName":"%s","EventSourceArn":"arn:aws:sqs:us-east-1:000000000000:%s","BatchSize":1,
                 "ScalingConfig":{"MaximumConcurrency":%d}}
                """.formatted(FUNCTION, queueName, maximumConcurrency))
        .when()
            .post("/2015-03-31/event-source-mappings")
        .then()
            .statusCode(202)
            .extract().path("UUID");
    }
}

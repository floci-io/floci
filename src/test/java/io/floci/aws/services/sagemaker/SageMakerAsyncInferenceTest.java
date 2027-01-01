package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.S3Service.ObjectRead;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sagemaker.SageMakerAsyncInference.Accepted;
import io.floci.aws.services.sagemaker.SageMakerAsyncInference.Request;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.FakeSageMakerContainer;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SageMakerAsyncInferenceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String SUCCESS = "arn:aws:sns:us-east-1:000000000000:done";
    private static final String ERROR = "arn:aws:sns:us-east-1:000000000000:failed";
    private static final long WAIT = 10_000;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final SageMakerService service = mock(SageMakerService.class);
    private final S3Service s3 = mock(S3Service.class);
    private final SnsService sns = mock(SnsService.class);
    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-27T10:00:00.120Z"));
    private FakeSageMakerContainer container;
    private EndpointResource endpoint;
    /** What the endpoint is configured with, read by the workers while a test changes it. */
    private volatile JsonNode config;
    private SageMakerRuntimeInvoker invoker;
    private SageMakerAsyncInference inference;

    @BeforeEach
    void start() throws IOException {
        container = FakeSageMakerContainer.start();
        container.responseType("text/csv");
        container.respond("0.7");
        endpoint = container.endpoint("churn");
        endpoint.accountId = ACCOUNT;
        when(service.endpoint(ACCOUNT, REGION, "churn")).thenReturn(Optional.of(endpoint));
        when(service.endpoint(REGION, "churn")).thenReturn(Optional.of(endpoint));
        when(service.asyncInferenceConfig(endpoint)).thenAnswer(call -> Optional.ofNullable(config));
        configure(4);
        invoker = new SageMakerRuntimeInvoker(service);
        inference = new SageMakerAsyncInference(service, invoker, s3, sns, MAPPER, clock);
    }

    @AfterEach
    void stop() {
        inference.stop();
        container.close();
    }

    private void configure(int concurrency) {
        config = MAPPER.readTree("""
                {"OutputConfig": {
                   "S3OutputPath": "s3://results/out", "S3FailurePath": "s3://results/errors/", "KmsKeyId": "alias/k",
                   "NotificationConfig": {"SuccessTopic": "%s", "ErrorTopic": "%s",
                     "IncludeInferenceResponseIn": ["SUCCESS_NOTIFICATION_TOPIC"]}},
                 "ClientConfig": {"MaxConcurrentInvocationsPerInstance": %d}}
                """.formatted(SUCCESS, ERROR, concurrency));
    }

    private static Request request(String id, String inputLocation, String body, Duration timeInQueue,
                                   Duration invocationTimeout) {
        return new Request("text/csv", "application/json", "trace-1", id, inputLocation, null, null, timeInQueue,
                invocationTimeout, body == null ? null : body.getBytes(StandardCharsets.UTF_8));
    }

    private Accepted invoke(String id, String inputLocation, String body) {
        return inference.invoke(ACCOUNT, REGION, "churn", request(id, inputLocation, body, Duration.ofMinutes(1),
                Duration.ofMinutes(1)));
    }

    private JsonNode notified(String topic) {
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(WAIT)).publish(eq(topic), any(), message.capture(), any(), eq(REGION));
        return MAPPER.readTree(message.getValue());
    }

    private String stored(String key) {
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<PutObjectOptions> options = ArgumentCaptor.forClass(PutObjectOptions.class);
        verify(s3, timeout(WAIT)).putObject(eq("results"), eq(key), body.capture(), any(), any(), options.capture());
        assertEquals("aws:kms", options.getValue().getServerSideEncryption());
        assertEquals("alias/k", options.getValue().getSseKmsKeyId());
        return new String(body.getValue(), StandardCharsets.UTF_8);
    }

    @Test
    void anObjectIsSentToTheContainerAndTheAnswerStoredAndNotified() {
        S3Object input = mock(S3Object.class);
        when(s3.openObject("inputs", "row.csv", null)).thenReturn(
                new ObjectRead(input, new ByteArrayInputStream("1,2".getBytes(StandardCharsets.UTF_8))));

        Accepted accepted = invoke("id-1", "s3://inputs/row.csv", null);

        assertEquals(new Accepted("id-1", "s3://results/out/id-1.out", "s3://results/errors/id-1-error.out"), accepted);
        assertEquals(MAPPER.readTree("""
                {"awsRegion": "us-east-1", "eventTime": "2026-12-27T10:00:00.120Z",
                 "receivedTime": "2026-12-27T10:00:00.120Z", "invocationStatus": "Completed",
                 "requestParameters": {"contentType": "text/csv", "endpointName": "churn",
                                       "inputLocation": "s3://inputs/row.csv"},
                 "responseParameters": {"contentType": "text/csv", "outputLocation": "s3://results/out/id-1.out"},
                 "responseBody": {"content": "MC43", "encoding": "BASE64"},
                 "inferenceId": "id-1", "eventVersion": "1.0", "eventSource": "aws:sagemaker",
                 "eventName": "InferenceResult"}
                """), notified(SUCCESS));
        assertEquals("0.7", stored("out/id-1.out"));
        assertEquals("1,2", container.lastRequest());
        assertEquals("application/json", container.lastHeaders().getFirst("Accept"));
        assertEquals("trace-1", container.lastHeaders().getFirst("X-Amzn-SageMaker-Custom-Attributes"));
    }

    @Test
    void theRequestNamesTheOutput() {
        Accepted accepted = inference.invoke(ACCOUNT, REGION, "churn", new Request(null, null, null, null, null,
                "daily/run", "scores.csv", Duration.ofMinutes(1), Duration.ofMinutes(1), new byte[] {1}));

        assertEquals("s3://results/out/daily/run/scores.csv", accepted.outputLocation());
        assertEquals("s3://results/errors/" + accepted.inferenceId() + "-error.out", accepted.failureLocation());
        assertEquals("0.7", stored("out/daily/run/scores.csv"));
    }

    @Test
    void aContainerErrorIsStoredAsTheFailure() {
        container.status(500);
        container.respond("model exploded");

        invoke("id-2", null, "1,2");

        JsonNode event = notified(ERROR);
        assertEquals("Failed", event.path("invocationStatus").stringValue());
        assertEquals("Received server error (500) from primary with message \"model exploded\"",
                event.path("failureReason").stringValue());
        assertTrue(event.path("responseBody").isMissingNode(), "only the success topic asked for the response");
        assertEquals("model exploded", stored("errors/id-2-error.out"));
    }

    @Test
    void anInputThatIsNotThereFailsTheInvocation() {
        when(s3.openObject("inputs", "gone", null)).thenThrow(new AwsException("NoSuchKey", "No such key.", 404));

        invoke("id-3", "s3://inputs/gone", null);

        assertEquals("Could not download s3://inputs/gone: No such key.",
                notified(ERROR).path("failureReason").stringValue());
        assertTrue(container.requests().isEmpty());
    }

    @Test
    void anInputOverTheLimitIsNotRead() throws IOException {
        S3Object input = mock(S3Object.class);
        when(input.getSize()).thenReturn((1L << 30) + 1);
        InputStream body = mock(InputStream.class);
        when(s3.openObject("inputs", "huge", null)).thenReturn(new ObjectRead(input, body));

        invoke("id-5", "s3://inputs/huge", null);

        assertEquals("The input is larger than 1 GB.", notified(ERROR).path("failureReason").stringValue());
        verify(body, timeout(WAIT)).close();
        verifyNoMoreInteractions(body);
        assertTrue(container.requests().isEmpty());
    }

    @Test
    void anUnexpectedFailureIsStoredAndNotifiedToo() {
        when(s3.openObject("inputs", "broken", null)).thenThrow(new IllegalStateException("disk gone"));

        invoke("id-6", "s3://inputs/broken", null);

        assertEquals("Could not download s3://inputs/broken: disk gone",
                notified(ERROR).path("failureReason").stringValue());
        assertEquals("Could not download s3://inputs/broken: disk gone", stored("errors/id-6-error.out"));
    }

    @Test
    void aWaitingRequestFailsWhenTheEndpointTurnsSynchronous() {
        CountDownLatch release = holdTheOnlyPlace();
        invoke("queued", null, "2");

        config = null;
        endpoint.generation++;
        release.countDown();

        assertEquals("Endpoint churn is not configured for asynchronous inference.", stored("errors/queued-error.out"));
        assertEquals(List.of("held"), container.requests());
    }

    @Test
    void waitingRequestsRunInOrderUnderTheNewLimit() {
        CountDownLatch release = holdTheOnlyPlace();
        invoke("first", null, "first");
        invoke("second", null, "second");
        assertEquals(List.of("held"), container.requests());

        configure(2);

        assertEquals("0.7", stored("out/first.out"));
        assertEquals("0.7", stored("out/second.out"));
        assertEquals(List.of("held", "first", "second"), container.requests());
        release.countDown();
    }

    /** Fills a limit of one with a request whose answer waits for the latch; later ones are answered at once. */
    private CountDownLatch holdTheOnlyPlace() {
        configure(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch reached = new CountDownLatch(1);
        container.respond(body -> {
            if ("held".equals(body)) {
                reached.countDown();
                await(release);
            }
            return "0.7";
        });
        invoke("held", null, "held");
        await(reached);
        return release;
    }

    @Test
    void aSlowInvocationTimesOut() {
        configure(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch reached = new CountDownLatch(1);
        container.respond(body -> {
            reached.countDown();
            await(release);
            return "late";
        });
        inference.invoke(ACCOUNT, REGION, "churn", request("slow", null, "1", Duration.ofMinutes(1),
                Duration.ofSeconds(1)));
        await(reached);
        assertEquals("The model did not answer within 1 seconds.", stored("errors/slow-error.out"));
        release.countDown();
        assertEquals(1, container.requests().size());
    }

    @Test
    void aRequestExpiresBehindAnotherByTheTimeItWasAccepted() {
        CountDownLatch release = holdTheOnlyPlace();
        invoke("waiting", null, "2");

        clock.advance(Duration.ofSeconds(61));

        assertEquals("The request expired in the queue.", stored("errors/waiting-error.out"));
        assertEquals(List.of("held"), container.requests());
        release.countDown();
    }

    @Test
    void aQueuedInvocationWaitsForAnUpdatingEndpoint() throws InterruptedException {
        EndpointResource updating = container.endpoint("churn");
        updating.accountId = ACCOUNT;
        updating.creationTime = endpoint.creationTime;
        updating.generation = endpoint.generation + 1;
        updating.endpointStatus = "Updating";
        AtomicReference<EndpointResource> deployment = new AtomicReference<>(updating);
        CountDownLatch workerReadUpdate = new CountDownLatch(1);
        when(service.endpoint(ACCOUNT, REGION, "churn")).thenReturn(Optional.of(endpoint)).thenAnswer(call -> {
            EndpointResource current = deployment.get();
            if (current == updating) {
                workerReadUpdate.countDown();
            }
            return Optional.of(current);
        });

        invoke("queued-during-update", null, "payload");
        assertTrue(workerReadUpdate.await(5, TimeUnit.SECONDS));
        verify(sns, after(300).never()).publish(eq(ERROR), any(), any(), any(), eq(REGION));
        assertTrue(container.requests().isEmpty());

        deployment.set(endpoint);
        assertEquals("0.7", stored("out/queued-during-update.out"));
    }

    @Test
    void theInputIsExactlyOneOfBodyAndLocation() {
        assertEquals("ValidationError", assertThrows(AwsException.class, () -> invoke(null, null, null)).getErrorCode());
        assertEquals("ValidationError",
                assertThrows(AwsException.class, () -> invoke(null, "s3://b/k", "1")).getErrorCode());
        assertEquals("ValidationError",
                assertThrows(AwsException.class, () -> invoke(null, "https://b/k", null)).getErrorCode());
        assertEquals("ValidationError",
                assertThrows(AwsException.class, () -> invoke(null, "s3://bucket", null)).getErrorCode());
    }

    @Test
    void eachEndpointTakesItsOwnKindOfInvocationOnly() {
        AwsException direct = assertThrows(AwsException.class, () -> invoker.invoke(ACCOUNT, REGION, "churn",
                new Invocation(null, null, null, new byte[0])));
        assertEquals("ValidationError", direct.getErrorCode());

        config = null;
        assertEquals("ValidationError", assertThrows(AwsException.class, () -> invoke(null, null, "1")).getErrorCode());
    }

    @Test
    void anEndpointWithoutPathsStoresNothing() {
        config = MAPPER.readTree(
                "{\"OutputConfig\": {\"NotificationConfig\": {\"SuccessTopic\": \"" + SUCCESS + "\"}}}");

        Accepted accepted = invoke("id-4", null, "1");

        assertNull(accepted.outputLocation());
        assertNull(accepted.failureLocation());
        assertTrue(notified(SUCCESS).path("responseParameters").path("outputLocation").isMissingNode());
    }

    @Test
    void aStartingEndpointSendsBothTopicsATest() {
        inference.sendTestNotifications(REGION, "churn");

        JsonNode expected = MAPPER.readTree("""
                {"eventVersion": "1.0", "eventSource": "aws:sagemaker", "eventName": "TestNotification"}""");
        assertEquals(expected, notified(SUCCESS));
        assertEquals(expected, notified(ERROR));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

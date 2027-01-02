package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.SageMakerTransformRunner.Outcome;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.aws.services.sagemaker.model.SageMakerTransformJob;
import io.floci.aws.testing.DockerArchiveUploadFixture;
import io.floci.aws.testing.FakeSageMakerContainer;
import io.floci.aws.testing.FakeSageMakerContainer.Reply;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.testing.GzipFixtures.gzip;
import static io.floci.aws.testing.TarFixtures.file;
import static io.floci.aws.testing.TarFixtures.tar;
import static io.floci.aws.testing.TarFixtures.untar;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The transform job operations and runner, on a fake Docker, a fake serving container and real S3. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SageMakerTransformJobTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String CONTAINER = "transform-container";
    private static final String MODEL_NAME = "echo-model";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final FakeSageMakerJobDocker fake = new FakeSageMakerJobDocker(CONTAINER);
    private final DockerClient docker = fake.client;
    private final ContainerLifecycleManager lifecycle = fake.lifecycle;
    private final ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
    private final EcrRegistryManager ecrRegistry = fake.ecrRegistry;
    private final AccountAwareStorageBackend<SageMakerTransformJob> store =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<ModelResource> modelStore =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final DockerArchiveUploadFixture staged = new DockerArchiveUploadFixture(docker, CONTAINER);
    private final CompletableFuture<WaitContainerResultCallback> watch = fake.watch;
    private FakeSageMakerContainer container;
    private S3Service s3;
    private SageMakerService sageMakerService;
    private SageMakerTransformRunner runner;
    private SageMakerTransformService service;

    @BeforeEach
    void setUp(@TempDir Path directory) throws IOException {
        container = FakeSageMakerContainer.start();
        container.respond(body -> body.toUpperCase());

        when(lifecycle.startCreated(eq(CONTAINER), any())).thenReturn(new ContainerInfo(CONTAINER,
                Map.of(SageMakerModelContainers.PORT, new EndpointInfo("127.0.0.1", container.port()))));

        s3 = SageMakerTrainingRunnerTest.channelStorage(directory);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        sageMakerService = new SageMakerService(modelStore,
                AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT),
                regionResolver, mapper, mock(SageMakerEndpointManager.class), mock(SageMakerTrainingRunner.class));
        registerModel(MODEL_NAME, "example/serve:1", null, Map.of("FROM_MODEL", "model", "SHARED", "model"));

        runner = new SageMakerTransformRunner(
                new ContainerBuilder(fake.config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycle, logStreamer, ecrRegistry, mock(ContainerDetector.class), s3, fake.config, mapper,
                0L, Duration.ofSeconds(10), Duration.ofMillis(20),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        service = new SageMakerTransformService(store, regionResolver, mapper, sageMakerService, s3, runner,
                Clock.systemUTC());
    }

    @AfterEach
    void tearDown() {
        try {
            runner.stopManagedContainers();
        } finally {
            container.close();
        }
    }

    @Test
    void aJobUnpacksModelDataMergesEnvDecompressesGzipSendsHeadersAndWritesSubfolderOutputs() throws IOException {
        byte[] modelTarGz = gzip(tar(file("weights.txt", "w=1")));
        s3.putObject("bucket", "model/model.tar.gz", modelTarGz, null, Map.of());
        registerModel("model-with-data", "000000000000.dkr.ecr.us-east-1.amazonaws.com/model:1",
                "s3://bucket/model/model.tar.gz", Map.of("MODEL_ONLY", "m", "SHARED", "from-model"));
        when(ecrRegistry.rewriteImageUri("000000000000.dkr.ecr.us-east-1.amazonaws.com/model:1"))
                .thenReturn("registry.floci/model:1");

        s3.putObject("bucket", "in/", new byte[0], null, Map.of());
        s3.putObject("bucket", "in/sub/", new byte[0], null, Map.of());
        s3.putObject("bucket", "in/sub/data.csv.gz", gzip(bytes("a,1\nb,2\n")), null, Map.of());

        ObjectNode request = request("job");
        request.put("ModelName", "model-with-data");
        request.put("BatchStrategy", "SingleRecord");
        request.put("MaxPayloadInMB", 2);
        request.put("MaxConcurrentTransforms", 2);
        request.putObject("Environment").put("JOB_ONLY", "j").put("SHARED", "from-job")
                .put("AWS_ENDPOINT_URL", "https://elsewhere.example");
        ((ObjectNode) request.path("TransformInput"))
                .put("ContentType", "text/csv")
                .put("CompressionType", "Gzip")
                .put("SplitType", "Line");
        ((ObjectNode) request.path("TransformOutput"))
                .put("Accept", "text/plain")
                .put("AssembleWith", "Line");

        String arn = service.createTransformJob(request, REGION).path("TransformJobArn").asString();
        assertEquals("arn:aws:sagemaker:us-east-1:000000000000:transform-job/job", arn);
        JsonNode job = ended("job");

        assertEquals("Completed", job.path("TransformJobStatus").asString());
        assertFalse(job.has("FailureReason"));
        assertTrue(job.path("TransformStartTime").asDouble() > 0);
        assertTrue(job.path("TransformEndTime").asDouble() >= job.path("TransformStartTime").asDouble());
        assertEquals("A,1\nB,2\n", object("out/sub/data.csv.gz.out"));
        assertEquals(List.of("out/sub/data.csv.gz.out"), keys("out/"));
        assertEquals("text/csv", container.firstHeader("Content-Type"));
        assertEquals("text/plain", container.firstHeader("Accept"));

        ContainerSpec spec = launched();
        assertEquals("registry.floci/model:1", spec.image());
        assertEquals(List.of("serve"), spec.cmd());
        assertTrue(spec.env().contains("MODEL_ONLY=m"));
        assertTrue(spec.env().contains("JOB_ONLY=j"));
        assertTrue(spec.env().contains("SHARED=from-job"));
        assertFalse(spec.env().contains("SHARED=from-model"));
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://host.docker.internal:4566"));
        assertTrue(spec.env().contains("SAGEMAKER_BATCH=true"));
        assertTrue(spec.env().contains("SAGEMAKER_MAX_PAYLOAD_IN_MB=2"));
        assertTrue(spec.env().contains("SAGEMAKER_BATCH_STRATEGY=SINGLE_RECORD"));
        assertTrue(spec.env().contains("SAGEMAKER_MAX_CONCURRENT_TRANSFORMS=2"));

        Map<String, byte[]> unpacked = untar(staged.completed.getFirst());
        assertArrayEquals(bytes("w=1"), unpacked.get("opt/ml/model/weights.txt"));
        verify(logStreamer).attachPolledForAccount(eq(ACCOUNT), eq(CONTAINER), eq("/aws/sagemaker/TransformJobs"),
                eq("job/algo-1-" + Duration.ofMillis(store.get("us-east-1::job").orElseThrow().creationTime).toSeconds()),
                eq(REGION), eq("sagemaker:job"));
        verify(lifecycle).stopAndRemove(eq(CONTAINER), any(), anyInt());
    }

    @Test
    void optionalBatchEnvVarsAreOmittedWhenNotInRequest() {
        s3.putObject("bucket", "in/a.txt", bytes("hello"), null, Map.of());

        service.createTransformJob(request("defaults"), REGION);
        assertEquals("Completed", ended("defaults").path("TransformJobStatus").asString());

        ContainerSpec spec = launched();
        assertTrue(spec.env().contains("SAGEMAKER_BATCH=true"));
        assertFalse(spec.env().stream().anyMatch(v -> v.startsWith("SAGEMAKER_MAX_PAYLOAD_IN_MB=")));
        assertFalse(spec.env().stream().anyMatch(v -> v.startsWith("SAGEMAKER_BATCH_STRATEGY=")));
        assertFalse(spec.env().stream().anyMatch(v -> v.startsWith("SAGEMAKER_MAX_CONCURRENT_TRANSFORMS=")));
    }

    @Test
    void concurrentRequestsAreAssembledInInputOrderRegardlessOfCompletionOrder() {
        s3.putObject("bucket", "in/rows.csv", bytes("r0\nr1\nr2\n"), null, Map.of());
        CountDownLatch allStarted = new CountDownLatch(3);
        CountDownLatch thirdFinished = new CountDownLatch(1);
        CountDownLatch secondFinished = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();

        container.respondWithReply((body, headers) -> {
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            try {
                allStarted.countDown();
                assertTrue(allStarted.await(5, TimeUnit.SECONDS));
                String trimmed = body.strip();
                if ("r0".equals(trimmed)) {
                    assertTrue(secondFinished.await(5, TimeUnit.SECONDS));
                } else if ("r1".equals(trimmed)) {
                    assertTrue(thirdFinished.await(5, TimeUnit.SECONDS));
                }
                Reply reply = new Reply(200, "pred-" + trimmed);
                if ("r2".equals(trimmed)) {
                    thirdFinished.countDown();
                } else if ("r1".equals(trimmed)) {
                    secondFinished.countDown();
                }
                return reply;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Reply(500, "interrupted");
            } finally {
                active.decrementAndGet();
            }
        });

        ObjectNode request = request("ordered");
        request.put("MaxConcurrentTransforms", 3);
        request.put("BatchStrategy", "SingleRecord");
        ((ObjectNode) request.path("TransformInput")).put("SplitType", "Line");
        ((ObjectNode) request.path("TransformOutput")).put("AssembleWith", "Line");

        service.createTransformJob(request, REGION);

        assertEquals("Completed", ended("ordered").path("TransformJobStatus").asString());
        assertEquals(3, maxActive.get());
        assertEquals("pred-r0\npred-r1\npred-r2\n", object("out/rows.csv.out"));
    }

    @Test
    void retriesNon2xxAndTimeoutsUpToConfiguredMaxRetries() {
        s3.putObject("bucket", "in/retry.txt", bytes("ok"), null, Map.of());
        AtomicInteger attempts = new AtomicInteger();
        container.respondWithReply((body, headers) -> {
            int attempt = attempts.incrementAndGet();
            if (attempt <= 2) {
                return new Reply(503, "busy-" + attempt);
            }
            return new Reply(200, "recovered");
        });

        ObjectNode request = request("retry-http");
        request.putObject("ModelClientConfig").put("InvocationsMaxRetries", 2).put("InvocationsTimeoutInSeconds", 5);
        service.createTransformJob(request, REGION);

        assertEquals("Completed", ended("retry-http").path("TransformJobStatus").asString());
        assertEquals(3, attempts.get());
        assertEquals("recovered", object("out/retry.txt.out"));

        CountDownLatch releaseSlow = new CountDownLatch(1);
        AtomicInteger timeoutAttempts = new AtomicInteger();
        container.respondWithReply((body, headers) -> {
            if (timeoutAttempts.incrementAndGet() == 1) {
                try {
                    releaseSlow.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new Reply(200, "after-timeout");
        });

        ObjectNode timeoutRequest = request("retry-timeout");
        timeoutRequest.putObject("ModelClientConfig")
                .put("InvocationsMaxRetries", 1)
                .put("InvocationsTimeoutInSeconds", 1);
        service.createTransformJob(timeoutRequest, REGION);

        assertEquals("Completed", ended("retry-timeout").path("TransformJobStatus").asString());
        releaseSlow.countDown();
        assertEquals(2, timeoutAttempts.get());
        assertEquals("after-timeout", object("out/retry.txt.out"));
    }

    @Test
    void oneBadObjectFailsTheJobWhileOtherObjectsStillProduceOutput() {
        s3.putObject("bucket", "in/a-good.txt", bytes("good-1"), null, Map.of());
        s3.putObject("bucket", "in/b-bad.txt", bytes("poison"), null, Map.of());
        s3.putObject("bucket", "in/c-good.txt", bytes("good-2"), null, Map.of());
        container.respondWithReply((body, headers) ->
                "poison".equals(body) ? new Reply(500, "bad record") : new Reply(200, body.toUpperCase()));

        ObjectNode request = request("partial-failure");
        request.putObject("ModelClientConfig").put("InvocationsMaxRetries", 1).put("InvocationsTimeoutInSeconds", 5);

        service.createTransformJob(request, REGION);
        JsonNode job = ended("partial-failure");

        assertEquals("Failed", job.path("TransformJobStatus").asString());
        assertThat(job.path("FailureReason").asString(), containsString("s3://bucket/in/b-bad.txt"));
        assertThat(job.path("FailureReason").asString(), containsString("500"));
        assertEquals(List.of("out/a-good.txt.out", "out/c-good.txt.out"), keys("out/"));
        assertEquals("GOOD-1", object("out/a-good.txt.out"));
        assertEquals("GOOD-2", object("out/c-good.txt.out"));
    }

    @Test
    void aLongErrorAnswerDoesNotPushTheNameOfTheObjectOutOfTheReason() {
        s3.putObject("bucket", "in/a.txt", bytes("a"), null, Map.of());
        s3.putObject("bucket", "in/b.txt", bytes("b"), null, Map.of());
        container.respondWithReply((body, headers) -> new Reply(500, "x".repeat(5000)));
        ObjectNode request = request("long-error");
        request.putObject("ModelClientConfig").put("InvocationsMaxRetries", 0);

        service.createTransformJob(request, REGION);
        String reason = ended("long-error").path("FailureReason").asString();

        assertThat(reason, containsString("s3://bucket/in/a.txt: The container answered with status 500: xxx"));
        assertThat(reason, containsString("s3://bucket/in/b.txt: The container answered with status 500: xxx"));
        assertTrue(reason.length() <= 1024, reason);
    }

    @Test
    void wholeObjectsAreSentAtTheSameTimeUpToTheLimit() {
        for (String name : List.of("a", "b", "c", "d")) {
            s3.putObject("bucket", "in/" + name, bytes(name), null, Map.of());
        }
        CountDownLatch firstTwo = new CountDownLatch(2);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        container.respondWithReply((body, headers) -> {
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                firstTwo.countDown();
                return new Reply(firstTwo.await(5, TimeUnit.SECONDS) ? 200 : 500, body.toUpperCase());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Reply(500, "interrupted");
            } finally {
                active.decrementAndGet();
            }
        });
        ObjectNode request = request("whole-objects");
        request.put("MaxConcurrentTransforms", 2);

        service.createTransformJob(request, REGION);

        assertEquals("Completed", ended("whole-objects").path("TransformJobStatus").asString());
        assertEquals(2, maxActive.get());
        assertEquals(List.of("out/a.out", "out/b.out", "out/c.out", "out/d.out"), keys("out/"));
        assertEquals("D", object("out/d.out"));
    }

    @Test
    void anInputWithoutObjectsIsRefusedAtTheCall() {
        s3.putObject("bucket", "other/a.txt", bytes("a"), null, Map.of());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.createTransformJob(request("no-input"), REGION));

        assertEquals("ValidationException", refused.getErrorCode());
        assertThat(refused.getMessage(),
                containsString("No S3 objects found under S3 URL \"s3://bucket/in/\" given in input data source."));
        assertTrue(store.get("us-east-1::no-input").isEmpty());
        verify(lifecycle, never()).create(any());
    }

    @Test
    void anOversizedObjectFailsOnlyThatObjectAndUnlimitedPayloadAcceptsIt() {
        byte[] twoMegabytes = new byte[2 * 1024 * 1024];
        s3.putObject("bucket", "in/big.bin", twoMegabytes, null, Map.of());
        s3.putObject("bucket", "in/small.txt", bytes("ok"), null, Map.of());
        container.respond("done");

        ObjectNode limited = request("too-big");
        limited.put("MaxPayloadInMB", 1);
        service.createTransformJob(limited, REGION);
        JsonNode failed = ended("too-big");

        assertEquals("Failed", failed.path("TransformJobStatus").asString());
        assertThat(failed.path("FailureReason").asString(), containsString("in/big.bin"));
        assertEquals(List.of("out/small.txt.out"), keys("out/"));

        ObjectNode unlimited = request("unlimited");
        unlimited.put("MaxPayloadInMB", 0);
        ((ObjectNode) unlimited.path("TransformOutput")).put("S3OutputPath", "s3://bucket/out-unlimited");
        service.createTransformJob(unlimited, REGION);

        assertEquals("Completed", ended("unlimited").path("TransformJobStatus").asString());
        assertEquals(List.of("out-unlimited/big.bin.out", "out-unlimited/small.txt.out"), keys("out-unlimited/"));
    }

    @Test
    void withoutAPayloadLimitAnObjectIsStreamedAndReadAgainForARetry() {
        s3.putObject("bucket", "in/data.txt", bytes("a\nb\n"), null, Map.of());
        s3.putObject("bucket", "in/empty.txt", new byte[0], null, Map.of());
        AtomicInteger attempts = new AtomicInteger();
        container.respondWithReply((body, headers) ->
                new Reply(attempts.incrementAndGet() == 1 ? 503 : 200, body.toUpperCase()));
        ObjectNode request = request("streamed");
        request.put("MaxPayloadInMB", 0);
        ((ObjectNode) request.path("TransformInput")).put("SplitType", "Line");

        service.createTransformJob(request, REGION);

        assertEquals("Completed", ended("streamed").path("TransformJobStatus").asString());
        assertEquals(List.of("a\nb\n", "a\nb\n"), container.requests());
        assertEquals("chunked", container.firstHeader("Transfer-Encoding"));
        assertEquals("A\nB\n", object("out/data.txt.out"));
        assertEquals("", object("out/empty.txt.out"));
    }

    @Test
    void objectsOfOnePrefixKeepApartWhatComesAfterItsLastSlash() {
        s3.putObject("bucket", "data/in/a.csv", bytes("one"), null, Map.of());
        s3.putObject("bucket", "data/in/in2/a.csv", bytes("two"), null, Map.of());
        s3.putObject("bucket", "data/in2/a.csv", bytes("three"), null, Map.of());
        s3.putObject("bucket", "data/input.csv", bytes("four"), null, Map.of());
        ObjectNode request = request("partial-prefix");
        ((ObjectNode) request.at("/TransformInput/DataSource/S3DataSource")).put("S3Uri", "s3://bucket/data/in");

        service.createTransformJob(request, REGION);
        JsonNode job = ended("partial-prefix");

        assertEquals(List.of("out/a.csv.out", "out/in2/a.csv.out", "out/input.csv.out"), keys("out/"));
        assertEquals("TWO", object("out/in2/a.csv.out"));
        assertEquals("Failed", job.path("TransformJobStatus").asString());
        assertEquals("s3://bucket/data/in2/a.csv: Another input object has the same output, out/in2/a.csv.out",
                job.path("FailureReason").asString());
    }

    @Test
    void anAcceptThatIsNoHeaderValueIsTheReasonTheJobFailsWith() {
        s3.putObject("bucket", "in/a.txt", bytes("a"), null, Map.of());
        ObjectNode request = request("bad-header");
        ((ObjectNode) request.path("TransformOutput")).put("Accept", "text/\u0007plain");

        service.createTransformJob(request, REGION);
        JsonNode job = ended("bad-header");

        assertEquals("Failed", job.path("TransformJobStatus").asString());
        assertThat(job.path("FailureReason").asString(), containsString("s3://bucket/in/a.txt: invalid header value"));
        assertTrue(keys("out/").isEmpty());
    }

    @Test
    void aReasonWithoutRoomForEveryObjectSaysHowManyFailed() {
        for (int i = 0; i < 12; i++) {
            s3.putObject("bucket", "in/" + i, bytes("a"), null, Map.of());
        }
        container.respondWithReply((body, headers) -> new Reply(500, "x".repeat(200)));
        ObjectNode request = request("many-failures");
        request.putObject("ModelClientConfig").put("InvocationsMaxRetries", 0);

        service.createTransformJob(request, REGION);
        String reason = ended("many-failures").path("FailureReason").asString();

        assertThat(reason, containsString("12 objects failed, all of them are in the log of Floci: s3://bucket/in/"));
        assertEquals(1024, reason.length());
    }

    @Test
    void executionParametersPrecedenceIsRequestThenContainerThenDefaults() {
        s3.putObject("bucket", "in/data.txt", bytes("a\nb\n"), null, Map.of());
        container.executionParameters("""
                {"MaxConcurrentTransforms":2,"BatchStrategy":"SINGLE_RECORD","MaxPayloadInMB":1}
                """);

        ObjectNode fromContainer = request("from-exec-params");
        fromContainer.put("MaxConcurrentTransforms", 0);
        ((ObjectNode) fromContainer.path("TransformInput")).put("SplitType", "Line");
        service.createTransformJob(fromContainer, REGION);

        assertEquals("Completed", ended("from-exec-params").path("TransformJobStatus").asString());
        assertEquals(2, container.requests().size());

        container.requests().clear();
        ObjectNode fromRequest = request("from-request");
        fromRequest.put("BatchStrategy", "MultiRecord");
        ((ObjectNode) fromRequest.path("TransformInput")).put("SplitType", "Line");
        service.createTransformJob(fromRequest, REGION);

        assertEquals("Completed", ended("from-request").path("TransformJobStatus").asString());
        assertEquals(1, container.requests().size());
        assertEquals("a\nb\n", container.requests().getFirst());
    }

    @Test
    void containerExitingBeforePingFailsTheJobWithTheEndOfItsLog() {
        container.pingStatus(503);
        when(lifecycle.lastLogLines(eq(CONTAINER), anyInt(), any()))
                .thenReturn("x".repeat(1500) + "RuntimeError: boot failed");
        s3.putObject("bucket", "in/a.txt", bytes("hi"), null, Map.of());

        service.createTransformJob(request("early-exit"), REGION);
        watch.orTimeout(5, TimeUnit.SECONDS).join().onNext(FakeSageMakerJobDocker.exited(2));
        JsonNode job = ended("early-exit");

        assertEquals("Failed", job.path("TransformJobStatus").asString());
        String reason = job.path("FailureReason").asString();
        assertTrue(reason.startsWith("AlgorithmError: Container exited with code 2: "), reason);
        assertTrue(reason.endsWith("RuntimeError: boot failed"), reason);
        assertEquals(1024, reason.length());
        verify(lifecycle).stopAndRemove(eq(CONTAINER), any(), anyInt());
    }

    @Test
    void aContainerThatExitsDuringARequestFailsTheJobWithItsExitCode() throws InterruptedException {
        s3.putObject("bucket", "in/a.txt", bytes("a"), null, Map.of());
        when(lifecycle.lastLogLines(eq(CONTAINER), anyInt(), any())).thenReturn("Killed");
        CountDownLatch inHandler = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        container.respondWithReply((body, headers) -> {
            inHandler.countDown();
            try {
                releaseHandler.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new Reply(200, body);
        });

        service.createTransformJob(request("late-exit"), REGION);
        assertTrue(inHandler.await(5, TimeUnit.SECONDS));
        watch.orTimeout(5, TimeUnit.SECONDS).join().onNext(FakeSageMakerJobDocker.exited(137));
        JsonNode job = ended("late-exit");
        releaseHandler.countDown();

        assertEquals("Failed", job.path("TransformJobStatus").asString());
        assertEquals("AlgorithmError: Container exited with code 137: Killed", job.path("FailureReason").asString());
        assertEquals(List.of(), keys("out/"));
    }

    @Test
    void stopDuringARequestEndsStoppedUploadsNothingAndRemovesContainer() throws InterruptedException {
        s3.putObject("bucket", "in/a.txt", bytes("first"), null, Map.of());
        s3.putObject("bucket", "in/b.txt", bytes("second"), null, Map.of());
        CountDownLatch inHandler = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        container.respondWithReply((body, headers) -> {
            inHandler.countDown();
            try {
                releaseHandler.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new Reply(200, body);
        });

        ObjectNode request = request("stop-mid-flight");
        request.put("MaxConcurrentTransforms", 1);
        service.createTransformJob(request, REGION);
        assertTrue(inHandler.await(5, TimeUnit.SECONDS));

        stop("stop-mid-flight");
        stop("stop-mid-flight");
        JsonNode job = ended("stop-mid-flight");
        releaseHandler.countDown();

        assertEquals("Stopped", job.path("TransformJobStatus").asString());
        assertFalse(job.has("FailureReason"));
        assertEquals(List.of(), keys("out/"));
        verify(lifecycle).stopAndRemove(eq(CONTAINER), any(), anyInt());

        AwsException refused = assertThrows(AwsException.class, () -> stop("stop-mid-flight"));
        assertEquals("ValidationException", refused.getErrorCode());
        assertThat(refused.getMessage(), containsString("Stopped"));
    }

    @Test
    void duplicateNameAndMissingModelAreRefused() {
        s3.putObject("bucket", "in/a.txt", bytes("hi"), null, Map.of());
        service.createTransformJob(request("taken"), REGION);
        ended("taken");

        AwsException duplicate = assertThrows(AwsException.class,
                () -> service.createTransformJob(request("taken"), REGION));
        assertEquals("ResourceInUse", duplicate.getErrorCode());
        assertEquals("Job name must be unique within an AWS account and region, and a job with this name already "
                + "exists (arn:aws:sagemaker:us-east-1:000000000000:transform-job/taken)", duplicate.getMessage());

        ObjectNode missingModel = request("missing-model");
        missingModel.put("ModelName", "no-such-model");
        AwsException notFound = assertThrows(AwsException.class,
                () -> service.createTransformJob(missingModel, REGION));
        assertEquals("ValidationException", notFound.getErrorCode());
        assertEquals("Could not find model \"no-such-model\".", notFound.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /TransformInput                        | SplitType          | "RecordIO"                  | SplitType
            /TransformInput                        | SplitType          | "TFRecord"                  | SplitType
            /TransformInput/DataSource/S3DataSource| S3DataType         | "ManifestFile"              | S3DataType
            /TransformInput/DataSource/S3DataSource| S3DataType         | "AugmentedManifestFile"     | S3DataType
            /TransformInput/DataSource/S3DataSource| S3DataType         | "Converse"                  | S3DataType
            /TransformInput/DataSource/S3DataSource| S3Uri              | "https://bucket/in"         | must be an s3:// location
            /TransformOutput                       | S3OutputPath       | "https://bucket/out"        | must be an s3:// location
            ''                                     | DataProcessing     | {"InputFilter":"$[1:]"}     | InputFilter
            ''                                     | DataProcessing     | {"OutputFilter":"$[0]"}     | OutputFilter
            ''                                     | DataProcessing     | {"JoinSource":"Input"}      | JoinSource
            ''                                     | DataCaptureConfig  | {"DestinationS3Uri":"s3://b/c"} | DataCaptureConfig
            ''                                     | MaxPayloadInMB     | 101                         | MaxPayloadInMB
            """)
    void unsupportedMembersAreRefusedWithValidationException(String pointer, String member, String json, String expected) {
        ObjectNode request = request("refused");
        ObjectNode holder = pointer.isEmpty() ? request : (ObjectNode) request.at(pointer);
        holder.set(member, mapper.readTree(json));

        AwsException refused = assertThrows(AwsException.class, () -> service.createTransformJob(request, REGION));
        assertEquals("ValidationException", refused.getErrorCode());
        assertThat(refused.getMessage(), containsString(expected));
        verify(lifecycle, never()).create(any());
    }

    @Test
    void multiContainerModelAndExcessiveConcurrentPayloadAreRefusedWhileNoOpDataProcessingAndMultiInstancePass() {
        ModelResource pipeline = new ModelResource();
        pipeline.modelName = "pipeline-model";
        pipeline.region = REGION;
        pipeline.accountId = ACCOUNT;
        pipeline.primaryContainer.put("Image", "example/first:1");
        pipeline.containers.add(pipeline.primaryContainer);
        pipeline.containers.add(Map.of("Image", "example/second:1"));
        modelStore.put("us-east-1::pipeline-model", pipeline);

        ObjectNode multiContainer = request("multi-container");
        multiContainer.put("ModelName", "pipeline-model");
        AwsException pipelineRefused = assertThrows(AwsException.class,
                () -> service.createTransformJob(multiContainer, REGION));
        assertEquals("ValidationException", pipelineRefused.getErrorCode());
        assertThat(pipelineRefused.getMessage(), containsString("ModelName"));

        ObjectNode tooMuchMemory = request("too-much-memory");
        tooMuchMemory.put("MaxConcurrentTransforms", 20);
        tooMuchMemory.put("MaxPayloadInMB", 6);
        AwsException memoryRefused = assertThrows(AwsException.class,
                () -> service.createTransformJob(tooMuchMemory, REGION));
        assertEquals("ValidationException", memoryRefused.getErrorCode());
        assertThat(memoryRefused.getMessage(), containsString("MaxConcurrentTransforms"));

        s3.putObject("bucket", "in/a.txt", bytes("hi"), null, Map.of());
        ObjectNode accepted = request("accepted-extras");
        ((ObjectNode) accepted.path("TransformResources")).put("InstanceCount", 4);
        accepted.putObject("DataProcessing")
                .put("InputFilter", "$")
                .put("OutputFilter", "$")
                .put("JoinSource", "None");
        service.createTransformJob(accepted, REGION);

        assertEquals("Completed", ended("accepted-extras").path("TransformJobStatus").asString());
        assertEquals("HI", object("out/a.txt.out"));
    }

    @Test
    void listTransformJobsSupportsFiltersSortingAndPagination() {
        for (int i = 1; i <= 3; i++) {
            SageMakerTransformJob job = stored("job-" + i, i == 2 ? "Failed" : "Completed");
            job.creationTime = i * 1000L;
            job.lastModifiedTime = (10 - i) * 1000L;
            store.put("us-east-1::job-" + i, job);
        }
        store.put("eu-west-1::elsewhere", stored("elsewhere", "Completed"));

        assertEquals(List.of("job-3", "job-2", "job-1"),
                names(service.listTransformJobs(mapper.createObjectNode(), REGION)));
        ObjectNode paged = mapper.createObjectNode().put("MaxResults", 2).put("SortOrder", "Ascending");
        ObjectNode first = service.listTransformJobs(paged, REGION);
        assertEquals(List.of("job-1", "job-2"), names(first));
        ObjectNode next = paged.deepCopy().put("NextToken", first.path("NextToken").asString());
        ObjectNode last = service.listTransformJobs(next, REGION);
        assertEquals(List.of("job-3"), names(last));
        assertFalse(last.has("NextToken"));

        assertEquals("Invalid NextToken.", assertThrows(AwsException.class, () -> service.listTransformJobs(
                next.deepCopy().put("SortOrder", "Descending"), REGION)).getMessage());
        assertEquals(List.of("job-1", "job-3", "job-2"), names(service.listTransformJobs(
                mapper.createObjectNode().put("SortBy", "Status").put("SortOrder", "Ascending"), REGION)));
        assertEquals(List.of("job-2"), names(service.listTransformJobs(
                mapper.createObjectNode().put("StatusEquals", "Failed"), REGION)));
        assertEquals(List.of("job-3"), names(service.listTransformJobs(
                mapper.createObjectNode().put("NameContains", "-3"), REGION)));
        assertEquals(List.of("job-3", "job-2"), names(service.listTransformJobs(
                mapper.createObjectNode().put("CreationTimeAfter", 2), REGION)));
        assertEquals(List.of("job-3"), names(service.listTransformJobs(
                mapper.createObjectNode().put("LastModifiedTimeBefore", 8), REGION)));
    }

    @Test
    void tagsAreKeptByTheArnOfTheJobInItsAccount() {
        s3.putObject("bucket", "in/a.txt", bytes("hi"), null, Map.of());
        ObjectNode taggedReq = request("tagged");
        taggedReq.putArray("Tags").addObject().put("Key", "env").put("Value", "test");
        String arn = service.createTransformJob(taggedReq, REGION).path("TransformJobArn").asString();
        ended("tagged");

        ObjectNode byArn = mapper.createObjectNode().put("ResourceArn", arn);
        ObjectNode added = byArn.deepCopy();
        added.putArray("Tags").addObject().put("Key", "owner").put("Value", "ml");
        service.addTags(added, REGION);
        assertEquals(2, service.listTags(byArn, REGION).path("Tags").size());
        ObjectNode deleted = byArn.deepCopy();
        deleted.putArray("TagKeys").add("env");
        service.deleteTags(deleted, REGION);
        assertEquals(Map.of("owner", "ml"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(ACCOUNT, "111111111111")));
    }

    @Test
    void aRestartEndsTheInterruptedJobsOfEveryAccountAndRemovesTheirContainers() {
        store.putForAccount(ACCOUNT, "us-east-1::running", stored("running", "InProgress"));
        store.putForAccount("111111111111", "us-east-1::stopping", stored("stopping", "Stopping"));
        Container leftover = dockerContainer("left", "another-process");
        Container endpoint = dockerContainer("endpoint", null);
        fake.containers(List.of(leftover, endpoint));
        service.finishInterruptedJobs();
        assertEquals("Failed", store.getForAccount(ACCOUNT, "us-east-1::running").orElseThrow().transformJobStatus);
        assertEquals("Stopped", store.getForAccount("111111111111", "us-east-1::stopping").orElseThrow()
                .transformJobStatus);
        verify(lifecycle, timeout(5000)).removeIfExistsStrict("left", true);
        verify(lifecycle, never()).removeIfExistsStrict("endpoint", true);
    }

    @Test
    void purgeStopsOnlyTheAccountsContainersAndResetDiscardsLateOutcomes() throws InterruptedException {
        s3.putObject("bucket", "in/a.txt", bytes("hi"), null, Map.of());
        CountDownLatch inHandler = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        container.respondWithReply((body, headers) -> {
            inHandler.countDown();
            try {
                releaseHandler.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new Reply(200, "ok");
        });
        service.createTransformJob(request("purged"), REGION);
        assertTrue(inHandler.await(5, TimeUnit.SECONDS));

        runner.purgeAccount("111111111111");
        verify(lifecycle, never()).stopAndRemove(anyString(), any(), anyInt());
        runner.purgeAccount(ACCOUNT);
        verify(lifecycle).stopAndRemove(eq(CONTAINER), any(), anyInt());
        releaseHandler.countDown();

        SageMakerTransformJob stale = store.get("us-east-1::purged").orElseThrow();
        runner.stopManagedContainers();
        assertEquals(503, assertThrows(AwsException.class,
                () -> service.createTransformJob(request("during-teardown"), REGION)).getHttpStatus());
        store.delete("us-east-1::purged");
        runner.clear();
        runner.afterReset();
        service.jobEnded(stale, Outcome.failed("late"));
        assertTrue(store.get("us-east-1::purged").isEmpty());
    }

    private void registerModel(String name, String image, String modelDataUrl, Map<String, String> env) {
        ModelResource model = new ModelResource();
        model.modelName = name;
        model.modelArn = "arn:aws:sagemaker:" + REGION + ":" + ACCOUNT + ":model/" + name;
        model.region = REGION;
        model.accountId = ACCOUNT;
        model.primaryContainer.put("Image", image);
        if (modelDataUrl != null) {
            model.primaryContainer.put("ModelDataUrl", modelDataUrl);
        }
        if (env != null && !env.isEmpty()) {
            model.primaryContainer.put("Environment", env);
        }
        modelStore.put(REGION + "::" + name, model);
    }

    private ObjectNode request(String name) {
        ObjectNode request = mapper.createObjectNode();
        request.put("TransformJobName", name);
        request.put("ModelName", MODEL_NAME);
        request.putObject("TransformInput").putObject("DataSource").putObject("S3DataSource")
                .put("S3DataType", "S3Prefix").put("S3Uri", "s3://bucket/in/");
        request.putObject("TransformOutput").put("S3OutputPath", "s3://bucket/out");
        request.putObject("TransformResources").put("InstanceType", "ml.m5.large").put("InstanceCount", 1);
        return request;
    }

    private SageMakerTransformJob stored(String name, String status) {
        SageMakerTransformJob job = new SageMakerTransformJob();
        job.transformJobName = name;
        job.transformJobArn = "arn:aws:sagemaker:" + REGION + ":" + ACCOUNT + ":transform-job/" + name;
        job.runId = name;
        job.region = REGION;
        job.accountId = ACCOUNT;
        job.transformJobStatus = status;
        return job;
    }

    private void stop(String name) {
        service.stopTransformJob(mapper.createObjectNode().put("TransformJobName", name), REGION);
    }

    private JsonNode describe(String name) {
        return service.describeTransformJob(mapper.createObjectNode().put("TransformJobName", name), REGION);
    }

    private JsonNode ended(String name) {
        return await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(20))
                .until(() -> describe(name), job -> job.has("TransformEndTime"));
    }

    private static List<String> names(JsonNode answer) {
        List<String> names = new ArrayList<>();
        answer.path("TransformJobSummaries").forEach(job -> names.add(job.path("TransformJobName").asString()));
        return names;
    }

    private ContainerSpec launched() {
        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycle).create(spec.capture());
        return spec.getValue();
    }

    private String object(String key) {
        return new String(s3.getObject("bucket", key).getData(), StandardCharsets.UTF_8);
    }

    private List<String> keys(String prefix) {
        return s3.listObjects("bucket", prefix, null, 100).stream().map(object -> object.getKey()).toList();
    }

    private static Container dockerContainer(String id, String run) {
        return FakeSageMakerJobDocker.container(id, ACCOUNT, REGION, SageMakerTransformRunner.RUN_LABEL, run);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}

package io.floci.aws.services.codepipeline;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.codebuild.CodeBuildService;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codedeploy.CodeDeployService;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.codepipeline.model.CodePipelineExecution;
import io.floci.aws.services.codepipeline.model.CodePipelineExecution.ActionExecution;
import io.floci.aws.services.codepipeline.model.CodePipelinePipeline;
import io.floci.aws.services.codepipeline.model.CodePipelinePipeline.TransitionState;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.storage.InMemoryStorage;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.CONFIG_MAPPING)
class CodePipelineServiceTest {

    private static final String MINIMUM_BATCH_SIZE_MESSAGE = "1 validation error detected: "
            + "Value at 'maxBatchSize' failed to satisfy constraint: Member must have value greater than or equal to 1";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CapturingStorageFactory storage = new CapturingStorageFactory();
    private final LambdaService lambdaService = mock(LambdaService.class);
    private final CodePipelineService service = new CodePipelineService(
            storage,
            mapper,
            mock(CodeBuildService.class),
            mock(CodeDeployService.class),
            lambdaService,
            mock(S3Service.class), configWithPollInterval(500L));

    @Test
    void listPipelineExecutionsPreservesValidationAndPageSize() throws Exception {
        handle("CreatePipeline", pipelineRequest("page-size", "[]"));
        waitingExecution(storage, "page-size", "older", 1.0, "Approve");
        waitingExecution(storage, "page-size", "newer", 2.0, "Approve");

        for (int maxResults : new int[] {0, 101}) {
            AwsException error = assertThrows(AwsException.class,
                    () -> handle("ListPipelineExecutions", """
                            {"pipelineName":"page-size","maxResults":%d}
                            """.formatted(maxResults)));
            assertEquals("ValidationException", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
            assertEquals("maxResults must be between 1 and 100", error.getMessage());
        }
        JsonNode first = handle("ListPipelineExecutions", """
                {"pipelineName":"page-size","maxResults":1}
                """);
        assertEquals(1, first.path("pipelineExecutionSummaries").size());
        assertEquals("newer", first.path("pipelineExecutionSummaries").get(0)
                .path("pipelineExecutionId").asString());
        assertEquals("1", first.path("nextToken").asString());
        JsonNode second = handle("ListPipelineExecutions", """
                {"pipelineName":"page-size","maxResults":1,"nextToken":"1"}
                """);
        assertEquals(1, second.path("pipelineExecutionSummaries").size());
        assertEquals("older", second.path("pipelineExecutionSummaries").get(0)
                .path("pipelineExecutionId").asString());
        assertFalse(second.has("nextToken"));

        for (String maxResultsField : new String[] {"", ",\"maxResults\":100"}) {
            JsonNode all = handle("ListPipelineExecutions", """
                    {"pipelineName":"page-size"%s}
                    """.formatted(maxResultsField));
            assertEquals(2, all.path("pipelineExecutionSummaries").size());
            assertFalse(all.has("nextToken"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void pollForJobsRejectsNonPositiveMaxBatchSize(int maxBatchSize) throws Exception {
        AwsException error = assertInvalidPollMaximum("PollForJobs", "Custom", Integer.toString(maxBatchSize));
        assertEquals(MINIMUM_BATCH_SIZE_MESSAGE, error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void pollForThirdPartyJobsRejectsNonPositiveMaxBatchSize(int maxBatchSize) throws Exception {
        AwsException error = assertInvalidPollMaximum("PollForThirdPartyJobs", "ThirdParty", Integer.toString(maxBatchSize));
        assertEquals(MINIMUM_BATCH_SIZE_MESSAGE, error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"1\"", "1.5", "true", "4294967297"})
    void pollForJobsRequiresInt32MaxBatchSize(String value) throws Exception {
        assertInvalidPollMaximum("PollForJobs", "Custom", value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"1\"", "1.5", "true", "4294967297"})
    void pollForThirdPartyJobsRequiresInt32MaxBatchSize(String value) throws Exception {
        assertInvalidPollMaximum("PollForThirdPartyJobs", "ThirdParty", value);
    }

    private AwsException assertInvalidPollMaximum(String operation, String owner, String maxBatchSize) throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> handle(operation, """
                {"actionTypeId":{"category":"Build","owner":"%s","provider":"Test","version":"1"},
                 "maxBatchSize":%s}
                """.formatted(owner, maxBatchSize)));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        return error;
    }

    @Test
    void pollingConfigDefaultsKeepWorkerAndSourceIntervalsIndependent() {
        EmulatorConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(EmulatorConfig.class)
                .build().getConfigMapping(EmulatorConfig.class);

        assertEquals(100L, config.services().codepipeline().workerPollIntervalMs());
        assertEquals(500L, config.services().codepipeline().sourcePollIntervalMs());
    }

    @Test
    void workerPollingConfigOverrideDoesNotChangeSourcePolling() {
        EmulatorConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(EmulatorConfig.class)
                .withDefaultValue("floci.services.codepipeline.worker-poll-interval-ms", "1")
                .build().getConfigMapping(EmulatorConfig.class);

        assertEquals(1L, config.services().codepipeline().workerPollIntervalMs());
        assertEquals(500L, config.services().codepipeline().sourcePollIntervalMs());
    }

    @Test
    void sourcePollingConfigOverrideDoesNotChangeWorkerPolling() {
        EmulatorConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(EmulatorConfig.class)
                .withDefaultValue("floci.services.codepipeline.source-poll-interval-ms", "739")
                .build().getConfigMapping(EmulatorConfig.class);

        assertEquals(739L, config.services().codepipeline().sourcePollIntervalMs());
        assertEquals(100L, config.services().codepipeline().workerPollIntervalMs());
    }

    @Test
    void applicationYamlDeclaresIndependentProductionAndTestPollingIntervals() throws Exception {
        YAMLMapper yaml = JacksonConfig.yamlMapper();
        JsonNode production = yaml.readTree(Path.of("src/main/resources/application.yml").toFile())
                .path("floci").path("services").path("codepipeline");
        JsonNode test = yaml.readTree(Path.of("src/test/resources/application.yml").toFile())
                .path("floci").path("services").path("codepipeline");

        assertEquals("${FLOCI_SERVICES_CODEPIPELINE_WORKER_POLL_INTERVAL_MS:100}",
                production.path("worker-poll-interval-ms").asString());
        assertEquals(1L, test.path("worker-poll-interval-ms").asLong());
        assertEquals(500L, production.path("source-poll-interval-ms").asLong());
        assertEquals(100L, test.path("source-poll-interval-ms").asLong());
    }

    /**
     * The configured interval reaches {@code scheduleWithFixedDelay}, which rejects a non-positive
     * delay. That schedule happens in {@code @PostConstruct}, so an IllegalArgumentException there
     * would leave CodePipeline unavailable rather than merely mis-scheduled.
     */
    @Test
    void nonPositiveConfiguredPollInterval_doesNotPreventStartup() throws Exception {
        for (long interval : new long[] {0L, -1L, Long.MIN_VALUE}) {
            CodePipelineService configured = new CodePipelineService(
                    new InMemoryStorageFactory(),
                    mapper,
                    mock(CodeBuildService.class),
                    mock(CodeDeployService.class),
                    mock(LambdaService.class),
                    mock(S3Service.class),
                    configWithPollInterval(interval));
            try {
                assertDoesNotThrow(configured::resumePersistedExecutions,
                        "interval " + interval + " must not abort startup");
            } finally {
                configured.shutdown();
            }
        }
    }

    /**
     * The guard below is unreachable while the constructor reads only the answered keys, so this is what
     * keeps the message it produces from rotting. {@code enabled()} returns a primitive and is not
     * in the answers map, which is exactly the shape that used to fail as "not an interface".
     */
    @Test
    void configStubNamesAnAccessorItCannotAnswer() {
        EmulatorConfig stub = configWithPollInterval(500L);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> stub.services().codepipeline().enabled());

        assertTrue(thrown.getMessage().contains("enabled()"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("answers map"), thrown.getMessage());
    }

    /**
     * Minimal {@link EmulatorConfig} view answering both polling intervals without standing up the
     * Quarkus config container.
     *
     * <p>Anything not in the answers map is assumed to be a further config view and is proxied in
     * turn. If another read returns a {@code String} or a primitive there is no interface to proxy, so the
     * handler says which method it could not answer instead of letting the JDK fail further down
     * with "not an interface".
     */
    private static EmulatorConfig configWithPollInterval(long intervalMs) {
        return configWithPollIntervals(intervalMs, 1L);
    }

    private static EmulatorConfig configWithPollIntervals(long sourceMs, long workerMs) {
        Map<String, Object> answers = Map.of("sourcePollIntervalMs", sourceMs, "workerPollIntervalMs", workerMs);

        InvocationHandler handler = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                Object answer = answers.get(method.getName());
                if (answer != null) {
                    return answer;
                }
                if (!method.getReturnType().isInterface()) {
                    throw new IllegalStateException("cannot stub " + method.getName() + "(), which returns "
                            + method.getReturnType().getSimpleName()
                            + ": add it to the answers map in configWithPollInterval");
                }
                // services() and codepipeline() return further config views; proxy those too.
                return Proxy.newProxyInstance(method.getReturnType().getClassLoader(),
                        new Class<?>[] {method.getReturnType()}, this);
            }
        };
        return (EmulatorConfig) Proxy.newProxyInstance(EmulatorConfig.class.getClassLoader(),
                new Class<?>[] {EmulatorConfig.class}, handler);
    }

    @Test
    void nonPositiveWorkerIntervalsFallBackToTheDefault() {
        for (boolean direct : new boolean[] {false, true}) {
            for (long interval : new long[] {0L, -1L, Long.MIN_VALUE}) {
                CodePipelineService pipelineService =
                        workerPollingService(mock(CodeBuildService.class), interval, direct);
                try {
                    assertEquals(100L, pipelineService.workerPollIntervalMs,
                            "interval " + interval + " (direct=" + direct + ") must fall back to 100ms");
                } finally {
                    pipelineService.shutdown();
                }
            }
        }
    }

    @Test
    void nonPositiveSourceIntervalsFallBackToTheDefault() {
        for (long interval : new long[] {0L, -1L, Long.MIN_VALUE}) {
            CodePipelineService pipelineService = new CodePipelineService(new InMemoryStorageFactory(), mapper,
                    mock(CodeBuildService.class), mock(CodeDeployService.class), mock(LambdaService.class),
                    mock(S3Service.class), configWithPollIntervals(interval, 739L));
            try {
                assertEquals(500L, pipelineService.sourcePollIntervalMs,
                        "source interval " + interval + " must fall back to 500ms");
                assertEquals(739L, pipelineService.workerPollIntervalMs,
                        "a valid worker interval must not follow the source fallback");
            } finally {
                pipelineService.shutdown();
            }
        }
    }

    @Test
    void resolvePollIntervalUsesTheFallbackOfEachKind() {
        for (long interval : new long[] {0L, -1L, Long.MIN_VALUE}) {
            assertEquals(500L, CodePipelineService.resolvePollInterval("source", interval, 500L));
            assertEquals(100L, CodePipelineService.resolvePollInterval("worker", interval, 100L));
        }
        for (long interval : new long[] {1L, 739L, Long.MAX_VALUE}) {
            assertEquals(interval, CodePipelineService.resolvePollInterval("source", interval, 500L));
            assertEquals(interval, CodePipelineService.resolvePollInterval("worker", interval, 100L));
        }
    }

    @Test
    void positiveWorkerIntervalsArePreserved() {
        for (boolean direct : new boolean[] {false, true}) {
            for (long interval : new long[] {1L, 739L, Long.MAX_VALUE}) {
                CodePipelineService pipelineService =
                        workerPollingService(mock(CodeBuildService.class), interval, direct);
                try {
                    assertEquals(interval, pipelineService.workerPollIntervalMs,
                            "interval " + interval + " (direct=" + direct + ") must not be replaced");
                } finally {
                    pipelineService.shutdown();
                }
            }
        }
    }

    @Test
    void invalidConfiguredWorkerIntervalKeepsPollingAndStopsAfterBuildCompletion() throws Exception {
        assertWorkerPollingProgress(0L, false);
    }

    @Test
    void invalidDirectWorkerIntervalKeepsPollingAndStopsAfterBuildCompletion() throws Exception {
        assertWorkerPollingProgress(Long.MIN_VALUE, true);
    }

    private CodePipelineService workerPollingService(CodeBuildService codeBuild, long interval, boolean direct) {
        if (direct) {
            return new CodePipelineService(new InMemoryStorageFactory(), mapper, codeBuild,
                    mock(CodeDeployService.class), mock(LambdaService.class), mock(S3Service.class),
                    new CodePipelineEventPublisher(null, null, mapper), 500L, interval,
                    TimeUnit.SECONDS.toNanos(5), () -> { });
        }
        return new CodePipelineService(new InMemoryStorageFactory(), mapper, codeBuild,
                mock(CodeDeployService.class), mock(LambdaService.class), mock(S3Service.class),
                configWithPollIntervals(500L, interval));
    }

    private void assertWorkerPollingProgress(long interval, boolean direct) throws Exception {
        CodeBuildService codeBuild = mock(CodeBuildService.class);
        AtomicReference<Build> currentBuild = new AtomicReference<>(build("IN_PROGRESS", false));
        CountDownLatch repeatedPolls = new CountDownLatch(3);
        when(codeBuild.startBuild(anyString(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> currentBuild.get());
        when(codeBuild.getBuild(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
            repeatedPolls.countDown();
            return currentBuild.get();
        });
        CodePipelineService pipelineService = workerPollingService(codeBuild, interval, direct);
        String pipeline = "worker-poll-guard";
        try {
            createExternalActionPipeline(pipelineService, pipeline, """
                    {"name":"BuildAction","actionTypeId":{
                      "category":"Build","owner":"AWS","provider":"CodeBuild","version":"1"},
                     "configuration":{"ProjectName":"build-project"}}
                    """);
            String execution = startExecution(pipelineService, pipeline);
            // The fallback interval itself is asserted directly; here only progress matters, so
            // there is a generous deadline and no upper bound on how many polls happen meanwhile.
            assertTrue(repeatedPolls.await(30, TimeUnit.SECONDS), "Worker must keep polling the build");
            stopExecution(pipelineService, pipeline, execution, false);
            waitForExecutionStatus(pipelineService, pipeline, execution, "Stopping");
            currentBuild.set(build("SUCCEEDED", true));
            waitForExecutionStatus(pipelineService, pipeline, execution, "Stopped");
            await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(3))
                    .until(() -> !pipelineService.activeRuns.contains(ACCOUNT + ":" + execution));
            assertEquals("Succeeded", pipelineState(pipelineService, pipeline).path("stageStates").path(0)
                    .path("actionStates").path(0).path("latestExecution").path("status").asString());
            verify(codeBuild, never()).stopBuild(anyString(), anyString(), anyString());
        } finally {
            pipelineService.shutdown();
        }
    }

    @Test
    void largePositiveWorkerIntervalIsPreservedAndShutdownInterruptsTheWorker() throws Exception {
        for (boolean direct : new boolean[] {false, true}) {
            CodeBuildService codeBuild = mock(CodeBuildService.class);
            CountDownLatch started = new CountDownLatch(1);
            AtomicReference<Thread> worker = new AtomicReference<>();
            when(codeBuild.startBuild(anyString(), anyString(), anyString(),
                    any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
                        worker.set(Thread.currentThread());
                        started.countDown();
                        return build("IN_PROGRESS", false);
                    });
            CodePipelineService pipelineService = workerPollingService(codeBuild, Long.MAX_VALUE, direct);
            try {
                createExternalActionPipeline(pipelineService, "large-worker-poll", """
                        {"name":"BuildAction","actionTypeId":{
                          "category":"Build","owner":"AWS","provider":"CodeBuild","version":"1"},
                         "configuration":{"ProjectName":"build-project"}}
                        """);
                String execution = startExecution(pipelineService, "large-worker-poll");
                assertTrue(started.await(30, TimeUnit.SECONDS));
                await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(30))
                        .until(() -> worker.get().getState() == Thread.State.TIMED_WAITING);
                pipelineService.shutdown();
                // The pool can report termination while its thread is still unwinding, so join it.
                worker.get().join(TimeUnit.SECONDS.toMillis(30));
                assertFalse(worker.get().isAlive(), "Shutdown must interrupt the worker's long sleep");
                // A preserved huge interval means the interrupted sleep was the first and only one.
                verify(codeBuild, never()).getBuild(anyString(), anyString(), anyString());
                assertFalse(pipelineService.activeRuns.contains(ACCOUNT + ":" + execution));
            } finally {
                pipelineService.shutdown();
            }
        }
    }

    @Test
    void getPipelineTreatsMissingStoredVersionAsVersionOne() throws Exception {
        CapturingStorageFactory storageFactory = new CapturingStorageFactory();
        CodePipelineService legacyService = new CodePipelineService(
                storageFactory,
                mapper,
                mock(CodeBuildService.class),
                mock(CodeDeployService.class),
                mock(LambdaService.class),
                mock(S3Service.class), configWithPollInterval(500L));
        CodePipelinePipeline pipeline = mapper.readValue("""
                {
                    "accountId": "000000000000",
                    "region": "us-east-1",
                    "name": "legacy-pipeline",
                    "arn": "arn:aws:codepipeline:us-east-1:000000000000:legacy-pipeline",
                    "created": 1.0,
                    "updated": 1.0,
                    "declaration": {
                        "name": "legacy-pipeline",
                        "version": 1
                    }
                }
                """, CodePipelinePipeline.class);
        storageFactory.pipelineStore().putForAccount(ACCOUNT, REGION + ":legacy-pipeline", pipeline);

        try {
            JsonNode current = legacyService.handle(
                    "GetPipeline", mapper.readTree("{\"name\":\"legacy-pipeline\"}"), REGION, ACCOUNT);
            JsonNode explicitVersion = legacyService.handle(
                    "GetPipeline", mapper.readTree("{\"name\":\"legacy-pipeline\",\"version\":1}"), REGION, ACCOUNT);

            assertEquals(1, current.path("pipeline").path("version").asInt());
            assertEquals(1, explicitVersion.path("pipeline").path("version").asInt());
            AwsException missing = assertThrows(AwsException.class,
                    () -> legacyService.handle(
                            "GetPipeline", mapper.readTree("{\"name\":\"legacy-pipeline\",\"version\":2}"),
                            REGION, ACCOUNT));
            assertEquals("PipelineVersionNotFoundException", missing.getErrorCode());
        } finally {
            legacyService.shutdown();
        }
    }

    @Test
    void sourcePollingAndPipelineUpdateSerializeBaselineChanges() throws Exception {
        S3Service s3Service = mock(S3Service.class);
        S3Object source = new S3Object();
        source.setETag("\"baseline\"");
        AtomicInteger headCalls = new AtomicInteger();
        CountDownLatch pollEntered = new CountDownLatch(1);
        CountDownLatch releasePoll = new CountDownLatch(1);
        when(s3Service.headObject("source-bucket", "source.zip")).thenAnswer(invocation -> {
            int call = headCalls.incrementAndGet();
            if (call == 2) {
                pollEntered.countDown();
                if (!releasePoll.await(2, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release the source poll");
                }
            }
            return source;
        });

        CodePipelineService pollingService = new CodePipelineService(
                new InMemoryStorageFactory(),
                mapper,
                mock(CodeBuildService.class),
                mock(CodeDeployService.class),
                mock(LambdaService.class),
                s3Service, configWithPollInterval(500L));
        String pipelineRequest = """
                {
                    "pipeline": {
                        "name": "polling-pipeline",
                        "roleArn": "arn:aws:iam::000000000000:role/codepipeline-role",
                        "artifactStore": {"type": "S3", "location": "codepipeline-artifacts"},
                        "stages": [{
                            "name": "Source",
                            "actions": [{
                                "name": "SourceObject",
                                "actionTypeId": {
                                    "category": "Source",
                                    "owner": "AWS",
                                    "provider": "S3",
                                    "version": "1"
                                },
                                "configuration": {
                                    "S3Bucket": "source-bucket",
                                    "S3ObjectKey": "source.zip"
                                },
                                "outputArtifacts": [{"name": "SourceOutput"}]
                            }]
                        }, {
                            "name": "Approve",
                            "actions": [{
                                "name": "ManualApproval",
                                "actionTypeId": {
                                    "category": "Approval",
                                    "owner": "AWS",
                                    "provider": "Manual",
                                    "version": "1"
                                }
                            }]
                        }]
                    }
                }
                """;
        JsonNode request = mapper.readTree(pipelineRequest);

        try {
            pollingService.handle("CreatePipeline", request, REGION, ACCOUNT);
            pollingService.resumePersistedExecutions();
            assertTrue(pollEntered.await(2, TimeUnit.SECONDS));

            JsonNode updateRequest = mapper.readTree(pipelineRequest);
            CompletableFuture<JsonNode> update = CompletableFuture.supplyAsync(
                    () -> pollingService.handle("UpdatePipeline", updateRequest, REGION, ACCOUNT));

            Thread.sleep(150);
            assertFalse(update.isDone(), "UpdatePipeline must wait for the in-flight source poll");

            releasePoll.countDown();
            update.get(2, TimeUnit.SECONDS);
        } finally {
            releasePoll.countDown();
            pollingService.shutdown();
        }
    }

    @Test
    void stoppingCodeBuildWaitsForSuccessWithoutStoppingTheBuild() throws Exception {
        CodeBuildService codeBuildService = mock(CodeBuildService.class);
        AtomicReference<Build> currentBuild = new AtomicReference<>(build("IN_PROGRESS", false));
        CountDownLatch buildStarted = new CountDownLatch(1);
        when(codeBuildService.startBuild(anyString(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
                    buildStarted.countDown();
                    return currentBuild.get();
                });
        when(codeBuildService.getBuild(anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> currentBuild.get());
        CodePipelineService pipelineService = serviceWith(codeBuildService, mock(CodeDeployService.class));
        String pipelineName = "codebuild-stop-wait";

        try {
            createExternalActionPipeline(pipelineService, pipelineName, """
                    {
                        "name": "BuildAction",
                        "actionTypeId": {
                            "category": "Build",
                            "owner": "AWS",
                            "provider": "CodeBuild",
                            "version": "1"
                        },
                        "configuration": {"ProjectName": "build-project"}
                    }
                    """);
            String executionId = startExecution(pipelineService, pipelineName);
            assertTrue(buildStarted.await(2, TimeUnit.SECONDS));

            stopExecution(pipelineService, pipelineName, executionId, false);
            waitForExecutionStatus(pipelineService, pipelineName, executionId, "Stopping");
            currentBuild.set(build("SUCCEEDED", true));

            waitForExecutionStatus(pipelineService, pipelineName, executionId, "Stopped");
            JsonNode state = pipelineState(pipelineService, pipelineName);
            assertEquals("Stopped", state.path("stageStates").path(0)
                    .path("latestExecution").path("status").asString());
            assertEquals("Succeeded", state.path("stageStates").path(0).path("actionStates").path(0)
                    .path("latestExecution").path("status").asString());
            verify(codeBuildService, never()).stopBuild(anyString(), anyString(), anyString());
        } finally {
            pipelineService.shutdown();
        }
    }

    @Test
    void stoppingCodeDeployWaitsForFailureWithoutFailingThePipeline() throws Exception {
        CodeDeployService codeDeployService = mock(CodeDeployService.class);
        AtomicReference<Deployment> currentDeployment = new AtomicReference<>(deployment("InProgress"));
        CountDownLatch deploymentStarted = new CountDownLatch(1);
        when(codeDeployService.createDeployment(anyString(), anyString(), anyString(),
                any(), any(), anyString())).thenAnswer(invocation -> {
                    deploymentStarted.countDown();
                    return "deployment-1";
                });
        when(codeDeployService.getDeployment(anyString(), anyString()))
                .thenAnswer(invocation -> currentDeployment.get());
        CodePipelineService pipelineService = serviceWith(mock(CodeBuildService.class), codeDeployService);
        String pipelineName = "codedeploy-stop-wait";

        try {
            createExternalActionPipeline(pipelineService, pipelineName, """
                    {
                        "name": "DeployAction",
                        "actionTypeId": {
                            "category": "Deploy",
                            "owner": "AWS",
                            "provider": "CodeDeploy",
                            "version": "1"
                        },
                        "configuration": {
                            "ApplicationName": "application",
                            "DeploymentGroupName": "deployment-group"
                        }
                    }
                    """);
            String executionId = startExecution(pipelineService, pipelineName);
            assertTrue(deploymentStarted.await(2, TimeUnit.SECONDS));

            stopExecution(pipelineService, pipelineName, executionId, false);
            waitForExecutionStatus(pipelineService, pipelineName, executionId, "Stopping");
            currentDeployment.set(deployment("Failed"));

            waitForExecutionStatus(pipelineService, pipelineName, executionId, "Stopped");
            JsonNode state = pipelineState(pipelineService, pipelineName);
            assertEquals("Failed", state.path("stageStates").path(0)
                    .path("latestExecution").path("status").asString());
            assertEquals("Failed", state.path("stageStates").path(0).path("actionStates").path(0)
                    .path("latestExecution").path("status").asString());
            verify(codeDeployService, never()).stopDeployment(anyString(), anyString());
        } finally {
            pipelineService.shutdown();
        }
    }

    @Test
    void abandoningExternalActionsStopsWaitingWithoutStoppingThem() throws Exception {
        CodeBuildService codeBuildService = mock(CodeBuildService.class);
        CodeDeployService codeDeployService = mock(CodeDeployService.class);
        CountDownLatch actionsStarted = new CountDownLatch(2);
        Build runningBuild = build("IN_PROGRESS", false);
        Deployment runningDeployment = deployment("InProgress");
        when(codeBuildService.startBuild(anyString(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
                    actionsStarted.countDown();
                    return runningBuild;
                });
        when(codeBuildService.getBuild(anyString(), anyString(), anyString())).thenReturn(runningBuild);
        when(codeDeployService.createDeployment(anyString(), anyString(), anyString(),
                any(), any(), anyString())).thenAnswer(invocation -> {
                    actionsStarted.countDown();
                    return "deployment-1";
                });
        when(codeDeployService.getDeployment(anyString(), anyString())).thenReturn(runningDeployment);
        CodePipelineService pipelineService = serviceWith(codeBuildService, codeDeployService);
        String pipelineName = "external-actions-abandon";

        try {
            createExternalActionPipeline(pipelineService, pipelineName, """
                    {
                        "name": "BuildAction",
                        "actionTypeId": {
                            "category": "Build",
                            "owner": "AWS",
                            "provider": "CodeBuild",
                            "version": "1"
                        },
                        "configuration": {"ProjectName": "build-project"}
                    },
                    {
                        "name": "DeployAction",
                        "actionTypeId": {
                            "category": "Deploy",
                            "owner": "AWS",
                            "provider": "CodeDeploy",
                            "version": "1"
                        },
                        "configuration": {
                            "ApplicationName": "application",
                            "DeploymentGroupName": "deployment-group"
                        }
                    }
                    """);
            String executionId = startExecution(pipelineService, pipelineName);
            assertTrue(actionsStarted.await(2, TimeUnit.SECONDS));

            stopExecution(pipelineService, pipelineName, executionId, true);

            waitForExecutionStatus(pipelineService, pipelineName, executionId, "Stopped");
            JsonNode state = pipelineState(pipelineService, pipelineName);
            assertEquals("Abandoned", state.path("stageStates").path(0).path("actionStates").path(0)
                    .path("latestExecution").path("status").asString());
            assertEquals("Abandoned", state.path("stageStates").path(0).path("actionStates").path(1)
                    .path("latestExecution").path("status").asString());
            verify(codeBuildService, never()).stopBuild(anyString(), anyString(), anyString());
            verify(codeDeployService, never()).stopDeployment(anyString(), anyString());
        } finally {
            pipelineService.shutdown();
        }
    }

    @Test
    void aStartAfterShutdownIsRefusedAndTheExecutionIsPersistedAsFailed() throws Exception {
        handle("CreatePipeline", """
                {
                    "pipeline": {
                        "name": "pipeline",
                        "roleArn": "arn:aws:iam::000000000000:role/codepipeline-role",
                        "artifactStore": {"type": "S3", "location": "codepipeline-artifacts"},
                        "stages": [{
                            "name": "Approve",
                            "actions": [{
                                "name": "ManualApproval",
                                "actionTypeId": {
                                    "category": "Approval",
                                    "owner": "AWS",
                                    "provider": "Manual",
                                    "version": "1"
                                }
                            }]
                        }, {
                            "name": "Complete",
                            "actions": [{
                                "name": "ManualApprovalComplete",
                                "actionTypeId": {
                                    "category": "Approval",
                                    "owner": "AWS",
                                    "provider": "Manual",
                                    "version": "1"
                                }
                            }]
                        }]
                    }
                }
                """);
        service.shutdown();

        AwsException refused = assertThrows(AwsException.class,
                () -> handle("StartPipelineExecution", "{\"name\": \"pipeline\"}"));

        assertEquals("ConflictException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        JsonNode summaries = handle("ListPipelineExecutions", "{\"pipelineName\": \"pipeline\"}")
                .path("pipelineExecutionSummaries");
        assertEquals(1, summaries.size());
        assertEquals("Failed", summaries.get(0).path("status").asString());
    }

    @Test
    void customActionTypeTagsAreResourceTagsOfItsArn() throws Exception {
        String arn = "arn:aws:codepipeline:us-east-1:000000000000:actiontype:Custom/Build/TagProvider/1";
        JsonNode created = handle("CreateCustomActionType", """
                {
                    "category": "Build",
                    "provider": "TagProvider",
                    "version": "1",
                    "inputArtifactDetails": {"minimumCount": 0, "maximumCount": 1},
                    "outputArtifactDetails": {"minimumCount": 0, "maximumCount": 1},
                    "tags": [{"key": "team", "value": "red"}]
                }
                """);

        assertEquals(mapper.readTree("[{\"key\": \"team\", \"value\": \"red\"}]"), created.path("tags"));
        assertFalse(created.path("actionType").has("tags"));
        assertEquals(created.path("tags"),
                handle("ListTagsForResource", "{\"resourceArn\": \"" + arn + "\"}").path("tags"));

        handle("TagResource", """
                {"resourceArn": "%s", "tags": [{"key": "env", "value": "dev"}]}
                """.formatted(arn));
        handle("UntagResource", """
                {"resourceArn": "%s", "tagKeys": ["team"]}
                """.formatted(arn));

        assertEquals(mapper.readTree("[{\"key\": \"env\", \"value\": \"dev\"}]"),
                handle("ListTagsForResource", "{\"resourceArn\": \"" + arn + "\"}").path("tags"));
        AwsException missing = assertThrows(AwsException.class, () -> handle("ListTagsForResource",
                "{\"resourceArn\": \"" + arn.replace("TagProvider", "OtherProvider") + "\"}"));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
    }

    @Test
    void tagResourceCountsTheTagsTheResourceAlreadyHas() throws Exception {
        String arn = "arn:aws:codepipeline:us-east-1:000000000000:actiontype:Custom/Build/FullProvider/1";
        handle("CreateCustomActionType", customActionTypeRequest("FullProvider", 50));

        AwsException tooMany = assertThrows(AwsException.class, () -> handle("TagResource", """
                {"resourceArn": "%s", "tags": [{"key": "k50", "value": "v"}]}
                """.formatted(arn)));
        assertEquals("TooManyTagsException", tooMany.getErrorCode());
        handle("TagResource", """
                {"resourceArn": "%s", "tags": [{"key": "k0", "value": "changed"}]}
                """.formatted(arn));

        JsonNode tags = handle("ListTagsForResource", "{\"resourceArn\": \"" + arn + "\"}").path("tags");
        assertEquals(50, tags.size());
        assertEquals("changed", tags.get(0).path("value").asString());
    }

    @Test
    void secondCreateOfACustomActionTypeWaitsForTheFirstAndIsRefused() throws Exception {
        String request = customActionTypeRequest("RaceProvider", 0);
        Future<JsonNode> second = handleWhileHoldingActionTypeLock("RaceProvider", "CreateCustomActionType",
                request, () -> handle("CreateCustomActionType", request));

        ExecutionException refused = assertThrows(ExecutionException.class, second::get);
        assertEquals("ActionTypeAlreadyExistsException", ((AwsException) refused.getCause()).getErrorCode());
    }

    @Test
    void tagWriteWaitsForACustomActionTypeDeleteAndDoesNotRestoreIt() throws Exception {
        String arn = "arn:aws:codepipeline:us-east-1:000000000000:actiontype:Custom/Build/DeletedProvider/1";
        handle("CreateCustomActionType", customActionTypeRequest("DeletedProvider", 0));
        Future<JsonNode> tagged = handleWhileHoldingActionTypeLock("DeletedProvider", "TagResource", """
                {"resourceArn": "%s", "tags": [{"key": "env", "value": "dev"}]}
                """.formatted(arn), () -> handle("DeleteCustomActionType", """
                {"category": "Build", "provider": "DeletedProvider", "version": "1"}
                """));

        ExecutionException missing = assertThrows(ExecutionException.class, tagged::get);
        assertEquals("ResourceNotFoundException", ((AwsException) missing.getCause()).getErrorCode());
        AwsException deleted = assertThrows(AwsException.class,
                () -> handle("ListTagsForResource", "{\"resourceArn\": \"" + arn + "\"}"));
        assertEquals("ResourceNotFoundException", deleted.getErrorCode());
    }

    /**
     * Sends {@code operation} from another thread while this one holds the lock of the custom action
     * type Build/{@code provider}/1, and runs {@code meanwhile} once the request waits on it.
     */
    private Future<JsonNode> handleWhileHoldingActionTypeLock(String provider, String operation, String body,
                                                              Executable meanwhile) {
        String lockKey = ACCOUNT + ":" + REGION + ":action:Build:Custom:" + provider + ":1";
        try (ExecutorService requests = Executors.newSingleThreadExecutor()) {
            AtomicReference<Thread> requestThread = new AtomicReference<>();
            return service.actionTypeLocks.withLock(lockKey, () -> {
                Future<JsonNode> response = requests.submit(() -> {
                    requestThread.set(Thread.currentThread());
                    return handle(operation, body);
                });
                assertDoesNotThrow(() -> ThreadStates.awaitBlockedOrDone(requestThread, response));
                assertDoesNotThrow(meanwhile);
                return response;
            });
        }
    }

    /**
     * IAM's lookup reads the tags of the pipeline, the webhook or the custom action type the ARN names, as the tag
     * calls and PutWebhook leave them, and nothing for a stage, another account's, another Region's or an unknown one.
     */
    @Test
    void storedTagsAreTheTagsOfThePipelineWebhookOrActionTypeTheArnNames() throws Exception {
        String pipelineArn = "arn:aws:codepipeline:us-east-1:000000000000:stored";
        handle("CreatePipeline", pipelineRequest("stored", "[{\"key\": \"team\", \"value\": \"web\"}]"));
        handle("TagResource", "{\"resourceArn\": \"" + pipelineArn
                + "\", \"tags\": [{\"key\": \"team\", \"value\": \"data\"}, {\"key\": \"env\", \"value\": \"dev\"}]}");
        handle("UntagResource", "{\"resourceArn\": \"" + pipelineArn + "\", \"tagKeys\": [\"env\"]}");
        String actionTypeArn = "arn:aws:codepipeline:us-east-1:000000000000:actiontype:Custom/Build/StoredProvider/1";
        handle("CreateCustomActionType", customActionTypeRequest("StoredProvider", 1));
        handle("PutWebhook", """
                {"webhook": {"name": "stored-hook", "targetPipeline": "stored", "targetAction": "ManualApproval"},
                 "tags": [{"key": "team", "value": "ops"}]}
                """);
        String webhookArn = "arn:aws:codepipeline:us-east-1:000000000000:webhook:stored-hook";

        assertEquals("codepipeline", service.namespace());
        assertEquals(Map.of("team", "data"), service.storedTags(pipelineArn));
        assertEquals(Map.of("k0", "v"), service.storedTags(actionTypeArn));
        assertEquals(Map.of("team", "ops"), service.storedTags(webhookArn));
        assertTrue(service.storedTags(pipelineArn + "/Approve").isEmpty());
        assertTrue(service.storedTags(pipelineArn.replace(ACCOUNT, "111122223333")).isEmpty());
        assertTrue(service.storedTags(pipelineArn.replace(REGION, "us-west-2")).isEmpty());
        assertTrue(service.storedTags(actionTypeArn.replace(REGION, "us-west-2")).isEmpty());
        assertTrue(service.storedTags(webhookArn.replace("stored-hook", "missing")).isEmpty());
        assertTrue(service.storedTags(pipelineArn.replace(":stored", ":missing")).isEmpty());
        assertTrue(service.storedTags("arn:aws:codebuild:us-east-1:000000000000:project/stored").isEmpty());
    }

    /** A pipeline stored before storage was account-aware is read in place: the lookup migrates nothing. */
    @Test
    void storedTagsReadAPreAccountAwarePipelineInPlace() {
        InMemoryStorage<String, CodePipelinePipeline> raw = new InMemoryStorage<>();
        StorageFactory factory = mock(StorageFactory.class);
        doAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT))
                .when(factory).create(anyString(), anyString(), any());
        doReturn(new AccountAwareStorageBackend<>(raw, null, ACCOUNT))
                .when(factory).create(anyString(), eq("codepipeline-pipelines.json"), any());
        CodePipelineService legacyState = new CodePipelineService(factory, mapper, mock(CodeBuildService.class),
                mock(CodeDeployService.class), mock(LambdaService.class), mock(S3Service.class),
                configWithPollInterval(500L));
        CodePipelinePipeline legacy = new CodePipelinePipeline();
        legacy.setName("legacy");
        legacy.setRegion(REGION);
        legacy.setArn("arn:aws:codepipeline:us-east-1:000000000000:legacy");
        legacy.setTags(Map.of("team", "data"));
        raw.put(REGION + ":legacy", legacy);

        assertEquals(Map.of("team", "data"), legacyState.storedTags(legacy.getArn()));
        assertEquals(Set.of(REGION + ":legacy"), raw.keys());
    }

    /** A two-stage pipeline of manual approvals named {@code name}, with the {@code tags} list. */
    private static String pipelineRequest(String name, String tags) {
        return """
                {
                    "pipeline": {
                        "name": "%s",
                        "roleArn": "arn:aws:iam::000000000000:role/codepipeline-role",
                        "artifactStore": {"type": "S3", "location": "codepipeline-artifacts"},
                        "stages": [
                            {"name": "Approve", "actions": [{"name": "ManualApproval", "actionTypeId":
                                {"category": "Approval", "owner": "AWS", "provider": "Manual", "version": "1"}}]},
                            {"name": "Complete", "actions": [{"name": "ManualApprovalComplete", "actionTypeId":
                                {"category": "Approval", "owner": "AWS", "provider": "Manual", "version": "1"}}]}
                        ]
                    },
                    "tags": %s
                }
                """.formatted(name, tags);
    }

    private static String customActionTypeRequest(String provider, int tagCount) {
        StringJoiner tags = new StringJoiner(", ");
        for (int i = 0; i < tagCount; i++) {
            tags.add("{\"key\": \"k" + i + "\", \"value\": \"v\"}");
        }
        return """
                {
                    "category": "Build",
                    "provider": "%s",
                    "version": "1",
                    "inputArtifactDetails": {"minimumCount": 0, "maximumCount": 1},
                    "outputArtifactDetails": {"minimumCount": 0, "maximumCount": 1},
                    "tags": [%s]
                }
                """.formatted(provider, tags);
    }

    private JsonNode handle(String action, String body) throws Exception {
        return service.handle(action, mapper.readTree(body), REGION, ACCOUNT);
    }

    @Test
    void supersededExecutionLeavesDisabledTransitionWithoutStartingActions() throws Exception {
        String pipeline = "superseded-pipeline";
        String transition = """
                {"pipelineName":"%s","stageName":"External","transitionType":"Inbound","reason":"paused"}
                """.formatted(pipeline);
        try {
            createExternalActionPipeline(service, pipeline, """
                    {"name":"Approve","actionTypeId":{
                    "category":"Approval","owner":"AWS","provider":"Manual","version":"1"}}
                    """);
            handle("DisableStageTransition", transition);
            String first = startExecution(service, pipeline);
            awaitWaitingStage(service, pipeline, first, "External");
            String second = startExecution(service, pipeline);
            waitForExecutionStatus(service, pipeline, first, "Superseded");
            await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(3))
                    .until(() -> !service.activeRuns.contains(ACCOUNT + ":" + first));

            handle("EnableStageTransition", transition);
            await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                    assertFalse(handle("ListActionExecutions", """
                            {"pipelineName":"%s","filter":{"pipelineExecutionId":"%s"}}
                            """.formatted(pipeline, second)).path("actionExecutionDetails").isEmpty()));
            assertEquals("Superseded", handle("GetPipelineExecution", """
                    {"pipelineName":"%s","pipelineExecutionId":"%s"}
                    """.formatted(pipeline, first)).path("pipelineExecution").path("status").asString());
            assertTrue(handle("ListActionExecutions", """
                    {"pipelineName":"%s","filter":{"pipelineExecutionId":"%s"}}
                    """.formatted(pipeline, first)).path("actionExecutionDetails").isEmpty());
            stopExecution(service, pipeline, second, true);
            waitForExecutionStatus(service, pipeline, second, "Stopped");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void enabledTransitionCatchUpOnlySupersedesOlderWaitersAtThatTransition() throws Exception {
        CapturingStorageFactory storage = new CapturingStorageFactory();
        CodePipelineService catchUpService = new CodePipelineService(storage, mapper,
                mock(CodeBuildService.class), mock(CodeDeployService.class),
                mock(LambdaService.class), mock(S3Service.class), configWithPollInterval(500L));
        String pipelineName = "enabled-catch-up";
        try {
            createExternalActionPipeline(catchUpService, pipelineName, """
                    {"name":"Approve","actionTypeId":{
                    "category":"Approval","owner":"AWS","provider":"Manual","version":"1"}}
                    """);
            CodePipelineExecution older = waitingExecution(storage, pipelineName, "older", 1.0, "External");
            CodePipelineExecution newer = waitingExecution(storage, pipelineName, "newer", 2.0, null);
            newer.setAdmissionOrdinal(2L);
            CodePipelineExecution later = waitingExecution(storage, pipelineName, "later", 3.0, "External");
            later.setAdmissionOrdinal(4L);
            // Unsequenced legacy ties remain unordered; sequenced ties use admission order.
            CodePipelineExecution sameTime = waitingExecution(storage, pipelineName, "same-time", 2.0, "External");
            CodePipelineExecution sameTimeOlder = waitingExecution(
                    storage, pipelineName, "same-time-older", 2.0, "External");
            sameTimeOlder.setAdmissionOrdinal(1L);
            CodePipelineExecution sameTimeNewer = waitingExecution(
                    storage, pipelineName, "same-time-newer", 2.0, "External");
            sameTimeNewer.setAdmissionOrdinal(3L);
            CodePipelineExecution otherStage = waitingExecution(storage, pipelineName, "other-stage", 1.0, "Complete");
            CodePipelineExecution active = waitingExecution(storage, pipelineName, "active", 1.0, "External");
            active.setCurrentStage("External");
            CodePipelineExecution terminal = waitingExecution(storage, pipelineName, "terminal", 1.0, "External");
            terminal.setStatus("Failed");
            CodePipelineExecution parallel = waitingExecution(storage, pipelineName, "parallel", 1.0, "External");
            parallel.setExecutionMode("PARALLEL");

            // Exercise arrival at an enabled transition while the older execution is still marked
            // waiting (the window before its polling worker observes EnableStageTransition).
            CodePipelinePipeline pipeline = storage.pipelineStore()
                    .getForAccount(ACCOUNT, REGION + ":" + pipelineName).orElseThrow();
            for (String mode : new String[] {"QUEUED", "PARALLEL"}) {
                newer.setExecutionMode(mode);
                catchUpService.waitForTransition(pipeline, newer, "External");
                assertEquals("InProgress", older.getStatus(), mode + " must not supersede waiters");
            }
            newer.setExecutionMode("SUPERSEDED");
            catchUpService.waitForTransition(pipeline, newer, "External");

            assertEquals("Superseded", older.getStatus());
            assertEquals("Superseded", sameTimeOlder.getStatus());
            assertNull(older.getWaitingStage());
            for (CodePipelineExecution untouched : new CodePipelineExecution[] {
                    newer, later, sameTime, sameTimeNewer, otherStage, active, parallel}) {
                assertEquals("InProgress", untouched.getStatus(), untouched.getPipelineExecutionId());
            }
            assertEquals("Failed", terminal.getStatus());
            JsonNode response = handle(catchUpService, "GetPipelineExecution", """
                    {"pipelineName":"%s","pipelineExecutionId":"later"}
                    """.formatted(pipelineName));
            assertFalse(response.path("pipelineExecution").has("waitingStage"),
                    "Internal waiting identity must not leak into the public execution response");
            assertFalse(response.path("pipelineExecution").has("admissionOrdinal"));
        } finally {
            catchUpService.shutdown();
        }
    }

    @Test
    void realAdmissionsPersistIncreasingOrdinalsDespiteEqualStartTimes() throws Exception {
        CapturingStorageFactory storage = new CapturingStorageFactory();
        // Force a wall-clock collision at the persistence boundary, without changing production now().
        // Both real StartPipelineExecution calls still traverse normal admission and worker startup.
        storage.fixedExecutionStartTime = 10.0;
        CodePipelineService pipelineService = new CodePipelineService(storage, mapper,
                mock(CodeBuildService.class), mock(CodeDeployService.class),
                mock(LambdaService.class), mock(S3Service.class), configWithPollInterval(500L));
        String pipeline = "ordinal-admission";
        try {
            createExternalActionPipeline(pipelineService, pipeline, """
                    {"name":"Approve","actionTypeId":{
                    "category":"Approval","owner":"AWS","provider":"Manual","version":"1"}}
                    """);
            CodePipelineExecution persisted = waitingExecution(storage, pipeline, "persisted", 1.0, null);
            persisted.setStatus("Succeeded");
            persisted.setAdmissionOrdinal(40L);
            // A deserialized record must seed the next ordinal, just as after process restart.
            storage.executionStore.putForAccount(ACCOUNT, REGION + ":" + pipeline + ":persisted",
                    mapper.readValue(mapper.writeValueAsBytes(persisted), CodePipelineExecution.class));

            String firstId = startExecution(pipelineService, pipeline);
            String secondId = startExecution(pipelineService, pipeline);
            CodePipelineExecution first = storage.executionStore
                    .getForAccount(ACCOUNT, REGION + ":" + pipeline + ":" + firstId).orElseThrow();
            CodePipelineExecution second = storage.executionStore
                    .getForAccount(ACCOUNT, REGION + ":" + pipeline + ":" + secondId).orElseThrow();
            assertEquals(first.getStartTime(), second.getStartTime());
            assertEquals(Long.valueOf(41L), first.getAdmissionOrdinal());
            assertEquals(Long.valueOf(42L), second.getAdmissionOrdinal());
            synchronized (second) {
                CodePipelineExecution restored = mapper.readValue(mapper.writeValueAsBytes(second),
                        CodePipelineExecution.class);
                assertEquals(second.getAdmissionOrdinal(), restored.getAdmissionOrdinal());
            }

            // Observe both actual workers reaching their first action before cleanup.
            await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                for (String id : new String[] {firstId, secondId}) {
                    assertFalse(handle(pipelineService, "ListActionExecutions", """
                            {"pipelineName":"%s","filter":{"pipelineExecutionId":"%s"}}
                            """.formatted(pipeline, id)).path("actionExecutionDetails").isEmpty());
                }
            });
            stopExecution(pipelineService, pipeline, firstId, true);
            stopExecution(pipelineService, pipeline, secondId, true);
            waitForExecutionStatus(pipelineService, pipeline, firstId, "Stopped");
            waitForExecutionStatus(pipelineService, pipeline, secondId, "Stopped");
        } finally {
            pipelineService.shutdown();
        }
    }

    @Test
    void equalTimeReverseWorkerArrivalCannotSupersedeNewerOrMutuallySupersede() throws Exception {
        CapturingStorageFactory storage = new CapturingStorageFactory();
        CodePipelineService pipelineService = new CodePipelineService(storage, mapper,
                mock(CodeBuildService.class), mock(CodeDeployService.class),
                mock(LambdaService.class), mock(S3Service.class), configWithPollInterval(500L));
        String pipeline = "ordinal-reverse-arrival";
        try {
            createExternalActionPipeline(pipelineService, pipeline, """
                    {"name":"Approve","actionTypeId":{
                    "category":"Approval","owner":"AWS","provider":"Manual","version":"1"}}
                    """);
            CodePipelineExecution older = waitingExecution(storage, pipeline, "older", 10.0, "External");
            older.setAdmissionOrdinal(1L);
            CodePipelineExecution newer = waitingExecution(storage, pipeline, "newer", 10.0, "External");
            newer.setAdmissionOrdinal(2L);
            CodePipelinePipeline definition = storage.pipelineStore()
                    .getForAccount(ACCOUNT, REGION + ":" + pipeline).orElseThrow();

            // B has reached the transition before A's delayed worker catches up. A cannot kill B.
            pipelineService.waitForTransition(definition, older, "External");
            assertEquals("InProgress", newer.getStatus());
            assertEquals("InProgress", older.getStatus());
            // B's next observation catches the older waiter; A's subsequent observation stays terminal.
            pipelineService.waitForTransition(definition, newer, "External");
            assertEquals("Superseded", older.getStatus());
            pipelineService.waitForTransition(definition, older, "External");
            assertEquals("InProgress", newer.getStatus());
            assertEquals("Superseded", older.getStatus());
            assertNull(older.getWaitingStage());
        } finally {
            pipelineService.shutdown();
        }
    }

    @Test
    void newerExecutionFailingBuildDoesNotSupersedeOlderWaitingAtDeploy() throws Exception {
        try (CatchUpFixture fixture = new CatchUpFixture()) {
            String older = fixture.start();
            fixture.complete(fixture.job("Build", older), true);
            fixture.awaitDeployWaiters(1);
            fixture.assertAction(older, "Build", "Succeeded");
            fixture.assertNoDeploy(older);

            String newer = fixture.start();
            JsonNode newerBuild = fixture.job("Build", newer);
            fixture.complete(newerBuild, false);
            fixture.awaitStatus(newer, "Failed");
            fixture.awaitWorkerExit(newer);
            fixture.assertAction(newer, "Build", "Failed");
            fixture.assertNoDeploy(newer);
            assertEquals(1, fixture.deployWaiters.size(), "B must fail before reaching Deploy");

            assertEquals("InProgress", fixture.status(older),
                    "A waiting at Deploy must survive B failing in Build");
            assertTrue(service.activeRuns.contains(ACCOUNT + ":" + older));
            fixture.enableDeploy();
            fixture.complete(fixture.job("Deploy", older), true);
            fixture.awaitStatus(older, "Succeeded");
            fixture.awaitWorkerExit(older);
            fixture.assertAction(older, "Deploy", "Succeeded");
            assertEquals("Failed", fixture.status(newer));
        }
    }

    @Test
    void olderExecutionIsSupersededOnlyWhenNewerReachesSameDisabledDeploy() throws Exception {
        try (CatchUpFixture fixture = new CatchUpFixture()) {
            String older = fixture.start();
            fixture.complete(fixture.job("Build", older), true);
            fixture.awaitDeployWaiters(1);
            fixture.assertAction(older, "Build", "Succeeded");
            fixture.assertNoDeploy(older);

            String newer = fixture.start();
            JsonNode newerBuild = fixture.job("Build", newer);
            // The job is deliberately unfinished: B's real worker is still in Build, not Deploy.
            fixture.assertAction(newer, "Build", "InProgress");
            assertEquals(1, fixture.deployWaiters.size());
            assertEquals("InProgress", fixture.status(older),
                    "Starting B is not catch-up: A must remain live while B is in Build");
            assertTrue(service.activeRuns.contains(ACCOUNT + ":" + older));

            fixture.complete(newerBuild, true);
            fixture.awaitDeployWaiters(2);
            fixture.assertAction(newer, "Build", "Succeeded");
            fixture.awaitStatus(older, "Superseded");
            fixture.awaitWorkerExit(older);
            fixture.assertNoDeploy(older);
            fixture.assertNoDeploy(newer);
            assertEquals("InProgress", fixture.status(newer));

            fixture.enableDeploy();
            fixture.complete(fixture.job("Deploy", newer), true);
            fixture.awaitStatus(newer, "Succeeded");
            fixture.awaitWorkerExit(newer);
            fixture.assertAction(newer, "Deploy", "Succeeded");
            assertEquals("Superseded", fixture.status(older));
            fixture.assertNoDeploy(older);
        }
    }

    /** Custom jobs provide explicit action barriers without external services or timed sleeps. */
    private final class CatchUpFixture implements AutoCloseable {
        private static final String PIPELINE = "review-catch-up";
        private static final Duration TIMEOUT = Duration.ofSeconds(5);
        private final Set<Thread> deployWaiters = ConcurrentHashMap.newKeySet();

        private CatchUpFixture() throws Exception {
            handle("CreatePipeline", """
                    {"pipeline": {
                      "name":"review-catch-up", "executionMode":"SUPERSEDED",
                      "roleArn":"arn:aws:iam::000000000000:role/codepipeline-role",
                      "artifactStore":{"type":"S3","location":"artifacts"},
                      "stages":[
                        {"name":"Build","actions":[{"name":"BuildAction",
                          "actionTypeId":{"category":"Build","owner":"Custom",
                            "provider":"ReviewBuild","version":"1"}}]},
                        {"name":"Deploy","actions":[{"name":"DeployAction",
                          "actionTypeId":{"category":"Deploy","owner":"Custom",
                            "provider":"ReviewDeploy","version":"1"}}]}
                      ]}}
                    """);
            transition("DisableStageTransition");
            CodePipelinePipeline pipeline = storage.pipelineStore()
                    .getForAccount(ACCOUNT, REGION + ":" + PIPELINE).orElseThrow();
            TransitionState disabled = spy(pipeline.getTransitions().get("Deploy"));
            // Probe the actual transition read, not merely activeRuns admission or Build completion.
            // Only execution workers read this transition in this fixture (no GetPipelineState calls).
            doAnswer(invocation -> {
                deployWaiters.add(Thread.currentThread());
                return invocation.callRealMethod();
            }).when(disabled).isEnabled();
            pipeline.getTransitions().put("Deploy", disabled);
        }

        private String start() throws Exception {
            return handle("StartPipelineExecution", "{\"name\":\"" + PIPELINE + "\"}")
                    .path("pipelineExecutionId").asString();
        }

        private void transition(String action) throws Exception {
            handle(action, """
                    {"pipelineName":"review-catch-up","stageName":"Deploy",
                     "transitionType":"Inbound","reason":"test barrier"}
                    """);
        }

        private void enableDeploy() throws Exception {
            transition("EnableStageTransition");
        }

        private void awaitDeployWaiters(int count) {
            await().pollInterval(Duration.ofMillis(1)).atMost(TIMEOUT).until(() -> deployWaiters.size() == count);
        }

        private JsonNode job(String stage, String execution) {
            AtomicReference<JsonNode> found = new AtomicReference<>();
            await().pollInterval(Duration.ofMillis(1)).atMost(TIMEOUT).until(() -> {
                JsonNode response = handle("PollForJobs", """
                        {"actionTypeId":{"category":"%s","owner":"Custom",
                         "provider":"Review%s","version":"1"},"maxBatchSize":10}
                        """.formatted(stage, stage));
                for (JsonNode job : response.path("jobs")) {
                    if (execution.equals(job.path("data").path("pipelineContext")
                            .path("pipelineExecutionId").asString())) {
                        found.set(job);
                        return true;
                    }
                }
                return false;
            });
            return found.get();
        }

        private void complete(JsonNode job, boolean success) throws Exception {
            handle("AcknowledgeJob", mapper.createObjectNode().put("jobId", job.path("id").asString())
                    .put("nonce", job.path("nonce").asString()).toString());
            handle(success ? "PutJobSuccessResult" : "PutJobFailureResult", """
                    {"jobId":"%s","failureDetails":{"type":"JobFailed","message":"Build failed"}}
                    """.formatted(job.path("id").asString()));
        }

        private String status(String execution) throws Exception {
            return handle("GetPipelineExecution", """
                    {"pipelineName":"review-catch-up","pipelineExecutionId":"%s"}
                    """.formatted(execution)).path("pipelineExecution").path("status").asString();
        }

        private void awaitStatus(String execution, String expected) {
            await().pollInterval(Duration.ofMillis(1)).atMost(TIMEOUT)
                    .untilAsserted(() -> assertEquals(expected, status(execution)));
        }

        private void awaitWorkerExit(String execution) {
            await().pollInterval(Duration.ofMillis(1)).atMost(TIMEOUT)
                    .until(() -> !service.activeRuns.contains(ACCOUNT + ":" + execution));
        }

        private JsonNode actions(String execution) throws Exception {
            return handle("ListActionExecutions", """
                    {"pipelineName":"review-catch-up","filter":{"pipelineExecutionId":"%s"}}
                    """.formatted(execution)).path("actionExecutionDetails");
        }

        private void assertAction(String execution, String stage, String expected) throws Exception {
            int count = 0;
            for (JsonNode action : actions(execution)) {
                if (stage.equals(action.path("stageName").asString())) {
                    count++;
                    assertEquals(expected, action.path("status").asString());
                }
            }
            assertEquals(1, count, "Expected exactly one " + stage + " action for " + execution);
        }

        private void assertNoDeploy(String execution) throws Exception {
            for (JsonNode action : actions(execution)) {
                assertFalse("Deploy".equals(action.path("stageName").asString()),
                        "Disabled/superseded execution must not run Deploy: " + execution);
            }
        }

        @Override
        public void close() {
            service.shutdown();
        }
    }

    private CodePipelineExecution waitingExecution(CapturingStorageFactory storage, String pipeline,
                                                   String id, double start, String stage) {
        CodePipelineExecution execution = new CodePipelineExecution();
        execution.setAccountId(ACCOUNT);
        execution.setRegion(REGION);
        execution.setPipelineName(pipeline);
        execution.setPipelineExecutionId(id);
        execution.setStartTime(start);
        execution.setStatus("InProgress");
        execution.setExecutionMode("SUPERSEDED");
        execution.setWaitingStage(stage);
        storage.executionStore.putForAccount(ACCOUNT, REGION + ":" + pipeline + ":" + id, execution);
        return execution;
    }

    private void awaitWaitingStage(CodePipelineService pipelineService, String pipeline,
                                   String executionId, String stage) throws Exception {
        await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(3)).until(() -> {
            CodePipelineExecution execution = storage.executionStore
                    .getForAccount(ACCOUNT, REGION + ":" + pipeline + ":" + executionId).orElseThrow();
            return stage.equals(execution.getWaitingStage())
                    && pipelineService.activeRuns.contains(ACCOUNT + ":" + executionId);
        });
    }

    @Test
    void startingNewExecutionDoesNotSupersedeAnActiveStage() throws Exception {
        String pipeline = "active-stage-pipeline";
        try {
            createExternalActionPipeline(service, pipeline, """
                    {"name":"Approve","actionTypeId":{
                    "category":"Approval","owner":"AWS","provider":"Manual","version":"1"}}
                    """);
            String first = startExecution(service, pipeline);
            await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                    assertFalse(handle("ListActionExecutions", """
                            {"pipelineName":"%s","filter":{"pipelineExecutionId":"%s"}}
                            """.formatted(pipeline, first)).path("actionExecutionDetails").isEmpty()));
            String second = startExecution(service, pipeline);
            assertEquals("InProgress", handle("GetPipelineExecution", """
                    {"pipelineName":"%s","pipelineExecutionId":"%s"}
                    """.formatted(pipeline, first)).path("pipelineExecution").path("status").asString());
            stopExecution(service, pipeline, first, true);
            stopExecution(service, pipeline, second, true);
            waitForExecutionStatus(service, pipeline, first, "Stopped");
            waitForExecutionStatus(service, pipeline, second, "Stopped");
        } finally {
            service.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void workerCompletionCannotBeOverwrittenByStopPublication(boolean abandon) throws Exception {
        String pipeline = "stop-publication";
        String executionId = "stopping-execution";
        CountDownLatch approvalPolling = new CountDownLatch(1);
        CountDownLatch stopPublished = new CountDownLatch(1);
        CountDownLatch releaseStop = new CountDownLatch(1);
        AtomicReference<Thread> requester = new AtomicReference<>();
        AtomicReference<Thread> worker = new AtomicReference<>();
        try (ExecutorService requests = Executors.newSingleThreadExecutor()) {
            createExternalActionPipeline(service, pipeline, """
                    {"name":"Approve","actionTypeId":{
                    "category":"Approval","owner":"AWS","provider":"Manual","version":"1"}}
                    """);
            CodePipelineExecution execution = spy(waitingExecution(storage, pipeline, executionId, 1, null));
            doAnswer(invocation -> {
                boolean requested = (boolean) invocation.callRealMethod();
                if (requested && Thread.currentThread() != requester.get()) {
                    worker.compareAndSet(null, Thread.currentThread());
                } else if (!requested && approvalPolling.getCount() > 0) {
                    synchronized (execution) {
                        if (execution.getActionExecutions().stream().anyMatch(action -> action.getToken() != null)) {
                            approvalPolling.countDown();
                        }
                    }
                }
                return requested;
            }).when(execution).isStopRequested();
            doAnswer(invocation -> {
                invocation.callRealMethod();
                if ((boolean) invocation.getArgument(0)) {
                    stopPublished.countDown();
                    assertTrue(releaseStop.await(5, TimeUnit.SECONDS));
                }
                return null;
            }).when(execution).setStopRequested(anyBoolean());
            storage.executionStore.putForAccount(ACCOUNT, REGION + ":" + pipeline + ":" + executionId, execution);
            service.resumePersistedExecutions();
            assertTrue(approvalPolling.await(5, TimeUnit.SECONDS),
                    "Approval worker must enter polling before stop holds the execution monitor");
            Future<?> stopped = requests.submit(() -> {
                requester.set(Thread.currentThread());
                stopExecution(service, pipeline, executionId, abandon);
                return null;
            });
            try {
                assertTrue(stopPublished.await(5, TimeUnit.SECONDS));
                await().atMost(Duration.ofSeconds(3)).until(() -> worker.get() != null);
                ThreadStates.awaitBlockedOrDone(worker.get());
            } finally {
                releaseStop.countDown();
            }
            stopped.get(5, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(3))
                    .until(() -> !service.activeRuns.contains(ACCOUNT + ":" + executionId));
            assertEquals("Stopped", execution.getStatus());
        } finally {
            releaseStop.countDown();
            service.shutdown();
        }
    }

    @Test
    void abandonIncludesAnActionRegisteredWhileTheStopWaits() throws Exception {
        String pipeline = "abandon-during-action-registration";
        String executionId = "registering-execution";
        try (ExecutorService requests = Executors.newSingleThreadExecutor()) {
            createExternalActionPipeline(service, pipeline, """
                    {"name":"Approve","actionTypeId":{
                      "category":"Approval","owner":"AWS","provider":"Manual","version":"1"}}
                    """);
            CodePipelineExecution execution = waitingExecution(storage, pipeline, executionId, 1, "External");
            ActionExecution completed = new ActionExecution();
            completed.setStatus("Succeeded");
            execution.getActionExecutions().add(completed);
            ActionExecution registering = new ActionExecution();
            registering.setStatus("InProgress");
            Future<JsonNode> stopped;
            synchronized (execution) {
                stopped = stopWaitingForExecutionMonitor(requests, execution, true);
                // The worker registers actions under this monitor before the stop can traverse them.
                execution.getActionExecutions().add(registering);
            }
            assertEquals(executionId, stopped.get(5, TimeUnit.SECONDS).path("pipelineExecutionId").asString());
            assertEquals("Abandoned", registering.getStatus());
            assertEquals("Succeeded", completed.getStatus());
            assertEquals("Stopping", execution.getStatus());
            assertTrue(execution.isStopRequested());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void actionFailureWaitsForStopPublicationBeforeEndingTheExecution() throws Exception {
        String pipeline = "action-failure-during-stop";
        String executionId = "failing-execution";
        CountDownLatch actionEntered = new CountDownLatch(1);
        CountDownLatch releaseAction = new CountDownLatch(1);
        CountDownLatch stopChecked = new CountDownLatch(1);
        CountDownLatch releaseStop = new CountDownLatch(1);
        AtomicReference<Thread> actionThread = new AtomicReference<>();
        AtomicReference<Thread> stoppingThread = new AtomicReference<>();
        CodeBuildService codeBuild = mock(CodeBuildService.class);
        when(codeBuild.startBuild(anyString(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
                    actionThread.set(Thread.currentThread());
                    actionEntered.countDown();
                    assertTrue(releaseAction.await(5, TimeUnit.SECONDS));
                    throw new AwsException("ResourceNotFoundException", "Build project is missing", 400);
                });
        CapturingStorageFactory captured = new CapturingStorageFactory();
        CodePipelineService pipelineService = new CodePipelineService(captured, mapper, codeBuild,
                mock(CodeDeployService.class), mock(LambdaService.class), mock(S3Service.class),
                configWithPollInterval(500L));
        try (ExecutorService requests = Executors.newSingleThreadExecutor()) {
            createExternalActionPipeline(pipelineService, pipeline, """
                    {
                      "name": "BuildAction",
                      "actionTypeId": {
                        "category": "Build",
                        "owner": "AWS",
                        "provider": "CodeBuild",
                        "version": "1"
                      },
                      "configuration": {
                        "ProjectName": "missing-project"
                      }
                    }
                    """);
            CodePipelineExecution execution = spy(waitingExecution(captured, pipeline, executionId, 1, null));
            doAnswer(invocation -> {
                String status = (String) invocation.callRealMethod();
                if (Thread.currentThread() == stoppingThread.get()) {
                    stopChecked.countDown();
                    assertTrue(releaseStop.await(5, TimeUnit.SECONDS));
                }
                return status;
            }).when(execution).getStatus();
            captured.executionStore.putForAccount(ACCOUNT, REGION + ":" + pipeline + ":" + executionId, execution);
            pipelineService.resumePersistedExecutions();
            assertTrue(actionEntered.await(5, TimeUnit.SECONDS));
            Future<?> stopped = requests.submit(() -> {
                stoppingThread.set(Thread.currentThread());
                stopExecution(pipelineService, pipeline, executionId, false);
                return null;
            });
            try {
                assertTrue(stopChecked.await(5, TimeUnit.SECONDS));
                releaseAction.countDown();
                ThreadStates.awaitBlockedOrDone(actionThread.get());
                assertEquals(Thread.State.BLOCKED, actionThread.get().getState());
                assertEquals("InProgress", execution.getStatus());
                assertFalse(execution.isStopRequested());
            } finally {
                releaseStop.countDown();
            }
            stopped.get(5, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(5))
                    .until(() -> !pipelineService.activeRuns.contains(ACCOUNT + ":" + executionId));
            assertEquals("Failed", execution.getStatus());
            assertEquals("Failed", execution.getActionExecutions().getFirst().getStatus());
            assertTrue(execution.getStatusSummary().contains("Build project is missing"));
        } finally {
            releaseAction.countDown();
            releaseStop.countDown();
            pipelineService.shutdown();
        }
    }

    @Test
    void aStopThatLosesToTheRunsOwnEndingIsRefusedInsteadOfReplacingIt() throws Exception {
        // A run ends under its execution's monitor, Stopped in answer to the stop signal or Failed
        // or Succeeded on its own, and then leaves. A stop that raised its signal or checked the
        // status outside that monitor could write Stopping after the ending, where it stood for
        // good: no run was left to finish it.
        String pipeline = "stop-losing-to-the-run-ending";
        String executionId = "ending-execution";
        try (ExecutorService requests = Executors.newSingleThreadExecutor()) {
            createExternalActionPipeline(service, pipeline, """
                    {
                      "name": "Approve",
                      "actionTypeId": {
                        "category": "Approval",
                        "owner": "AWS",
                        "provider": "Manual",
                        "version": "1"
                      }
                    }
                    """);
            CodePipelineExecution execution = waitingExecution(storage, pipeline, executionId, 1, "External");
            Future<JsonNode> stopped;
            synchronized (execution) {
                stopped = stopWaitingForExecutionMonitor(requests, execution, true);
                assertFalse(execution.isStopRequested());
                assertEquals("InProgress", execution.getStatus());
                // The run ends here, as it does under this monitor.
                execution.setStatus("Succeeded");
            }
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> stopped.get(5, TimeUnit.SECONDS));
            AwsException cause = (AwsException) refused.getCause();
            assertEquals("PipelineExecutionNotStoppableException", cause.getErrorCode());
            assertEquals("Succeeded", execution.getStatus());
            assertFalse(execution.isStopRequested());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void rejectedApprovalCompletesBeforeAStopWaitingOnItsMonitor() throws Exception {
        String pipeline = "rejection-during-stop";
        CountDownLatch approvalChecked = new CountDownLatch(1);
        CountDownLatch releaseApproval = new CountDownLatch(1);
        AtomicReference<Thread> approvalThread = new AtomicReference<>();
        try (ExecutorService requests = Executors.newFixedThreadPool(2)) {
            CodePipelineExecution execution = createWaitingApprovalExecution(pipeline);
            ActionExecution approval = spy(approvalAction());
            doAnswer(invocation -> {
                String status = (String) invocation.callRealMethod();
                if (Thread.currentThread() == approvalThread.get()) {
                    approvalChecked.countDown();
                    assertTrue(releaseApproval.await(5, TimeUnit.SECONDS));
                }
                return status;
            }).when(approval).getStatus();
            execution.getActionExecutions().add(approval);
            Future<JsonNode> rejected = requests.submit(() -> {
                approvalThread.set(Thread.currentThread());
                return handle("PutApprovalResult", """
                        {
                          "pipelineName": "%s",
                          "stageName": "External",
                          "actionName": "Approve",
                          "token": "%s",
                          "result": {
                            "status": "Rejected",
                            "summary": "rejected by test"
                          }
                        }
                        """.formatted(pipeline, approval.getToken()));
            });
            Future<JsonNode> stopped;
            try {
                assertTrue(approvalChecked.await(5, TimeUnit.SECONDS));
                stopped = stopWaitingForExecutionMonitor(requests, execution, false);
                assertFalse(execution.isStopRequested(), "Stop must wait for the approval result to be written");
                assertEquals("InProgress", execution.getStatus());
            } finally {
                releaseApproval.countDown();
            }
            assertTrue(rejected.get(5, TimeUnit.SECONDS).path("approvedAt").isNumber());
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> stopped.get(5, TimeUnit.SECONDS));
            AwsException cause = (AwsException) refused.getCause();
            assertEquals("PipelineExecutionNotStoppableException", cause.getErrorCode());
            assertEquals("Failed", approval.getStatus());
            assertEquals("Failed", execution.getStatus());
            assertEquals("Failed", execution.getStageExecutionStatuses().get("External"));
            assertEquals("Action Approve failed: rejected by test", execution.getStatusSummary());
            assertFalse(execution.isStopRequested());
        } finally {
            releaseApproval.countDown();
            service.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queuedActionCannotRegisterAfterStopHasTraversedTheExecution(boolean abandon) throws Exception {
        String pipeline = "stop-before-action-admission";
        String executionId = "queued-execution";
        try (ExecutorService workers = Executors.newSingleThreadExecutor()) {
            JsonNode action = mapper.readTree("""
                    {"name":"Invoke","actionTypeId":{"category":"Invoke","owner":"AWS","provider":"Lambda","version":"1"},
                     "configuration":{"FunctionName":"function"}}
                    """);
            createExternalActionPipeline(service, pipeline, action.toString());
            CodePipelineExecution execution = waitingExecution(storage, pipeline, executionId, 1, "External");
            AtomicReference<Thread> worker = new AtomicReference<>();
            Future<?> queued;
            synchronized (execution) {
                queued = workers.submit(() -> {
                    worker.set(Thread.currentThread());
                    service.runAction(new CodePipelinePipeline(), execution, "External", action);
                });
                ThreadStates.awaitBlockedOrDone(worker, queued);
                assertFalse(queued.isDone());
                stopExecution(service, pipeline, executionId, abandon);
            }
            queued.get(5, TimeUnit.SECONDS);
            assertTrue(execution.getActionExecutions().isEmpty(), "No provider may be admitted after stop");
            assertEquals("Stopping", execution.getStatus());
            verify(lambdaService, never()).invoke(anyString(), anyString(), any(), any());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void listActionsIncludesAnActionRegisteredWhileTheRequestWaits() throws Exception {
        String pipeline = "list-during-action-registration";
        try {
            CodePipelineExecution execution = createWaitingApprovalExecution(pipeline);
            ActionExecution registering = approvalAction();
            JsonNode response = handleWhileRegisteringAction("ListActionExecutions", """
                    {"pipelineName":"%s"}
                    """.formatted(pipeline), execution, registering);

            JsonNode actions = response.path("actionExecutionDetails");
            assertEquals(1, actions.size());
            assertEquals(registering.getActionExecutionId(), actions.get(0).path("actionExecutionId").asString());
            assertEquals(execution.getPipelineExecutionId(), actions.get(0).path("pipelineExecutionId").asString());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void approvalAcceptsAnActionRegisteredWhileTheRequestWaits() throws Exception {
        String pipeline = "approve-during-action-registration";
        try {
            CodePipelineExecution execution = createWaitingApprovalExecution(pipeline);
            ActionExecution registering = approvalAction();
            JsonNode response = handleWhileRegisteringAction("PutApprovalResult", """
                    {
                        "pipelineName": "%s",
                        "stageName": "External",
                        "actionName": "Approve",
                        "token": "%s",
                        "result": {"status": "Approved", "summary": "accepted"}
                    }
                    """.formatted(pipeline, registering.getToken()), execution, registering);

            assertTrue(response.path("approvedAt").isNumber());
            assertEquals("Succeeded", registering.getStatus());
            assertEquals("accepted", registering.getSummary());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void stageStateIncludesAnActionRegisteredOnAnOlderExecution() throws Exception {
        String pipeline = "state-during-action-registration";
        try {
            CodePipelineExecution execution = createWaitingApprovalExecution(pipeline);
            waitingExecution(storage, pipeline, "newer-execution", 2, "External");
            JsonNode response = handleWhileRegisteringAction("GetPipelineState", """
                    {"name":"%s"}
                    """.formatted(pipeline), execution, approvalAction());

            JsonNode stage = response.path("stageStates").get(0);
            assertEquals("External", stage.path("stageName").asString());
            assertEquals(execution.getPipelineExecutionId(),
                    stage.path("latestExecution").path("pipelineExecutionId").asString());
            assertEquals("InProgress", stage.path("latestExecution").path("status").asString());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void stageSuccessFilterExcludesAnActionRegisteredWhileTheRequestWaits() throws Exception {
        String pipeline = "filter-during-action-registration";
        try {
            CodePipelineExecution execution = createWaitingApprovalExecution(pipeline);
            JsonNode response = handleWhileRegisteringAction("ListPipelineExecutions", """
                    {
                        "pipelineName": "%s",
                        "filter": {"succeededInStage": {"stageName": "External"}}
                    }
                    """.formatted(pipeline), execution, approvalAction());

            assertTrue(response.path("pipelineExecutionSummaries").isEmpty());
        } finally {
            service.shutdown();
        }
    }

    private Future<JsonNode> stopWaitingForExecutionMonitor(ExecutorService requests,
                                                            CodePipelineExecution execution,
                                                            boolean abandon) throws Exception {
        AtomicReference<Thread> stoppingThread = new AtomicReference<>();
        Future<JsonNode> stopped = requests.submit(() -> {
            stoppingThread.set(Thread.currentThread());
            return handle("StopPipelineExecution", """
                    {
                      "pipelineName": "%s",
                      "pipelineExecutionId": "%s",
                      "abandon": %s
                    }
                    """.formatted(execution.getPipelineName(), execution.getPipelineExecutionId(), abandon));
        });
        ThreadStates.awaitBlockedOrDone(stoppingThread, stopped);
        return stopped;
    }

    private CodePipelineExecution createWaitingApprovalExecution(String pipeline) throws Exception {
        createExternalActionPipeline(service, pipeline, """
                {"name":"Approve","actionTypeId":{
                    "category":"Approval","owner":"AWS","provider":"Manual","version":"1"}}
                """);
        return waitingExecution(storage, pipeline, "registering-execution", 1, "External");
    }

    private ActionExecution approvalAction() {
        ActionExecution action = new ActionExecution();
        action.setActionExecutionId("registering-action");
        action.setStageName("External");
        action.setActionName("Approve");
        action.setCategory("Approval");
        action.setOwner("AWS");
        action.setProvider("Manual");
        action.setStatus("InProgress");
        action.setStartTime(1.0);
        action.setToken("approval-token");
        return action;
    }

    private JsonNode handleWhileRegisteringAction(String operation, String body,
                                                  CodePipelineExecution execution,
                                                  ActionExecution registering) throws Exception {
        try (ExecutorService requests = Executors.newSingleThreadExecutor()) {
            AtomicReference<Thread> requestThread = new AtomicReference<>();
            Future<JsonNode> response;
            synchronized (execution) {
                response = requests.submit(() -> {
                    requestThread.set(Thread.currentThread());
                    return handle(operation, body);
                });
                ThreadStates.awaitBlockedOrDone(requestThread, response);
                // The worker finishes registering the action before the waiting reader acquires its monitor.
                execution.getActionExecutions().add(registering);
            }
            return response.get(5, TimeUnit.SECONDS);
        }
    }

    private CodePipelineService serviceWith(CodeBuildService codeBuildService,
                                            CodeDeployService codeDeployService) {
        return new CodePipelineService(
                new InMemoryStorageFactory(), mapper, codeBuildService, codeDeployService,
                mock(LambdaService.class), mock(S3Service.class), configWithPollInterval(500L));
    }

    private void createExternalActionPipeline(CodePipelineService pipelineService,
                                              String pipelineName, String actions) throws Exception {
        handle(pipelineService, "CreatePipeline", """
                {
                    "pipeline": {
                        "name": "%s",
                        "roleArn": "arn:aws:iam::000000000000:role/codepipeline-role",
                        "artifactStore": {"type": "S3", "location": "codepipeline-artifacts"},
                        "stages": [{
                            "name": "External",
                            "actions": [%s]
                        }, {
                            "name": "Complete",
                            "actions": [{
                                "name": "ManualApproval",
                                "actionTypeId": {
                                    "category": "Approval",
                                    "owner": "AWS",
                                    "provider": "Manual",
                                    "version": "1"
                                }
                            }]
                        }]
                    }
                }
                """.formatted(pipelineName, actions));
    }

    private String startExecution(CodePipelineService pipelineService, String pipelineName) throws Exception {
        return handle(pipelineService, "StartPipelineExecution", """
                {"name": "%s"}
                """.formatted(pipelineName)).path("pipelineExecutionId").asString();
    }

    private void stopExecution(CodePipelineService pipelineService, String pipelineName,
                               String executionId, boolean abandon) throws Exception {
        handle(pipelineService, "StopPipelineExecution", """
                {
                    "pipelineName": "%s",
                    "pipelineExecutionId": "%s",
                    "abandon": %s
                }
                """.formatted(pipelineName, executionId, abandon));
    }

    private JsonNode waitForExecutionStatus(CodePipelineService pipelineService, String pipelineName,
                                            String executionId, String expectedStatus) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        JsonNode execution;
        do {
            execution = handle(pipelineService, "GetPipelineExecution", """
                    {"pipelineName": "%s", "pipelineExecutionId": "%s"}
                    """.formatted(pipelineName, executionId)).path("pipelineExecution");
            if (expectedStatus.equals(execution.path("status").asString())) {
                return execution;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Pipeline did not reach " + expectedStatus
                + "; last status was " + execution.path("status").asString());
    }

    private JsonNode pipelineState(CodePipelineService pipelineService, String pipelineName) throws Exception {
        return handle(pipelineService, "GetPipelineState", """
                {"name": "%s"}
                """.formatted(pipelineName));
    }

    private JsonNode handle(CodePipelineService pipelineService, String action, String body) throws Exception {
        return pipelineService.handle(action, mapper.readTree(body), REGION, ACCOUNT);
    }

    private Build build(String status, boolean complete) {
        Build build = new Build();
        build.setId("build-1");
        build.setBuildStatus(status);
        build.setBuildComplete(complete);
        return build;
    }

    private Deployment deployment(String status) {
        Deployment deployment = new Deployment();
        deployment.setDeploymentId("deployment-1");
        deployment.setStatus(status);
        return deployment;
    }

    private static final class InMemoryStorageFactory extends StorageFactory {
        private InMemoryStorageFactory() {
            super(null, null);
        }

        @Override
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            return AccountAwareStorageBackend.inMemory(ACCOUNT);
        }
    }

    private static final class CapturingStorageFactory extends StorageFactory {
        private AccountAwareStorageBackend<CodePipelinePipeline> pipelineStore;
        private AccountAwareStorageBackend<CodePipelineExecution> executionStore;
        private Double fixedExecutionStartTime;

        private CapturingStorageFactory() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                         TypeReference<Map<String, V>> typeReference) {
            AccountAwareStorageBackend<V> store = AccountAwareStorageBackend.inMemory(ACCOUNT);
            if ("codepipeline-pipelines.json".equals(fileName)) {
                pipelineStore = (AccountAwareStorageBackend<CodePipelinePipeline>) (AccountAwareStorageBackend<?>) store;
            } else if ("codepipeline-executions.json".equals(fileName)) {
                if (fixedExecutionStartTime != null) {
                    store = spy(store);
                    doAnswer(invocation -> {
                        CodePipelineExecution execution = invocation.getArgument(2);
                        execution.setStartTime(fixedExecutionStartTime);
                        return invocation.callRealMethod();
                    }).when(store).putForAccount(anyString(), anyString(), any());
                }
                executionStore = (AccountAwareStorageBackend<CodePipelineExecution>) (AccountAwareStorageBackend<?>) store;
            }
            return store;
        }

        private AccountAwareStorageBackend<CodePipelinePipeline> pipelineStore() {
            return pipelineStore;
        }
    }
}

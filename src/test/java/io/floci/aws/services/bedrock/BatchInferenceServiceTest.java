package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.bedrock.BatchInferenceStorage.InputFile;
import io.floci.aws.services.bedrock.model.ModelInvocationJob;
import io.floci.aws.services.bedrockruntime.BatchModelInvoker;
import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The worker of a batch inference job against what can happen to the job meanwhile, each at a chosen moment. */
class BatchInferenceServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
    private final AccountAwareStorageBackend<ModelInvocationJob> backend = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final ModelInvocationJobStore jobs = new ModelInvocationJobStore(backend, regionResolver);
    private final BatchInferenceStorage storage = mock(BatchInferenceStorage.class);
    private final BatchModelInvoker models = mock(BatchModelInvoker.class);
    private final Map<String, String> written = new LinkedHashMap<>();
    private final List<Runnable> held = new ArrayList<>();
    private Instant now = Instant.parse("2026-12-28T10:00:00Z");
    private BatchInferenceService service;

    @BeforeEach
    void setUp() {
        service = service();
        when(storage.read(any())).thenReturn(List.of(input("in.jsonl", "a", "b", "c")));
        when(models.invokeModel(anyString(), any(), anyString())).thenAnswer(call -> answer());
        doAnswer(this::write).when(storage).write(any(), anyString(), any(), anyString());
    }

    @Test
    void aJobRunsEachRecordAndWritesItsOutputThenItsManifest() throws Exception {
        String arn = start();
        assertEquals("Submitted", status(arn));

        runWorker();

        ModelInvocationJob job = service.get(arn, REGION);
        assertEquals("Completed", job.getStatus());
        assertEquals(List.of(3L, 3L, 3L, 0L), counts(job));
        assertNotNull(job.getEndTime());
        assertNull(job.getMessage());
        assertEquals(List.of("in.jsonl.out", "manifest.json.out"), List.copyOf(written.keySet()));
        assertEquals(3, written.get("in.jsonl.out").lines().count());
        assertEquals(MAPPER.readTree("""
                {"totalRecordCount":3,"processedRecordCount":3,"successRecordCount":3,"errorRecordCount":0,
                 "inputTokenCount":6,"outputTokenCount":9}"""), MAPPER.readTree(written.get("manifest.json.out")));
    }

    @Test
    void aRecordTheModelRefusesIsAnErrorLineAndTheJobStillCompletes() throws Exception {
        when(models.invokeModel(anyString(), any(), anyString()))
                .thenAnswer(call -> answer())
                .thenThrow(new AwsException("ThrottlingException", "Too many requests", 429))
                .thenThrow(new IllegalStateException("broken"));
        String arn = start();
        runWorker();

        ModelInvocationJob job = service.get(arn, REGION);
        assertEquals("Completed", job.getStatus());
        assertEquals(List.of(3L, 3L, 1L, 2L), counts(job));
        List<JsonNode> lines = written.get("in.jsonl.out").lines().map(MAPPER::readTree).toList();
        assertTrue(lines.get(0).has("modelOutput"));
        assertEquals(MAPPER.readTree("""
                {"recordId":"b","modelInput":{"id":"b"},
                 "error":{"errorCode":429,"errorMessage":"Too many requests"}}"""), lines.get(1));
        assertEquals(500, lines.get(2).path("error").path("errorCode").asInt());
    }

    @Test
    void aJobStoppedBeforeItsWorkerStartsReadsAndWritesNothing() {
        String arn = start();
        service.stop(arn, REGION);
        assertEquals("Stopping", status(arn));

        runWorker();

        assertEquals("Stopped", status(arn));
        assertEquals(Map.of(), written);
        verify(storage, never()).read(any());
    }

    @Test
    void aJobStoppedWhileARecordRunsRunsNoOtherAndWritesNoOutput() {
        String arn = start();
        when(models.invokeModel(anyString(), any(), anyString())).thenAnswer(call -> {
            service.stop(arn, REGION);
            assertEquals("Stopping", status(arn));
            // Stopping it again changes nothing.
            service.stop(arn, REGION);
            return answer();
        });

        runWorker();

        ModelInvocationJob job = service.get(arn, REGION);
        assertEquals("Stopped", job.getStatus());
        assertEquals(List.of(3L, 1L, 1L, 0L), counts(job));
        assertNotNull(job.getEndTime());
        assertEquals(Map.of(), written);
    }

    @Test
    void aJobStoppedDuringItsLastRecordWritesNoOutput() {
        when(storage.read(any())).thenReturn(List.of(input("in.jsonl", "only")));
        String arn = start();
        when(models.invokeModel(anyString(), any(), anyString())).thenAnswer(call -> {
            service.stop(arn, REGION);
            return answer();
        });
        runWorker();

        assertEquals("Stopped", status(arn));
        assertEquals(Map.of(), written);
    }

    @Test
    void aJobStoppedWhileItFailsEndsStopped() {
        String arn = start();
        when(storage.read(any())).thenAnswer(call -> {
            service.stop(arn, REGION);
            throw new BatchInferenceFailure("no bucket");
        });
        runWorker();

        assertEquals("Stopped", status(arn));
        assertNull(service.get(arn, REGION).getMessage());
    }

    @Test
    void aStopWhileTheOutputIsWrittenIsRefusedAndTheJobCompletes() {
        String arn = start();
        List<String> refusals = new ArrayList<>();
        doAnswer(call -> {
            refusals.add(assertThrows(AwsException.class, () -> service.stop(arn, REGION)).getErrorCode());
            return write(call);
        }).when(storage).write(any(), anyString(), any(), anyString());
        runWorker();

        assertEquals(List.of("ConflictException", "ConflictException"), refusals);
        assertEquals("Completed", status(arn));
        assertEquals(2, written.size());
        assertEquals("ConflictException",
                assertThrows(AwsException.class, () -> service.stop(arn, REGION)).getErrorCode());
        assertEquals("Completed", status(arn));
    }

    @Test
    void aJobThatTimesOutWritesTheRecordsItProcessedAndEndsPartiallyCompleted() throws Exception {
        String arn = start();
        when(models.invokeModel(anyString(), any(), anyString())).thenAnswer(call -> {
            now = now.plus(Duration.ofHours(13));
            return answer();
        });
        runWorker();

        ModelInvocationJob job = service.get(arn, REGION);
        assertEquals("PartiallyCompleted", job.getStatus());
        assertEquals(List.of(3L, 2L, 2L, 0L), counts(job));
        assertEquals(2, written.get("in.jsonl.out").lines().count());
        assertEquals(2, MAPPER.readTree(written.get("manifest.json.out")).path("processedRecordCount").asInt());
    }

    @Test
    void aFailureNamesItsReason() {
        doThrow(new BatchInferenceFailure("not permitted")).when(storage).validate(any());
        String arn = start();
        runWorker();

        assertEquals("Failed", status(arn));
        assertEquals("not permitted", service.get(arn, REGION).getMessage());
        assertEquals(Map.of(), written);
    }

    @Test
    void anUnexpectedErrorEndsTheJobFailed() {
        when(storage.read(any())).thenThrow(new IllegalStateException("x".repeat(5000)));
        String arn = start();
        runWorker();

        assertEquals("Failed", status(arn));
        assertEquals(2048, service.get(arn, REGION).getMessage().length());
    }

    @Test
    void aMalformedRecordFailsTheJobBeforeAnyIsRun() {
        for (String line : List.of("{", "[]", "{\"recordId\":\"x\"}", "{\"modelInput\":\"text\"}",
                "{\"recordId\":1,\"modelInput\":{}}", "{\"modelInput\":{}} {\"modelInput\":{}}")) {
            when(storage.read(any())).thenReturn(List.of(new InputFile("in.jsonl",
                    ("{\"modelInput\":{}}\n\n" + line).getBytes(StandardCharsets.UTF_8))));
            String arn = start();
            runWorker();

            assertEquals("Failed", status(arn), line);
            assertTrue(service.get(arn, REGION).getMessage().startsWith("Line 3 of in.jsonl"), line);
        }
        verifyNoInteractions(models);
    }

    @Test
    void aResetLeavesAWorkerItOvertakesNothingToStoreOrWrite() {
        String arn = start();
        when(models.invokeModel(anyString(), any(), anyString())).thenAnswer(call -> {
            // The fence waits for the worker's thread, which this is, so the reset runs beside it.
            Thread reset = Thread.ofVirtual().start(service::beforeReset);
            ThreadStates.awaitState(reset, Set.of(Thread.State.TIMED_WAITING), Duration.ofSeconds(10), "the reset");
            backend.clear();
            return answer();
        });
        runWorker();
        service.afterReset();

        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.get(arn, REGION)).getErrorCode());
        assertEquals(Map.of(), written);
    }

    @Test
    void aResetWhileTheOutputIsWrittenLeavesTheRestUnwritten() {
        start();
        doAnswer(call -> {
            Thread reset = Thread.ofVirtual().start(service::beforeReset);
            ThreadStates.awaitState(reset, Set.of(Thread.State.TIMED_WAITING), Duration.ofSeconds(10), "the reset");
            return write(call);
        }).when(storage).write(any(), anyString(), any(), anyString());
        runWorker();
        service.afterReset();

        assertEquals(List.of("in.jsonl.out"), List.copyOf(written.keySet()));
    }

    @Test
    void jobsOfOneMillisecondAreListedInTheOrderTheyWereSubmitted() {
        List<String> arns = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            arns.add(start());
            now = now.plusNanos(1_000);
        }

        assertEquals(arns, list("Ascending"));
        assertEquals(arns.reversed(), list("Descending"));
    }

    @Test
    void anAccountPurgeEndsTheAccountsWorkersAndNoOther() {
        String arn = start();
        service.purgeAccount("111122223333");
        runWorker();
        assertEquals("Completed", status(arn));

        written.clear();
        String purged = start();
        when(models.invokeModel(anyString(), any(), anyString())).thenAnswer(call -> {
            service.purgeAccount(ACCOUNT);
            backend.clear();
            return answer();
        });
        runWorker();
        assertThrows(AwsException.class, () -> service.get(purged, REGION));
        assertEquals(Map.of(), written);
    }

    @Test
    void aRestartEndsTheJobsItInterrupted() {
        String running = start();
        String stopping = start();
        service.stop(stopping, REGION);
        String completed = start();
        held.removeLast().run();

        service().failInterruptedJobs();

        assertEquals("Failed", status(running));
        assertEquals("The emulator restarted before the job finished.", service.get(running, REGION).getMessage());
        assertEquals("Stopped", status(stopping));
        assertEquals("Completed", status(completed));
    }

    @Test
    void tagsGivenWhileAJobRunsOutliveItsStatusChanges() {
        String arn = start();
        when(models.invokeModel(anyString(), any(), anyString())).thenAnswer(call -> {
            jobs.tag(arn, Map.of("k", "v"), REGION);
            return answer();
        });
        runWorker();

        assertEquals("Completed", status(arn));
        assertEquals(Map.of("k", "v"), jobs.tags(arn, REGION));
    }

    private BatchInferenceService service() {
        BatchInferenceService created = new BatchInferenceService(jobs, storage, models, regionResolver, MAPPER,
                ((InstantSource) () -> now).withZone(ZoneOffset.UTC));
        created.useWorkers(held::add);
        return created;
    }

    private String start() {
        return service.create(MAPPER.readTree("""
                {"jobName":"job","roleArn":"arn:aws:iam::000000000000:role/batch",
                 "modelId":"anthropic.claude-3-haiku-20240307-v1:0",
                 "inputDataConfig":{"s3InputDataConfig":{"s3Uri":"s3://in-bucket/in.jsonl"}},
                 "outputDataConfig":{"s3OutputDataConfig":{"s3Uri":"s3://out-bucket/out/"}}}"""), REGION);
    }

    private void runWorker() {
        held.removeLast().run();
    }

    private List<String> list(String sortOrder) {
        return service.list(new BatchInferenceService.Listing(null, null, null, null, null, null, null, sortOrder),
                REGION).items().stream().map(ModelInvocationJob::getJobArn).toList();
    }

    private String status(String arn) {
        return service.get(arn, REGION).getStatus();
    }

    private static List<Long> counts(ModelInvocationJob job) {
        return List.of(job.getTotalRecordCount(), job.getProcessedRecordCount(), job.getSuccessRecordCount(),
                job.getErrorRecordCount());
    }

    private static InputFile input(String name, String... ids) {
        StringBuilder lines = new StringBuilder();
        for (String id : ids) {
            lines.append("{\"recordId\":\"%s\",\"modelInput\":{\"id\":\"%s\"}}\n".formatted(id, id));
        }
        return new InputFile(name, lines.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static BatchModelInvoker.Answer answer() {
        return new BatchModelInvoker.Answer(MAPPER.createObjectNode().put("text", "hi"), 2, 3);
    }

    private Object write(InvocationOnMock call) {
        written.put(call.getArgument(1), new String((byte[]) call.getArgument(2), StandardCharsets.UTF_8));
        return null;
    }
}

package io.floci.aws.services.datasync;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.datasync.DataSyncS3Transfer.PhaseOutcome;
import io.floci.aws.services.datasync.model.DataSyncLocationType;
import io.floci.aws.services.datasync.model.DataSyncTaskExecution;
import io.floci.aws.services.datasync.model.DataSyncTransferCounters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The life of a task execution, with a transfer that waits until a test lets it go on. */
class DataSyncTaskExecutionsTest {

    private static final String REGION = "us-east-1";
    private static final String COMPLETED = "Sync task cannot be cancelled in its current status: COMPLETED.";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final DataSyncS3Transfer transfer = Mockito.mock(DataSyncS3Transfer.class);
    private final Semaphore transferring = new Semaphore(0);
    private final Semaphore goOn = new Semaphore(0);
    private DataSyncService dataSync;
    private DataSyncTaskExecutions executions;
    private String taskArn;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory("000000000000"));
        dataSync = new DataSyncService(storageFactory, new RegionResolver(REGION, "000000000000"), mapper);
        executions = new DataSyncTaskExecutions(dataSync, transfer);
        when(transfer.prepare(any(), any())).thenAnswer(invocation -> new PhaseOutcome(invocation.getArgument(1), true));
        when(transfer.transfer(any(), any(), any(), any())).thenAnswer(invocation -> {
            DataSyncTransferCounters counters = invocation.getArgument(1);
            BooleanSupplier cancelled = invocation.getArgument(2);
            transferring.release();
            goOn.acquire();
            return new PhaseOutcome(counters.transferred(cancelled.getAsBoolean() ? 0 : 1, 10, 0, 0), true);
        });
        when(transfer.verify(any(), any(), any())).thenAnswer(invocation -> new PhaseOutcome(invocation.getArgument(1), true));
        taskArn = createTask("{}");
    }

    @AfterEach
    void stopWorkers() {
        executions.shutdown();
    }

    private String createTask(String options) {
        return dataSync.createTask(json("""
                {"SourceLocationArn": "%s", "DestinationLocationArn": "%s", "Options": %s}
                """.formatted(location("source"), location("destination"), options)), REGION).getTaskArn();
    }

    private String location(String bucket) {
        return dataSync.createLocation(DataSyncLocationType.S3, json("""
                {"S3BucketArn": "arn:aws:s3:::%s",
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """.formatted(bucket)), REGION).getLocationArn();
    }

    private JsonNode json(String body) {
        return mapper.readTree(body);
    }

    private String start() {
        return start("{}");
    }

    private String start(String options) {
        return executions.start(json("""
                {"TaskArn": "%s", "OverrideOptions": %s}
                """.formatted(taskArn, options))).getTaskExecutionArn();
    }

    private String status(String executionArn) {
        return executions.describe(executionArn, DataSyncTaskExecution::getStatus);
    }

    private String errorCode(String executionArn) {
        return executions.describe(executionArn, DataSyncTaskExecution::getErrorCode);
    }

    private void awaitStatus(String executionArn, String status) {
        await().until(() -> status.equals(status(executionArn)));
    }

    private String refusal(Runnable call) {
        AwsException refusal = assertThrows(AwsException.class, call::run);
        assertEquals("InvalidRequestException", refusal.getErrorCode());
        return refusal.getMessage();
    }

    @Test
    void secondExecutionWaitsForTheFirstAndThenRuns() {
        String first = start();
        transferring.acquireUninterruptibly();
        String second = start();

        assertEquals("TRANSFERRING", status(first));
        assertEquals("QUEUED", status(second));
        assertEquals("QUEUED", executions.taskStatus(dataSync.getTask(taskArn)));
        assertEquals(second, executions.currentExecutionArn(taskArn).orElseThrow());

        goOn.release();
        transferring.acquireUninterruptibly();
        assertEquals("SUCCESS", status(first));
        assertEquals("RUNNING", executions.taskStatus(dataSync.getTask(taskArn)));

        goOn.release();
        awaitStatus(second, "SUCCESS");
        assertEquals("AVAILABLE", executions.taskStatus(dataSync.getTask(taskArn)));
        verify(transfer, times(2)).transfer(any(), any(), any(), any());
    }

    @Test
    void executionIsRefusedWhileAnotherRunsWithQueueingDisabled() {
        start();
        transferring.acquireUninterruptibly();

        assertTrue(refusal(() -> start("{\"TaskQueueing\": \"DISABLED\"}")).contains("TaskQueueing is DISABLED"));
    }

    @Test
    void cancellingAQueuedExecutionEndsItWithNoPhaseRun() {
        String first = start();
        transferring.acquireUninterruptibly();
        String second = start();

        executions.cancel(second);

        assertEquals("ERROR", status(second));
        assertEquals("SyncCancelled", errorCode(second));
        assertEquals("PENDING", executions.describe(second, execution -> execution.getPrepare().status()));
        goOn.release();
        awaitStatus(first, "SUCCESS");
        verify(transfer, times(1)).prepare(any(), any());
        assertEquals(COMPLETED, refusal(() -> executions.cancel(first)));
        assertEquals(COMPLETED, refusal(() -> executions.cancel(second)));
    }

    @Test
    void cancellingARunningExecutionInterruptsIt() {
        String execution = start();
        transferring.acquireUninterruptibly();

        executions.cancel(execution);
        assertEquals("CANCELLING", status(execution));
        goOn.release();

        awaitStatus(execution, "ERROR");
        assertEquals("InvalidOpOnCancelledTask", errorCode(execution));
        assertEquals(0, executions.describe(execution, DataSyncTaskExecution::getCounters).filesTransferred());
        verify(transfer, never()).verify(any(), any(), any());
    }

    @Test
    void updateChangesOnlyTheBandwidthOfAnUnfinishedExecution() {
        String first = start();
        transferring.acquireUninterruptibly();
        String second = start();

        executions.update(second, json("{\"BytesPerSecond\": 4096, \"VerifyMode\": \"NONE\"}"));

        JsonNode options = executions.describe(second, DataSyncTaskExecution::getOptions);
        assertEquals(4096, options.path("BytesPerSecond").asLong());
        assertEquals("POINT_IN_TIME_CONSISTENT", options.path("VerifyMode").asString());
        assertEquals(-1, dataSync.getTask(taskArn).getOptions().path("BytesPerSecond").asLong());
        goOn.release(2);
        awaitStatus(first, "SUCCESS");
        assertEquals("Invalid parameter: When dynamically updating syncOptions, one cannot specify a task that's "
                + "already completed.", refusal(() -> executions.update(first, json("{\"BytesPerSecond\": 1}"))));
    }

    @Test
    void bandwidthThatIsNoWholeNumberFromMinusOneIsRefused() {
        String execution = start();
        transferring.acquireUninterruptibly();

        for (String value : List.of("\"fast\"", "-2", "1.5", "{}")) {
            assertTrue(refusal(() -> executions.update(execution, json("{\"BytesPerSecond\": " + value + "}")))
                    .contains("BytesPerSecond"), value);
        }
        assertEquals(-1, executions.describe(execution, DataSyncTaskExecution::getOptions)
                .path("BytesPerSecond").asLong());
        assertTrue(refusal(() -> createTask("{\"BytesPerSecond\": \"fast\"}")).contains("BytesPerSecond"));
    }

    @Test
    void listTokenOutlivesTheExecutionItEndedOn() {
        goOn.release(3);
        String first = start();
        awaitStatus(first, "SUCCESS");
        String firstTask = taskArn;
        taskArn = createTask("{}");
        String second = start();
        awaitStatus(second, "SUCCESS");
        DataSyncService.Page<DataSyncTaskExecution> page = executions.list(null, null, 1);
        assertEquals(first, page.items().getFirst().getTaskExecutionArn());

        executions.deleteTask(firstTask);

        assertEquals(second, executions.list(null, page.nextToken(), 1).items().getFirst().getTaskExecutionArn());
        assertEquals("NextToken is not valid.", refusal(() -> executions.list(null, "other", 1)));
    }

    @Test
    void deletingATaskStopsItsRunningExecution() {
        String execution = start();
        transferring.acquireUninterruptibly();

        executions.deleteTask(taskArn);
        goOn.release();

        assertEquals("Task execution " + execution.substring(execution.lastIndexOf('/') + 1) + " is not found.",
                refusal(() -> status(execution)));
        verify(transfer, never()).verify(any(), any(), any());
    }

    @Test
    void unexpectedFailureEndsTheExecutionAndTheNextOneRuns() {
        when(transfer.prepare(any(), any())).thenThrow(new IllegalStateException("disk full"))
                .thenAnswer(invocation -> new PhaseOutcome(invocation.getArgument(1), true));
        String first = start();
        awaitStatus(first, "ERROR");
        assertEquals("InternalError", errorCode(first));

        String second = start();
        goOn.release();
        awaitStatus(second, "SUCCESS");
    }

    @Test
    void restartRunsUnfinishedExecutionsAgainAndEndsACancelledOne() {
        String first = start();
        transferring.acquireUninterruptibly();
        String second = start();
        executions.shutdown();
        String cancelled = stored("CANCELLING");
        dataSync.executions().get(first).orElseThrow().setErrorCode("CompleteWithErrorNoLogsWithNoVerificationError");

        DataSyncTaskExecutions restarted = new DataSyncTaskExecutions(dataSync, transfer);
        try {
            restarted.resumeUnfinished();
            goOn.release(2);

            awaitStatus(first, "SUCCESS");
            awaitStatus(second, "SUCCESS");
            assertEquals("ERROR", status(cancelled));
        } finally {
            restarted.shutdown();
        }
    }

    /** An execution of another task as an earlier emulator left it. */
    private String stored(String status) {
        String otherTask = createTask("{}");
        DataSyncTaskExecution execution = new DataSyncTaskExecution();
        execution.setTaskArn(otherTask);
        execution.setTaskExecutionArn(otherTask + "/execution/exec-0123456789abcdef0");
        execution.setSequence(99);
        execution.setStatus(status);
        dataSync.executions().put(execution.getTaskExecutionArn(), execution);
        return execution.getTaskExecutionArn();
    }

    @Test
    void storedExecutionReadsBackAsItWas() {
        String execution = start();
        goOn.release();
        awaitStatus(execution, "SUCCESS");
        DataSyncTaskExecution stored = dataSync.executions().get(execution).orElseThrow();

        DataSyncTaskExecution read = mapper.readValue(mapper.writeValueAsString(stored), DataSyncTaskExecution.class);

        assertEquals(mapper.writeValueAsString(stored), mapper.writeValueAsString(read));
        assertEquals(stored.getCounters(), read.getCounters());
        assertNotNull(read.getEndTime());
        assertNull(read.getErrorCode());
    }

    @Test
    void executionHasTagsOfItsOwn() {
        String execution = executions.start(json("""
                {"TaskArn": "%s", "Tags": [{"Key": "run", "Value": "nightly"}]}
                """.formatted(taskArn))).getTaskExecutionArn();

        assertEquals("nightly", dataSync.listTagsForResource(execution).get("run"));
        assertEquals("nightly", dataSync.storedTags(execution).get("run"));
        dataSync.untagResource(execution, List.of("run"));
        assertTrue(dataSync.listTagsForResource(execution).isEmpty());
        assertTrue(dataSync.listTagsForResource(taskArn).isEmpty());
    }

    @Test
    void optionsThatContradictEachOtherAreRefused() {
        assertEquals("Invalid SyncOption value. Option: TransferMode,OverwriteMode, Value: ALL,NEVER.",
                refusal(() -> createTask("{\"TransferMode\": \"ALL\", \"OverwriteMode\": \"NEVER\"}")));
        assertEquals("Invalid SyncOption value. Option: TransferMode,PreserveDeletedFiles, Value: ALL,REMOVE.",
                refusal(() -> start("{\"TransferMode\": \"ALL\", \"PreserveDeletedFiles\": \"REMOVE\"}")));
        assertEquals("Invalid SyncOption value. Option: Atime,Mtime, Value: BEST_EFFORT,NONE.",
                refusal(() -> start("{\"Mtime\": \"NONE\"}")));
    }

    @Test
    void manifestAndTaskReportAreRefused() {
        for (String member : List.of("ManifestConfig", "TaskReportConfig")) {
            assertTrue(refusal(() -> executions.start(json("""
                    {"TaskArn": "%s", "%s": {"Action": "TRANSFER"}}
                    """.formatted(taskArn, member)))).contains(member));
        }
    }
}

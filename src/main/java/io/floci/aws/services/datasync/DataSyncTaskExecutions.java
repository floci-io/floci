package io.floci.aws.services.datasync;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.datasync.DataSyncS3Transfer.Bucket;
import io.floci.aws.services.datasync.DataSyncS3Transfer.Job;
import io.floci.aws.services.datasync.DataSyncS3Transfer.PhaseOutcome;
import io.floci.aws.services.datasync.DataSyncS3Transfer.UnreachableBucketException;
import io.floci.aws.services.datasync.model.DataSyncLocation;
import io.floci.aws.services.datasync.model.DataSyncLocationType;
import io.floci.aws.services.datasync.model.DataSyncPhase;
import io.floci.aws.services.datasync.model.DataSyncTask;
import io.floci.aws.services.datasync.model.DataSyncTaskExecution;
import io.floci.aws.services.datasync.model.DataSyncTransferCounters;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Runs the executions of tasks between two S3 buckets, one at a time for each task and in the order they were started.
 *
 * <p>An execution changes only under {@link DataSyncService#lock()}, which the tag calls take too. The transfer itself
 * runs outside it, and stops at the next object once its execution is cancelled or deleted.
 */
@ApplicationScoped
public class DataSyncTaskExecutions {

    private static final Logger LOG = Logger.getLogger(DataSyncTaskExecutions.class);

    static final String TASK_STATUS_QUEUED = DataSyncTaskExecution.STATUS_QUEUED;
    static final String TASK_STATUS_RUNNING = "RUNNING";

    private static final String VERIFICATION_ERROR_CODE = "CompleteWithErrorNoLogsWithVerificationError";
    private static final String VERIFICATION_ERROR_DETAIL = "Transfer and verification completed. Verification "
            + "detected mismatches. To see a list of files with mismatches in CloudWatch logs, provide a log group "
            + "when creating or editing a task.";
    private static final String TRANSFER_ERROR_CODE = "CompleteWithErrorNoLogsWithNoVerificationError";
    private static final String TRANSFER_ERROR_DETAIL = "Transfer and verification completed. There were some errors "
            + "in your task execution. To see a list of affected files in CloudWatch logs, provide a log group when "
            + "creating or editing a task.";

    private static final Comparator<DataSyncTaskExecution> BY_START =
            Comparator.comparingLong(DataSyncTaskExecution::getSequence);

    private final DataSyncService dataSync;
    private final DataSyncS3Transfer transfer;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    /** The tasks a worker runs the executions of, so that a task never has two. */
    private final Set<String> tasksWithAWorker = new HashSet<>();

    @Inject
    public DataSyncTaskExecutions(DataSyncService dataSync, DataSyncS3Transfer transfer) {
        this.dataSync = dataSync;
        this.transfer = transfer;
    }

    /** Runs again what a stopped emulator left unfinished: each phase works from what the buckets hold when it runs. */
    @PostConstruct
    void resumeUnfinished() {
        synchronized (dataSync.lock()) {
            Set<String> taskArns = new HashSet<>();
            for (DataSyncTaskExecution execution : dataSync.executions().scanAllAccounts()) {
                if (execution.isFinished()) {
                    continue;
                }
                if (DataSyncTaskExecution.STATUS_CANCELLING.equals(execution.getStatus())) {
                    finishInterrupted(execution);
                } else {
                    startOver(execution);
                    taskArns.add(execution.getTaskArn());
                }
                dataSync.executions().putForAccount(AwsArnUtils.parse(execution.getTaskArn()).accountId(),
                        execution.getTaskExecutionArn(), execution);
            }
            taskArns.forEach(this::submit);
        }
    }

    private static void startOver(DataSyncTaskExecution execution) {
        execution.setStatus(DataSyncTaskExecution.STATUS_QUEUED);
        execution.setPrepare(DataSyncPhase.PENDING);
        execution.setTransfer(DataSyncPhase.PENDING);
        execution.setVerify(DataSyncPhase.PENDING);
        execution.setCounters(DataSyncTransferCounters.NONE);
        execution.setErrorCode(null);
        execution.setErrorDetail(null);
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }

    // ---- Operations ----

    public DataSyncTaskExecution start(JsonNode request) {
        synchronized (dataSync.lock()) {
            DataSyncTask task = dataSync.getTask(JsonNodes.asText(request.path("TaskArn"), null));
            requireS3Bucket(task.getSourceLocationArn());
            requireS3Bucket(task.getDestinationLocationArn());
            requireAbsent("ManifestConfig", request, task.getManifestConfig());
            requireAbsent("TaskReportConfig", request, task.getTaskReportConfig());

            DataSyncTaskExecution execution = new DataSyncTaskExecution();
            execution.setOptions(appliedOptions(dataSync.overriddenOptions(task, request.get("OverrideOptions"))));
            List<DataSyncTaskExecution> earlier = ofTask(task.getTaskArn());
            boolean busy = earlier.stream().anyMatch(other -> !other.isFinished());
            if (busy && "DISABLED".equals(JsonNodes.asText(execution.getOptions().path("TaskQueueing"), ""))) {
                throw invalidRequest("Task " + task.getTaskArn() + " already has a task execution in progress and "
                        + "TaskQueueing is DISABLED.");
            }
            execution.setTaskArn(task.getTaskArn());
            execution.setTaskExecutionArn(task.getTaskArn() + "/execution/exec-" + DataSyncService.randomResourceId());
            execution.setTaskMode(DataSyncService.taskModeOf(task));
            execution.setIncludes(filterOf(request.get("Includes"), task.getIncludes()));
            execution.setExcludes(filterOf(request.get("Excludes"), task.getExcludes()));
            execution.setTags(DataSyncService.tagsOf(request.path("Tags")));
            execution.setStartTime(Instant.now());
            execution.setSequence(nextSequence(execution.getStartTime()));
            execution.setStatus(DataSyncTaskExecution.STATUS_QUEUED);
            if (!busy) {
                launch(execution);
            }
            put(execution);
            if (!busy) {
                submit(task.getTaskArn());
            }
            LOG.infov("Started DataSync task execution: {0}", execution.getTaskExecutionArn());
            return execution;
        }
    }

    /** A number above every earlier execution's, those deleted since included: a list token names one. */
    private long nextSequence(Instant startTime) {
        long latest = dataSync.executions().scan(arn -> true).stream()
                .mapToLong(DataSyncTaskExecution::getSequence).max().orElse(0);
        return Math.max(latest + 1, startTime.toEpochMilli());
    }

    /** What {@code view} makes of the execution, read while nothing changes it. */
    public <T> T describe(String executionArn, Function<DataSyncTaskExecution, T> view) {
        synchronized (dataSync.lock()) {
            return view.apply(get(executionArn));
        }
    }

    public void cancel(String executionArn) {
        synchronized (dataSync.lock()) {
            DataSyncTaskExecution execution = get(executionArn);
            if (execution.isFinished()) {
                throw invalidRequest("Sync task cannot be cancelled in its current status: COMPLETED.");
            }
            if (DataSyncTaskExecution.STATUS_QUEUED.equals(execution.getStatus())) {
                finish(execution, "SyncCancelled", "This task execution was cancelled");
            } else {
                execution.setStatus(DataSyncTaskExecution.STATUS_CANCELLING);
            }
            put(execution);
        }
    }

    /** Changes {@code BytesPerSecond}, the one option a started execution takes. */
    public void update(String executionArn, JsonNode options) {
        synchronized (dataSync.lock()) {
            DataSyncTaskExecution execution = get(executionArn);
            if (options == null || !options.isObject()) {
                throw invalidRequest("Options is required for UpdateTaskExecution.");
            }
            if (execution.isFinished()) {
                throw invalidRequest("Invalid parameter: When dynamically updating syncOptions, one cannot specify a "
                        + "task that's already completed.");
            }
            if (options.hasNonNull("BytesPerSecond")) {
                DataSyncService.requireBytesPerSecond(options.get("BytesPerSecond"));
                ObjectNode changed = (ObjectNode) execution.getOptions().deepCopy();
                changed.set("BytesPerSecond", options.get("BytesPerSecond").deepCopy());
                execution.setOptions(changed);
                put(execution);
            }
        }
    }

    /**
     * The executions of a task, or of every task when {@code taskArn} is null, in the order they were started. A full
     * page carries a token even when nothing follows it. The token is the last entry's place in that order, so it stays
     * good when that execution is deleted.
     */
    public DataSyncService.Page<DataSyncTaskExecution> list(String taskArn, String nextToken, int maxResults) {
        synchronized (dataSync.lock()) {
            List<DataSyncTaskExecution> executions = dataSync.executions().scan(dataSync::inRequestRegion).stream()
                    .filter(execution -> taskArn == null || taskArn.equals(execution.getTaskArn()))
                    .sorted(BY_START).toList();
            long after = sequenceOf(nextToken);
            int limit = maxResults > 0 ? maxResults : DataSyncService.DEFAULT_MAX_RESULTS;
            List<DataSyncTaskExecution> page = executions.stream()
                    .filter(execution -> execution.getSequence() > after).limit(limit).toList();
            return new DataSyncService.Page<>(page,
                    page.size() == limit ? String.valueOf(page.getLast().getSequence()) : null);
        }
    }

    private static long sequenceOf(String nextToken) {
        if (nextToken == null) {
            return 0;
        }
        try {
            return Long.parseLong(nextToken);
        } catch (NumberFormatException e) {
            throw invalidRequest("NextToken is not valid.");
        }
    }

    /** Deletes a task with its executions; one that is running stops at its next object. */
    public void deleteTask(String taskArn) {
        synchronized (dataSync.lock()) {
            dataSync.deleteTask(taskArn);
            ofTask(taskArn).forEach(execution -> dataSync.executions().delete(execution.getTaskExecutionArn()));
        }
    }

    /** {@code QUEUED} or {@code RUNNING} while an execution of the task is, as its latest unfinished one stands. */
    public String taskStatus(DataSyncTask task) {
        synchronized (dataSync.lock()) {
            return ofTask(task.getTaskArn()).stream().filter(execution -> !execution.isFinished()).max(BY_START)
                    .map(execution -> DataSyncTaskExecution.STATUS_QUEUED.equals(execution.getStatus())
                            ? TASK_STATUS_QUEUED : TASK_STATUS_RUNNING)
                    .orElse(task.getStatus());
        }
    }

    public Optional<String> currentExecutionArn(String taskArn) {
        synchronized (dataSync.lock()) {
            return ofTask(taskArn).stream().max(BY_START).map(DataSyncTaskExecution::getTaskExecutionArn);
        }
    }

    // ---- Runs ----

    private void submit(String taskArn) {
        if (!tasksWithAWorker.add(taskArn)) {
            return;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(taskArn);
        workers.submit(() -> RequestScopes.callAsService(arn.accountId(), arn.region(), () -> {
            runQueue(taskArn);
            return null;
        }));
    }

    /** Runs the task's executions one after another until none waits. */
    private void runQueue(String taskArn) {
        Optional<String> next = nextToRun(taskArn);
        while (next.isPresent()) {
            String executionArn = next.get();
            try {
                run(executionArn);
            } catch (RuntimeException e) {
                if (workers.isShutdown()) {
                    LOG.debugv(e, "DataSync task execution {0} stopped with the emulator", executionArn);
                    return;
                }
                LOG.errorv(e, "DataSync task execution {0} failed", executionArn);
                change(executionArn, execution -> finish(execution, "InternalError", e.getMessage()));
            }
            next = nextToRun(taskArn);
        }
    }

    /** The launched execution, or the first one waiting, which this launches. With neither, the worker is done. */
    private Optional<String> nextToRun(String taskArn) {
        synchronized (dataSync.lock()) {
            Optional<DataSyncTaskExecution> next = ofTask(taskArn).stream()
                    .filter(execution -> !execution.isFinished()).min(BY_START);
            next.filter(execution -> DataSyncTaskExecution.STATUS_QUEUED.equals(execution.getStatus()))
                    .ifPresent(execution -> {
                        launch(execution);
                        put(execution);
                    });
            if (next.isEmpty()) {
                tasksWithAWorker.remove(taskArn);
            }
            return next.map(DataSyncTaskExecution::getTaskExecutionArn);
        }
    }

    private void run(String executionArn) {
        Optional<Job> job = jobOf(executionArn);
        if (job.isEmpty()) {
            change(executionArn, execution -> finish(execution, DataSyncS3Transfer.ACCESS_ERROR_CODE,
                    "A location of the task no longer exists."));
            return;
        }
        Set<String> transferred = new HashSet<>();
        boolean ran = runPhase(executionArn, DataSyncTaskExecution.STATUS_PREPARING,
                counters -> transfer.prepare(job.get(), counters), DataSyncTaskExecution::setPrepare, null, null)
                && runPhase(executionArn, DataSyncTaskExecution.STATUS_TRANSFERRING,
                counters -> transfer.transfer(job.get(), counters, () -> stopped(executionArn), transferred),
                DataSyncTaskExecution::setTransfer, TRANSFER_ERROR_CODE, TRANSFER_ERROR_DETAIL)
                && runPhase(executionArn, DataSyncTaskExecution.STATUS_VERIFYING,
                counters -> transfer.verify(job.get(), counters, transferred), DataSyncTaskExecution::setVerify,
                VERIFICATION_ERROR_CODE, VERIFICATION_ERROR_DETAIL);
        if (ran) {
            change(executionArn, execution ->
                    finish(execution, execution.getErrorCode(), execution.getErrorDetail()));
        }
    }

    @FunctionalInterface
    private interface PhaseSetter {
        void set(DataSyncTaskExecution execution, DataSyncPhase phase);
    }

    /** Runs one phase and records it, and returns whether the execution goes on to the next. */
    private boolean runPhase(String executionArn, String status,
                             Function<DataSyncTransferCounters, PhaseOutcome> work, PhaseSetter phase,
                             String errorCode, String errorDetail) {
        Instant started = Instant.now();
        Optional<DataSyncTransferCounters> counters = change(executionArn, execution -> execution.setStatus(status))
                .map(DataSyncTaskExecution::getCounters);
        if (counters.isEmpty()) {
            return false;
        }
        try {
            PhaseOutcome outcome = work.apply(counters.get());
            return change(executionArn, outcome.counters(), execution -> {
                phase.set(execution, phase(outcome.complete(), started));
                if (!outcome.complete()) {
                    execution.setErrorCode(errorCode);
                    execution.setErrorDetail(errorDetail);
                }
            }).isPresent();
        } catch (UnreachableBucketException e) {
            change(executionArn, execution -> {
                phase.set(execution, phase(false, started));
                finish(execution, DataSyncS3Transfer.ACCESS_ERROR_CODE, e.getMessage());
            });
            return false;
        }
    }

    private static DataSyncPhase phase(boolean complete, Instant started) {
        return new DataSyncPhase(complete ? DataSyncPhase.STATUS_SUCCESS : DataSyncPhase.STATUS_ERROR,
                Duration.between(started, Instant.now()).toMillis());
    }

    private Optional<DataSyncTaskExecution> change(String executionArn, Consumer<DataSyncTaskExecution> change) {
        return change(executionArn, null, change);
    }

    /**
     * Applies {@code change} to a running execution and returns it, or nothing when it is to stop: it was deleted, or
     * cancelled, which ends it here. {@code counters}, when given, is what it did up to then.
     */
    private Optional<DataSyncTaskExecution> change(String executionArn, DataSyncTransferCounters counters,
                                                   Consumer<DataSyncTaskExecution> change) {
        synchronized (dataSync.lock()) {
            Optional<DataSyncTaskExecution> running = dataSync.executions().get(executionArn)
                    .filter(execution -> !execution.isFinished());
            if (running.isEmpty()) {
                return Optional.empty();
            }
            DataSyncTaskExecution execution = running.get();
            if (counters != null) {
                execution.setCounters(counters);
            }
            boolean cancelled = DataSyncTaskExecution.STATUS_CANCELLING.equals(execution.getStatus());
            if (cancelled) {
                finishInterrupted(execution);
            } else {
                change.accept(execution);
            }
            put(execution);
            return cancelled ? Optional.empty() : running;
        }
    }

    private boolean stopped(String executionArn) {
        synchronized (dataSync.lock()) {
            return dataSync.executions().get(executionArn)
                    .map(execution -> DataSyncTaskExecution.STATUS_CANCELLING.equals(execution.getStatus()))
                    .orElse(true);
        }
    }

    private static void launch(DataSyncTaskExecution execution) {
        execution.setStatus(DataSyncTaskExecution.STATUS_LAUNCHING);
        execution.setLaunchTime(Instant.now());
    }

    private static void finishInterrupted(DataSyncTaskExecution execution) {
        finish(execution, "InvalidOpOnCancelledTask", "Invalid operation on a cancelled task");
    }

    private static void finish(DataSyncTaskExecution execution, String errorCode, String errorDetail) {
        execution.setStatus(errorCode == null
                ? DataSyncTaskExecution.STATUS_SUCCESS : DataSyncTaskExecution.STATUS_ERROR);
        execution.setErrorCode(errorCode);
        execution.setErrorDetail(errorDetail);
        execution.setEndTime(Instant.now());
    }

    private Optional<Job> jobOf(String executionArn) {
        synchronized (dataSync.lock()) {
            return dataSync.executions().get(executionArn).flatMap(execution -> {
                DataSyncTask task = dataSync.getTask(execution.getTaskArn());
                Optional<Bucket> source = bucketOf(task.getSourceLocationArn());
                Optional<Bucket> destination = bucketOf(task.getDestinationLocationArn());
                if (source.isEmpty() || destination.isEmpty()) {
                    return Optional.empty();
                }
                AwsArnUtils.Arn arn = AwsArnUtils.parse(task.getTaskArn());
                return Optional.of(new Job(task.getTaskArn(), arn.accountId(), arn.region(), source.get(),
                        destination.get(), execution.getOptions(), DataSyncFilter.of(execution.getIncludes()),
                        DataSyncFilter.of(execution.getExcludes()),
                        DataSyncService.TASK_MODE_ENHANCED.equals(execution.getTaskMode())));
            });
        }
    }

    // ---- Helpers ----

    private DataSyncTaskExecution get(String executionArn) {
        if (executionArn == null || executionArn.isBlank()) {
            throw invalidRequest("TaskExecutionArn is required.");
        }
        return dataSync.executions().get(executionArn).filter(execution -> dataSync.inRequestRegion(executionArn))
                .orElseThrow(() -> invalidRequest("Task execution " + executionId(executionArn)
                        + " is not found."));
    }

    /** The {@code exec-} id an execution's ARN ends with, or the whole value when it is no DataSync ARN. */
    private static String executionId(String executionArn) {
        return AwsArnUtils.resourceIfArnFor(executionArn, "datasync")
                .map(resource -> List.of(resource.split("/")).getLast()).orElse(executionArn);
    }

    private void put(DataSyncTaskExecution execution) {
        dataSync.executions().put(execution.getTaskExecutionArn(), execution);
    }

    private List<DataSyncTaskExecution> ofTask(String taskArn) {
        return dataSync.executions().scan(arn -> arn.startsWith(taskArn + "/"));
    }

    private void requireS3Bucket(String locationArn) {
        dataSync.getLocation(locationArn);
        if (bucketOf(locationArn).isEmpty()) {
            throw invalidRequest("Floci runs a task execution only between two Amazon S3 buckets, and location "
                    + locationArn + " is not one.");
        }
    }

    /** The bucket of an S3 location, or nothing for any other location, an S3 access point's included. */
    private Optional<Bucket> bucketOf(String locationArn) {
        return dataSync.findLocation(locationArn)
                .filter(location -> location.getLocationType() == DataSyncLocationType.S3)
                .flatMap(DataSyncTaskExecutions::bucketOf);
    }

    private static Optional<Bucket> bucketOf(DataSyncLocation location) {
        JsonNode configuration = location.getConfiguration();
        String bucketArn = JsonNodes.asText(configuration.path("S3BucketArn"), "");
        String name = AwsArnUtils.isArn(bucketArn) ? AwsArnUtils.parse(bucketArn).resource() : "";
        if (name.isEmpty() || name.contains("/") || name.contains(":")) {
            return Optional.empty();
        }
        String prefix = DataSyncService.subdirectory(configuration).substring(1);
        return Optional.of(new Bucket(bucketArn, name, prefix.isEmpty() ? "" : prefix + "/",
                JsonNodes.asText(configuration.path("S3Config").path("BucketAccessRoleArn"), ""),
                JsonNodes.asText(configuration.path("S3StorageClass"), "STANDARD")));
    }

    private static void requireAbsent(String member, JsonNode request, JsonNode ofTask) {
        JsonNode effective = request.hasNonNull(member) ? request.get(member) : ofTask;
        if (effective != null && !effective.isEmpty()) {
            throw invalidRequest("Floci does not run a task execution with a " + member + ".");
        }
    }

    private static JsonNode filterOf(JsonNode requested, JsonNode ofTask) {
        return requested != null && requested.isArray() ? requested.deepCopy() : ofTask;
    }

    /** The options in force between two buckets, which keep no POSIX owner or permissions and no security descriptor. */
    private static JsonNode appliedOptions(ObjectNode options) {
        for (String member : List.of("Uid", "Gid", "PosixPermissions", "SecurityDescriptorCopyFlags")) {
            options.put(member, "NONE");
        }
        return options;
    }

    private static AwsException invalidRequest(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }
}

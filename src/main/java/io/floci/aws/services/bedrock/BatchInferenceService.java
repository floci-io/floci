package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.concurrent.WorkerResetFence;
import io.floci.aws.services.bedrock.BatchInferenceStorage.InputFile;
import io.floci.aws.services.bedrock.model.ModelInvocationJob;
import io.floci.aws.services.bedrockruntime.BatchModelInvoker;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Batch inference: CreateModelInvocationJob stores a job and hands it to a worker, which reads the JSONL records at
 * its input location, invokes the model for each through the configured Bedrock Runtime backend, and writes an output
 * file for each input file and a manifest ({@link BatchInferenceStorage}).
 *
 * <p>A job's worker and StopModelInvocationJob change its status under one lock, never held while a model is invoked
 * or S3 is written. The worker writes no output until it has claimed, under that lock, that the job was not stopped;
 * from then on a stop is refused at once. So a stop that succeeded means that no output is ever written, and it never
 * waits for the worker.
 */
@ApplicationScoped
public class BatchInferenceService implements Resettable, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(BatchInferenceService.class);

    static final String SUBMITTED = "Submitted";
    static final String VALIDATING = "Validating";
    static final String SCHEDULED = "Scheduled";
    static final String IN_PROGRESS = "InProgress";
    static final String STOPPING = "Stopping";
    static final String STOPPED = "Stopped";
    static final String COMPLETED = "Completed";
    static final String PARTIALLY_COMPLETED = "PartiallyCompleted";
    static final String FAILED = "Failed";
    private static final Set<String> ENDED = Set.of(STOPPED, COMPLETED, PARTIALLY_COMPLETED, FAILED);

    private static final String INVOKE_MODEL = "InvokeModel";
    private static final String CONVERSE = "Converse";
    private static final List<String> LISTING_MEMBERS = List.of("statusEquals", "nameContains", "maxResults",
            "nextToken", "sortBy", "sortOrder");
    private static final int DEFAULT_TIMEOUT_HOURS = 24;
    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int MAX_PAGE_SIZE = 1000;
    private static final int MAX_MESSAGE_LENGTH = 2048;
    private static final int ID_LENGTH = 12;
    private static final String ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    /** How often a running job's record counts are stored; AWS documents a delay of up to a minute. */
    private static final Duration PROGRESS_INTERVAL = Duration.ofSeconds(1);
    private static final long PURGE_WAIT_MILLIS = 5_000L;

    private final ModelInvocationJobStore jobs;
    private final BatchInferenceStorage storage;
    private final BatchModelInvoker models;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final ObjectReader recordReader;
    private final SecureRandom random = new SecureRandom();
    private final Object lock = new Object();
    /** The jobs whose worker has not ended, by ARN. */
    private final Map<String, Run> running = new ConcurrentHashMap<>();
    private final WorkerResetFence resetFence = new WorkerResetFence(lock, "Bedrock batch inference",
            () -> new AwsException("ThrottlingException",
                    "Batch inference jobs are not accepted while the emulator is resetting.", 429));
    private volatile Executor workers = work -> Thread.ofVirtual().name("bedrock-batch-inference").start(work);

    @Inject
    BatchInferenceService(ModelInvocationJobStore jobs, BatchInferenceStorage storage, BatchModelInvoker models,
                          RegionResolver regionResolver, ObjectMapper objectMapper, Clock clock) {
        this.jobs = jobs;
        this.storage = storage;
        this.models = models;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.recordReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /** Package-private for tests: runs each job's worker, so a test can hold one back. */
    void useWorkers(Executor workers) {
        this.workers = workers;
    }

    /** One job's worker. The flags are guarded by {@link #lock}. */
    private static final class Run {
        private final ModelInvocationJob job;
        private final String accountId;
        private final String region;
        private final int startedIn;
        private boolean stopRequested;
        private boolean publishing;
        private boolean purged;

        private Run(ModelInvocationJob job, String accountId, String region, int startedIn) {
            this.job = job;
            this.accountId = accountId;
            this.region = region;
            this.startedIn = startedIn;
        }

        private String arn() {
            return job.getJobArn();
        }
    }

    /** Ends a worker whose job was stopped, or was removed by a reset or an account purge. */
    private static final class Halted extends RuntimeException {
        private Halted() {
            super(null, null, false, false);
        }
    }

    /** One line of an input file. */
    private record InputRecord(String recordId, ObjectNode modelInput) {
    }

    /** An input file's name and its records, in order. */
    private record Batch(String name, List<InputRecord> records) {
    }

    /** An output file, written once every record has been answered. */
    private record OutputFile(String name, byte[] content) {
    }

    /** What a run has counted so far. */
    private static final class Totals {
        private long records;
        private long succeeded;
        private long failed;
        private long inputTokens;
        private long outputTokens;

        private long processed() {
            return succeeded + failed;
        }

        private void storeIn(ModelInvocationJob job) {
            job.setTotalRecordCount(records);
            job.setProcessedRecordCount(processed());
            job.setSuccessRecordCount(succeeded);
            job.setErrorRecordCount(failed);
        }
    }

    // CreateModelInvocationJob

    /** Starts a job and returns its ARN; that of the job already started with the same client request token, if any. */
    public String create(JsonNode request, String region) {
        BedrockRequestShapes.check("CreateModelInvocationJob", request);
        requireLocation(request, "inputDataConfig", "s3InputDataConfig");
        requireLocation(request, "outputDataConfig", "s3OutputDataConfig");
        String accountId = regionResolver.getAccountId();
        Map<String, String> tags = BedrockService.parseTagList(request.get("tags"));
        String token = JsonNodes.asText(request.path("clientRequestToken"), null);
        int timeout = request.path("timeoutDurationInHours").asInt(DEFAULT_TIMEOUT_HOURS);

        synchronized (lock) {
            int startedIn = resetFence.admit();
            if (token != null) {
                List<ModelInvocationJob> sameToken = jobs.list(region,
                        job -> token.equals(job.getClientRequestToken()));
                if (!sameToken.isEmpty()) {
                    return sameToken.getFirst().getJobArn();
                }
            }
            Instant now = clock.instant();
            ModelInvocationJob job = new ModelInvocationJob();
            job.setJobArn(jobs.arn(region, randomId()));
            BedrockService.requireTagsWithinLimit(job.getJobArn(), tags);
            job.setJobName(JsonNodes.asText(request.path("jobName")));
            job.setModelId(JsonNodes.asText(request.path("modelId")));
            job.setModelInvocationType(JsonNodes.asText(request.path("modelInvocationType"), INVOKE_MODEL));
            job.setClientRequestToken(token);
            job.setRoleArn(JsonNodes.asText(request.path("roleArn")));
            job.setStatus(SUBMITTED);
            job.setSubmitTime(now);
            job.setLastModifiedTime(now);
            job.setTimeoutDurationInHours(timeout);
            job.setJobExpirationTime(now.plus(Duration.ofHours(timeout)));
            job.setInputDataConfig(request.get("inputDataConfig"));
            job.setOutputDataConfig(request.get("outputDataConfig"));
            job.setVpcConfig(request.hasNonNull("vpcConfig") ? request.get("vpcConfig") : null);
            job.setTags(tags);
            jobs.add(job);
            Run run = new Run(job, accountId, region, startedIn);
            running.put(run.arn(), run);
            workers.execute(() -> resetFence.run(() -> RequestScopes.callAsService(accountId, region, () -> {
                work(run);
                return null;
            })));
            return run.arn();
        }
    }

    /** Both data configurations are unions whose one member the model leaves optional. */
    private static void requireLocation(JsonNode request, String config, String member) {
        if (!request.path(config).path(member).isObject()) {
            throw new AwsException("ValidationException", config + " must specify " + member + ".", 400);
        }
    }

    // GetModelInvocationJob, ListModelInvocationJobs, StopModelInvocationJob

    public ModelInvocationJob get(String identifier, String region) {
        checkIdentifier("GetModelInvocationJob", identifier);
        return jobs.get(identifier, region);
    }

    /** A ListModelInvocationJobs request, each member as its query parameter gives it, null for one left out. */
    public record Listing(String submitTimeAfter, String submitTimeBefore, String statusEquals, String nameContains,
                          String maxResults, String nextToken, String sortBy, String sortOrder) {
    }

    /** The Region's jobs a listing selects, newest first unless it asks otherwise. */
    public PaginatedResult<ModelInvocationJob> list(Listing listing, String region) {
        Integer maxResults = Pagination.parseMaxResults(listing.maxResults(), "ValidationException");
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        JsonNodes.putIfPresent(request, "statusEquals", listing.statusEquals());
        JsonNodes.putIfPresent(request, "nameContains", listing.nameContains());
        JsonNodes.putIfPresent(request, "nextToken", listing.nextToken());
        JsonNodes.putIfPresent(request, "sortBy", listing.sortBy());
        JsonNodes.putIfPresent(request, "sortOrder", listing.sortOrder());
        if (maxResults != null) {
            request.put("maxResults", maxResults);
        }
        // The submit times, which the check cannot word, are read below.
        BedrockRequestShapes.check("ListModelInvocationJobs", LISTING_MEMBERS, request);
        Instant after = instant("submitTimeAfter", listing.submitTimeAfter());
        Instant before = instant("submitTimeBefore", listing.submitTimeBefore());
        List<ModelInvocationJob> selected = jobs.list(region, job ->
                (after == null || job.getSubmitTime().isAfter(after))
                        && (before == null || job.getSubmitTime().isBefore(before))
                        && (listing.statusEquals() == null || listing.statusEquals().equals(job.getStatus()))
                        && (listing.nameContains() == null || job.getJobName().contains(listing.nameContains())));
        boolean ascending = "Ascending".equals(listing.sortOrder());
        return Pagination.paginate(selected, job -> cursor(job, ascending), maxResults, listing.nextToken(),
                DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE, "ValidationException");
    }

    /** Orders the jobs by submit time, whose digits are counted down for the newest to come first. */
    private static String cursor(ModelInvocationJob job, boolean ascending) {
        Instant submitted = job.getSubmitTime();
        long nanos = Math.addExact(Math.multiplyExact(submitted.getEpochSecond(), 1_000_000_000L),
                submitted.getNano());
        return String.format("%019d:%s", ascending ? nanos : Long.MAX_VALUE - nanos, job.getJobArn());
    }

    private static Instant instant(String member, String value) {
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeException e) {
            throw new AwsException("ValidationException", member + " must be an ISO 8601 timestamp.", 400);
        }
    }

    /**
     * Stops a job. Its worker ends before the next record, which turns {@code Stopping} into {@code Stopped}, and
     * writes no output. A job that has ended, or is already writing its output, is refused.
     */
    public void stop(String identifier, String region) {
        checkIdentifier("StopModelInvocationJob", identifier);
        synchronized (lock) {
            ModelInvocationJob job = jobs.get(identifier, region);
            Run run = running.get(job.getJobArn());
            if (ENDED.contains(job.getStatus()) || run == null || run.publishing) {
                throw new AwsException("ConflictException", "The model invocation job " + job.getJobArn()
                        + " cannot be stopped because it " + (ENDED.contains(job.getStatus())
                                ? "is " + job.getStatus() : "is writing its output") + ".", 400);
            }
            run.stopRequested = true;
            if (!STOPPING.equals(job.getStatus())) {
                jobs.update(run.accountId, run.arn(), changed -> setStatus(changed, STOPPING));
            }
        }
    }

    private static void checkIdentifier(String operation, String identifier) {
        BedrockRequestShapes.check(operation, JsonNodeFactory.instance.objectNode().put("jobIdentifier", identifier));
    }

    // The worker

    private void work(Run run) {
        Totals totals = new Totals();
        try {
            advance(run, job -> setStatus(job, VALIDATING));
            storage.validate(run.job);
            List<Batch> batches = parse(storage.read(run.job));
            totals.records = batches.stream().mapToLong(batch -> batch.records().size()).sum();
            if (totals.records == 0) {
                throw new BatchInferenceFailure("The input files contain no records.");
            }
            advance(run, job -> setStatus(job, SCHEDULED));
            advance(run, job -> {
                setStatus(job, IN_PROGRESS);
                totals.storeIn(job);
            });
            List<OutputFile> outputs = answer(run, batches, totals);
            startPublishing(run);
            for (OutputFile output : outputs) {
                requireActive(run);
                storage.write(run.job, output.name(), output.content(), "application/octet-stream");
            }
            requireActive(run);
            storage.write(run.job, "manifest.json.out", manifest(totals), "application/octet-stream");
            end(run, totals, totals.processed() < totals.records ? PARTIALLY_COMPLETED : COMPLETED, null);
        } catch (Halted e) {
            end(run, totals, STOPPED, null);
        } catch (BatchInferenceFailure e) {
            end(run, totals, FAILED, e.getMessage());
        } catch (RuntimeException e) {
            LOG.errorv(e, "Batch inference job {0} failed", run.arn());
            end(run, totals, FAILED, "The job failed with an internal error: " + e.getMessage());
        } finally {
            synchronized (lock) {
                running.remove(run.arn());
                lock.notifyAll();
            }
        }
    }

    /**
     * Answers the records in order, and returns the output files; the records left when the job times out are in
     * none.
     */
    private List<OutputFile> answer(Run run, List<Batch> batches, Totals totals) {
        List<OutputFile> outputs = new ArrayList<>();
        Instant stored = clock.instant();
        for (Batch batch : batches) {
            ByteArrayOutputStream lines = new ByteArrayOutputStream();
            for (InputRecord record : batch.records()) {
                requireActive(run);
                Instant now = clock.instant();
                if (!now.isBefore(run.job.getJobExpirationTime())) {
                    if (lines.size() > 0) {
                        outputs.add(new OutputFile(batch.name() + ".out", lines.toByteArray()));
                    }
                    return outputs;
                }
                if (Duration.between(stored, now).compareTo(PROGRESS_INTERVAL) >= 0) {
                    advance(run, totals::storeIn);
                    stored = now;
                }
                lines.writeBytes(objectMapper.writeValueAsBytes(answer(run, record, totals)));
                lines.write('\n');
            }
            outputs.add(new OutputFile(batch.name() + ".out", lines.toByteArray()));
        }
        return outputs;
    }

    /** One record's output line: the model's answer, or the error the same request to Bedrock Runtime is given. */
    private ObjectNode answer(Run run, InputRecord record, Totals totals) {
        ObjectNode line = objectMapper.createObjectNode();
        line.put("recordId", record.recordId());
        line.set("modelInput", record.modelInput());
        String modelId = run.job.getModelId();
        // The backends may change the request they are given, and the line repeats the record's own.
        ObjectNode input = record.modelInput().deepCopy();
        try {
            BatchModelInvoker.Answer answer = CONVERSE.equals(run.job.getModelInvocationType())
                    ? models.converse(modelId, input, run.region) : models.invokeModel(modelId, input, run.region);
            line.set("modelOutput", answer.output());
            totals.succeeded++;
            totals.inputTokens += answer.inputTokens();
            totals.outputTokens += answer.outputTokens();
        } catch (AwsException e) {
            putError(line, e.getHttpStatus(), e.getMessage());
            totals.failed++;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Batch inference job {0} could not run record {1}", run.arn(), record.recordId());
            putError(line, 500, e.getMessage());
            totals.failed++;
        }
        return line;
    }

    private static void putError(ObjectNode line, int code, String message) {
        line.putObject("error").put("errorCode", code).put("errorMessage", message);
    }

    private byte[] manifest(Totals totals) {
        return objectMapper.writeValueAsBytes(objectMapper.createObjectNode()
                .put("totalRecordCount", totals.records)
                .put("processedRecordCount", totals.processed())
                .put("successRecordCount", totals.succeeded)
                .put("errorRecordCount", totals.failed)
                .put("inputTokenCount", totals.inputTokens)
                .put("outputTokenCount", totals.outputTokens));
    }

    /** Reads every record before any is run: one that is malformed fails the job's validation. */
    private List<Batch> parse(List<InputFile> files) {
        List<Batch> batches = new ArrayList<>();
        for (InputFile file : files) {
            List<InputRecord> records = new ArrayList<>();
            int number = 0;
            for (String line : new String(file.content(), StandardCharsets.UTF_8).split("\n")) {
                number++;
                if (!line.isBlank()) {
                    records.add(parse(line, file.name(), number));
                }
            }
            batches.add(new Batch(file.name(), records));
        }
        return batches;
    }

    private InputRecord parse(String line, String file, int number) {
        JsonNode record;
        try {
            record = recordReader.readTree(line);
        } catch (JacksonException e) {
            throw malformed(file, number, "it is not valid JSON");
        }
        if (!record.isObject()) {
            throw malformed(file, number, "it is not a JSON object");
        }
        if (!(record.get("modelInput") instanceof ObjectNode modelInput)) {
            throw malformed(file, number, "modelInput must be a JSON object");
        }
        JsonNode recordId = record.get("recordId");
        if (recordId != null && !recordId.isString()) {
            throw malformed(file, number, "recordId must be a string");
        }
        return new InputRecord(recordId == null ? randomId() : recordId.asString(), modelInput);
    }

    private static BatchInferenceFailure malformed(String file, int number, String reason) {
        return new BatchInferenceFailure("Line " + number + " of " + file + " is not a valid record: " + reason + ".");
    }

    private String randomId() {
        StringBuilder id = new StringBuilder(ID_LENGTH);
        for (int i = 0; i < ID_LENGTH; i++) {
            id.append(ID_ALPHABET.charAt(random.nextInt(ID_ALPHABET.length())));
        }
        return id.toString();
    }

    // The job's state, which the worker changes only while it is still the job's

    private void requireActive(Run run) {
        synchronized (lock) {
            if (run.stopRequested || isAbandoned(run)) {
                throw new Halted();
            }
        }
    }

    private void advance(Run run, Consumer<ModelInvocationJob> change) {
        synchronized (lock) {
            requireActive(run);
            jobs.update(run.accountId, run.arn(), change);
        }
    }

    /** From here on the job can no longer be stopped. */
    private void startPublishing(Run run) {
        synchronized (lock) {
            requireActive(run);
            run.publishing = true;
        }
    }

    /** Ends the job; a job stopped before it could complete or fail ends {@code Stopped}. */
    private void end(Run run, Totals totals, String status, String message) {
        synchronized (lock) {
            if (isAbandoned(run)) {
                return;
            }
            String ended = run.stopRequested ? STOPPED : status;
            jobs.update(run.accountId, run.arn(), job -> {
                totals.storeIn(job);
                setStatus(job, ended);
                job.setEndTime(job.getLastModifiedTime());
                job.setMessage(FAILED.equals(ended) ? truncated(message) : null);
            });
            LOG.infov("Batch inference job {0} ended {1}: {2} of {3} records processed", run.arn(), ended,
                    totals.processed(), totals.records);
        }
    }

    private boolean isAbandoned(Run run) {
        return run.purged || !resetFence.isCurrent(run.startedIn);
    }

    private void setStatus(ModelInvocationJob job, String status) {
        job.setStatus(status);
        job.setLastModifiedTime(clock.instant());
    }

    private static String truncated(String message) {
        return message.length() <= MAX_MESSAGE_LENGTH ? message : message.substring(0, MAX_MESSAGE_LENGTH);
    }

    // Lifecycle

    /** No worker survives a restart, so a job one left running would never end. */
    @PostConstruct
    void failInterruptedJobs() {
        jobs.updateInEveryAccount(job -> !ENDED.contains(job.getStatus()), job -> {
            boolean stopping = STOPPING.equals(job.getStatus());
            setStatus(job, stopping ? STOPPED : FAILED);
            job.setEndTime(job.getLastModifiedTime());
            job.setMessage(stopping ? null : "The emulator restarted before the job finished.");
        });
    }

    @Override
    public void beforeReset() {
        resetFence.beforeReset();
    }

    @Override
    public void clear() {
        // The jobs are in a store, which StorageFactory wipes, and each worker removes its own run.
    }

    @Override
    public void afterReset() {
        resetFence.afterReset();
    }

    /** Has the account's workers end without storing or writing anything more, once those writing output are done. */
    @Override
    public void purgeAccount(String accountId) {
        long deadline = System.nanoTime() + Duration.ofMillis(PURGE_WAIT_MILLIS).toNanos();
        synchronized (lock) {
            List<Run> runs = running.values().stream().filter(run -> run.accountId.equals(accountId)).toList();
            runs.forEach(run -> run.purged = true);
            while (runs.stream().anyMatch(run -> run.publishing && running.containsKey(run.arn()))) {
                long left = Duration.ofNanos(deadline - System.nanoTime()).toMillis();
                if (left <= 0) {
                    throw new IllegalStateException("A batch inference job is still writing its output");
                }
                try {
                    lock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while a batch inference job wrote its output", e);
                }
            }
        }
    }
}

package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.SageMakerProcessingRunner.Outcome;
import io.floci.aws.services.sagemaker.model.SageMakerProcessingJob;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.COMPLETED;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.FAILED;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.IN_PROGRESS;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.STOPPED;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.STOPPING;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.key;
import static io.floci.aws.services.sagemaker.SageMakerService.validation;

/**
 * SageMaker processing jobs. {@link SageMakerProcessingRunner} runs each in a container and is the only one to end a
 * job: StopProcessingJob marks it {@code Stopping} and the run that reads it ends it {@code Stopped}, so a stop that
 * meets the end of the container changes no outcome already stored.
 */
@ApplicationScoped
public class SageMakerProcessingService {

    private static final Logger LOG = Logger.getLogger(SageMakerProcessingService.class);

    private static final String RESOURCE_TYPE = "processing-job";
    private static final String LOCAL_ROOT = "/opt/ml/processing/";
    private static final int DEFAULT_MAX_RUNTIME_SECONDS = 86_400;
    private static final List<String> DESCRIBED_MEMBERS = List.of("ProcessingInputs", "ProcessingOutputConfig",
            "ProcessingResources", "StoppingCondition", "AppSpecification", "Environment", "NetworkConfig", "RoleArn",
            "ExperimentConfig");

    private final StorageBackend<String, SageMakerProcessingJob> jobs;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;
    private final S3Service s3Service;
    private final SageMakerProcessingRunner runner;
    private final Clock clock;

    @Inject
    public SageMakerProcessingService(StorageFactory storageFactory, RegionResolver regionResolver,
                                      ObjectMapper mapper, S3Service s3Service,
                                      SageMakerProcessingRunner runner) {
        this(storageFactory.create("sagemaker", "sagemaker-processing-jobs.json",
                        new TypeReference<Map<String, SageMakerProcessingJob>>() {}),
                regionResolver, mapper, s3Service, runner, Clock.systemUTC());
    }

    SageMakerProcessingService(StorageBackend<String, SageMakerProcessingJob> jobs, RegionResolver regionResolver,
                               ObjectMapper mapper, S3Service s3Service, SageMakerProcessingRunner runner,
                               Clock clock) {
        this.jobs = jobs;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
        this.s3Service = s3Service;
        this.runner = runner;
        this.clock = clock;
    }

    public synchronized ObjectNode createProcessingJob(JsonNode sent, String region) {
        SageMakerRequestShapes.checkProcessingJob("CreateProcessingJob", sent);
        JsonNode request = JsonNodes.withoutNulls(sent);
        requireRunnable(request);
        String account = regionResolver.getAccountId();
        String name = SageMakerService.text(request, "ProcessingJobName");
        String arn = AwsArnUtils.Arn.of("sagemaker", region, account, RESOURCE_TYPE + "/" + name).toString();
        if (jobs.get(key(region, name)).isPresent()) {
            throw SageMakerJobSupport.duplicateJob(arn);
        }
        requireInputObjects(request, region);

        SageMakerProcessingJob job = new SageMakerProcessingJob();
        job.processingJobName = name;
        job.processingJobArn = arn;
        job.runId = UUID.randomUUID().toString();
        job.processingJobStatus = IN_PROGRESS;
        job.creationTime = clock.millis();
        job.lastModifiedTime = job.creationTime;
        job.region = region;
        job.accountId = account;
        job.definition = SageMakerService.map(definition(request));
        job.tags = SageMakerService.tagsFromList(request.path("Tags"));
        jobs.put(key(region, name), job);
        try {
            runner.runAsync(job, this);
        } catch (RejectedExecutionException e) {
            jobs.delete(key(region, name));
            LOG.warnv("Processing job {0} was not started: Floci is being reset or is shutting down", name);
            throw new AwsException("ServiceUnavailable", "The processing job could not be started. Try again.", 503);
        }
        ObjectNode out = mapper.createObjectNode();
        out.put("ProcessingJobArn", arn);
        return out;
    }

    public synchronized ObjectNode describeProcessingJob(JsonNode request, String region) {
        SageMakerRequestShapes.checkProcessingJob("DescribeProcessingJob", request);
        String name = SageMakerService.text(request, "ProcessingJobName");
        SageMakerProcessingJob job = jobs.get(key(region, name))
                .orElseThrow(() -> SageMakerJobSupport.jobNotFound(name));
        ObjectNode out = mapper.valueToTree(job.definition);
        if (job.processingStartTime > 0 && out.at("/ProcessingResources/ClusterConfig")
                instanceof ObjectNode cluster && cluster.has("InstancePreferences")) {
            cluster.put("SelectedInstanceType", selectedInstanceType(out));
            cluster.put("SelectedInstanceCount", 1);
        }
        putSummary(job, out);
        if (job.processingStartTime > 0) {
            out.put("ProcessingStartTime", EpochSeconds.fromMillis(job.processingStartTime));
        }
        return out;
    }

    public synchronized ObjectNode listProcessingJobs(JsonNode request, String region) {
        SageMakerRequestShapes.checkProcessingJob("ListProcessingJobs", request);
        PaginatedResult<SageMakerProcessingJob> page = SageMakerJobSupport.listJobs(
                jobs, regionResolver, request, region, "ListProcessingJobs", "Ascending",
                SageMakerService.DEFAULT_LIMIT,
                job -> job.processingJobName, job -> job.processingJobStatus,
                job -> job.creationTime, job -> job.lastModifiedTime);

        ObjectNode out = mapper.createObjectNode();
        ArrayNode summaries = out.putArray("ProcessingJobSummaries");
        page.items().forEach(job -> putSummary(job, summaries.addObject()));
        if (page.nextToken() != null) {
            out.put("NextToken", page.nextToken());
        }
        return out;
    }

    public synchronized ObjectNode stopProcessingJob(JsonNode request, String region) {
        SageMakerRequestShapes.checkProcessingJob("StopProcessingJob", request);
        String name = SageMakerService.text(request, "ProcessingJobName");
        SageMakerProcessingJob job = jobs.get(key(region, name))
                .orElseThrow(() -> SageMakerJobSupport.jobNotFoundForUpdate(name));
        switch (job.processingJobStatus) {
            case IN_PROGRESS -> {
                job.processingJobStatus = STOPPING;
                job.lastModifiedTime = clock.millis();
                jobs.put(key(region, name), job);
                runner.stop(job);
            }
            case STOPPING -> LOG.debugv("Processing job {0} is already stopping", name);
            default -> throw validation("The request was rejected because the processing job is in status "
                    + job.processingJobStatus + ".");
        }
        return mapper.createObjectNode();
    }

    boolean supportsArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "sagemaker", RESOURCE_TYPE);
    }

    /** The tags IAM reads of the caller's job that {@code arn} names; empty when there is none. */
    synchronized Map<String, String> storedTags(String arn) {
        return SageMakerJobSupport.storedTags(jobs, regionResolver, arn, job -> job.tags);
    }

    synchronized ObjectNode addTags(JsonNode request, String region) {
        SageMakerService.validateTagList(request, true);
        SageMakerProcessingJob job = SageMakerJobSupport.taggedJob(jobs, regionResolver, request, region);
        SageMakerService.mergeTags(job.tags, request);
        jobs.put(key(region, job.processingJobName), job);
        return SageMakerJobSupport.tagsResponse(mapper, job.tags);
    }

    synchronized ObjectNode listTags(JsonNode request, String region) {
        return SageMakerJobSupport.tagsResponse(
                mapper, SageMakerJobSupport.taggedJob(jobs, regionResolver, request, region).tags);
    }

    synchronized ObjectNode deleteTags(JsonNode request, String region) {
        SageMakerProcessingJob job = SageMakerJobSupport.taggedJob(jobs, regionResolver, request, region);
        JsonNodes.asTexts(request.path("TagKeys")).forEach(job.tags::remove);
        jobs.put(key(region, job.processingJobName), job);
        return mapper.createObjectNode();
    }

    /** The container of {@code run} started. False when its job is no longer stored, as after a reset. */
    synchronized boolean jobStarted(SageMakerProcessingJob run) {
        Optional<SageMakerProcessingJob> stored = stored(run);
        stored.ifPresent(job -> {
            job.processingStartTime = clock.millis();
            job.lastModifiedTime = job.processingStartTime;
            putInAccount(jobs, job.accountId, key(job.region, job.processingJobName), job);
        });
        return stored.isPresent();
    }

    /**
     * Ends the job of {@code run}. A job asked to stop ends {@code Stopped}, whatever its container did meanwhile. A
     * run that was halted though nobody stopped the job, by a reset or a shutdown, leaves the record as it is.
     */
    synchronized void jobEnded(SageMakerProcessingJob run, Outcome outcome) {
        SageMakerProcessingJob job = stored(run).orElse(null);
        if (job == null) {
            LOG.debugv("SageMaker processing job {0} is no longer stored; discarding its outcome",
                    run.processingJobName);
            return;
        }
        boolean stopping = STOPPING.equals(job.processingJobStatus);
        if (outcome.halted() && !stopping) {
            return;
        }
        end(job, stopping ? STOPPED : outcome.status(), stopping ? null : outcome.failureReason());
        job.exitMessage = outcome.exitMessage();
        putInAccount(jobs, job.accountId, key(job.region, job.processingJobName), job);
    }

    /** No run survives a restart, so a job that was under way ends here and its waiters can return. */
    synchronized void finishInterruptedJobs() {
        boolean interrupted = SageMakerJobSupport.finishInterruptedJobs(
                jobs, regionResolver, job -> job.processingJobStatus,
                (job, stopping) -> end(job, stopping ? STOPPED : FAILED,
                        stopping ? null : "Floci restarted before the processing job finished."),
                "processing", LOG);
        if (interrupted) {
            runner.removeLeftoversAsync();
        }
    }

    private void end(SageMakerProcessingJob job, String status, String failureReason) {
        job.processingJobStatus = status;
        job.failureReason = failureReason;
        job.processingEndTime = clock.millis();
        job.lastModifiedTime = job.processingEndTime;
    }

    private Optional<SageMakerProcessingJob> stored(SageMakerProcessingJob run) {
        return getInAccount(jobs, run.accountId, key(run.region, run.processingJobName))
                .filter(job -> run.runId.equals(job.runId));
    }

    /** Refuses what the constraints of the model do not express, and what a job here could not do as asked. */
    private static void requireRunnable(JsonNode request) {
        requireRunnableCluster(request.path("ProcessingResources").path("ClusterConfig"));
        for (JsonNode input : request.path("ProcessingInputs")) {
            String name = "Processing input " + SageMakerService.text(input, "InputName");
            if (input.has("S3Input") == input.has("DatasetDefinition")) {
                throw validation(name + " must specify exactly one of S3Input or DatasetDefinition.");
            }
            if (input.has("DatasetDefinition")) {
                throw unsupported(name, "DatasetDefinition (Athena and Redshift queries)");
            }
            JsonNode s3 = input.path("S3Input");
            SageMakerService.requiredS3Uri(name + ": S3Uri", SageMakerService.text(s3, "S3Uri"), "ValidationException");
            requireLocalPath(name, input, s3);
            if (appManaged(input)) {
                continue;
            }
            if ("ManifestFile".equals(SageMakerService.text(s3, "S3DataType"))) {
                throw unsupported(name, "S3DataType ManifestFile");
            }
            if ("Pipe".equals(SageMakerService.text(s3, "S3InputMode"))) {
                throw unsupported(name, "S3InputMode Pipe");
            }
            if ("Gzip".equals(SageMakerService.text(s3, "S3CompressionType"))) {
                throw validation(name + ": S3CompressionType Gzip can only be used with S3InputMode Pipe.");
            }
        }
        for (JsonNode output : request.path("ProcessingOutputConfig").path("Outputs")) {
            String name = "Processing output " + SageMakerService.text(output, "OutputName");
            if (output.has("S3Output") == output.has("FeatureStoreOutput")) {
                throw validation(name + " must specify exactly one of S3Output or FeatureStoreOutput.");
            }
            if (output.has("FeatureStoreOutput")) {
                throw unsupported(name, "FeatureStoreOutput");
            }
            JsonNode s3 = output.path("S3Output");
            SageMakerService.requiredS3Uri(name + ": S3Uri", SageMakerService.text(s3, "S3Uri"), "ValidationException");
            requireLocalPath(name, output, s3);
            if (!appManaged(output) && "Continuous".equals(SageMakerService.text(s3, "S3UploadMode"))) {
                throw unsupported(name, "S3UploadMode Continuous");
            }
        }
    }

    private static void requireRunnableCluster(JsonNode cluster) {
        if (cluster.has("SelectedInstanceType") || cluster.has("SelectedInstanceCount")) {
            throw validation("SelectedInstanceType and SelectedInstanceCount are read-only.");
        }
        JsonNode preferences = cluster.path("InstancePreferences");
        if (cluster.has("InstanceType") == preferences.isArray()) {
            throw validation("ClusterConfig must specify exactly one of InstanceType or InstancePreferences.");
        }
        Set<String> types = new HashSet<>();
        int counts = 0;
        for (JsonNode preference : preferences) {
            String type = SageMakerService.text(preference, "InstanceType");
            if (!types.add(type)) {
                throw validation("InstancePreferences names the instance type " + type + " more than once.");
            }
            counts += preference.has("InstanceCount") ? 1 : 0;
            requireOneInstance(preference);
        }
        if (preferences.isArray() && counts != (cluster.has("InstanceCount") ? 0 : preferences.size())) {
            throw validation("InstanceCount must be given either once for the cluster or on every entry of "
                    + "InstancePreferences.");
        }
        requireOneInstance(cluster);
    }

    private static void requireOneInstance(JsonNode holder) {
        if (JsonNodes.asInt(holder.path("InstanceCount"), 1) > 1) {
            throw validation("Floci runs a processing job as a single container, so InstanceCount must be 1.");
        }
    }

    private static void requireLocalPath(String name, JsonNode holder, JsonNode s3) {
        String path = SageMakerService.text(s3, "LocalPath");
        if (path == null) {
            if (!appManaged(holder)) {
                throw validation(name + ": LocalPath is required when AppManaged is false.");
            }
            return;
        }
        if (!path.startsWith(LOCAL_ROOT) || !Path.of(path).normalize().startsWith(LOCAL_ROOT)) {
            throw validation(name + ": LocalPath must be an absolute path that begins with " + LOCAL_ROOT
                    + ", but was " + path);
        }
    }

    private static AwsException unsupported(String name, String what) {
        return validation(name + ": " + what + " is not supported by Floci.");
    }

    private void requireInputObjects(JsonNode request, String region) {
        for (JsonNode input : request.path("ProcessingInputs")) {
            if (!appManaged(input)) {
                SageMakerJobSupport.requireInputObjects(s3Service, SageMakerService.text(input.path("S3Input"), "S3Uri"),
                        region, SageMakerService.text(request, "RoleArn"));
            }
        }
    }

    private ObjectNode definition(JsonNode request) {
        JsonNode modeled = SageMakerRequestShapes.modeledProcessingJob(request);
        ObjectNode definition = mapper.createObjectNode();
        for (String member : DESCRIBED_MEMBERS) {
            if (modeled.has(member)) {
                definition.set(member, modeled.get(member));
            }
        }
        definition.path("ProcessingInputs").forEach(SageMakerProcessingService::defaultAppManaged);
        definition.path("ProcessingOutputConfig").path("Outputs")
                .forEach(SageMakerProcessingService::defaultAppManaged);
        ObjectNode cluster = (ObjectNode) definition.at("/ProcessingResources/ClusterConfig");
        if (!cluster.has("InstancePreferences") && !cluster.has("InstanceCount")) {
            cluster.put("InstanceCount", 1);
        }
        if (!definition.has("StoppingCondition")) {
            definition.putObject("StoppingCondition").put("MaxRuntimeInSeconds", DEFAULT_MAX_RUNTIME_SECONDS);
        }
        return definition;
    }

    private static void defaultAppManaged(JsonNode holder) {
        if (!holder.has("AppManaged")) {
            ((ObjectNode) holder).put("AppManaged", false);
        }
    }

    /** Whether the application moves the data of an input or output itself, rather than SageMaker. */
    static boolean appManaged(JsonNode holder) {
        return JsonNodes.asBoolean(holder.path("AppManaged"), false);
    }

    /** The type a job runs on: the one it names, or the first it prefers, as capacity never runs out here. */
    static String selectedInstanceType(JsonNode definition) {
        JsonNode cluster = definition.path("ProcessingResources").path("ClusterConfig");
        return SageMakerService.text(cluster.has("InstanceType") ? cluster
                : cluster.path("InstancePreferences").path(0), "InstanceType");
    }

    private static void putSummary(SageMakerProcessingJob job, ObjectNode out) {
        out.put("ProcessingJobName", job.processingJobName);
        out.put("ProcessingJobArn", job.processingJobArn);
        out.put("ProcessingJobStatus", job.processingJobStatus);
        out.put("CreationTime", EpochSeconds.fromMillis(job.creationTime));
        out.put("LastModifiedTime", EpochSeconds.fromMillis(job.lastModifiedTime));
        if (job.processingEndTime > 0) {
            out.put("ProcessingEndTime", EpochSeconds.fromMillis(job.processingEndTime));
        }
        JsonNodes.putIfPresent(out, "ExitMessage", job.exitMessage);
        JsonNodes.putIfPresent(out, "FailureReason", job.failureReason);
    }
}

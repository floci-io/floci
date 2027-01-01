package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.SageMakerTransformRunner.Outcome;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.aws.services.sagemaker.model.SageMakerTransformJob;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.FAILED;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.IN_PROGRESS;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.STOPPED;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.STOPPING;
import static io.floci.aws.services.sagemaker.SageMakerJobSupport.key;
import static io.floci.aws.services.sagemaker.SageMakerService.validation;

/**
 * SageMaker batch transform jobs. {@link SageMakerTransformRunner} runs each in its model container and is the only
 * one to end a job: StopTransformJob marks it {@code Stopping} and the run that reads it ends it {@code Stopped}.
 */
@ApplicationScoped
public class SageMakerTransformService {

    private static final Logger LOG = Logger.getLogger(SageMakerTransformService.class);

    private static final String RESOURCE_TYPE = "transform-job";
    private static final int DEFAULT_LIST_LIMIT = 10;
    private static final int MAX_PAYLOAD_MB = 100;
    private static final List<String> DESCRIBED_MEMBERS = List.of("ModelName", "MaxConcurrentTransforms",
            "ModelClientConfig", "MaxPayloadInMB", "BatchStrategy", "Environment", "TransformInput",
            "TransformOutput", "TransformResources", "DataProcessing", "ExperimentConfig");

    private final StorageBackend<String, SageMakerTransformJob> jobs;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;
    private final SageMakerService sageMakerService;
    private final S3Service s3Service;
    private final SageMakerTransformRunner runner;
    private final Clock clock;

    @Inject
    public SageMakerTransformService(StorageFactory storageFactory, RegionResolver regionResolver,
                                     ObjectMapper mapper, SageMakerService sageMakerService, S3Service s3Service,
                                     SageMakerTransformRunner runner) {
        this(storageFactory.create("sagemaker", "sagemaker-transform-jobs.json",
                        new TypeReference<Map<String, SageMakerTransformJob>>() {}),
                regionResolver, mapper, sageMakerService, s3Service, runner, Clock.systemUTC());
    }

    SageMakerTransformService(StorageBackend<String, SageMakerTransformJob> jobs, RegionResolver regionResolver,
                              ObjectMapper mapper, SageMakerService sageMakerService, S3Service s3Service,
                              SageMakerTransformRunner runner, Clock clock) {
        this.jobs = jobs;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
        this.sageMakerService = sageMakerService;
        this.s3Service = s3Service;
        this.runner = runner;
        this.clock = clock;
    }

    public synchronized ObjectNode createTransformJob(JsonNode sent, String region) {
        SageMakerRequestShapes.checkTransformJob("CreateTransformJob", sent);
        JsonNode request = JsonNodes.withoutNulls(sent);
        requireRunnable(request);

        String account = regionResolver.getAccountId();
        String name = SageMakerService.text(request, "TransformJobName");
        String arn = AwsArnUtils.Arn.of("sagemaker", region, account, RESOURCE_TYPE + "/" + name).toString();
        if (jobs.get(key(region, name)).isPresent()) {
            throw SageMakerJobSupport.duplicateJob(arn);
        }

        String modelName = SageMakerService.text(request, "ModelName");
        ModelResource model = sageMakerService.model(region, modelName)
                .orElseThrow(() -> validation("Could not find model \"" + modelName + "\"."));
        if (SageMakerModelContainers.isMultiContainer(model)) {
            throw validation("ModelName \"" + modelName
                    + "\" has more than one container, which is not supported by Floci.");
        }
        String image = SageMakerEndpointManager.string(model.primaryContainer.get("Image"));
        if (image == null || image.isBlank()) {
            throw validation("Model \"" + modelName + "\" is missing PrimaryContainer.Image.");
        }

        SageMakerJobSupport.requireInputObjects(s3Service,
                request.at("/TransformInput/DataSource/S3DataSource/S3Uri").asString(), region, model.executionRoleArn);

        SageMakerTransformJob job = new SageMakerTransformJob();
        job.transformJobName = name;
        job.transformJobArn = arn;
        job.runId = UUID.randomUUID().toString();
        job.transformJobStatus = IN_PROGRESS;
        job.creationTime = clock.millis();
        job.lastModifiedTime = job.creationTime;
        job.region = region;
        job.accountId = account;
        job.definition = SageMakerService.map(definition(request));
        job.tags = SageMakerService.tagsFromList(request.path("Tags"));
        jobs.put(key(region, name), job);

        Map<String, Object> primaryContainer = copyContainer(model.primaryContainer);
        try {
            runner.runAsync(job, primaryContainer, this);
        } catch (RejectedExecutionException e) {
            jobs.delete(key(region, name));
            LOG.warnv("Transform job {0} was not started: Floci is being reset or is shutting down", name);
            throw new AwsException("ServiceUnavailable", "The transform job could not be started. Try again.", 503);
        }
        ObjectNode out = mapper.createObjectNode();
        out.put("TransformJobArn", arn);
        return out;
    }

    public synchronized ObjectNode describeTransformJob(JsonNode request, String region) {
        SageMakerRequestShapes.checkTransformJob("DescribeTransformJob", request);
        String name = SageMakerService.text(request, "TransformJobName");
        SageMakerTransformJob job = jobs.get(key(region, name))
                .orElseThrow(() -> SageMakerJobSupport.jobNotFound(name));
        ObjectNode out = mapper.valueToTree(job.definition);
        out.put("TransformJobName", job.transformJobName);
        out.put("TransformJobArn", job.transformJobArn);
        out.put("TransformJobStatus", job.transformJobStatus);
        out.put("CreationTime", EpochSeconds.fromMillis(job.creationTime));
        if (job.transformStartTime > 0) {
            out.put("TransformStartTime", EpochSeconds.fromMillis(job.transformStartTime));
        }
        if (job.transformEndTime > 0) {
            out.put("TransformEndTime", EpochSeconds.fromMillis(job.transformEndTime));
        }
        JsonNodes.putIfPresent(out, "FailureReason", job.failureReason);
        return out;
    }

    public synchronized ObjectNode listTransformJobs(JsonNode request, String region) {
        SageMakerRequestShapes.checkTransformJob("ListTransformJobs", request);
        PaginatedResult<SageMakerTransformJob> page = SageMakerJobSupport.listJobs(
                jobs, regionResolver, request, region, "ListTransformJobs", "Descending", DEFAULT_LIST_LIMIT,
                job -> job.transformJobName, job -> job.transformJobStatus,
                job -> job.creationTime, job -> job.lastModifiedTime);

        ObjectNode out = mapper.createObjectNode();
        ArrayNode summaries = out.putArray("TransformJobSummaries");
        page.items().forEach(job -> putSummary(job, summaries.addObject()));
        if (page.nextToken() != null) {
            out.put("NextToken", page.nextToken());
        }
        return out;
    }

    public synchronized ObjectNode stopTransformJob(JsonNode request, String region) {
        SageMakerRequestShapes.checkTransformJob("StopTransformJob", request);
        String name = SageMakerService.text(request, "TransformJobName");
        SageMakerTransformJob job = jobs.get(key(region, name))
                .orElseThrow(() -> SageMakerJobSupport.jobNotFoundForUpdate(name));
        switch (job.transformJobStatus) {
            case IN_PROGRESS -> {
                job.transformJobStatus = STOPPING;
                job.lastModifiedTime = clock.millis();
                jobs.put(key(region, name), job);
                runner.stop(job);
            }
            case STOPPING -> LOG.debugv("Transform job {0} is already stopping", name);
            default -> throw validation("The request was rejected because the transform job is in status "
                    + job.transformJobStatus + ".");
        }
        return mapper.createObjectNode();
    }

    boolean supportsArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "sagemaker", RESOURCE_TYPE);
    }

    synchronized Map<String, String> storedTags(String arn) {
        return SageMakerJobSupport.storedTags(jobs, regionResolver, arn, job -> job.tags);
    }

    synchronized ObjectNode addTags(JsonNode request, String region) {
        SageMakerService.validateTagList(request, true);
        SageMakerTransformJob job = SageMakerJobSupport.taggedJob(jobs, regionResolver, request, region);
        SageMakerService.mergeTags(job.tags, request);
        jobs.put(key(region, job.transformJobName), job);
        return SageMakerJobSupport.tagsResponse(mapper, job.tags);
    }

    synchronized ObjectNode listTags(JsonNode request, String region) {
        return SageMakerJobSupport.tagsResponse(
                mapper, SageMakerJobSupport.taggedJob(jobs, regionResolver, request, region).tags);
    }

    synchronized ObjectNode deleteTags(JsonNode request, String region) {
        SageMakerTransformJob job = SageMakerJobSupport.taggedJob(jobs, regionResolver, request, region);
        JsonNodes.asTexts(request.path("TagKeys")).forEach(job.tags::remove);
        jobs.put(key(region, job.transformJobName), job);
        return mapper.createObjectNode();
    }

    synchronized boolean jobStarted(SageMakerTransformJob run) {
        Optional<SageMakerTransformJob> stored = stored(run);
        stored.ifPresent(job -> {
            job.transformStartTime = clock.millis();
            job.lastModifiedTime = job.transformStartTime;
            putInAccount(jobs, job.accountId, key(job.region, job.transformJobName), job);
        });
        return stored.isPresent();
    }

    synchronized void jobEnded(SageMakerTransformJob run, Outcome outcome) {
        SageMakerTransformJob job = stored(run).orElse(null);
        if (job == null) {
            LOG.debugv("SageMaker transform job {0} is no longer stored; discarding its outcome",
                    run.transformJobName);
            return;
        }
        boolean stopping = STOPPING.equals(job.transformJobStatus);
        if (outcome.halted() && !stopping) {
            return;
        }
        end(job, stopping ? STOPPED : outcome.status(), stopping ? null : outcome.failureReason());
        putInAccount(jobs, job.accountId, key(job.region, job.transformJobName), job);
    }

    synchronized void finishInterruptedJobs() {
        boolean interrupted = SageMakerJobSupport.finishInterruptedJobs(
                jobs, regionResolver, job -> job.transformJobStatus,
                (job, stopping) -> end(job, stopping ? STOPPED : FAILED,
                        stopping ? null : "Floci restarted before the transform job finished."),
                "transform", LOG);
        if (interrupted) {
            runner.removeLeftoversAsync();
        }
    }

    private void end(SageMakerTransformJob job, String status, String failureReason) {
        job.transformJobStatus = status;
        job.failureReason = failureReason;
        job.transformEndTime = clock.millis();
        job.lastModifiedTime = job.transformEndTime;
    }

    private Optional<SageMakerTransformJob> stored(SageMakerTransformJob run) {
        return getInAccount(jobs, run.accountId, key(run.region, run.transformJobName))
                .filter(job -> run.runId.equals(job.runId));
    }

    private static void requireRunnable(JsonNode request) {
        JsonNode input = request.path("TransformInput");
        JsonNode s3Data = input.path("DataSource").path("S3DataSource");
        String s3DataType = SageMakerService.text(s3Data, "S3DataType");
        if (!"S3Prefix".equals(s3DataType)) {
            throw validation("TransformInput.DataSource.S3DataSource.S3DataType " + s3DataType
                    + " is not supported by Floci; only S3Prefix is supported.");
        }
        SageMakerService.requiredS3Uri("TransformInput.DataSource.S3DataSource.S3Uri",
                SageMakerService.text(s3Data, "S3Uri"), "ValidationException");
        SageMakerService.requiredS3Uri("TransformOutput.S3OutputPath",
                SageMakerService.text(request.path("TransformOutput"), "S3OutputPath"), "ValidationException");

        String splitType = SageMakerService.text(input, "SplitType");
        if ("RecordIO".equals(splitType) || "TFRecord".equals(splitType)) {
            throw validation("TransformInput.SplitType " + splitType + " is not supported by Floci.");
        }
        if (request.has("DataCaptureConfig")) {
            throw validation("DataCaptureConfig is not supported by Floci.");
        }
        if (request.has("DataProcessing")) {
            JsonNode processing = request.path("DataProcessing");
            String inputFilter = SageMakerService.text(processing, "InputFilter");
            if (inputFilter != null && !"$".equals(inputFilter)) {
                throw validation("DataProcessing.InputFilter other than \"$\" is not supported by Floci.");
            }
            String outputFilter = SageMakerService.text(processing, "OutputFilter");
            if (outputFilter != null && !"$".equals(outputFilter)) {
                throw validation("DataProcessing.OutputFilter other than \"$\" is not supported by Floci.");
            }
            String joinSource = SageMakerService.text(processing, "JoinSource");
            if (joinSource != null && !"None".equals(joinSource)) {
                throw validation("DataProcessing.JoinSource other than \"None\" is not supported by Floci.");
            }
        }
        if (request.has("MaxPayloadInMB")) {
            int maxPayload = request.path("MaxPayloadInMB").asInt();
            if (maxPayload > MAX_PAYLOAD_MB) {
                throw validation("MaxPayloadInMB cannot be greater than " + MAX_PAYLOAD_MB + ".");
            }
            if (maxPayload > 0 && request.has("MaxConcurrentTransforms")) {
                int maxConcurrent = request.path("MaxConcurrentTransforms").asInt();
                if (maxConcurrent > 0 && (long) maxConcurrent * maxPayload > MAX_PAYLOAD_MB) {
                    throw validation("MaxConcurrentTransforms * MaxPayloadInMB cannot exceed "
                            + MAX_PAYLOAD_MB + ".");
                }
            }
        }
    }

    private ObjectNode definition(JsonNode request) {
        JsonNode modeled = SageMakerRequestShapes.modeledTransformJob(request);
        ObjectNode definition = mapper.createObjectNode();
        for (String member : DESCRIBED_MEMBERS) {
            if (modeled.has(member)) {
                definition.set(member, modeled.get(member));
            }
        }
        return definition;
    }

    private static Map<String, Object> copyContainer(Map<String, Object> primaryContainer) {
        Map<String, Object> copy = new LinkedHashMap<>(primaryContainer);
        if (copy.get("Environment") instanceof Map<?, ?> env) {
            copy.put("Environment", new LinkedHashMap<>(env));
        }
        return copy;
    }

    private static void putSummary(SageMakerTransformJob job, ObjectNode out) {
        out.put("TransformJobName", job.transformJobName);
        out.put("TransformJobArn", job.transformJobArn);
        out.put("TransformJobStatus", job.transformJobStatus);
        out.put("CreationTime", EpochSeconds.fromMillis(job.creationTime));
        out.put("LastModifiedTime", EpochSeconds.fromMillis(job.lastModifiedTime));
        if (job.transformEndTime > 0) {
            out.put("TransformEndTime", EpochSeconds.fromMillis(job.transformEndTime));
        }
        JsonNodes.putIfPresent(out, "FailureReason", job.failureReason);
    }
}

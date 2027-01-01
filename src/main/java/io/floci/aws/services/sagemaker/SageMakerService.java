package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.sagemaker.SageMakerTrainingRunner.InterruptedContainer;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointConfigResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.SecondaryStatusTransition;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.deleteInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;

@ApplicationScoped
public class SageMakerService {
    private static final Logger LOG = Logger.getLogger(SageMakerService.class);
    static final int DEFAULT_LIMIT = 100;
    private static final int MAX_TAGS = 50;
    static final int MAX_RESULTS_CEILING = 100;
    private static final ObjectMapper STATIC_MAPPER = JacksonConfig.jsonMapper();

    private final StorageBackend<String, ModelResource> modelStore;
    private final StorageBackend<String, EndpointConfigResource> endpointConfigStore;
    private final StorageBackend<String, EndpointResource> endpointStore;
    private final StorageBackend<String, TrainingJobResource> trainingJobStore;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;
    private final SageMakerEndpointManager endpointManager;
    private final SageMakerTrainingRunner trainingRunner;
    private final Clock clock;
    private final SageMakerEventPublisher eventPublisher;

    @Inject
    public SageMakerService(StorageFactory storageFactory, RegionResolver regionResolver, ObjectMapper mapper,
                            SageMakerEndpointManager endpointManager, SageMakerTrainingRunner trainingRunner,
                            SageMakerEventPublisher eventPublisher) {
        this(storageFactory.create("sagemaker", "sagemaker-models.json", new TypeReference<Map<String, ModelResource>>() {}),
                storageFactory.create("sagemaker", "sagemaker-endpoint-configs.json", new TypeReference<Map<String, EndpointConfigResource>>() {}),
                storageFactory.create("sagemaker", "sagemaker-endpoints.json", new TypeReference<Map<String, EndpointResource>>() {}),
                storageFactory.create("sagemaker", "sagemaker-training-jobs.json", new TypeReference<Map<String, TrainingJobResource>>() {}),
                regionResolver, mapper, endpointManager, trainingRunner, Clock.systemUTC(), eventPublisher);
    }

    SageMakerService(StorageBackend<String, ModelResource> modelStore,
                     StorageBackend<String, EndpointConfigResource> endpointConfigStore,
                     StorageBackend<String, EndpointResource> endpointStore,
                     StorageBackend<String, TrainingJobResource> trainingJobStore,
                     RegionResolver regionResolver,
                     ObjectMapper mapper,
                     SageMakerEndpointManager endpointManager,
                     SageMakerTrainingRunner trainingRunner) {
        this(modelStore, endpointConfigStore, endpointStore, trainingJobStore, regionResolver, mapper, endpointManager,
                trainingRunner, Clock.systemUTC());
    }

    SageMakerService(StorageBackend<String, ModelResource> modelStore,
                     StorageBackend<String, EndpointConfigResource> endpointConfigStore,
                     StorageBackend<String, EndpointResource> endpointStore,
                     StorageBackend<String, TrainingJobResource> trainingJobStore,
                     RegionResolver regionResolver,
                     ObjectMapper mapper,
                     SageMakerEndpointManager endpointManager,
                     SageMakerTrainingRunner trainingRunner,
                     Clock clock) {
        this(modelStore, endpointConfigStore, endpointStore, trainingJobStore, regionResolver, mapper,
                endpointManager, trainingRunner, clock, null);
    }

    private SageMakerService(StorageBackend<String, ModelResource> modelStore,
                             StorageBackend<String, EndpointConfigResource> endpointConfigStore,
                             StorageBackend<String, EndpointResource> endpointStore,
                             StorageBackend<String, TrainingJobResource> trainingJobStore,
                             RegionResolver regionResolver,
                             ObjectMapper mapper,
                             SageMakerEndpointManager endpointManager,
                             SageMakerTrainingRunner trainingRunner,
                             Clock clock,
                             SageMakerEventPublisher eventPublisher) {
        this.modelStore = modelStore;
        this.endpointConfigStore = endpointConfigStore;
        this.endpointStore = endpointStore;
        this.trainingJobStore = trainingJobStore;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
        this.endpointManager = endpointManager;
        this.trainingRunner = trainingRunner;
        this.clock = clock;
        this.eventPublisher = eventPublisher;
    }

    public synchronized ObjectNode createModel(JsonNode request, String region) {
        String name = required(request, "ModelName");
        if (model(region, name).isPresent()) {
            throw new AwsException("ValidationException", "Cannot create already existing model \"" + name + "\".", 400);
        }
        JsonNode primary = request.path("PrimaryContainer");
        JsonNode containers = request.path("Containers");
        boolean hasContainers = containers.isArray() && !containers.isEmpty() && containers.get(0).isObject();
        if (!primary.isObject() && !hasContainers) {
            throw validation("PrimaryContainer or Containers is required");
        }
        ModelResource model = new ModelResource();
        model.modelName = name;
        model.modelArn = arn(region, "model/" + name);
        model.executionRoleArn = text(request, "ExecutionRoleArn");
        model.creationTime = nowMillis();
        model.region = region;
        model.accountId = regionResolver.getAccountId();
        model.primaryContainer = primary.isObject() ? map(primary) : map(containers.get(0));
        model.containers = listMap(containers);
        model.tags = tagsFromList(request.path("Tags"));
        modelStore.put(regionKey(region, name), model);
        ObjectNode out = mapper.createObjectNode();
        out.put("ModelArn", model.modelArn);
        return out;
    }

    public ObjectNode describeModel(JsonNode request, String region) {
        String name = required(request, "ModelName");
        ModelResource m = model(region, name).orElseThrow(() -> validation("Could not find model \"" + name + "\"."));
        ObjectNode out = mapper.createObjectNode();
        out.put("ModelName", m.modelName);
        out.put("ModelArn", m.modelArn);
        out.set("PrimaryContainer", mapper.valueToTree(m.primaryContainer));
        if (!m.containers.isEmpty()) {
            out.set("Containers", mapper.valueToTree(m.containers));
        }
        if (m.executionRoleArn != null) {
            out.put("ExecutionRoleArn", m.executionRoleArn);
        }
        out.put("CreationTime", EpochSeconds.fromMillis(m.creationTime));
        return out;
    }

    public synchronized ObjectNode deleteModel(JsonNode request, String region) {
        String name = required(request, "ModelName");
        model(region, name).orElseThrow(() -> validation("Could not find model \"" + name + "\"."));
        modelStore.delete(regionKey(region, name));
        return mapper.createObjectNode();
    }

    public ObjectNode listModels(JsonNode request, String region) {
        SortOptions sort = sortOptions(request, "CreationTime", "Descending", "Name", "CreationTime");
        String sortBy = sort.sortBy();
        String sortOrder = sort.sortOrder();
        Comparator<ModelResource> comparator = modelComparator(sortBy, sortOrder);
        List<ModelResource> models = modelStore.scan(k -> k.startsWith(region + "::")).stream().sorted(comparator).toList();
        String nameContains = text(request, "NameContains");
        if (nameContains != null && !nameContains.isBlank()) {
            models = models.stream().filter(m -> m.modelName.contains(nameContains)).toList();
        }
        Instant createdAfter = AwsJsonTimestamp.epochSeconds(request, "CreationTimeAfter", "SerializationException");
        if (createdAfter != null) {
            models = models.stream().filter(m -> m.creationTime >= createdAfter.toEpochMilli()).toList();
        }
        Instant createdBefore = AwsJsonTimestamp.epochSeconds(request, "CreationTimeBefore", "SerializationException");
        if (createdBefore != null) {
            models = models.stream().filter(m -> m.creationTime < createdBefore.toEpochMilli()).toList();
        }
        String creationTimes = createdAfter == null && createdBefore == null ? ""
                : createdAfter + "/" + createdBefore;
        return paginate(models, request, sortBy, sortOrder,
                new CursorScope("ListModels", region,
                        nameContains == null || nameContains.isBlank() ? "" : nameContains, "", creationTimes),
                m -> modelCursor(m, sortBy, sortOrder),
                m -> modelAnchor(m, sortBy), comparator, (m, n) -> {
            n.put("ModelName", m.modelName);
            n.put("ModelArn", m.modelArn);
            n.put("CreationTime", EpochSeconds.fromMillis(m.creationTime));
        }, "Models");
    }

    public synchronized ObjectNode createEndpointConfig(JsonNode request, String region) {
        String name = required(request, "EndpointConfigName");
        if (endpointConfig(region, name).isPresent()) {
            throw new AwsException("ValidationException", "Cannot create already existing endpoint configuration \"" + name + "\".", 400);
        }
        List<Map<String, Object>> variants = listMap(request.path("ProductionVariants"));
        if (variants.isEmpty()) {
            throw validation("ProductionVariants is required");
        }
        for (Map<String, Object> v : variants) {
            String modelName = SageMakerEndpointManager.string(v.get("ModelName"));
            if (modelName == null || modelName.isBlank()) {
                throw validation("ProductionVariants.ModelName is required");
            }
            if (model(region, modelName).isEmpty()) {
                throw validation("Could not find model \"" + modelName + "\".");
            }
        }
        JsonNode async = request.path("AsyncInferenceConfig");
        boolean asynchronous = !async.isMissingNode() && !async.isNull();
        if (asynchronous) {
            SageMakerRequestShapes.checkAsyncInferenceConfig(async);
            requireS3Path(async, "S3OutputPath");
            requireS3Path(async, "S3FailurePath");
        }
        EndpointConfigResource cfg = new EndpointConfigResource();
        cfg.endpointConfigName = name;
        cfg.asyncInferenceConfig = asynchronous ? map(async) : null;
        cfg.endpointConfigArn = arn(region, "endpoint-config/" + name);
        cfg.productionVariants = variants;
        cfg.creationTime = nowMillis();
        cfg.region = region;
        cfg.accountId = regionResolver.getAccountId();
        cfg.tags = tagsFromList(request.path("Tags"));
        endpointConfigStore.put(regionKey(region, name), cfg);
        ObjectNode out = mapper.createObjectNode();
        out.put("EndpointConfigArn", cfg.endpointConfigArn);
        return out;
    }

    public ObjectNode describeEndpointConfig(JsonNode request, String region) {
        String name = required(request, "EndpointConfigName");
        EndpointConfigResource cfg = endpointConfig(region, name)
                .orElseThrow(() -> validation("Could not find endpoint configuration \"" + name + "\"."));
        ObjectNode out = mapper.createObjectNode();
        out.put("EndpointConfigName", cfg.endpointConfigName);
        out.put("EndpointConfigArn", cfg.endpointConfigArn);
        out.set("ProductionVariants", mapper.valueToTree(cfg.productionVariants));
        if (cfg.asyncInferenceConfig != null) {
            out.set("AsyncInferenceConfig", mapper.valueToTree(cfg.asyncInferenceConfig));
        }
        out.put("CreationTime", EpochSeconds.fromMillis(cfg.creationTime));
        return out;
    }

    public synchronized ObjectNode deleteEndpointConfig(JsonNode request, String region) {
        String name = required(request, "EndpointConfigName");
        endpointConfig(region, name).orElseThrow(() -> validation("Could not find endpoint configuration \"" + name + "\"."));
        endpointConfigStore.delete(regionKey(region, name));
        return mapper.createObjectNode();
    }

    public ObjectNode listEndpointConfigs(JsonNode request, String region) {
        SortOptions sort = sortOptions(request, "CreationTime", "Descending", "Name", "CreationTime");
        String sortBy = sort.sortBy();
        String sortOrder = sort.sortOrder();
        Comparator<EndpointConfigResource> comparator = endpointConfigComparator(sortBy, sortOrder);
        List<EndpointConfigResource> configs = endpointConfigStore.scan(k -> k.startsWith(region + "::")).stream()
                .sorted(comparator).toList();
        return paginate(configs, request, sortBy, sortOrder,
                new CursorScope("ListEndpointConfigs", region, "", ""),
                c -> endpointConfigCursor(c, sortBy, sortOrder),
                c -> endpointConfigAnchor(c, sortBy), comparator, (c, n) -> {
            n.put("EndpointConfigName", c.endpointConfigName);
            n.put("EndpointConfigArn", c.endpointConfigArn);
            n.put("CreationTime", EpochSeconds.fromMillis(c.creationTime));
        }, "EndpointConfigs");
    }

    public ObjectNode createEndpoint(JsonNode request, String region) {
        return withStateEvents(() -> createEndpointLocked(request, region));
    }

    private ObjectNode createEndpointLocked(JsonNode request, String region) {
        String name = required(request, "EndpointName");
        if (endpoint(region, name).isPresent()) {
            throw new AwsException("ValidationException", "Cannot create already existing endpoint \"" + name + "\".", 400);
        }
        String cfgName = required(request, "EndpointConfigName");
        EndpointConfigResource config = endpointConfig(region, cfgName)
                .orElseThrow(() -> validation("Could not find endpoint configuration \"" + cfgName + "\"."));
        EndpointResource ep = new EndpointResource();
        ep.endpointName = name;
        ep.endpointArn = endpointArn(regionResolver.getAccountId(), region, name);
        ep.endpointConfigName = cfgName;
        ep.asyncInferenceConfig = config.asyncInferenceConfig;
        ep.endpointStatus = "Creating";
        ep.creationTime = nowMillis();
        ep.lastModifiedTime = ep.creationTime;
        ep.region = region;
        ep.accountId = regionResolver.getAccountId();
        ep.tags = tagsFromList(request.path("Tags"));
        ep.generation = 1;
        endpointStore.put(regionKey(region, name), ep);
        queueEndpointStateChange(ep, null);
        endpointManager.startEndpointAsync(startRun(ep), this);
        ObjectNode out = mapper.createObjectNode();
        out.put("EndpointArn", ep.endpointArn);
        return out;
    }

    public ObjectNode updateEndpoint(JsonNode request, String region) {
        return withStateEvents(() -> updateEndpointLocked(request, region));
    }

    private ObjectNode updateEndpointLocked(JsonNode request, String region) {
        String name = required(request, "EndpointName");
        EndpointResource ep = endpoint(region, name).orElseThrow(() -> validation("Could not find endpoint \"" + name + "\"."));
        String cfgName = required(request, "EndpointConfigName");
        EndpointConfigResource config = endpointConfig(region, cfgName)
                .orElseThrow(() -> validation("Could not find endpoint configuration \"" + cfgName + "\"."));
        if ("Deleting".equals(ep.endpointStatus)) {
            throw validation("Cannot update endpoint \"" + name + "\" while it is deleting.");
        }
        // The async start replaces the preceding container in prepareStart. Don't wait for Docker
        // while holding the service monitor, which protects unrelated SageMaker API calls.
        ep.endpointConfigName = cfgName;
        ep.asyncInferenceConfig = config.asyncInferenceConfig;
        String previousStatus = ep.endpointStatus;
        ep.endpointStatus = "Creating";
        ep.failureReason = null;
        ep.containerId = null;
        ep.lastModifiedTime = nowMillis();
        ep.generation++;
        endpointStore.put(regionKey(region, name), ep);
        queueEndpointStateChange(ep, previousStatus);
        endpointManager.startEndpointAsync(startRun(ep), this);
        ObjectNode out = mapper.createObjectNode();
        out.put("EndpointArn", ep.endpointArn);
        return out;
    }

    public ObjectNode describeEndpoint(JsonNode request, String region) {
        String name = required(request, "EndpointName");
        EndpointResource ep = endpoint(region, name).orElseThrow(() -> validation("Could not find endpoint \"" + name + "\"."));
        ObjectNode out = mapper.createObjectNode();
        out.put("EndpointName", ep.endpointName);
        out.put("EndpointArn", ep.endpointArn);
        out.put("EndpointConfigName", ep.endpointConfigName);
        out.put("EndpointStatus", ep.endpointStatus);
        if (ep.failureReason != null) {
            out.put("FailureReason", ep.failureReason);
        }
        out.put("CreationTime", EpochSeconds.fromMillis(ep.creationTime));
        out.put("LastModifiedTime", EpochSeconds.fromMillis(ep.lastModifiedTime));
        return out;
    }

    public ObjectNode deleteEndpoint(JsonNode request, String region) {
        String name = required(request, "EndpointName");
        EndpointResource removal;
        Object resetGeneration;
        synchronized (this) {
            resetGeneration = endpointManager.resetGeneration();
            EndpointResource ep = endpoint(region, name)
                    .orElseThrow(() -> validation("Could not find endpoint \"" + name + "\"."));
            String previousStatus = ep.endpointStatus;
            ep.endpointStatus = "Deleting";
            ep.lastModifiedTime = nowMillis();
            // Refuse a start's result from before this deletion.
            ep.generation++;
            endpointStore.put(regionKey(region, name), ep);
            queueEndpointStateChange(ep, previousStatus);
            removal = startRun(ep);
        }
        publishStateChanges();
        // Docker can take seconds to stop. Keep the Deleting record reserved, but let other APIs run.
        endpointManager.stopEndpoint(removal, resetGeneration);
        synchronized (this) {
            EndpointResource current = endpoint(region, name).orElse(null);
            // Reset can wipe the old record while the stop is pending; never delete a replacement.
            if (resetGeneration == endpointManager.resetGeneration() && current != null
                    && "Deleting".equals(current.endpointStatus) && current.generation == removal.generation
                    && current.creationTime == removal.creationTime) {
                endpointStore.delete(regionKey(region, name));
            }
        }
        return mapper.createObjectNode();
    }

    public ObjectNode listEndpoints(JsonNode request, String region) {
        SortOptions sort = sortOptions(request, "CreationTime", "Descending", "Name", "CreationTime", "Status");
        String sortBy = sort.sortBy();
        String sortOrder = sort.sortOrder();
        Comparator<EndpointResource> comparator = endpointComparator(sortBy, sortOrder);
        List<EndpointResource> endpoints = endpointStore.scan(k -> k.startsWith(region + "::")).stream()
                .map(SageMakerService::endpointListSnapshot)
                .sorted(comparator).toList();
        return paginate(endpoints, request, sortBy, sortOrder,
                new CursorScope("ListEndpoints", region, "", ""),
                e -> endpointCursor(e, sortBy, sortOrder),
                e -> endpointAnchor(e, sortBy), comparator, (e, n) -> {
            n.put("EndpointName", e.endpointName);
            n.put("EndpointArn", e.endpointArn);
            n.put("EndpointStatus", e.endpointStatus);
            n.put("CreationTime", EpochSeconds.fromMillis(e.creationTime));
            n.put("LastModifiedTime", EpochSeconds.fromMillis(e.lastModifiedTime));
        }, "Endpoints");
    }

    public ObjectNode createTrainingJob(JsonNode request, String region) {
        return withStateEvents(() -> createTrainingJobLocked(request, region));
    }

    private ObjectNode createTrainingJobLocked(JsonNode request, String region) {
        String name = required(request, "TrainingJobName");
        if (trainingJob(region, name).isPresent()) {
            throw new AwsException("ResourceInUse", "Training job already exists: " + name, 400);
        }
        if (!request.path("AlgorithmSpecification").isObject() || text(request.path("AlgorithmSpecification"), "TrainingImage") == null) {
            throw validation("AlgorithmSpecification.TrainingImage is required");
        }
        if (!request.path("OutputDataConfig").isObject() || text(request.path("OutputDataConfig"), "S3OutputPath") == null) {
            throw validation("OutputDataConfig.S3OutputPath is required");
        }
        validateS3Uri(text(request.path("OutputDataConfig"), "S3OutputPath"), "OutputDataConfig.S3OutputPath");
        for (JsonNode channel : request.path("InputDataConfig")) {
            JsonNode s3DataSource = channel.path("DataSource").path("S3DataSource");
            if (s3DataSource.isObject()) {
                validateS3Uri(text(s3DataSource, "S3Uri"), "InputDataConfig[].DataSource.S3DataSource.S3Uri");
            }
        }
        SageMakerRequestShapes.checkTrainingEnvironment(request.get("Environment"));
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = name;
        job.trainingJobArn = arn(region, "training-job/" + name);
        job.trainingJobStatus = "InProgress";
        long now = nowMillis();
        job.creationTime = now;
        job.recordSecondaryStatus("Starting", now, null);
        job.region = region;
        job.accountId = regionResolver.getAccountId();
        job.roleArn = text(request, "RoleArn");
        job.algorithmSpecification = map(request.path("AlgorithmSpecification"));
        job.inputDataConfig = listMap(request.path("InputDataConfig"));
        job.outputDataConfig = map(request.path("OutputDataConfig"));
        job.environment = stringMap(request.path("Environment"));
        job.resourceConfig = map(request.path("ResourceConfig"));
        job.stoppingCondition = map(request.path("StoppingCondition"));
        job.hyperParameters = stringMap(request.path("HyperParameters"));
        job.tags = tagsFromList(request.path("Tags"));
        trainingJobStore.put(regionKey(region, name), job);
        queueTrainingStateChange(job, job.accountId, job.creationTime);
        trainingRunner.runAsync(job, this);
        ObjectNode out = mapper.createObjectNode();
        out.put("TrainingJobArn", job.trainingJobArn);
        return out;
    }

    public ObjectNode describeTrainingJob(JsonNode request, String region) {
        String name = required(request, "TrainingJobName");
        TrainingJobResource job = trainingJob(region, name).orElseThrow(() -> validation("Could not find training job \"" + name + "\"."));
        List<SecondaryStatusTransition> transitionsSnapshot;
        ObjectNode out;
        synchronized (job) {
            out = mapper.valueToTree(Map.of(
                    "TrainingJobName", job.trainingJobName,
                    "TrainingJobArn", job.trainingJobArn,
                    "TrainingJobStatus", job.trainingJobStatus,
                    "SecondaryStatus", job.secondaryStatus == null ? "" : job.secondaryStatus,
                    "AlgorithmSpecification", job.algorithmSpecification,
                    "InputDataConfig", job.inputDataConfig,
                    "OutputDataConfig", job.outputDataConfig,
                    "ResourceConfig", job.resourceConfig,
                    "StoppingCondition", job.stoppingCondition,
                    "CreationTime", EpochSeconds.fromMillis(job.creationTime)
            ));
            out.put("LastModifiedTime", EpochSeconds.fromMillis(lastModifiedOf(job)));
            if (job.roleArn != null) {
                out.put("RoleArn", job.roleArn);
            }
            if (job.hyperParameters != null && !job.hyperParameters.isEmpty()) {
                out.set("HyperParameters", mapper.valueToTree(job.hyperParameters));
            }
            transitionsSnapshot = job.secondaryStatusTransitionsSnapshot();
            if (job.trainingStartTime > 0) {
                out.put("TrainingStartTime", EpochSeconds.fromMillis(job.trainingStartTime));
            }
            if (job.trainingEndTime > 0) {
                out.put("TrainingEndTime", EpochSeconds.fromMillis(job.trainingEndTime));
            }
            if (job.failureReason != null) {
                out.put("FailureReason", job.failureReason);
            }
            if (job.modelArtifactsS3ModelArtifacts != null) {
                ObjectNode ma = mapper.createObjectNode();
                ma.put("S3ModelArtifacts", job.modelArtifactsS3ModelArtifacts);
                out.set("ModelArtifacts", ma);
            }
            if (!job.environment.isEmpty()) {
                out.set("Environment", mapper.valueToTree(job.environment));
            }
        }
        if (!transitionsSnapshot.isEmpty()) {
            ArrayNode transitions = mapper.createArrayNode();
            for (SecondaryStatusTransition transition : transitionsSnapshot) {
                ObjectNode item = mapper.createObjectNode();
                item.put("Status", transition.status);
                item.put("StartTime", EpochSeconds.fromMillis(transition.startTime));
                if (transition.endTime > 0) {
                    item.put("EndTime", EpochSeconds.fromMillis(transition.endTime));
                }
                if (transition.statusMessage != null) {
                    item.put("StatusMessage", transition.statusMessage);
                }
                transitions.add(item);
            }
            out.set("SecondaryStatusTransitions", transitions);
        }
        return out;
    }

    public ObjectNode listTrainingJobs(JsonNode request, String region) {
        SortOptions sort = sortOptions(request, "CreationTime", "Ascending", "Name", "CreationTime", "Status");
        String sortBy = sort.sortBy();
        String sortOrder = sort.sortOrder();
        Comparator<TrainingJobResource> comparator = trainingJobComparator(sortBy, sortOrder);
        List<TrainingJobResource> jobs = trainingJobStore.scan(k -> k.startsWith(region + "::")).stream()
                .map(SageMakerService::trainingJobListSnapshot)
                .sorted(comparator).toList();
        String nameContains = text(request, "NameContains");
        if (nameContains != null && !nameContains.isBlank()) {
            jobs = jobs.stream().filter(j -> j.trainingJobName.contains(nameContains)).toList();
        }
        String statusEquals = text(request, "StatusEquals");
        if (statusEquals != null && !statusEquals.isBlank()) {
            jobs = jobs.stream().filter(j -> statusEquals.equals(j.trainingJobStatus)).toList();
        }
        return paginate(jobs, request, sortBy, sortOrder,
                new CursorScope("ListTrainingJobs", region,
                        nameContains == null || nameContains.isBlank() ? "" : nameContains,
                        statusEquals == null || statusEquals.isBlank() ? "" : statusEquals),
                j -> trainingJobCursor(j, sortBy, sortOrder),
                j -> trainingJobAnchor(j, sortBy), comparator, (j, n) -> {
            n.put("TrainingJobName", j.trainingJobName);
            n.put("TrainingJobArn", j.trainingJobArn);
            n.put("TrainingJobStatus", j.trainingJobStatus);
            n.put("CreationTime", EpochSeconds.fromMillis(j.creationTime));
            if (j.trainingEndTime > 0) {
                n.put("TrainingEndTime", EpochSeconds.fromMillis(j.trainingEndTime));
            }
            n.put("LastModifiedTime", EpochSeconds.fromMillis(lastModifiedOf(j)));
        }, "TrainingJobSummaries");
    }

    public ObjectNode stopTrainingJob(JsonNode request, String region) {
        return withStateEvents(() -> stopTrainingJobLocked(request, region));
    }

    private ObjectNode stopTrainingJobLocked(JsonNode request, String region) {
        String name = required(request, "TrainingJobName");
        TrainingJobResource job = trainingJob(region, name).orElseThrow(() -> validation("Could not find training job \"" + name + "\"."));
        // A job already in a terminal state is left as-is rather than relabeled "Stopped" out
        // from under its real outcome. The runner ends the job once its container has stopped.
        if ("InProgress".equals(job.trainingJobStatus)) {
            trainingRunner.stop(job);
            job.trainingJobStatus = "Stopping";
            job.recordSecondaryStatus("Stopping", nowMillis(), null);
            trainingJobStore.put(regionKey(region, name), job);
            queueTrainingStateChange(job, regionResolver.getAccountId(), nowMillis());
        }
        return mapper.createObjectNode();
    }

    /**
     * The tags of the caller's model, endpoint configuration, endpoint or training job the ARN names, in the ARN's
     * Region, the ones {@code ListTags} reads, read in place and copied under the monitor {@code AddTags} and
     * {@code DeleteTags} change them under; empty for an ARN of another kind, account or Region, or naming nothing
     * this service holds. The kind is the resource part the ARN starts with, as its format names it.
     */
    public synchronized Map<String, String> storedTags(String arn) {
        String account = regionResolver.getAccountId();
        Optional<Named> named = named(arn).filter(resource -> account.equals(resource.account())
                && !resource.region().isBlank());
        if (named.isEmpty()) {
            return Map.of();
        }
        String key = regionKey(named.get().region(), named.get().name());
        Optional<Map<String, String>> tags = switch (named.get().kind()) {
            case "model" -> AccountAwareStorageBackend.readInAccount(modelStore, account, key).map(model -> model.tags);
            case "endpoint-config" -> AccountAwareStorageBackend.readInAccount(endpointConfigStore, account, key)
                    .map(config -> config.tags);
            case "endpoint" -> AccountAwareStorageBackend.readInAccount(endpointStore, account, key)
                    .map(endpoint -> endpoint.tags);
            case "training-job" -> AccountAwareStorageBackend.readInAccount(trainingJobStore, account, key)
                    .map(job -> job.tags);
            default -> Optional.empty();
        };
        return tags.<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    public synchronized ObjectNode addTags(JsonNode request) {
        String arn = required(request, "ResourceArn");
        validateTagList(request, true);
        mergeTags(resourceTags(arn), request);
        persistByArn(arn);
        ObjectNode out = mapper.createObjectNode();
        out.set("Tags", tagsArray(mapper, resourceTags(arn)));
        return out;
    }

    public ObjectNode listTags(JsonNode request) {
        String arn = required(request, "ResourceArn");
        ObjectNode out = mapper.createObjectNode();
        out.set("Tags", tagsArray(mapper, resourceTags(arn)));
        return out;
    }

    public synchronized ObjectNode deleteTags(JsonNode request) {
        String arn = required(request, "ResourceArn");
        Map<String, String> tags = resourceTags(arn);
        request.path("TagKeys").forEach(k -> tags.remove(JsonNodes.asText(k)));
        persistByArn(arn);
        return mapper.createObjectNode();
    }

    Optional<ModelResource> model(String region, String name) {
        return modelStore.get(regionKey(region, name));
    }

    Optional<EndpointConfigResource> endpointConfig(String region, String name) {
        return endpointConfigStore.get(regionKey(region, name));
    }

    public Optional<EndpointResource> endpoint(String region, String name) {
        return endpointStore.get(regionKey(region, name));
    }

    /** The endpoint of an account named outright, for a caller outside any request, as a Redshift session is. */
    public Optional<EndpointResource> endpoint(String accountId, String region, String name) {
        return getInAccount(endpointStore, accountId, regionKey(region, name));
    }

    Optional<TrainingJobResource> trainingJob(String region, String name) {
        return trainingJobStore.get(regionKey(region, name));
    }

    /** The name of the variant {@link #modelForEndpoint} takes the model of, empty when the configuration is gone. */
    Optional<String> firstVariant(EndpointResource ep) {
        return getInAccount(endpointConfigStore, ep.accountId, regionKey(ep.region, ep.endpointConfigName))
                .map(config -> config.productionVariants.getFirst().get("VariantName"))
                .map(String::valueOf);
    }

    /** The configuration that makes the endpoint an asynchronous one; empty for any other. */
    Optional<JsonNode> asyncInferenceConfig(EndpointResource ep) {
        return Optional.ofNullable(ep.asyncInferenceConfig).map(config -> mapper.<JsonNode>valueToTree(config));
    }

    private static void requireS3Path(JsonNode asyncInferenceConfig, String member) {
        String path = text(asyncInferenceConfig.path("OutputConfig"), member);
        if (path != null && !path.isEmpty()) {
            requiredS3Uri("AsyncInferenceConfig.OutputConfig." + member, path, "ValidationException");
        }
    }

    public ModelResource modelForEndpoint(EndpointResource ep) {
        EndpointConfigResource cfg = getInAccount(endpointConfigStore, ep.accountId, regionKey(ep.region, ep.endpointConfigName))
                .orElseThrow(() -> validation("Could not find endpoint configuration \"" + ep.endpointConfigName + "\"."));
        String modelName = String.valueOf(cfg.productionVariants.get(0).get("ModelName"));
        return getInAccount(modelStore, ep.accountId, regionKey(ep.region, modelName))
                .orElseThrow(() -> validation("Could not find model \"" + modelName + "\"."));
    }

    /**
     * Training workers do not survive a restart. Finish interrupted jobs before returning so waiters can exit.
     * Brings the persisted endpoints back after Floci restarts. Shutdown stops their containers
     * ({@link SageMakerEndpointManager#stopManagedContainers}), so an endpoint stored {@code InService}, or still
     * {@code Creating}, has nothing behind it. Each goes back to {@code Creating} and is started again from its
     * endpoint config and model, as {@code CreateEndpoint} starts one, which replaces a container a crash left
     * running: it reports {@code InService} once the container answers {@code /ping}, or {@code Failed} with the
     * reason. A {@code Failed} endpoint is left as it is, and one a crash left {@code Deleting} is deleted with its
     * container. Every endpoint is tried, and the ones that could not be restored are thrown together at the end.
     */
    public void restorePersistedRuntime() {
        withStateEvents(() -> {
            restorePersistedRuntimeLocked();
            return null;
        });
    }

    private void restorePersistedRuntimeLocked() {
        try {
            finishInterruptedTrainingJobs();
        } catch (RuntimeException e) {
            LOG.error("Failed to restore persisted SageMaker training jobs at startup", e);
        }
        if (endpointStore instanceof AccountAwareStorageBackend<EndpointResource> aware) {
            // Records from before stores were account-scoped belong to the default account; move them there, so the
            // restore writes and deletes the records the store reads.
            aware.migrateLegacyEntries(regionResolver.getDefaultAccountId(), key -> true,
                    ep -> regionKey(ep.region, ep.endpointName), ep -> true);
        }
        RuntimeException failure = null;
        for (AccountEntry<EndpointResource> entry : persistedEndpoints()) {
            EndpointResource ep = entry.value();
            try {
                restoreEndpoint(entry.accountId(), entry.key(), ep);
            } catch (RuntimeException e) {
                RuntimeException restoreFailure = new IllegalStateException("Could not restore SageMaker endpoint "
                        + ep.endpointName + " of account " + entry.accountId(), e);
                if (failure == null) {
                    failure = restoreFailure;
                } else {
                    failure.addSuppressed(restoreFailure);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void finishInterruptedTrainingJobs() {
        if (trainingJobStore instanceof AccountAwareStorageBackend<TrainingJobResource> aware) {
            aware.moveLegacyEntriesToTheDefaultAccount();
        }
        List<InterruptedContainer> pending = new ArrayList<>();
        for (AccountEntry<TrainingJobResource> entry : AccountAwareStorageBackend.entriesInEveryAccount(
                trainingJobStore, regionResolver.getDefaultAccountId(), key -> true)) {
            TrainingJobResource job = entry.value();
            boolean stopping = "Stopping".equals(job.trainingJobStatus);
            if (stopping || "InProgress".equals(job.trainingJobStatus)) {
                long endedAt = nowMillis();
                job.trainingJobStatus = stopping ? "Stopped" : "Failed";
                if (!stopping) {
                    job.failureReason = "Floci restarted before the training job finished.";
                }
                job.trainingEndTime = endedAt;
                job.recordSecondaryStatus(job.trainingJobStatus, endedAt, job.failureReason);
                job.restartCleanupPending = job.containerId != null;
                try {
                    putInAccount(trainingJobStore, entry.accountId(), entry.key(), job);
                } catch (RuntimeException e) {
                    LOG.errorv(e, "Could not save interrupted training job {0} in account {1}",
                            entry.key(), entry.accountId());
                    continue;
                }
                queueTrainingStateChange(job, entry.accountId(), job.trainingEndTime);
            }
            if (job.restartCleanupPending && job.containerId != null) {
                pending.add(new InterruptedContainer(entry.accountId(), entry.key(), job.containerId));
            }
        }
        if (!pending.isEmpty()) {
            trainingRunner.cleanupAfterRestart(pending, this);
        }
    }

    synchronized void confirmTrainingCleanup(InterruptedContainer container) {
        // A reset may have removed the job or replaced it while Docker was stopping its container.
        try {
            TrainingJobResource job = getInAccount(trainingJobStore, container.accountId(), container.key()).orElse(null);
            if (job != null && job.restartCleanupPending && container.id().equals(job.containerId)) {
                job.containerId = null;
                job.restartCleanupPending = false;
                putInAccount(trainingJobStore, container.accountId(), container.key(), job);
            }
        } catch (RuntimeException e) {
            LOG.errorv(e, "Could not record container removal for training job {0} in account {1}",
                    container.key(), container.accountId());
        }
    }

    private void restoreEndpoint(String accountId, String key, EndpointResource ep) {
        ep.accountId = accountId;
        if ("Failed".equals(ep.endpointStatus)) {
            return;
        }
        if ("Deleting".equals(ep.endpointStatus)) {
            endpointManager.stopEndpoint(ep);
            deleteInAccount(endpointStore, accountId, key);
            return;
        }
        String previousStatus = ep.endpointStatus;
        ep.endpointStatus = "Creating";
        ep.failureReason = null;
        ep.containerId = null;
        ep.invokeHost = null;
        ep.invokePort = 0;
        ep.hostedVariant = null;
        if (!ep.endpointStatus.equals(previousStatus)) {
            ep.lastModifiedTime = nowMillis();
        }
        ep.generation++;
        putInAccount(endpointStore, accountId, key, ep);
        queueEndpointStateChange(ep, previousStatus);
        endpointManager.startEndpointAsync(startRun(ep), this);
    }

    private List<AccountEntry<EndpointResource>> persistedEndpoints() {
        if (endpointStore instanceof AccountAwareStorageBackend<EndpointResource> aware) {
            return aware.scanAllAccountEntries(key -> true);
        }
        return endpointStore.scan(key -> true).stream()
                .map(ep -> new AccountEntry<>(ep.accountId, regionKey(ep.region, ep.endpointName), ep))
                .toList();
    }

    /**
     * The endpoint a start worker runs with: a copy, so a later update or delete, which changes the stored record,
     * cannot change the generation the worker's result is checked against.
     */
    private static EndpointResource startRun(EndpointResource ep) {
        EndpointResource run = new EndpointResource();
        run.endpointName = ep.endpointName;
        run.endpointArn = ep.endpointArn;
        run.endpointConfigName = ep.endpointConfigName;
        run.endpointStatus = ep.endpointStatus;
        run.failureReason = ep.failureReason;
        run.creationTime = ep.creationTime;
        run.lastModifiedTime = ep.lastModifiedTime;
        run.region = ep.region;
        run.accountId = ep.accountId;
        run.containerId = ep.containerId;
        run.invokeHost = ep.invokeHost;
        run.invokePort = ep.invokePort;
        run.hostedVariant = ep.hostedVariant;
        run.generation = ep.generation;
        run.tags = new LinkedHashMap<>(ep.tags);
        return run;
    }

    /**
     * Persists the result of an endpoint start (success or failure) unless a delete or a
     * newer start has superseded it since {@code run} was handed to {@link SageMakerEndpointManager}.
     * Returns {@code false} when the caller should tear down whatever it just started instead
     * of publishing it, because the endpoint it belongs to is gone or has moved on. Only the start's
     * own fields are written onto the stored endpoint, so tags added meanwhile are kept.
     */
    boolean finalizeEndpointStart(EndpointResource run) {
        return withStateEvents(() -> finalizeEndpointStartLocked(run));
    }

    private boolean finalizeEndpointStartLocked(EndpointResource run) {
        String key = regionKey(run.region, run.endpointName);
        EndpointResource current = getInAccount(endpointStore, run.accountId, key).orElse(null);
        if (current == null || current.generation != run.generation) {
            return false;
        }
        String previousStatus = current.endpointStatus;
        current.endpointStatus = run.endpointStatus;
        current.failureReason = run.failureReason;
        current.containerId = run.containerId;
        current.invokeHost = run.invokeHost;
        current.invokePort = run.invokePort;
        current.hostedVariant = run.hostedVariant;
        current.lastModifiedTime = nowMillis();
        putInAccount(endpointStore, run.accountId, key, current);
        queueEndpointStateChange(current, previousStatus);
        return true;
    }

    /**
     * Publishes a training run's progress or outcome only while the job the run started from is
     * still stored. A state reset interrupts in-flight runs and wipes the store, and an
     * interrupted run's failure write must not bring the wiped job back, whether it lands before
     * or after the wipe, nor overwrite a same-named job created after the reset.
     */
    public synchronized boolean updateTrainingJob(TrainingJobResource job) {
        String key = regionKey(job.region, job.trainingJobName);
        TrainingJobResource current = getInAccount(trainingJobStore, job.accountId, key).orElse(null);
        if (current == null || !Objects.equals(current.trainingJobArn, job.trainingJobArn)
                || current.creationTime != job.creationTime) {
            LOG.debugv("SageMaker training job {0} is no longer the stored job; discarding its run update",
                    job.trainingJobName);
            return false;
        }
        if (job != current && !isTrainingJobActive(current.trainingJobStatus)) {
            LOG.debugv("SageMaker training job {0} is already terminal ({1}); discarding run update",
                    job.trainingJobName, current.trainingJobStatus);
            return false;
        }
        if (job.lastModifiedTime < job.creationTime) {
            job.lastModifiedTime = nowMillis();
        }
        putInAccount(trainingJobStore, job.accountId, key, job);
        return true;
    }

    private static boolean isTrainingJobActive(String status) {
        return "InProgress".equals(status) || "Stopping".equals(status);
    }

    private static long lastModifiedOf(TrainingJobResource job) {
        if (job.lastModifiedTime > 0) {
            return job.lastModifiedTime;
        }
        return Math.max(job.creationTime, Math.max(job.trainingStartTime, job.trainingEndTime));
    }

    /** Called under the service lock after the worker's update has been accepted. */
    void queueTrainingStateChange(TrainingJobResource job, String previousStatus, String previousSecondaryStatus) {
        if (!Objects.equals(previousStatus, job.trainingJobStatus)
                || !Objects.equals(previousSecondaryStatus, job.secondaryStatus)) {
            queueTrainingStateChange(job, job.accountId, nowMillis());
        }
    }

    private void queueTrainingStateChange(TrainingJobResource job, String accountId, long modifiedAt) {
        if (eventPublisher != null) {
            try {
                eventPublisher.queueTrainingJob(job, accountId, modifiedAt);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not queue SageMaker state change for {0}", job.trainingJobArn);
            }
        }
    }

    private void queueEndpointStateChange(EndpointResource endpoint, String previousStatus) {
        if (eventPublisher != null && !Objects.equals(previousStatus, endpoint.endpointStatus)) {
            try {
                List<Map<String, Object>> variants = getInAccount(endpointConfigStore, endpoint.accountId,
                        regionKey(endpoint.region, endpoint.endpointConfigName))
                        .map(config -> config.productionVariants).orElseGet(List::of);
                eventPublisher.queueEndpoint(endpoint, variants);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not queue SageMaker state change for {0}", endpoint.endpointArn);
            }
        }
    }

    private <T> T withStateEvents(Supplier<T> operation) {
        try {
            synchronized (this) {
                return operation.get();
            }
        } finally {
            publishStateChanges();
        }
    }

    void publishStateChanges() {
        if (eventPublisher != null) {
            eventPublisher.publishQueued();
        }
    }

    private Map<String, String> resourceTags(String arn) {
        Named resource = taggable(arn);
        String region = resource.region();
        String name = resource.name();
        return switch (resource.kind()) {
            case "model" -> model(region, name)
                    .orElseThrow(() -> validation("Could not find model \"" + name + "\".")).tags;
            case "endpoint-config" -> endpointConfig(region, name)
                    .orElseThrow(() -> validation("Could not find endpoint configuration \"" + name + "\".")).tags;
            case "endpoint" -> endpoint(region, name)
                    .orElseThrow(() -> validation("Could not find endpoint \"" + name + "\".")).tags;
            case "training-job" -> trainingJob(region, name)
                    .orElseThrow(() -> validation("Could not find training job \"" + name + "\".")).tags;
            default -> throw validation("ResourceArn is invalid");
        };
    }

    private void persistByArn(String arn) {
        Named resource = taggable(arn);
        String region = resource.region();
        String name = resource.name();
        String key = regionKey(region, name);
        switch (resource.kind()) {
            case "model" -> model(region, name).ifPresent(v -> modelStore.put(key, v));
            case "endpoint-config" -> endpointConfig(region, name).ifPresent(v -> endpointConfigStore.put(key, v));
            case "endpoint" -> endpoint(region, name).ifPresent(v -> endpointStore.put(key, v));
            case "training-job" -> trainingJob(region, name).ifPresent(v -> trainingJobStore.put(key, v));
            default -> {
                // resourceTags refused any other kind before the tags changed.
            }
        }
    }

    /** The resource a tag operation's ARN names, refused when it names none in a Region. */
    private static Named taggable(String arn) {
        return named(arn).filter(resource -> !resource.region().isBlank())
                .orElseThrow(() -> validation("ResourceArn is invalid"));
    }

    /**
     * The SageMaker resource an ARN names ({@code arn:aws:sagemaker:<region>:<account>:<kind>/<name>}): its kind, the
     * resource part before its first {@code /}, and its name, all after it, as each store keys it, so IAM's read of its
     * tags and the tag operations' change of them reach the same resource; empty for no SageMaker ARN or no kind.
     */
    private static Optional<Named> named(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException expected) {
            // Not an ARN: it names no SageMaker resource.
            return Optional.empty();
        }
        String resource = parsed.resource();
        int slash = resource.indexOf('/');
        if (!"sagemaker".equals(parsed.service()) || slash < 0) {
            return Optional.empty();
        }
        return Optional.of(new Named(parsed.accountId(), parsed.region(), resource.substring(0, slash),
                resource.substring(slash + 1)));
    }

    private record Named(String account, String region, String kind, String name) {
    }

    private static String regionKey(String region, String name) {
        return region + "::" + name;
    }

    private String arn(String region, String resource) {
        return arn(regionResolver.getAccountId(), region, resource);
    }

    private static String arn(String accountId, String region, String resource) {
        return AwsArnUtils.Arn.of("sagemaker", region, accountId, resource).toString();
    }

    /** The ARN CreateEndpoint gives the endpoint {@code name} of an account, for a caller outside any request too. */
    public static String endpointArn(String accountId, String region, String name) {
        return arn(accountId, region, "endpoint/" + name);
    }

    private long nowMillis() {
        return clock.millis();
    }

    static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    static void validateS3Uri(String uri, String field) {
        try {
            S3Uri.parse(uri);
        } catch (IllegalArgumentException e) {
            throw validation(field + ": " + e.getMessage());
        }
    }

    /** The location a request gives as {@code member}, refused with {@code errorCode} when it is not one. */
    static S3Uri requiredS3Uri(String member, String location, String errorCode) {
        try {
            return S3Uri.parse(location);
        } catch (IllegalArgumentException e) {
            throw new AwsException(errorCode, member + " must be an s3:// location: " + location, 400);
        }
    }

    static String required(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null || value.isBlank()) {
            throw validation(field + " is required");
        }
        return value;
    }

    static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : JsonNodes.asText(v);
    }

    static Map<String, Object> map(JsonNode node) {
        if (!node.isObject()) {
            return new LinkedHashMap<>();
        }
        return STATIC_MAPPER.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() {});
    }

    static Map<String, String> stringMap(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        if (node.isObject()) {
            node.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue())));
        }
        return out;
    }

    static List<Map<String, Object>> listMap(JsonNode node) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (node.isArray()) {
            node.forEach(n -> out.add(map(n)));
        }
        return out;
    }

    static Map<String, String> tagsFromList(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        if (node.isArray()) {
            node.forEach(t -> {
                String key = text(t, "Key");
                if (key != null && !key.isBlank()) {
                    out.put(key, text(t, "Value"));
                }
            });
        }
        return out;
    }

    static void validateTagList(JsonNode request, boolean required) {
        JsonNode tags = request.path("Tags");
        if (tags.isMissingNode() || tags.isNull()) {
            if (required) {
                throw validation("Tags is required");
            }
        } else if (!tags.isArray() || tags.size() > MAX_TAGS) {
            throw validation("Tags must contain at most " + MAX_TAGS + " items");
        }
    }

    /** Adds the tags of an AddTags request to those a resource has, up to the number it may have. */
    static void mergeTags(Map<String, String> tags, JsonNode request) {
        Map<String, String> additions = tagsFromList(request.path("Tags"));
        if (additions.keySet().stream().filter(key -> !tags.containsKey(key)).count() + tags.size() > MAX_TAGS) {
            throw validation("Resource cannot have more than " + MAX_TAGS + " tags");
        }
        tags.putAll(additions);
    }

    static ArrayNode tagsArray(ObjectMapper mapper, Map<String, String> tags) {
        ArrayNode arr = mapper.createArrayNode();
        tags.forEach((k, v) -> {
            ObjectNode n = mapper.createObjectNode();
            n.put("Key", k);
            n.put("Value", v);
            arr.add(n);
        });
        return arr;
    }

    private <T> ObjectNode paginate(List<T> sorted, JsonNode request, String sortBy, String sortOrder,
                                    CursorScope scope,
                                    Function<T, SortCursor> cursorOf,
                                    Function<SortCursor, T> anchorOf, Comparator<T> comparator,
                                    BiConsumer<T, ObjectNode> render, String itemsField) {
        int max = maxResults(request);
        String nextToken = text(request, "NextToken");
        List<T> remaining = sorted;
        if (nextToken != null && !nextToken.isBlank()) {
            SortCursor cursor = decodeCursor(nextToken, sortBy, sortOrder, scope);
            T anchor = anchorOf.apply(cursor);
            remaining = remaining.stream().dropWhile(v -> comparator.compare(v, anchor) <= 0).toList();
        }
        return page(remaining, max, render, itemsField, value -> encodeCursor(cursorOf.apply(value), scope));
    }

    static SortOptions sortOptions(JsonNode request, String defaultSortBy, String defaultSortOrder,
                                   String... allowed) {
        String sortBy = text(request, "SortBy");
        String sortOrder = text(request, "SortOrder");
        sortBy = sortBy == null ? defaultSortBy : sortBy;
        sortOrder = sortOrder == null ? defaultSortOrder : sortOrder;
        List<String> violations = new ArrayList<>();
        if (!List.of(allowed).contains(sortBy)) {
            violations.add(SmithyValidationErrors.notInEnum(sortBy, "sortBy", List.of(allowed)));
        }
        if (!sortOrder.equals("Ascending") && !sortOrder.equals("Descending")) {
            violations.add(SmithyValidationErrors.notInEnum(sortOrder, "sortOrder",
                    List.of("Ascending", "Descending")));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        return new SortOptions(sortBy, sortOrder);
    }

    record SortOptions(String sortBy, String sortOrder) {
    }


    private static Comparator<ModelResource> modelComparator(String sortBy, String sortOrder) {
        Comparator<ModelResource> comparator = "Name".equals(sortBy)
                ? Comparator.comparing(m -> m.modelName)
                : Comparator.comparingLong((ModelResource m) -> m.creationTime).thenComparing(m -> m.modelName);
        return "Descending".equals(sortOrder) ? comparator.reversed() : comparator;
    }

    private static Comparator<EndpointConfigResource> endpointConfigComparator(String sortBy, String sortOrder) {
        Comparator<EndpointConfigResource> comparator = switch (sortBy) {
            case "Name" -> Comparator.comparing(c -> c.endpointConfigName);
            case "CreationTime" -> Comparator.comparingLong((EndpointConfigResource c) -> c.creationTime)
                    .thenComparing(c -> c.endpointConfigName);
            default -> throw new IllegalStateException("Unexpected endpoint config sort key: " + sortBy);
        };
        return "Descending".equals(sortOrder) ? comparator.reversed() : comparator;
    }

    private static EndpointResource endpointListSnapshot(EndpointResource endpoint) {
        EndpointResource snapshot = new EndpointResource();
        snapshot.endpointName = endpoint.endpointName;
        snapshot.endpointArn = endpoint.endpointArn;
        snapshot.endpointStatus = endpoint.endpointStatus;
        snapshot.creationTime = endpoint.creationTime;
        snapshot.lastModifiedTime = endpoint.lastModifiedTime;
        return snapshot;
    }

    private static TrainingJobResource trainingJobListSnapshot(TrainingJobResource job) {
        TrainingJobResource snapshot = new TrainingJobResource();
        snapshot.trainingJobName = job.trainingJobName;
        snapshot.trainingJobArn = job.trainingJobArn;
        snapshot.trainingJobStatus = job.trainingJobStatus;
        snapshot.creationTime = job.creationTime;
        snapshot.trainingEndTime = job.trainingEndTime;
        snapshot.lastModifiedTime = job.lastModifiedTime;
        return snapshot;
    }

    private static Comparator<EndpointResource> endpointComparator(String sortBy, String sortOrder) {
        Comparator<EndpointResource> comparator = switch (sortBy) {
            case "Name" -> Comparator.comparing(e -> e.endpointName);
            case "CreationTime" -> Comparator.comparingLong((EndpointResource e) -> e.creationTime)
                    .thenComparing(e -> e.endpointName);
            case "Status" -> Comparator.comparing((EndpointResource e) -> e.endpointStatus)
                    .thenComparing(e -> e.endpointName);
            default -> throw new IllegalStateException("Unexpected endpoint sort key: " + sortBy);
        };
        return "Descending".equals(sortOrder) ? comparator.reversed() : comparator;
    }

    private static Comparator<TrainingJobResource> trainingJobComparator(String sortBy, String sortOrder) {
        Comparator<TrainingJobResource> comparator = switch (sortBy) {
            case "Name" -> Comparator.comparing(j -> j.trainingJobName);
            case "CreationTime" -> Comparator.comparingLong((TrainingJobResource j) -> j.creationTime)
                    .thenComparing(j -> j.trainingJobName);
            case "Status" -> Comparator.comparing((TrainingJobResource j) -> j.trainingJobStatus)
                    .thenComparing(j -> j.trainingJobName);
            default -> throw new IllegalStateException("Unexpected training job sort key: " + sortBy);
        };
        return "Descending".equals(sortOrder) ? comparator.reversed() : comparator;
    }

    private static SortCursor endpointConfigCursor(EndpointConfigResource config, String sortBy, String sortOrder) {
        String value = "Name".equals(sortBy) ? config.endpointConfigName : Long.toString(config.creationTime);
        return new SortCursor(sortBy, sortOrder, value, config.endpointConfigName);
    }

    private static EndpointConfigResource endpointConfigAnchor(SortCursor cursor, String sortBy) {
        EndpointConfigResource anchor = new EndpointConfigResource();
        anchor.endpointConfigName = cursor.name();
        if ("CreationTime".equals(sortBy)) {
            anchor.creationTime = parseCursorTime(cursor.value());
        }
        return anchor;
    }

    private static SortCursor endpointCursor(EndpointResource endpoint, String sortBy, String sortOrder) {
        String value = switch (sortBy) {
            case "Name" -> endpoint.endpointName;
            case "CreationTime" -> Long.toString(endpoint.creationTime);
            case "Status" -> endpoint.endpointStatus;
            default -> throw new IllegalStateException("Unexpected endpoint sort key: " + sortBy);
        };
        return new SortCursor(sortBy, sortOrder, value, endpoint.endpointName);
    }

    private static EndpointResource endpointAnchor(SortCursor cursor, String sortBy) {
        EndpointResource anchor = new EndpointResource();
        anchor.endpointName = cursor.name();
        if ("CreationTime".equals(sortBy)) {
            anchor.creationTime = parseCursorTime(cursor.value());
        } else if ("Status".equals(sortBy)) {
            anchor.endpointStatus = cursor.value();
        }
        return anchor;
    }

    private static SortCursor trainingJobCursor(TrainingJobResource job, String sortBy, String sortOrder) {
        String value = switch (sortBy) {
            case "Name" -> job.trainingJobName;
            case "CreationTime" -> Long.toString(job.creationTime);
            case "Status" -> job.trainingJobStatus;
            default -> throw new IllegalStateException("Unexpected training job sort key: " + sortBy);
        };
        return new SortCursor(sortBy, sortOrder, value, job.trainingJobName);
    }

    private static TrainingJobResource trainingJobAnchor(SortCursor cursor, String sortBy) {
        TrainingJobResource anchor = new TrainingJobResource();
        anchor.trainingJobName = cursor.name();
        if ("CreationTime".equals(sortBy)) {
            anchor.creationTime = parseCursorTime(cursor.value());
        } else if ("Status".equals(sortBy)) {
            anchor.trainingJobStatus = cursor.value();
        }
        return anchor;
    }

    private static SortCursor modelCursor(ModelResource model, String sortBy, String sortOrder) {
        String value = "Name".equals(sortBy) ? model.modelName : Long.toString(model.creationTime);
        return new SortCursor(sortBy, sortOrder, value, model.modelName);
    }

    private static ModelResource modelAnchor(SortCursor cursor, String sortBy) {
        ModelResource anchor = new ModelResource();
        anchor.modelName = cursor.name();
        if ("CreationTime".equals(sortBy)) {
            anchor.creationTime = parseCursorTime(cursor.value());
        }
        return anchor;
    }

    private static long parseCursorTime(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw validation("Invalid NextToken.");
        }
    }

    private static String encodeCursor(SortCursor cursor, CursorScope scope) {
        if ("Name".equals(cursor.sortBy())) {
            return cursor.value();
        }
        ObjectNode token = STATIC_MAPPER.createObjectNode();
        token.put("version", 1);
        token.put("operation", scope.operation());
        token.put("region", scope.region());
        token.put("sortBy", cursor.sortBy());
        token.put("sortOrder", cursor.sortOrder());
        token.put("nameContains", scope.nameContains());
        token.put("statusEquals", scope.statusEquals());
        token.put("creationTimes", scope.creationTimes());
        token.put("value", cursor.value());
        token.put("name", cursor.name());
        return Base64Url.encode(token.toString());
    }

    private static SortCursor decodeCursor(String token, String sortBy, String sortOrder, CursorScope scope) {
        if ("Name".equals(sortBy)) {
            return new SortCursor(sortBy, sortOrder, token, token);
        }
        try {
            JsonNode cursor = STATIC_MAPPER.readTree(Base64Url.decode(token));
            if (cursor == null || JsonNodes.asInt(cursor.path("version"), 0) != 1
                    || !scope.operation().equals(JsonNodes.asText(cursor.path("operation"), null))
                    || !scope.region().equals(JsonNodes.asText(cursor.path("region"), null))
                    || !sortBy.equals(JsonNodes.asText(cursor.path("sortBy"), null))
                    || !sortOrder.equals(JsonNodes.asText(cursor.path("sortOrder"), null))
                    || !scope.nameContains().equals(JsonNodes.asText(cursor.path("nameContains"), null))
                    || !scope.statusEquals().equals(JsonNodes.asText(cursor.path("statusEquals"), null))
                    || !scope.creationTimes().equals(JsonNodes.asText(cursor.path("creationTimes"), ""))
                    || !cursor.path("value").isString()
                    || !cursor.path("name").isString()
                    || JsonNodes.asText(cursor.path("name")).isBlank()) {
                throw validation("Invalid NextToken.");
            }
            return new SortCursor(sortBy, sortOrder, JsonNodes.asText(cursor.path("value")), JsonNodes.asText(cursor.path("name")));
        } catch (IllegalArgumentException | JacksonException e) {
            throw validation("Invalid NextToken.");
        }
    }

    private record SortCursor(String sortBy, String sortOrder, String value, String name) {
    }

    private record CursorScope(String operation, String region, String nameContains, String statusEquals,
                               String creationTimes) {

        CursorScope(String operation, String region, String nameContains, String statusEquals) {
            this(operation, region, nameContains, statusEquals, "");
        }
    }

    private <T> ObjectNode page(List<T> remaining, int max, BiConsumer<T, ObjectNode> render,
                                String itemsField, Function<T, String> tokenOf) {
        List<T> page = remaining.stream().limit(max).toList();
        ArrayNode arr = mapper.createArrayNode();
        page.forEach(v -> {
            ObjectNode n = mapper.createObjectNode();
            render.accept(v, n);
            arr.add(n);
        });
        ObjectNode out = mapper.createObjectNode();
        out.set(itemsField, arr);
        if (page.size() == max && remaining.size() > max) {
            out.put("NextToken", tokenOf.apply(page.get(page.size() - 1)));
        }
        return out;
    }

    private static int maxResults(JsonNode request) {
        JsonNode node = request.path("MaxResults");
        if (node.isMissingNode() || node.isNull()) {
            return DEFAULT_LIMIT;
        }
        int max = JsonNodes.asInt(node, 0);
        if (max < 1 || max > MAX_RESULTS_CEILING) {
            throw validation("MaxResults must be between 1 and " + MAX_RESULTS_CEILING + ".");
        }
        return max;
    }
}

package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iot.model.IotJob;
import io.floci.aws.services.iot.model.IotJobTemplate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.floci.aws.services.iot.IotRequestBody.requireObject;
import static io.floci.aws.services.iot.IotRequestBody.serializationError;
import static io.floci.aws.services.iot.IotRequestBody.text;

/** AWS IoT job templates, and the template a CreateJob request names. */
@ApplicationScoped
public class IotJobTemplateService {

    private static final String ID_REGEX = "[a-zA-Z0-9_-]+";
    private static final Pattern ID_PATTERN = Pattern.compile(ID_REGEX);
    private static final Pattern DESCRIPTION_PATTERN = Pattern.compile("[^\\p{C}]+");
    private static final String RESOURCE_PREFIX = "jobtemplate/";
    private static final int MAX_PAGE = 250;
    /**
     * The settings a template stores, each with the JSON types the CreateJobTemplate model gives it: a
     * {@link Scalar}, a map of a structure's members, or a list holding the shape of its elements.
     */
    private static final Map<String, Object> SETTINGS = Map.of(
            "presignedUrlConfig", Map.of("roleArn", Scalar.STRING, "expiresInSec", Scalar.INTEGER),
            "jobExecutionsRolloutConfig", Map.of("maximumPerMinute", Scalar.INTEGER,
                    "exponentialRate", Map.of("baseRatePerMinute", Scalar.INTEGER, "incrementFactor", Scalar.NUMBER,
                            "rateIncreaseCriteria", Map.of("numberOfNotifiedThings", Scalar.INTEGER,
                                    "numberOfSucceededThings", Scalar.INTEGER))),
            "abortConfig", Map.of("criteriaList", List.of(Map.of("failureType", Scalar.STRING,
                    "action", Scalar.STRING, "thresholdPercentage", Scalar.NUMBER,
                    "minNumberOfExecutedThings", Scalar.INTEGER))),
            "timeoutConfig", Map.of("inProgressTimeoutInMinutes", Scalar.INTEGER),
            "jobExecutionsRetryConfig", Map.of("criteriaList", List.of(Map.of("failureType", Scalar.STRING,
                    "numberOfRetries", Scalar.INTEGER))),
            "maintenanceWindows", List.of(Map.of("startTime", Scalar.STRING, "durationInMinutes", Scalar.INTEGER)),
            "destinationPackageVersions", List.of(Scalar.STRING));

    private enum Scalar { STRING, INTEGER, NUMBER }

    private final StorageBackend<String, IotJobTemplate> store;
    private final IotService iotService;
    private final RegionResolver regionResolver;
    /** Makes the duplicate check and the write of CreateJobTemplate one step. */
    private final Object lock = new Object();

    @Inject
    public IotJobTemplateService(StorageFactory storageFactory, IotService iotService, RegionResolver regionResolver) {
        this(storageFactory.create("iot", "iot-job-templates.json",
                new TypeReference<Map<String, IotJobTemplate>>() {}), iotService, regionResolver);
    }

    IotJobTemplateService(StorageBackend<String, IotJobTemplate> store, IotService iotService,
                          RegionResolver regionResolver) {
        this.store = store;
        this.iotService = iotService;
        this.regionResolver = regionResolver;
    }

    /** The document comes from the request, or from the job named by {@code jobArn}. */
    public IotJobTemplate createJobTemplate(String jobTemplateId, JsonNode request, String region) {
        requireObject(request);
        requireId(jobTemplateId);
        String description = text(request.path("description"), "description");
        if (description == null || description.length() > 2028
                || !DESCRIPTION_PATTERN.matcher(description).matches()) {
            throw invalid("description is required: 1 to 2028 characters without control characters");
        }
        String document = text(request.path("document"), "document");
        String documentSource = text(request.path("documentSource"), "documentSource");
        String jobArn = text(request.path("jobArn"), "jobArn");
        if (jobArn != null) {
            IotJob job = job(jobArn, region);
            if (document == null && documentSource == null) {
                document = job.getDocument();
                documentSource = job.getDocumentSource();
            }
        }
        if (document == null && documentSource == null) {
            throw invalid("One of document, documentSource or a jobArn with a document is required");
        }
        if (document != null && document.length() > 32768) {
            throw invalid("document cannot exceed 32768 characters");
        }
        if (documentSource != null && (documentSource.isEmpty() || documentSource.length() > 1350)) {
            throw invalid("documentSource must be 1 to 1350 characters");
        }
        ObjectNode settings = JsonNodeFactory.instance.objectNode();
        SETTINGS.forEach((member, shape) -> {
            if (request.hasNonNull(member)) {
                requireShape(request.get(member), shape, member);
                settings.set(member, request.get(member));
            }
        });
        synchronized (lock) {
            if (store.get(key(region, jobTemplateId)).isPresent()) {
                throw new AwsException("ConflictException", "Job template " + jobTemplateId + " already exists", 409);
            }
            IotJobTemplate created = new IotJobTemplate(jobTemplateId,
                    regionResolver.buildArn("iot", region, RESOURCE_PREFIX + jobTemplateId), description, document,
                    documentSource, Instant.now(), settings);
            store.put(key(region, jobTemplateId), created);
            return created;
        }
    }

    public IotJobTemplate describeJobTemplate(String jobTemplateId, String region) {
        requireId(jobTemplateId);
        return store.get(key(region, jobTemplateId))
                .orElseThrow(() -> notFound("Job template " + jobTemplateId + " not found"));
    }

    public PaginatedResult<IotJobTemplate> listJobTemplates(Integer maxResults, String nextToken, String region) {
        String prefix = key(region, "");
        List<IotJobTemplate> templates = store.scan(storeKey -> storeKey.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(IotJobTemplate::jobTemplateId))
                .toList();
        return Pagination.paginate(templates, IotJobTemplate::jobTemplateId, maxResults, nextToken, MAX_PAGE,
                "InvalidRequestException");
    }

    public void deleteJobTemplate(String jobTemplateId, String region) {
        synchronized (lock) {
            describeJobTemplate(jobTemplateId, region);
            store.delete(key(region, jobTemplateId));
        }
    }

    /**
     * A CreateJob request with what its {@code jobTemplateArn} supplies filled in: the document, unless
     * the request has its own {@code document} or {@code documentSource}, and the description.
     * A request naming no template is returned as it is.
     */
    public JsonNode applyTemplate(JsonNode request, String region) {
        if (!request.isObject() || !request.hasNonNull("jobTemplateArn")) {
            return request;
        }
        String arn = text(request.path("jobTemplateArn"), "jobTemplateArn");
        String jobTemplateId = resourceName(arn, RESOURCE_PREFIX, "jobTemplateArn");
        IotJobTemplate template = store.get(key(region, jobTemplateId))
                .filter(stored -> stored.jobTemplateArn().equals(arn))
                .orElseThrow(() -> notFound("Job template " + arn + " not found"));
        ObjectNode merged = (ObjectNode) request.deepCopy();
        if (!merged.hasNonNull("document") && !merged.hasNonNull("documentSource")) {
            if (template.document() != null) {
                merged.put("document", template.document());
            }
            if (template.documentSource() != null) {
                merged.put("documentSource", template.documentSource());
            }
        }
        if (!merged.hasNonNull("description")) {
            merged.put("description", template.description());
        }
        return merged;
    }

    private IotJob job(String jobArn, String region) {
        IotJob job = iotService.describeJob(resourceName(jobArn, "job/", "jobArn"), region);
        if (!job.getJobArn().equals(jobArn)) {
            throw notFound("Job " + jobArn + " not found");
        }
        return job;
    }

    /** Fails as AWS fails to deserialize a value of the wrong JSON type; absent and null members pass. */
    private static void requireShape(JsonNode value, Object shape, String path) {
        if (value.isMissingNode() || value.isNull()) {
            return;
        }
        if (shape instanceof Map<?, ?> members) {
            if (!value.isObject()) {
                throw serializationError(path, JsonNodeType.OBJECT);
            }
            members.forEach((name, member) -> requireShape(value.path((String) name), member, path + "." + name));
        } else if (shape instanceof List<?> elements) {
            if (!value.isArray()) {
                throw serializationError(path, JsonNodeType.ARRAY);
            }
            for (JsonNode element : value) {
                requireShape(element, elements.getFirst(), path + "[]");
            }
        } else if (shape == Scalar.STRING) {
            if (!value.isString()) {
                throw serializationError(path, JsonNodeType.STRING);
            }
        } else if (shape == Scalar.INTEGER ? !value.isIntegralNumber() : !value.isNumber()) {
            throw serializationError(path, JsonNodeType.NUMBER);
        }
    }

    private static String resourceName(String arn, String prefix, String member) {
        if (!AwsArnUtils.isArn(arn) || !AwsArnUtils.parse(arn).resource().startsWith(prefix)) {
            throw invalid("Invalid " + member + ": " + arn);
        }
        return AwsArnUtils.parse(arn).resource().substring(prefix.length());
    }

    private static void requireId(String jobTemplateId) {
        if (jobTemplateId.length() > 64) {
            throw violation(SmithyValidationErrors.lengthOutOfRange("jobTemplateId", jobTemplateId, 1, 64));
        }
        if (!ID_PATTERN.matcher(jobTemplateId).matches()) {
            throw violation(SmithyValidationErrors.pattern("jobTemplateId", jobTemplateId, ID_REGEX));
        }
    }

    private static AwsException violation(String violation) {
        return SmithyValidationErrors.exception("InvalidRequestException", violation);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }

    private static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 404);
    }

    private static String key(String region, String jobTemplateId) {
        return "job-template:" + region + ":" + jobTemplateId;
    }
}

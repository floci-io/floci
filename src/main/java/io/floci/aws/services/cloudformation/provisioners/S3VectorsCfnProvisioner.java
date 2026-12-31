package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3vectors.S3VectorsAccessLogs;
import io.floci.aws.services.s3vectors.S3VectorsService;
import io.floci.aws.services.s3vectors.model.TextSearchConfiguration;
import io.floci.aws.services.s3vectors.model.VectorBucket;
import io.floci.aws.services.s3vectors.model.VectorBucketLogging;
import io.floci.aws.services.s3vectors.model.VectorIndex;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@ApplicationScoped
public class S3VectorsCfnProvisioner implements CfnResourceProvisioner {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String PROPERTIES = "__FlociS3VectorsProperties";
    private static final String PROPERTIES_PRIOR = "__FlociS3VectorsPropertiesBeforeUpdate";
    private static final String TAG_SNAPSHOT = "__FlociS3VectorsTagsBeforeUpdate";
    private static final String LOGGING = "LoggingConfiguration";
    private static final String LOGGING_SNAPSHOT = "__FlociS3VectorsLoggingBeforeUpdate";
    private static final String METADATA = "MetadataConfiguration";
    private static final String TEXT_SEARCH = "TextSearchConfigurations";
    private static final String TEXT_SEARCH_SNAPSHOT = "__FlociS3VectorsTextSearchBeforeUpdate";
    private static final Pattern KMS_KEY_ARN = Pattern.compile(
            "arn:" + AwsArnUtils.PARTITION_REGEX + ":kms:[-a-z0-9]*:[0-9]{12}:key/.+");

    private final S3VectorsService service;
    private final S3VectorsAccessLogs accessLogs;

    public S3VectorsCfnProvisioner(S3VectorsService service, S3VectorsAccessLogs accessLogs) {
        this.service = service;
        this.accessLogs = accessLogs;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::S3Vectors::VectorBucket", "AWS::S3Vectors::Index");
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        ObjectNode resolved = props == null ? MAPPER.createObjectNode()
                : (ObjectNode) ctx.engine().resolveNode(props);
        ObjectNode immutable = immutable(resolved);
        Map<String, String> before = new HashMap<>(resource.getAttributes());
        boolean updatesEntity = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), before);
        boolean reuse = updatesEntity && immutable.equals(readProperties(resource));
        Map<String, String> tags = ctx.resolveTags(resolved, "Tags");
        switch (resource.getResourceType()) {
            case "AWS::S3Vectors::VectorBucket" -> provisionBucket(resource, resolved, tags, reuse, updatesEntity, ctx);
            case "AWS::S3Vectors::Index" -> provisionIndex(resource, resolved, tags, reuse, updatesEntity, ctx);
            default -> throw new IllegalStateException("Unsupported S3 Vectors type: " + resource.getResourceType());
        }
        resource.getAttributes().put(PROPERTIES, immutable.toString());
        if (ctx.isUpdate() && !ctx.priorPhysicalId().equals(resource.getPhysicalId())) {
            resource.getAttributes().put(PROPERTIES_PRIOR, before.getOrDefault(PROPERTIES, ""));
        }
    }

    private void provisionBucket(StackResource resource, JsonNode props, Map<String, String> tags,
                                 boolean reuse, boolean updatesEntity, ProvisionContext ctx) {
        VectorBucketLogging logging = logging(props);
        // Before anything is created or changed, so that a refused target leaves neither a bucket nor changed tags.
        accessLogs.requireTarget(logging, ctx.region());
        VectorBucket bucket;
        if (reuse) {
            String name = arnParts(ctx.priorPhysicalId(), false)[1];
            bucket = service.getVectorBucket(name, ctx.region());
            snapshotTags(resource, bucket.getTags());
            resource.getAttributes().put(LOGGING_SNAPSHOT, MAPPER.valueToTree(bucket.getLogging()).toString());
            service.replaceBucketTags(name, tags, ctx.region());
        } else {
            String name = physicalName(props, "VectorBucketName", resource, ctx);
            rejectSameNameReplacement(ctx, updatesEntity, "bucket/" + name);
            bucket = service.createVectorBucket(name, encryption(props, ctx, "AES256", true), tags, ctx.region());
        }
        resource.setPhysicalId(bucket.getVectorBucketArn());
        resource.getAttributes().put("VectorBucketArn", bucket.getVectorBucketArn());
        resource.getAttributes().put("CreationTime", bucket.getCreationTime().toString());
        if (logging != null || bucket.getLogging() != null) {
            service.putLogging(bucket.getVectorBucketName(), logging, ctx.region());
        }
    }

    /** The LoggingConfiguration {@code props} give, checked as the API's own member is, or null when they give none. */
    private static VectorBucketLogging logging(JsonNode props) {
        JsonNode config = props.path(LOGGING);
        return config.isMissingNode() || config.isNull() ? null
                : S3VectorsAccessLogs.loggingOf(Map.of("loggingEnabled", apiMembers(config)));
    }

    /** {@code node} with the first letter of each property's name in lower case, as the API spells its members. */
    private static JsonNode apiMembers(JsonNode node) {
        if (!node.isObject()) {
            return node;
        }
        ObjectNode members = MAPPER.createObjectNode();
        node.properties().forEach(property -> members.set(
                Character.toLowerCase(property.getKey().charAt(0)) + property.getKey().substring(1),
                apiMembers(property.getValue())));
        return members;
    }

    private void provisionIndex(StackResource resource, JsonNode props, Map<String, String> tags,
                                boolean reuse, boolean updatesEntity, ProvisionContext ctx) {
        String bucketName = bucketName(props, ctx);
        List<TextSearchConfiguration> textSearch = textSearch(props, ctx);
        String dataType = required(props, "DataType", ctx);
        String distanceMetric = required(props, "DistanceMetric", ctx);
        int dimension;
        try {
            dimension = Integer.parseInt(required(props, "Dimension", ctx));
        } catch (NumberFormatException e) {
            throw validation("Dimension must be an integer between 1 and 4096.");
        }
        VectorIndex index;
        if (reuse) {
            String name = arnParts(ctx.priorPhysicalId(), true)[3];
            index = service.getIndex(bucketName, name, ctx.region());
            // Before the tags are changed, so that refused keys leave them as they were.
            service.requireTextSearch(index, textSearch);
            snapshotTags(resource, index.getTags());
            resource.getAttributes().put(TEXT_SEARCH_SNAPSHOT,
                    MAPPER.valueToTree(index.getTextSearchConfigurations()).toString());
            service.replaceIndexTags(bucketName, name, tags, ctx.region());
            if (!textSearch.equals(index.getTextSearchConfigurations())) {
                service.replaceTextSearch(bucketName, name, textSearch, ctx.region());
            }
        } else {
            String name = physicalName(props, "IndexName", resource, ctx);
            rejectSameNameReplacement(ctx, updatesEntity, "bucket/" + bucketName + "/index/" + name);
            JsonNode metadataKeys = props.path(METADATA).path("NonFilterableMetadataKeys");
            List<String> keys = new ArrayList<>();
            if (!metadataKeys.isMissingNode()) {
                if (!metadataKeys.isArray()) {
                    throw validation("NonFilterableMetadataKeys must be a list of strings.");
                }
                for (JsonNode key : metadataKeys) {
                    keys.add(key.isString() ? key.stringValue(null) : null);
                }
            }
            index = service.createIndex(bucketName, name, dimension, dataType, distanceMetric,
                    keys, textSearch, encryption(props, ctx, null, false), tags, ctx.region());
        }
        resource.setPhysicalId(index.getIndexArn());
        resource.getAttributes().put("IndexArn", index.getIndexArn());
        resource.getAttributes().put("CreationTime", index.getCreationTime().toString());
    }

    private static List<TextSearchConfiguration> textSearch(JsonNode props, ProvisionContext ctx) {
        JsonNode given = props.path(METADATA).path(TEXT_SEARCH);
        List<TextSearchConfiguration> configurations = new ArrayList<>();
        if (given.isMissingNode() || given.isNull()) {
            return configurations;
        }
        if (!given.isArray()) {
            throw validation("TextSearchConfigurations must be a list.");
        }
        for (JsonNode each : given) {
            configurations.add(new TextSearchConfiguration(ctx.resolveOptional(each, "MetadataKey"),
                    ctx.resolveOptional(each, "Language")));
        }
        return configurations;
    }

    /** The properties of {@code props} a change of replaces the resource: all but its tags, logging and text search. */
    private static ObjectNode immutable(ObjectNode props) {
        ObjectNode immutable = props.deepCopy();
        immutable.remove("Tags");
        immutable.remove(LOGGING);
        if (immutable.path(METADATA) instanceof ObjectNode metadata) {
            metadata.remove(TEXT_SEARCH);
            if (metadata.isEmpty()) {
                immutable.remove(METADATA);
            }
        }
        return immutable;
    }

    private static String physicalName(JsonNode props, String property, StackResource resource,
                                       ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, property);
        if (name == null) {
            return ctx.generatePhysicalName(resource.getLogicalId(), 63, true);
        }
        return validateName(name, property);
    }

    private static String validateName(String name, String property) {
        return S3VectorsService.validateName(name, property, "ValidationError");
    }

    private static void rejectSameNameReplacement(ProvisionContext ctx, boolean updatesEntity, String resourcePath) {
        if (updatesEntity && AwsArnUtils.parse(ctx.priorPhysicalId()).resource().equals(resourcePath)) {
            throw validation("Updating this custom-named S3 Vectors resource requires replacement. Specify a new name.");
        }
    }

    private static String bucketName(JsonNode props, ProvisionContext ctx) {
        S3VectorsService.ResolvedBucket resolved = S3VectorsService.resolveBucket(
                ctx.resolveOptional(props, "VectorBucketName"),
                ctx.resolveOptional(props, "VectorBucketArn"),
                ctx.region(), AwsRegions::partitionFor, "ValidationError");
        if (resolved.accountId() != null
                && (!ctx.region().equals(resolved.region()) || !ctx.accountId().equals(resolved.accountId()))) {
            throw validation("VectorBucketArn must belong to the stack's region and account.");
        }
        return resolved.bucketName();
    }

    private static String[] arnParts(String arn, boolean index) {
        return S3VectorsService.arnParts(arn, index, "ValidationError");
    }

    /**
     * The encryption configuration {@code props} give, with {@code defaultType} for a left-out SseType. A KmsKeyArn
     * goes only with aws:kms, and with {@code keyWithKms} it is required there too, as the reference says of a
     * vector bucket's: "required if and only if SseType is set to aws:kms".
     */
    private static Object encryption(JsonNode props, ProvisionContext ctx, String defaultType, boolean keyWithKms) {
        JsonNode config = props.path("EncryptionConfiguration");
        if (config.isMissingNode() || config.isNull()) {
            return null;
        }
        if (!config.isObject()) {
            throw validation("EncryptionConfiguration must be an object.");
        }
        String type = ctx.resolveOrDefault(config, "SseType", defaultType);
        String key = ctx.resolveOptional(config, "KmsKeyArn");
        if ((type != null && !"AES256".equals(type) && !"aws:kms".equals(type))
                || (key != null && !"aws:kms".equals(type))) {
            throw validation("EncryptionConfiguration requires AES256 or aws:kms; KmsKeyArn requires aws:kms.");
        }
        if (keyWithKms && key == null && "aws:kms".equals(type)) {
            throw validation("KmsKeyArn is required when SseType is aws:kms.");
        }
        if (type == null) {
            return null;
        }
        Map<String, String> result = new LinkedHashMap<>();
        result.put("sseType", type);
        if (key != null) {
            if (key.length() > 2048 || !KMS_KEY_ARN.matcher(key).matches()) {
                throw validation("KmsKeyArn must be a KMS key ARN of at most 2048 characters.");
            }
            result.put("kmsKeyArn", key);
        }
        return result;
    }

    private static String required(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOrDefault(props, name, null);
        if (value == null) {
            throw validation(name + " is required for AWS::S3Vectors::Index.");
        }
        return value;
    }

    private static JsonNode readProperties(StackResource resource) {
        // A stack from before logging or text search was applied kept it with the rest; a change of either
        // replaces nothing.
        return readJson(resource.getAttributes().getOrDefault(PROPERTIES, "{}")) instanceof ObjectNode properties
                ? immutable(properties) : MAPPER.createObjectNode();
    }

    private static JsonNode readJson(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot read S3 Vectors CloudFormation update state", e);
        }
    }

    private static void snapshotTags(StackResource resource, Map<String, String> tags) {
        resource.getAttributes().put(TAG_SNAPSHOT, MAPPER.valueToTree(tags).toString());
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        boolean index = "AWS::S3Vectors::Index".equals(resourceType);
        String[] parts = arnParts(physicalId, index);
        CfnDeletes.safeDelete("S3 Vectors resource", physicalId, () -> {
            if (index) {
                service.deleteIndex(parts[1], parts[3], region);
            } else {
                service.deleteVectorBucket(parts[1], region);
            }
        }, "NotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean replaced = ReplacementCleanup.rollback(resource, this::delete);
        String prior = resource.getAttributes().remove(PROPERTIES_PRIOR);
        if (prior != null) {
            if (prior.isEmpty()) {
                resource.getAttributes().remove(PROPERTIES);
            } else {
                resource.getAttributes().put(PROPERTIES, prior);
            }
        }
        if (replaced) {
            return true;
        }
        String snapshot = resource.getAttributes().get(TAG_SNAPSHOT);
        if (snapshot == null) {
            return false;
        }
        Map<String, String> tags = new LinkedHashMap<>();
        readJson(snapshot).properties().iterator().forEachRemaining(entry -> tags.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        String region = AwsArnUtils.parse(resource.getPhysicalId()).region();
        boolean index = "AWS::S3Vectors::Index".equals(resource.getResourceType());
        String[] parts = arnParts(resource.getPhysicalId(), index);
        if (index) {
            service.replaceIndexTags(parts[1], parts[3], tags, region);
            String textSearch = resource.getAttributes().remove(TEXT_SEARCH_SNAPSHOT);
            if (textSearch != null) {
                service.replaceTextSearch(parts[1], parts[3], List.of(MAPPER.treeToValue(readJson(textSearch),
                        TextSearchConfiguration[].class)), region);
            }
        } else {
            service.replaceBucketTags(parts[1], tags, region);
            String logging = resource.getAttributes().remove(LOGGING_SNAPSHOT);
            if (logging != null) {
                service.putLogging(parts[1], MAPPER.treeToValue(readJson(logging), VectorBucketLogging.class), region);
            }
        }
        resource.getAttributes().remove(TAG_SNAPSHOT);
        return true;
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(PROPERTIES_PRIOR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(PROPERTIES_PRIOR);
        resource.getAttributes().remove(TAG_SNAPSHOT);
        resource.getAttributes().remove(LOGGING_SNAPSHOT);
        resource.getAttributes().remove(TEXT_SEARCH_SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }
}

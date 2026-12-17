package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.TableBucket;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::S3Tables::TableBucket} and
 * {@code AWS::S3Tables::Namespace}, backed by {@link S3TablesService}.
 *
 * <p>A table bucket's {@code Ref} and {@code Fn::GetAtt TableBucketARN} are its ARN. A namespace has
 * no attribute, and its {@code Ref} is the schema's composite primary identifier, the bucket ARN and
 * the namespace name joined by {@code |}. Both types are createOnly in every property that names
 * them, so a changed name is refused as a replacement. A table bucket's tags and encryption
 * configuration update in place.
 *
 * <p>UnreferencedFileRemoval, MetricsConfiguration, StorageClassConfiguration,
 * ReplicationConfiguration and LoggingConfiguration are accepted without effect: the API has
 * counterparts for some of them, but the provisioner does not wire them through yet.
 */
@ApplicationScoped
public class S3TablesCfnProvisioner implements CfnResourceProvisioner {

    private static final String BUCKET_TYPE = "AWS::S3Tables::TableBucket";
    private static final String NAMESPACE_TYPE = "AWS::S3Tables::Namespace";
    private static final String NOT_FOUND = "NotFoundException";
    private static final char NAMESPACE_SEPARATOR = '|';

    private final S3TablesService service;

    @Inject
    public S3TablesCfnProvisioner(S3TablesService service) {
        this.service = service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(BUCKET_TYPE, NAMESPACE_TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case BUCKET_TYPE -> provisionBucket(r, props, ctx);
            case NAMESPACE_TYPE -> provisionNamespace(r, props, ctx);
            default -> throw new IllegalStateException("S3TablesCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    private void provisionBucket(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = required(ctx.resolveOptional(props, "TableBucketName"), "TableBucketName", BUCKET_TYPE);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Map<String, String> encryption = encryption(props, ctx);

        if (ctx.isUpdate()) {
            TableBucket existing = findBucket(ctx.priorPhysicalId(), ctx.region());
            if (existing != null) {
                if (!existing.getName().equals(name)) {
                    throw replacementNotSupported("TableBucketName");
                }
                reconcileEncryption(existing, encryption, ctx.region());
                reconcileTags(existing, tags, ctx.region());
                recordBucket(r, existing);
                return;
            }
        }
        recordBucket(r, service.createTableBucket(name, encryption, null, tags, ctx.region()));
    }

    private void provisionNamespace(StackResource r, JsonNode props, ProvisionContext ctx) {
        String bucketArn = required(ctx.resolveOptional(props, "TableBucketARN"), "TableBucketARN", NAMESPACE_TYPE);
        String namespace = required(ctx.resolveOptional(props, "Namespace"), "Namespace", NAMESPACE_TYPE);
        String id = bucketArn + NAMESPACE_SEPARATOR + namespace;

        if (ctx.isUpdate()) {
            if (!ctx.reusesPriorEntity(id)) {
                throw replacementNotSupported("Namespace and TableBucketARN");
            }
            if (namespaceExists(bucketArn, namespace, ctx.region())) {
                r.setPhysicalId(id);
                return;
            }
        }
        service.createNamespace(bucketArn, List.of(namespace), ctx.region());
        r.setPhysicalId(id);
    }

    private TableBucket findBucket(String arn, String region) {
        try {
            return service.getTableBucket(arn, region);
        } catch (AwsException e) {
            if (!NOT_FOUND.equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    private boolean namespaceExists(String bucketArn, String namespace, String region) {
        try {
            service.getNamespace(bucketArn, namespace, region);
            return true;
        } catch (AwsException e) {
            if (!NOT_FOUND.equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    /**
     * The API's {@code encryptionConfiguration} for the template's {@code EncryptionConfiguration},
     * or null when the template has none. The service validates the algorithm and the key.
     */
    private static Map<String, String> encryption(JsonNode props, ProvisionContext ctx) {
        JsonNode config = props.path("EncryptionConfiguration");
        if (!config.isObject()) {
            return null;
        }
        Map<String, String> encryption = new LinkedHashMap<>();
        String algorithm = ctx.resolveOptional(config, "SSEAlgorithm");
        String keyArn = ctx.resolveOptional(config, "KMSKeyArn");
        if (algorithm != null) {
            encryption.put("sseAlgorithm", algorithm);
        }
        if (keyArn != null) {
            encryption.put("kmsKeyArn", keyArn);
        }
        return encryption;
    }

    private void reconcileEncryption(TableBucket bucket, Map<String, String> desired, String region) {
        Object current = bucket.getEncryptionConfiguration();
        if (Objects.equals(current, desired)) {
            return;
        }
        if (desired == null) {
            service.deleteTableBucketEncryption(bucket.getArn(), region);
        } else {
            service.putTableBucketEncryption(bucket.getArn(), desired, region);
        }
    }

    /**
     * Drives the bucket's tags to the template's set. TagResource only adds, so a key the template
     * dropped has to be untagged explicitly.
     */
    private void reconcileTags(TableBucket bucket, Map<String, String> desired, String region) {
        Map<String, String> current = bucket.getTags() == null ? Map.of() : bucket.getTags();
        List<String> stale = ProvisionContext.staleTagKeys(current, desired);
        if (!stale.isEmpty()) {
            service.untagResource(bucket.getArn(), stale, region);
        }
        boolean changed = desired.entrySet().stream()
                .anyMatch(e -> !Objects.equals(current.get(e.getKey()), e.getValue()));
        if (changed) {
            service.tagResource(bucket.getArn(), desired, region);
        }
    }

    private static void recordBucket(StackResource r, TableBucket bucket) {
        r.setPhysicalId(bucket.getArn());
        r.getAttributes().put("TableBucketARN", bucket.getArn());
    }

    private static String required(String value, String property, String type) {
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", property + " is required for " + type + ".", 400);
        }
        return value;
    }

    private static AwsException replacementNotSupported(String property) {
        return new AwsException("ValidationError",
                "Updating " + property + " requires resource replacement, which is not supported.", 400);
    }

    /**
     * Without this the bucket or namespace outlives its stack. A bucket that still holds a namespace,
     * or a namespace that still holds a table, refuses to go as on AWS, and that failure is left to
     * surface on the stack delete.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        if (BUCKET_TYPE.equals(resourceType)) {
            CfnDeletes.safeDelete("S3 Tables table bucket", physicalId,
                    () -> service.deleteTableBucket(physicalId, region), NOT_FOUND);
            return;
        }
        int separator = physicalId.lastIndexOf(NAMESPACE_SEPARATOR);
        if (separator < 0) {
            return;
        }
        String bucketArn = physicalId.substring(0, separator);
        String namespace = physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("S3 Tables namespace", physicalId,
                () -> service.deleteNamespace(bucketArn, namespace, region), NOT_FOUND);
    }
}

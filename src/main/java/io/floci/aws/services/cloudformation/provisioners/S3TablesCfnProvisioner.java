package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.TableBucket;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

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
 * configuration update in place and are restored when the update rolls back.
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
    static final String SNAPSHOT_ATTR = "__FlociS3TablesBucketUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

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
        r.getAttributes().remove(SNAPSHOT_ATTR);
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

        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (ctx.isUpdate() && !stub) {
            updateBucketInPlace(r, props, ctx, name, tags, encryption);
            return;
        }
        recordBucket(r, service.createTableBucket(name, encryption, null, tags, ctx.region()));
        if (stub) {
            recordCreatedFromStub(r, ctx);
        }
    }

    /**
     * Updates the bucket's encryption and tags, having snapshotted both so that a failure here or in a
     * later resource puts them back. A bucket removed outside the stack fails the update. A property
     * that neither this template nor the previous one declares is left as it is.
     */
    private void updateBucketInPlace(StackResource r, JsonNode props, ProvisionContext ctx, String name,
                                     Map<String, String> tags, Map<String, String> encryption) {
        TableBucket bucket = service.getTableBucket(ctx.priorPhysicalId(), ctx.region());
        if (!bucket.getName().equals(name)) {
            throw replacementNotSupported("TableBucketName");
        }
        recordBucket(r, bucket);
        ObjectNode snapshot = snapshot(bucket, ctx.region());
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(snapshot), () -> {
            if (encryption != null || ctx.previouslyDeclared("EncryptionConfiguration")) {
                reconcileEncryption(bucket.getArn(), encryption, ctx.region());
            }
            if (props.has("Tags") || ctx.previouslyDeclared("Tags")) {
                reconcileTags(bucket.getArn(), tags, ctx.region());
            }
        });
    }

    private void provisionNamespace(StackResource r, JsonNode props, ProvisionContext ctx) {
        String bucketArn = required(ctx.resolveOptional(props, "TableBucketARN"), "TableBucketARN", NAMESPACE_TYPE);
        String namespace = required(ctx.resolveOptional(props, "Namespace"), "Namespace", NAMESPACE_TYPE);
        String id = bucketArn + NAMESPACE_SEPARATOR + namespace;

        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (ctx.isUpdate() && !stub) {
            if (!ctx.reusesPriorEntity(id)) {
                throw replacementNotSupported("Namespace and TableBucketARN");
            }
            service.getNamespace(bucketArn, namespace, ctx.region());
        } else {
            service.createNamespace(bucketArn, List.of(namespace), ctx.region());
        }
        r.setPhysicalId(id);
        if (stub) {
            recordCreatedFromStub(r, ctx);
        }
    }

    /**
     * The API's {@code encryptionConfiguration} for the template's {@code EncryptionConfiguration},
     * or null when the template has none. The service validates the algorithm and the key.
     */
    private static Map<String, String> encryption(JsonNode props, ProvisionContext ctx) {
        if (!props.has("EncryptionConfiguration")) {
            return null;
        }
        JsonNode config = ctx.engine().resolveNode(props.get("EncryptionConfiguration"));
        if (!config.isObject()) {
            return null;
        }
        Map<String, String> encryption = new LinkedHashMap<>();
        String algorithm = ctx.resolveOptional(config, "SSEAlgorithm");
        String keyArn = ctx.resolveOptional(config, "KMSKeyArn");
        if (algorithm != null && !algorithm.isEmpty()) {
            encryption.put("sseAlgorithm", algorithm);
        }
        if (keyArn != null && !keyArn.isEmpty()) {
            encryption.put("kmsKeyArn", keyArn);
        }
        return encryption;
    }

    private void reconcileEncryption(String arn, Map<String, String> desired, String region) {
        Object current = service.getTableBucket(arn, region).getEncryptionConfiguration();
        if (Objects.equals(current, desired)) {
            return;
        }
        if (desired == null) {
            service.deleteTableBucketEncryption(arn, region);
        } else {
            service.putTableBucketEncryption(arn, desired, region);
        }
    }

    /**
     * Drives the bucket's tags to {@code desired}. TagResource only adds, so a key that is to go has to
     * be untagged explicitly.
     */
    private void reconcileTags(String arn, Map<String, String> desired, String region) {
        Map<String, String> current = tagsOf(service.getTableBucket(arn, region));
        CfnRollback.reconcileTags(current.keySet(), desired,
                dropped -> service.untagResource(arn, dropped, region),
                added -> service.tagResource(arn, added, region));
    }

    /**
     * The dispatcher drops the stub's {@code Arn} once this provision returns, so the snapshot keeps it:
     * a rolled back resource has to read as a stub again.
     */
    private static void recordCreatedFromStub(StackResource r, ProvisionContext ctx) {
        CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        ObjectNode snapshot = (ObjectNode) CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        snapshot.put("stubArn", r.getAttributes().get("Arn"));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
    }

    private static Map<String, String> tagsOf(TableBucket bucket) {
        return bucket.getTags() == null ? Map.of() : new LinkedHashMap<>(bucket.getTags());
    }

    private static ObjectNode snapshot(TableBucket bucket, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("arn", bucket.getArn());
        snapshot.put("region", region);
        snapshot.set("tags", MAPPER.valueToTree(tagsOf(bucket)));
        snapshot.set("encryption", MAPPER.valueToTree(bucket.getEncryptionConfiguration()));
        return snapshot;
    }

    private void restore(JsonNode snapshot) {
        String arn = JsonNodes.asText(snapshot.path("arn"));
        String region = JsonNodes.asText(snapshot.path("region"));
        reconcileEncryption(arn, stringMap(snapshot.path("encryption")), region);
        Map<String, String> tags = stringMap(snapshot.path("tags"));
        reconcileTags(arn, tags == null ? Map.of() : tags, region);
    }

    private static Map<String, String> stringMap(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        Map<String, String> map = new LinkedHashMap<>();
        node.properties().forEach(entry -> map.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return map;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Puts back the bucket settings the update started from, or deletes what an update from a stub
     * created. Nothing is written without a snapshot, so without one there is nothing to undo. The
     * snapshot is spent only once the undo succeeded.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, null,
                (createdId, region) -> delete(resource.getResourceType(), createdId, region))) {
            resource.getAttributes().remove("TableBucketARN");
            resource.getAttributes().put("Arn", CfnRollback.snapshotText(snapshot, "stubArn"));
            return true;
        }
        restore(snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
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
        int separator = physicalId.indexOf(NAMESPACE_SEPARATOR);
        if (separator < 0) {
            return;
        }
        String bucketArn = physicalId.substring(0, separator);
        String namespace = physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("S3 Tables namespace", physicalId,
                () -> service.deleteNamespace(bucketArn, namespace, region), NOT_FOUND);
    }
}

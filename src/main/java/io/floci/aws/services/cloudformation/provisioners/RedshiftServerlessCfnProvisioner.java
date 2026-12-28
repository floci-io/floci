package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService.NamespaceUpdateSnapshot;
import io.floci.aws.services.redshiftserverless.WorkgroupSettings;
import io.floci.aws.services.redshiftserverless.model.ConfigParameter;
import io.floci.aws.services.redshiftserverless.model.Namespace;
import io.floci.aws.services.redshiftserverless.model.PricePerformanceTarget;
import io.floci.aws.services.redshiftserverless.model.RedshiftServerlessSnapshot;
import io.floci.aws.services.redshiftserverless.model.Workgroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import static io.floci.aws.services.cloudformation.provisioners.CfnRollback.REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR;

/**
 * Provisions {@code AWS::RedshiftServerless::Namespace}, {@code AWS::RedshiftServerless::Workgroup},
 * and {@code AWS::RedshiftServerless::Snapshot}.
 * Each type uses its name as the physical id, which is what {@code Ref} returns.
 *
 * <p>The CloudFormation engine treats {@code NamespaceName} as create-only for namespaces.
 * For workgroups, the create-only properties are {@code WorkgroupName} and {@code NamespaceName}.
 * An unnamed resource keeps its generated name on in-place updates and
 * gets a new name on replacement. In-place namespace updates snapshot the prior state for rollback.
 *
 * <p>The registry schema declares every read-only attribute under a nested pointer
 * ({@code /properties/Namespace/NamespaceArn}), so {@code Fn::GetAtt} takes the dotted form
 * ({@code Namespace.NamespaceArn}, {@code Workgroup.Endpoint.Address}) and each is set under that
 * exact key. An update carries the prior attributes forward, so attributes absent from the live
 * resource must be removed.
 */
@ApplicationScoped
public class RedshiftServerlessCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(RedshiftServerlessCfnProvisioner.class);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            // Jackson 2 found the parameter-names module on the classpath.
            .enable(MapperFeature.DETECT_PARAMETER_NAMES)
            .build();
    private static final String NAMESPACE = "AWS::RedshiftServerless::Namespace";
    private static final String WORKGROUP = "AWS::RedshiftServerless::Workgroup";
    private static final String SNAPSHOT = "AWS::RedshiftServerless::Snapshot";
    private static final int NAME_MAX_LENGTH = 64;
    private static final List<String> UNSUPPORTED_WORKGROUP_PROPERTIES =
            List.of("SnapshotArn", "SnapshotName", "SnapshotOwnerAccount", "RecoveryPointId");

    private final RedshiftServerlessService service;

    @Inject
    public RedshiftServerlessCfnProvisioner(RedshiftServerlessService service) {
        this.service = service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(NAMESPACE, WORKGROUP, SNAPSHOT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        boolean priorIsStub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        NamedChange change = switch (r.getResourceType()) {
            case NAMESPACE -> provisionNamespace(r, props, ctx, priorIsStub);
            case WORKGROUP -> provisionWorkgroup(r, props, ctx, priorIsStub);
            case SNAPSHOT -> provisionSnapshot(r, props, ctx, priorIsStub);
            default -> throw new IllegalStateException(
                    "RedshiftServerlessCfnProvisioner cannot provision " + r.getResourceType());
        };
        ReplacementCleanup.record(r, ctx, attributesBefore, change.replaces());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case NAMESPACE -> CfnDeletes.safeDelete("Redshift Serverless namespace", physicalId,
                    () -> service.deleteNamespace(physicalId, region), "ResourceNotFoundException");
            case WORKGROUP -> CfnDeletes.safeDelete("Redshift Serverless workgroup", physicalId,
                    () -> service.deleteWorkgroup(physicalId, region), "ResourceNotFoundException");
            case SNAPSHOT -> CfnDeletes.safeDelete("Redshift Serverless snapshot", physicalId,
                    () -> service.deleteSnapshot(physicalId, region), "ResourceNotFoundException");
            default -> throw new IllegalStateException(
                    "RedshiftServerlessCfnProvisioner cannot delete " + resourceType);
        }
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
        if (resource.getAttributes().containsKey(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR)
                && !ReplacementCleanup.hasReplacement(resource)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
        if (raw != null) {
            try {
                JsonNode snapshot = MAPPER.readTree(raw);
                service.restoreNamespaceUpdate(MAPPER.treeToValue(snapshot.path("state"), NamespaceUpdateSnapshot.class),
                        JsonNodes.asText(snapshot.path("region")));
                resource.getAttributes().clear();
                snapshot.path("attributes").properties().iterator().forEachRemaining(entry ->
                        resource.getAttributes().put(entry.getKey(), JsonNodes.asText(entry.getValue())));
                return true;
            } catch (JacksonException e) {
                throw new IllegalStateException("Could not read the Redshift Serverless namespace update snapshot", e);
            }
        }
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    private NamedChange provisionNamespace(StackResource r, JsonNode props, ProvisionContext ctx, boolean priorIsStub) {
        NamedChange change = ctx.changes(NAMESPACE, props, ctx.resolveOptional(props, "NamespaceName"),
                r.getLogicalId(), NAME_MAX_LENGTH, true, UnaryOperator.identity(), priorIsStub);
        String name = change.name();
        boolean inPlace = ctx.isUpdate() && !change.replaces() && !priorIsStub;
        String adminUsername = ctx.resolveOptional(props, "AdminUsername");
        String adminUserPassword = ctx.resolveOptional(props, "AdminUserPassword");
        String manageAdminPasswordProperty = ctx.resolveOptional(props, "ManageAdminPassword");
        Boolean manageAdminPassword = manageAdminPasswordProperty == null
                ? null : Boolean.parseBoolean(manageAdminPasswordProperty);
        String adminPasswordSecretKmsKeyId = ctx.resolveOptional(props, "AdminPasswordSecretKmsKeyId");
        String kmsKeyId = ctx.resolveOptional(props, "KmsKeyId");
        String defaultIamRoleArn = ctx.resolveOptional(props, "DefaultIamRoleArn");
        List<String> iamRoles = ctx.resolveStringList(props, "IamRoles");
        List<String> logExports = ctx.resolveStringList(props, "LogExports");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        Namespace namespace;
        if (inPlace) {
            String dbName = ctx.resolveOptional(props, "DbName");
            String currentDbName = service.getNamespace(name, ctx.region()).getDbName();
            if (dbName != null && !dbName.equals(currentDbName)) {
                throw new AwsException("ValidationException",
                        "DbName cannot be changed in place; it is fixed when the namespace is created, so "
                                + "remove the namespace from the template and add it back",
                        400);
            }
            if (r.getAttributes().containsKey(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR)) {
                throw new AwsException("ConflictException", "Namespace update rollback is still pending.", 400);
            }
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
            snapshot.set("attributes", MAPPER.valueToTree(r.getAttributes()));
            snapshot.set("state", MAPPER.valueToTree(service.snapshotNamespaceUpdate(name, ctx.region())));
            r.getAttributes().put(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
            namespace = service.reconcileNamespace(name, adminUsername, adminUserPassword, kmsKeyId,
                    defaultIamRoleArn, iamRoles, logExports, Boolean.TRUE.equals(manageAdminPassword),
                    adminPasswordSecretKmsKeyId, ctx.region());
            reconcileTags(namespace.getNamespaceArn(), tags, ctx);
        } else {
            namespace = service.createNamespace(name, adminUsername, adminUserPassword,
                    ctx.resolveOptional(props, "DbName"), kmsKeyId, defaultIamRoleArn, iamRoles, logExports,
                    tags, manageAdminPassword, adminPasswordSecretKmsKeyId, ctx.region());
        }

        r.setPhysicalId(name);
        r.getAttributes().put("Namespace.NamespaceName", namespace.getNamespaceName());
        r.getAttributes().put("Namespace.NamespaceId", namespace.getNamespaceId());
        r.getAttributes().put("Namespace.NamespaceArn", namespace.getNamespaceArn());
        r.getAttributes().put("Namespace.DbName", namespace.getDbName());
        r.getAttributes().put("Namespace.KmsKeyId", namespace.getKmsKeyId());
        r.getAttributes().put("Namespace.Status", namespace.getStatus());
        r.getAttributes().put("Namespace.CreationDate", namespace.getCreationDate().toString());
        r.getAttributes().put("Namespace.IamRoles", String.join(",", namespace.getIamRoles()));
        r.getAttributes().put("Namespace.LogExports", String.join(",", namespace.getLogExports()));
        if (namespace.getAdminUsername() != null) {
            r.getAttributes().put("Namespace.AdminUsername", namespace.getAdminUsername());
        } else {
            r.getAttributes().remove("Namespace.AdminUsername");
        }
        if (namespace.getDefaultIamRoleArn() != null) {
            r.getAttributes().put("Namespace.DefaultIamRoleArn", namespace.getDefaultIamRoleArn());
        } else {
            r.getAttributes().remove("Namespace.DefaultIamRoleArn");
        }
        return change;
    }

    private NamedChange provisionWorkgroup(StackResource r, JsonNode props, ProvisionContext ctx, boolean priorIsStub) {
        for (String unsupported : UNSUPPORTED_WORKGROUP_PROPERTIES) {
            if (ctx.resolveOptional(props, unsupported) != null) {
                LOG.warnv("{0} is not supported on AWS::RedshiftServerless::Workgroup {1}; restoring from a "
                        + "snapshot is not emulated and the property is ignored", unsupported, r.getLogicalId());
            }
        }
        NamedChange change = ctx.changes(WORKGROUP, props, ctx.resolveOptional(props, "WorkgroupName"),
                r.getLogicalId(), NAME_MAX_LENGTH, true, UnaryOperator.identity(), priorIsStub);
        String name = change.name();
        boolean inPlace = ctx.isUpdate() && !change.replaces() && !priorIsStub;
        String namespaceName = ctx.resolveOptional(props, "NamespaceName");
        WorkgroupSettings settings = settings(props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        Workgroup workgroup;
        if (inPlace) {
            workgroup = service.updateWorkgroup(name, settings, ctx.region());
            reconcileTags(workgroup.getWorkgroupArn(), tags, ctx);
        } else {
            workgroup = service.createWorkgroup(name, namespaceName, settings, tags, ctx.region());
        }

        r.setPhysicalId(name);
        r.getAttributes().put("Workgroup.WorkgroupName", workgroup.getWorkgroupName());
        r.getAttributes().put("Workgroup.WorkgroupId", workgroup.getWorkgroupId());
        r.getAttributes().put("Workgroup.WorkgroupArn", workgroup.getWorkgroupArn());
        r.getAttributes().put("Workgroup.NamespaceName", workgroup.getNamespaceName());
        r.getAttributes().put("Workgroup.Status", workgroup.getStatus());
        r.getAttributes().put("Workgroup.BaseCapacity", String.valueOf(workgroup.getBaseCapacity()));
        r.getAttributes().put("Workgroup.EnhancedVpcRouting", String.valueOf(workgroup.isEnhancedVpcRouting()));
        r.getAttributes().put("Workgroup.PubliclyAccessible", String.valueOf(workgroup.isPubliclyAccessible()));
        r.getAttributes().put("Workgroup.TrackName", workgroup.getTrackName());
        r.getAttributes().put("Workgroup.CreationDate", workgroup.getCreationDate().toString());
        r.getAttributes().put("Workgroup.SecurityGroupIds", String.join(",", workgroup.getSecurityGroupIds()));
        r.getAttributes().put("Workgroup.SubnetIds", String.join(",", workgroup.getSubnetIds()));
        r.getAttributes().put("Workgroup.ConfigParameters", configParametersJson(workgroup.getConfigParameters()));
        r.getAttributes().put("Workgroup.Endpoint.Address", workgroup.getEndpoint().getAddress());
        r.getAttributes().put("Workgroup.Endpoint.Port", String.valueOf(workgroup.getEndpoint().getPort()));
        if (workgroup.getMaxCapacity() != null) {
            r.getAttributes().put("Workgroup.MaxCapacity", String.valueOf(workgroup.getMaxCapacity()));
        } else {
            r.getAttributes().remove("Workgroup.MaxCapacity");
        }
        return change;
    }

    private NamedChange provisionSnapshot(StackResource r, JsonNode props, ProvisionContext ctx, boolean priorIsStub) {
        NamedChange change = ctx.changes(SNAPSHOT, props, ctx.resolveOptional(props, "SnapshotName"),
                r.getLogicalId(), NAME_MAX_LENGTH, true, UnaryOperator.identity(), priorIsStub);
        String name = change.name();
        boolean inPlace = ctx.isUpdate() && !change.replaces() && !priorIsStub;
        Integer retentionPeriod = integer(props, "RetentionPeriod", ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        RedshiftServerlessSnapshot snapshot;
        if (inPlace) {
            boolean hadRetention = r.getAttributes().containsKey("Snapshot.RetentionPeriod");
            Integer effectiveRetention = retentionPeriod == null && hadRetention
                    ? Integer.valueOf(-1) : retentionPeriod;
            snapshot = service.updateSnapshot(name, effectiveRetention, ctx.region());
            reconcileTags(snapshot.getSnapshotArn(), tags, ctx);
        } else {
            String namespaceName = ctx.resolveOptional(props, "NamespaceName");
            if (namespaceName == null || namespaceName.isBlank()) {
                throw new AwsException("ValidationException",
                        "NamespaceName is required for AWS::RedshiftServerless::Snapshot", 400);
            }
            snapshot = service.createSnapshot(name, namespaceName, retentionPeriod, tags, ctx.region());
        }

        r.setPhysicalId(name);
        if (snapshot.getOwnerAccount() != null) {
            r.getAttributes().put("OwnerAccount", snapshot.getOwnerAccount());
            r.getAttributes().put("Snapshot.OwnerAccount", snapshot.getOwnerAccount());
        } else {
            r.getAttributes().remove("OwnerAccount");
            r.getAttributes().remove("Snapshot.OwnerAccount");
        }
        if (snapshot.getAdminUsername() != null) {
            r.getAttributes().put("Snapshot.AdminUsername", snapshot.getAdminUsername());
        } else {
            r.getAttributes().remove("Snapshot.AdminUsername");
        }
        if (snapshot.getKmsKeyId() != null) {
            r.getAttributes().put("Snapshot.KmsKeyId", snapshot.getKmsKeyId());
        } else {
            r.getAttributes().remove("Snapshot.KmsKeyId");
        }
        if (snapshot.getNamespaceArn() != null) {
            r.getAttributes().put("Snapshot.NamespaceArn", snapshot.getNamespaceArn());
        } else {
            r.getAttributes().remove("Snapshot.NamespaceArn");
        }
        if (snapshot.getNamespaceName() != null) {
            r.getAttributes().put("Snapshot.NamespaceName", snapshot.getNamespaceName());
        } else {
            r.getAttributes().remove("Snapshot.NamespaceName");
        }
        if (snapshot.getRetentionPeriod() != null) {
            r.getAttributes().put("Snapshot.RetentionPeriod", String.valueOf(snapshot.getRetentionPeriod()));
        } else {
            r.getAttributes().remove("Snapshot.RetentionPeriod");
        }
        if (snapshot.getSnapshotArn() != null) {
            r.getAttributes().put("Snapshot.SnapshotArn", snapshot.getSnapshotArn());
        } else {
            r.getAttributes().remove("Snapshot.SnapshotArn");
        }
        if (snapshot.getSnapshotCreateTime() != null) {
            r.getAttributes().put("Snapshot.SnapshotCreateTime", snapshot.getSnapshotCreateTime().toString());
        } else {
            r.getAttributes().remove("Snapshot.SnapshotCreateTime");
        }
        if (snapshot.getSnapshotName() != null) {
            r.getAttributes().put("Snapshot.SnapshotName", snapshot.getSnapshotName());
        } else {
            r.getAttributes().remove("Snapshot.SnapshotName");
        }
        if (snapshot.getStatus() != null) {
            r.getAttributes().put("Snapshot.Status", snapshot.getStatus());
        } else {
            r.getAttributes().remove("Snapshot.Status");
        }
        return change;
    }

    private static String configParametersJson(List<ConfigParameter> parameters) {
        ArrayNode array = MAPPER.createArrayNode();
        for (ConfigParameter parameter : parameters) {
            array.addObject()
                    .put("ParameterKey", parameter.getParameterKey())
                    .put("ParameterValue", parameter.getParameterValue());
        }
        return array.toString();
    }

    private static JsonNode parseConfigParametersAttribute(String text) {
        try {
            JsonNode parsed = MAPPER.readTree(text);
            if (parsed != null && parsed.isArray()) {
                return parsed;
            }
        } catch (JacksonException e) {
            LOG.debugv(e, "ConfigParameters is not valid JSON: {0}", text);
        }
        throw new AwsException("ValidationException",
                "ConfigParameters must be a list of ParameterKey/ParameterValue pairs, got: " + text, 400);
    }

    /**
     * CloudFormation drives a resource to the template, so a property the template omits means its
     * default, not "keep what is stored". Every setting that has a default is therefore sent with it,
     * which also resets a value an earlier template set. {@code MaxCapacity} has no default and the
     * API cannot unset it, so removing it from a template leaves the stored value.
     */
    private WorkgroupSettings settings(JsonNode props, ProvisionContext ctx) {
        List<ConfigParameter> configParameters = new ArrayList<>();
        JsonNode configNode = props != null ? ctx.engine().resolveNode(props.get("ConfigParameters")) : null;
        if (configNode != null && configNode.isString() && !configNode.stringValue(null).isBlank()) {
            configNode = parseConfigParametersAttribute(configNode.stringValue(null));
        }
        if (configNode != null && configNode.isArray()) {
            for (JsonNode entry : configNode) {
                configParameters.add(new ConfigParameter(ctx.engine().resolve(entry.path("ParameterKey")),
                        ctx.engine().resolve(entry.path("ParameterValue"))));
            }
        }
        PricePerformanceTarget target = null;
        JsonNode targetNode = props != null ? ctx.engine().resolveNode(props.get("PricePerformanceTarget")) : null;
        if (targetNode != null && targetNode.isObject()) {
            String level = ctx.engine().resolve(targetNode.path("Level"));
            target = new PricePerformanceTarget(ctx.engine().resolve(targetNode.path("Status")),
                    level == null || level.isBlank() ? null : Integer.valueOf(level.trim()));
        } else {
            target = new PricePerformanceTarget("DISABLED", null);
        }
        return new WorkgroupSettings(
                orDefault(integer(props, "BaseCapacity", ctx), RedshiftServerlessService.DEFAULT_BASE_CAPACITY),
                integer(props, "MaxCapacity", ctx),
                orDefault(bool(props, "EnhancedVpcRouting", ctx), Boolean.FALSE),
                orDefault(bool(props, "PubliclyAccessible", ctx), Boolean.FALSE),
                null,
                configParameters,
                ctx.resolveStringList(props, "SecurityGroupIds"),
                ctx.resolveStringList(props, "SubnetIds"),
                orDefault(integer(props, "Port", ctx), RedshiftServerlessService.DEFAULT_PORT),
                target,
                null,
                ctx.resolveOrDefault(props, "TrackName", RedshiftServerlessService.DEFAULT_TRACK_NAME));
    }

    private static <T> T orDefault(T value, T fallback) {
        return value != null ? value : fallback;
    }

    private static Integer integer(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationException", name + " must be an integer, got: " + value, 400);
        }
    }

    private static Boolean bool(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, name);
        return value == null || value.isBlank() ? null : Boolean.valueOf(value.trim());
    }

    /** Drives the stored tags to the template's, since TagResource alone never removes a key. */
    private void reconcileTags(String resourceArn, Map<String, String> desired, ProvisionContext ctx) {
        Map<String, String> current = service.listTagsForResource(resourceArn, ctx.region());
        List<String> stale = ProvisionContext.staleTagKeys(current, desired);
        if (!stale.isEmpty()) {
            service.untagResource(resourceArn, stale, ctx.region());
        }
        if (!desired.isEmpty()) {
            service.tagResource(resourceArn, desired, ctx.region());
        }
    }
}

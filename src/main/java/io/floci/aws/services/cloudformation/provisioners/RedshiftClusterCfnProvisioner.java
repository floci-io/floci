package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterParameterGroup;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.Parameter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions AWS::Redshift::Cluster and its metadata companion types, replacing the generic
 * unsupported-type stub for AWS::Redshift::*. Injects only RedshiftService; discovered by
 * CloudFormationResourceRegistry via CDI.
 */
@ApplicationScoped
public class RedshiftClusterCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(RedshiftClusterCfnProvisioner.class);
    private static final String CLUSTER_IDENTIFIER_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftClusterIdentifier";
    private static final String SNAPSHOT_IDENTIFIER_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftSnapshotIdentifier";
    private static final String RESTORE_MASTER_USERNAME_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftRestoreMasterUsername";
    private static final String MASTER_USER_PASSWORD_HASH_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftMasterUserPasswordHash";
    private static final String DB_NAME_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftDBName";

    private static final String CLUSTER = "AWS::Redshift::Cluster";
    private static final String PARAMETER_GROUP = "AWS::Redshift::ClusterParameterGroup";
    private static final String SUBNET_GROUP = "AWS::Redshift::ClusterSubnetGroup";
    private static final String SECURITY_GROUP = "AWS::Redshift::ClusterSecurityGroup";
    private static final int IDENTIFIER_MAX_LENGTH = 63;
    private static final int METADATA_NAME_MAX_LENGTH = 255;

    private final RedshiftService redshiftService;

    @Inject
    public RedshiftClusterCfnProvisioner(RedshiftService redshiftService) {
        this.redshiftService = redshiftService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLUSTER, PARAMETER_GROUP, SUBNET_GROUP, SECURITY_GROUP);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case CLUSTER -> {
                Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
                provisionCluster(r, props, ctx, attributesBefore);
                ReplacementCleanup.record(r, ctx, attributesBefore);
            }
            case PARAMETER_GROUP -> {
                Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
                provisionParameterGroup(r, props, ctx);
                ReplacementCleanup.record(r, ctx, attributesBefore);
            }
            case SUBNET_GROUP -> provisionSubnetGroup(r, props, ctx);
            case SECURITY_GROUP -> provisionSecurityGroup(r, props, ctx);
            default -> throw new IllegalStateException(
                    "RedshiftClusterCfnProvisioner cannot provision " + r.getResourceType());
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
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    private void provisionCluster(StackResource r, JsonNode props, ProvisionContext ctx,
                                  Map<String, String> attributesBefore) {
        boolean manageMasterPassword = Boolean.parseBoolean(ctx.resolveOptional(props, "ManageMasterPassword"));
        String nodeType = ctx.resolveOptional(props, "NodeType");
        String masterUsername = ctx.resolveOptional(props, "MasterUsername");
        String masterUserPassword = ctx.resolveOptional(props, "MasterUserPassword");
        String snapshotIdentifier = ctx.resolveOptional(props, "SnapshotIdentifier");
        if (snapshotIdentifier != null && snapshotIdentifier.isBlank()) {
            throw new AwsException("ValidationException", "SnapshotIdentifier must not be blank", 400);
        }
        if (snapshotIdentifier != null && manageMasterPassword && masterUserPassword != null) {
            throw new AwsException("ValidationException",
                    "MasterUserPassword cannot be used with ManageMasterPassword", 400);
        }
        if (snapshotIdentifier == null && !manageMasterPassword
                && (masterUserPassword == null || masterUserPassword.isBlank())) {
            throw new AwsException("ValidationException",
                    "MasterUserPassword is required unless ManageMasterPassword is set", 400);
        }
        String subnetGroup = ctx.resolveOptional(props, "ClusterSubnetGroupName");
        List<String> securityGroups = ctx.resolveStringList(props, "VpcSecurityGroupIds");

        String dbName = ctx.resolveOptional(props, "DBName");
        String priorDbName = attributesBefore.getOrDefault(DB_NAME_ATTR, attributesBefore.get("Floci::DBName"));
        boolean dbNameChanged = ctx.isUpdate() && dbName != null && priorDbName != null && !dbName.equals(priorDbName);

        String explicitId = ctx.resolveOptional(props, "ClusterIdentifier");
        Cluster prior = ctx.isUpdate() ? findExistingCluster(ctx.priorPhysicalId()) : null;
        boolean snapshotChanged = ctx.isUpdate()
                && !Objects.equals(snapshotIdentifier, attributesBefore.get(SNAPSHOT_IDENTIFIER_ATTR));
        boolean masterUsernameChanged = snapshotIdentifier == null
                ? prior != null && masterUsername != null && !masterUsername.equals(prior.getMasterUsername())
                : ctx.isUpdate() && !Objects.equals(masterUsername, attributesBefore.get(RESTORE_MASTER_USERNAME_ATTR));
        boolean createOnlyChanged = dbNameChanged || snapshotChanged || masterUsernameChanged
                || prior != null && subnetGroup != null && !Objects.equals(subnetGroup, prior.getClusterSubnetGroupName());
        boolean sameTemplateIdentifier = explicitId == null || explicitId.equals(ctx.priorPhysicalId())
                || explicitId.equals(attributesBefore.get(CLUSTER_IDENTIFIER_ATTR));

        String id;
        if (createOnlyChanged && sameTemplateIdentifier) {
            if (explicitId != null && !explicitId.isBlank()) {
                id = replacementId(explicitId, IDENTIFIER_MAX_LENGTH, true);
            } else {
                id = ctx.generatePhysicalName(r.getLogicalId(), IDENTIFIER_MAX_LENGTH, true);
            }
        } else if (ctx.isUpdate() && sameTemplateIdentifier) {
            id = ctx.priorPhysicalId();
        } else {
            id = ctx.stablePhysicalName(explicitId, r.getLogicalId(), IDENTIFIER_MAX_LENGTH, true);
        }

        warnUnsupported(props, ctx, id);

        // provision() is the update path too. A same-id cluster already on file is reconciled;
        // a derived id that differs from the prior physical id is a replacement handled via ReplacementCleanup.
        Integer requestedNodes = numberOfNodes(props, ctx);
        Cluster cluster;
        if (ctx.reusesPriorEntity(id)) {
            String passwordToApply = null;
            if (!manageMasterPassword && masterUserPassword != null) {
                String passwordHash = Digests.sha256Hex(masterUserPassword);
                boolean passwordExplicitlyChanged = !Objects.equals(passwordHash,
                        attributesBefore.get(MASTER_USER_PASSWORD_HASH_ATTR));
                if (passwordExplicitlyChanged) {
                    passwordToApply = masterUserPassword;
                }
            }

            cluster = redshiftService.modifyCluster(id, nodeType, requestedNodes,
                    passwordToApply, ctx.resolveOptional(props, "ClusterParameterGroupName"),
                    securityGroups);
        } else if (snapshotIdentifier != null) {
            cluster = requestedNodes == null
                    ? redshiftService.restoreFromClusterSnapshot(id, snapshotIdentifier, nodeType, subnetGroup,
                            manageMasterPassword, ctx.resolveOptional(props, "MasterPasswordSecretKmsKeyId"),
                            ctx.region())
                    : redshiftService.restoreFromClusterSnapshot(id, snapshotIdentifier, nodeType, subnetGroup,
                            manageMasterPassword, ctx.resolveOptional(props, "MasterPasswordSecretKmsKeyId"),
                            ctx.region(), requestedNodes);
            String parameterGroup = ctx.resolveOptional(props, "ClusterParameterGroupName");
            if (parameterGroup != null || !securityGroups.isEmpty()) {
                try {
                    cluster = redshiftService.modifyCluster(id, nodeType, requestedNodes,
                            null, parameterGroup, securityGroups);
                } catch (RuntimeException failure) {
                    cleanupRestoredCluster(id, failure);
                    throw failure;
                }
            }
        } else if (manageMasterPassword) {
            String kmsKeyId = JsonNodes.asText(props.path("MasterPasswordSecretKmsKeyId"), null);
            cluster = requestedNodes == null
                    ? redshiftService.createClusterWithManagedMasterPassword(id, nodeType, masterUsername,
                            subnetGroup, securityGroups, List.of(), kmsKeyId, ctx.region())
                    : redshiftService.createClusterWithManagedMasterPassword(id, nodeType, masterUsername,
                            subnetGroup, securityGroups, List.of(), kmsKeyId, ctx.region(), null, null, null,
                            requestedNodes);
        } else {
            cluster = requestedNodes == null
                    ? redshiftService.createCluster(id, nodeType, masterUsername, masterUserPassword,
                            subnetGroup, securityGroups)
                    : redshiftService.createCluster(id, nodeType, masterUsername, masterUserPassword,
                            subnetGroup, securityGroups, List.of(), null, null, null, requestedNodes);
        }

        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        try {
            reconcileTags(redshiftService.clusterArn(id), cluster.getTags(), tags);
        } catch (RuntimeException failure) {
            if (snapshotIdentifier != null && !ctx.reusesPriorEntity(id)) {
                cleanupRestoredCluster(id, failure);
            }
            throw failure;
        }

        r.setPhysicalId(id);
        r.getAttributes().remove(CLUSTER_IDENTIFIER_ATTR);
        if (explicitId != null) {
            r.getAttributes().put(CLUSTER_IDENTIFIER_ATTR, explicitId);
        }
        r.getAttributes().remove(SNAPSHOT_IDENTIFIER_ATTR);
        r.getAttributes().remove(RESTORE_MASTER_USERNAME_ATTR);
        if (snapshotIdentifier != null) {
            r.getAttributes().put(SNAPSHOT_IDENTIFIER_ATTR, snapshotIdentifier);
            if (masterUsername != null) {
                r.getAttributes().put(RESTORE_MASTER_USERNAME_ATTR, masterUsername);
            }
        }
        r.getAttributes().remove(MASTER_USER_PASSWORD_HASH_ATTR);
        if (!manageMasterPassword && masterUserPassword != null) {
            r.getAttributes().put(MASTER_USER_PASSWORD_HASH_ATTR, Digests.sha256Hex(masterUserPassword));
        }
        if (dbName != null && !dbName.isBlank()) {
            r.getAttributes().put(DB_NAME_ATTR, dbName);
        }
        if (cluster.getEndpoint() != null) {
            r.getAttributes().put("Endpoint.Address", cluster.getEndpoint().getAddress());
            r.getAttributes().put("Endpoint.Port", String.valueOf(cluster.getEndpoint().getPort()));
        }
        if (cluster.getMasterPasswordSecretArn() != null) {
            r.getAttributes().put("MasterPasswordSecretArn", cluster.getMasterPasswordSecretArn());
        } else {
            r.getAttributes().remove("MasterPasswordSecretArn");
        }
        r.getAttributes().put("ClusterNamespaceArn", namespaceArn(ctx, id));
    }

    private void cleanupRestoredCluster(String id, RuntimeException failure) {
        try {
            redshiftService.deleteCluster(id);
        } catch (RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
            LOG.warnv(cleanupFailure, "Failed to clean up restored cluster {0}", id);
        }
    }

    private Integer numberOfNodes(JsonNode props, ProvisionContext ctx) {
        String raw = ctx.resolveOptional(props, "NumberOfNodes");
        return raw == null || raw.isBlank() ? null : Integer.valueOf(raw);
    }

    /** Deterministic from the cluster identity: enough for a template that feeds it to a policy. */
    private String namespaceArn(ProvisionContext ctx, String clusterId) {
        UUID ns = UUID.nameUUIDFromBytes(
                (ctx.accountId() + ":" + clusterId).getBytes(StandardCharsets.UTF_8));
        return AwsArnUtils.Arn.of("redshift", ctx.region(), ctx.accountId(), "namespace:" + ns).toString();
    }

    private void warnUnsupported(JsonNode props, ProvisionContext ctx, String id) {
        String dbName = ctx.resolveOptional(props, "DBName");
        if (dbName != null && !dbName.isBlank() && !"dev".equals(dbName)) {
            LOG.warnv("Cluster {0}: DBName={1} ignored, the emulated container database is always dev", id, dbName);
        }
        if (ctx.resolveOptional(props, "Port") != null) {
            LOG.warnv("Cluster {0}: Port ignored, Floci assigns the host proxy port", id);
        }
        if (!ctx.isUpdate() && ctx.resolveOptional(props, "SnapshotIdentifier") == null
                && ctx.resolveOptional(props, "ClusterParameterGroupName") != null) {
            LOG.warnv("Cluster {0}: ClusterParameterGroupName is only applied on update", id);
        }
    }

    private void provisionParameterGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String explicitName = ctx.resolveOptional(props, "ParameterGroupName");
        String family = ctx.resolveOptional(props, "ParameterGroupFamily");
        String description = ctx.resolveOptional(props, "Description");

        // Description and ParameterGroupFamily are AWS replacement properties; ParameterGroupName
        // already forces replacement because a changed explicit name yields a different id below.
        ClusterParameterGroup prior = ctx.isUpdate() ? findExistingParameterGroup(ctx.priorPhysicalId()) : null;
        boolean createOnlyChanged = prior != null && (
                (family != null && !family.equals(prior.getParameterGroupFamily()))
                || (description != null && !description.equals(prior.getDescription())));

        String id;
        if (createOnlyChanged && (explicitName == null || explicitName.equals(ctx.priorPhysicalId()))) {
            String base = explicitName != null && !explicitName.isBlank() ? explicitName : r.getLogicalId();
            id = replacementId(base, METADATA_NAME_MAX_LENGTH, false);
        } else {
            id = ctx.stablePhysicalName(explicitName, r.getLogicalId(), METADATA_NAME_MAX_LENGTH, false);
        }

        if (!ctx.reusesPriorEntity(id)) {
            redshiftService.createClusterParameterGroup(id, family, description);
        }

        List<Parameter> parameters = parseParameters(props);
        if (!parameters.isEmpty()) {
            redshiftService.modifyClusterParameterGroup(id, parameters);
        }

        reconcileTags(redshiftService.parameterGroupArn(id),
                redshiftService.getClusterParameterGroup(id).map(ClusterParameterGroup::getTags).orElse(null),
                ctx.resolveTags(props, "Tags"));

        r.setPhysicalId(id);
    }

    /** Drives the stored tags to the template's, since CreateTags alone never removes a key. */
    private void reconcileTags(String resourceArn, Map<String, String> current, Map<String, String> desired) {
        List<String> stale = ProvisionContext.staleTagKeys(current, desired);
        if (!stale.isEmpty()) {
            redshiftService.deleteTags(resourceArn, stale);
        }
        if (!desired.isEmpty()) {
            redshiftService.createTags(resourceArn, desired);
        }
    }

    private ClusterParameterGroup findExistingParameterGroup(String parameterGroupName) {
        if (parameterGroupName == null || parameterGroupName.isBlank()) {
            return null;
        }
        return redshiftService.getClusterParameterGroup(parameterGroupName).orElse(null);
    }

    private List<Parameter> parseParameters(JsonNode props) {
        JsonNode params = props != null ? props.get("Parameters") : null;
        if (params == null || !params.isArray()) {
            return List.of();
        }
        List<Parameter> parsed = new ArrayList<>();
        for (JsonNode p : params) {
            String name = JsonNodes.asText(p.path("ParameterName"), null);
            if (name == null || name.isBlank()) {
                continue;
            }
            parsed.add(new Parameter(name, JsonNodes.asText(p.path("ParameterValue"), null)));
        }
        return parsed;
    }

    private void provisionSubnetGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String explicitName = ctx.resolveOptional(props, "ClusterSubnetGroupName");
        String id = ctx.stablePhysicalName(explicitName, r.getLogicalId(), METADATA_NAME_MAX_LENGTH, false);
        String description = ctx.resolveOptional(props, "Description");
        List<String> subnetIds = ctx.resolveStringList(props, "SubnetIds");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        if (ctx.reusesPriorEntity(id)) {
            ClusterSubnetGroup group = redshiftService.modifyClusterSubnetGroup(id, description, subnetIds);
            reconcileTags(redshiftService.subnetGroupArn(id), group.getTags(), tags);
        } else {
            redshiftService.createClusterSubnetGroup(id, description, null, subnetIds, tags);
        }

        r.setPhysicalId(id);
        r.getAttributes().put("ClusterSubnetGroupName", id);
    }

    private void provisionSecurityGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String id = ctx.stablePhysicalName(null, r.getLogicalId(), METADATA_NAME_MAX_LENGTH, false);
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (resourceType == null || physicalId == null) {
            return;
        }
        switch (resourceType) {
            case CLUSTER -> CfnDeletes.safeDelete("Redshift cluster", physicalId,
                    () -> redshiftService.deleteCluster(physicalId), "ClusterNotFound");
            case PARAMETER_GROUP -> CfnDeletes.safeDelete("Redshift parameter group", physicalId,
                    () -> redshiftService.deleteClusterParameterGroup(physicalId),
                    "ClusterParameterGroupNotFound", "ClusterParameterGroupNotFoundFault");
            case SUBNET_GROUP -> CfnDeletes.safeDelete("Redshift subnet group", physicalId,
                    () -> redshiftService.deleteClusterSubnetGroup(physicalId),
                    "ClusterSubnetGroupNotFound", "ClusterSubnetGroupNotFoundFault");
            case SECURITY_GROUP -> {
                // Accept-only, delete is a no-op
            }
            default -> {
            }
        }
    }

    private Cluster findExistingCluster(String clusterIdentifier) {
        if (clusterIdentifier == null || clusterIdentifier.isBlank()) {
            return null;
        }
        try {
            List<Cluster> list = redshiftService.describeClusters(clusterIdentifier);
            return (list != null && !list.isEmpty()) ? list.get(0) : null;
        } catch (AwsException e) {
            if ("ClusterNotFound".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    private String replacementId(String baseId, int maxLength, boolean lowercase) {
        String suffix = "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        int keep = Math.max(0, maxLength - suffix.length());
        String prefix = baseId.length() > keep ? baseId.substring(0, keep) : baseId;
        while (prefix.endsWith("-")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        String result = prefix + suffix;
        return lowercase ? result.toLowerCase() : result;
    }
}

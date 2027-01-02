package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbParameterGroup;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyAuth;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import io.floci.aws.services.rds.model.DbRoleAssociation;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.floci.aws.core.common.Strings.blankToNull;

/**
 * CloudFormation provisioning for RDS: the two parameter-group types, {@code DBSubnetGroup},
 * {@code DBInstance}, {@code DBCluster}, {@code ClusterSnapshot}, {@code DBProxy} and {@code DBProxyTargetGroup}
 * (eight types).
 * Extracted from the former CloudFormation monolith.
 *
 * <p>Every type here deletes by physical id alone, so the id-only
 * {@link #delete(String, String, String)} serves all eight. {@code DBCluster} and {@code DBInstance}
 * are the types that replace through {@link ReplacementCleanup}, as is {@code ClusterSnapshot}; see
 * {@code provisionDbCluster}, {@code provisionDbInstance} and {@code provisionClusterSnapshot}.
 *
 * <p>Unlike most extractions this one does not take {@code RdsService} out of the monolith.
 * {@code AWS::SecretsManager::SecretTargetAttachment} is still served there and reads an
 * instance's or cluster's endpoint to build its connection detail, so the monolith keeps its own
 * reference to the service.
 */
@ApplicationScoped
public class RdsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(RdsCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int RESET_PARAMETERS_BATCH = 20;

    /**
     * The createOnlyProperties of {@code AWS::RDS::DBCluster} that nothing on the cluster on file
     * records. {@code DBClusterIdentifier} is the physical id, {@code EngineMode},
     * {@code StorageEncrypted} and {@code DatabaseName} are fields of the cluster, but Floci does not
     * emulate a KMS key, public access or a restore source on a cluster, and the subnet group the
     * template names is compared as the template spelled it, so a change to one of these can only
     * be seen against what the template said last time. The values the last successful provision
     * resolved are kept on the resource under {@link #DB_CLUSTER_CREATE_ONLY}, which is how
     * CloudFormation decides too: on the template's change, not on the live entity.
     */
    static final List<String> DB_CLUSTER_RECORDED_CREATE_ONLY = List.of(
            "ClusterScalabilityType", "DBSubnetGroupName", "DBSystemId", "KmsKeyId",
            "PubliclyAccessible", "RestoreToTime", "RestoreType", "SnapshotIdentifier",
            "SourceDBClusterIdentifier", "SourceDbClusterResourceId", "SourceRegion",
            "UseLatestRestorableTime");
    /**
     * {@code AvailabilityZones}, which the schema makes create-only under conditions: Floci replaces
     * the cluster on any change to the list, its order included, as a change set reports it. It is
     * recorded as the JSON array the template resolves to, or an empty value when the template leaves
     * it out, so an empty list and none differ as they do to a change set. A record without it
     * predates it, and the prior template's list stands in.
     */
    private static final String DB_CLUSTER_AVAILABILITY_ZONES = "AvailabilityZones";
    /**
     * The booleans among {@link #DB_CLUSTER_RECORDED_CREATE_ONLY}, recorded as {@code true}/
     * {@code false} however the template spelled them. {@code UseLatestRestorableTime} defaults to
     * false, so an absent one is recorded as false. {@code PubliclyAccessible} has no fixed default
     * (AWS documents true without a subnet group or with the default one, false with a custom one),
     * so an absent one is recorded as absent and a template that later spells out either value is a
     * change: the cluster may have been created public.
     */
    private static final Set<String> DB_CLUSTER_BOOLEAN_CREATE_ONLY =
            Set.of("PubliclyAccessible", "UseLatestRestorableTime");
    private static final Set<String> DB_CLUSTER_DEFAULT_FALSE_CREATE_ONLY = Set.of("UseLatestRestorableTime");
    /**
     * The recorded createOnly values of a DB cluster resource, a JSON object keyed by property.
     * Internal, like the other {@code __Floci} attributes. A resource provisioned before these were
     * recorded has none, and its first update records them without replacing anything. The record
     * an update overwrote is kept until the update commits, so a rollback puts it back beside the
     * prior cluster.
     */
    private static final CreateOnlyInputs DB_CLUSTER_CREATE_ONLY = new CreateOnlyInputs(
            "__FlociDbClusterCreateOnly", "__FlociDbClusterCreateOnlyPrior");

    /**
     * The {@code AssociatedRoles} the template declared at the last successful provision, a JSON
     * array of {@code {RoleArn, FeatureName}}. An update removes only roles this record names and
     * the template no longer does, so a role associated outside the stack is left in place. The
     * record an update overwrote is kept until the update commits, so a rollback that puts the prior
     * cluster or instance back puts its record back too.
     */
    private static final CreateOnlyInputs ASSOCIATED_ROLES = new CreateOnlyInputs(
            "__FlociAssociatedRoles", "__FlociAssociatedRolesPrior");

    /**
     * The {@code StorageEncrypted} a DB instance resource was last provisioned with, {@code true} or
     * {@code false}. The property is createOnly, so an update that changes it replaces the instance.
     * The change is read against this record, as CloudFormation reads the template's change, and not
     * against the instance: one a stack created before Floci applied the property is unencrypted
     * whatever its template said. Such a resource has no record, so its first update reads the
     * previous template's value instead, resolved with the previous deployment's parameters (see
     * {@link ProvisionContext}), and replaces the instance only when that changed, a change made only
     * through a parameter included.
     */
    private static final CreateOnlyInputs DB_INSTANCE_STORAGE_ENCRYPTED = new CreateOnlyInputs(
            "__FlociDbInstanceStorageEncrypted", "__FlociDbInstanceStorageEncryptedPrior");
    /**
     * What an update that kept a DB instance or cluster needs for {@link #rollbackUpdate}: the region
     * and whether it changed anything else, which has no rollback here. An instance's record holds the
     * VPC security groups it had when the update changed them; a cluster's holds all it can change
     * (see {@link DbClusterInPlaceState}).
     * A cluster's record holds its previous master password, a secret, so the update's commit clears
     * it: only a rollback needs it, and {@link #completeUpdate} drops it on every committed update.
     */
    static final String DB_INSTANCE_PRIOR_IN_PLACE_ATTR = "__FlociDbInstancePriorInPlaceUpdate";

    private static final String DB_CLUSTER_PARAMETER_GROUP = "AWS::RDS::DBClusterParameterGroup";
    /** The parameters of the last deployed template: the next update resets the ones its template omits. */
    static final String DEPLOYED_PARAMETERS_ATTR = "__FlociDbParameterGroupParameters";
    /** The parameters an update of a kept group changed, for its rollback. */
    static final String PARAMETERS_SNAPSHOT_ATTR = "__FlociDbParameterGroupSnapshot";
    /** The tag keys the template of a subnet or parameter group declared at the last successful provision. */
    static final String TAG_KEYS_ATTR = "__FlociDbGroupTagKeys";
    /** The tags an update changed on a group it kept, as they were before it, with the group's ARN and Region. */
    static final String TAGS_SNAPSHOT_ATTR = "__FlociDbGroupTagsSnapshot";
    /** The subnets a DB subnet group had before an update that kept it, with its Region. */
    static final String SUBNETS_SNAPSHOT_ATTR = "__FlociDbSubnetGroupSnapshot";

    private final RdsService rdsService;
    private final CfnDynamicReferences dynamicReferences;

    @Inject
    public RdsCfnProvisioner(RdsService rdsService, CfnDynamicReferences dynamicReferences) {
        this.rdsService = rdsService;
        this.dynamicReferences = dynamicReferences;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(
                "AWS::RDS::DBSubnetGroup",
                "AWS::RDS::DBParameterGroup",
                DB_CLUSTER_PARAMETER_GROUP,
                "AWS::RDS::DBInstance",
                "AWS::RDS::DBCluster",
                "AWS::RDS::ClusterSnapshot",
                "AWS::RDS::DBProxy",
                "AWS::RDS::DBProxyTargetGroup");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        r.getAttributes().remove(TAGS_SNAPSHOT_ATTR);
        r.getAttributes().remove(SUBNETS_SNAPSHOT_ATTR);
        switch (r.getResourceType()) {
            case "AWS::RDS::DBSubnetGroup" -> provisionDbSubnetGroup(r, props, engine, ctx, region);
            case "AWS::RDS::DBParameterGroup" -> provisionDbParameterGroup(r, props, engine, ctx, region);
            case DB_CLUSTER_PARAMETER_GROUP ->
                    provisionDbClusterParameterGroup(r, props, engine, ctx, region);
            case "AWS::RDS::DBInstance" -> provisionDbInstance(r, props, engine, ctx, region);
            case "AWS::RDS::DBCluster" -> provisionDbCluster(r, props, engine, ctx, region);
            case "AWS::RDS::ClusterSnapshot" -> provisionClusterSnapshot(r, props, engine, ctx, region);
            case "AWS::RDS::DBProxy" -> provisionDbProxy(r, props, engine, region);
            case "AWS::RDS::DBProxyTargetGroup" -> provisionDbProxyTargetGroup(r, props, engine, region);
            default -> throw new IllegalStateException(
                    "RdsCfnProvisioner received an unsupported type: " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case "AWS::RDS::DBInstance" -> CfnDeletes.safeDelete("DB instance", physicalId,
                    () -> rdsService.deleteDbInstance(physicalId, region), "DBInstanceNotFound");
            case "AWS::RDS::DBCluster" -> CfnDeletes.safeDelete("DB cluster", physicalId,
                    () -> rdsService.deleteDbCluster(physicalId, region), "DBClusterNotFoundFault");
            // Ref is the snapshot ARN; the identifier is its last segment.
            case "AWS::RDS::ClusterSnapshot" -> CfnDeletes.safeDelete("DB cluster snapshot", physicalId,
                    () -> rdsService.deleteDbClusterSnapshot(
                            clusterSnapshotId(physicalId), region),
                    "DBClusterSnapshotNotFoundFault");
            case "AWS::RDS::DBProxy" -> deleteDbProxySafe(physicalId, region);
            case "AWS::RDS::DBProxyTargetGroup" -> clearDbProxyTargetGroupSafe(physicalId, region);
            case "AWS::RDS::DBSubnetGroup" -> rdsService.deleteDbSubnetGroup(physicalId, region);
            case "AWS::RDS::DBParameterGroup" -> rdsService.deleteDbParameterGroup(physicalId, region);
            case DB_CLUSTER_PARAMETER_GROUP ->
                    rdsService.deleteDbClusterParameterGroup(physicalId, region);
            default -> throw new IllegalStateException(
                    "RdsCfnProvisioner received an unsupported type: " + resourceType);
        }
    }

    // ── replacement lifecycle: only DBCluster, DBInstance and ClusterSnapshot record one, so the
    // other types answer "no cleanup owed" through ReplacementCleanup's own empty-record handling ──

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
        // An in-place update owes no cleanup, so the engine calls clearUpdate only after a
        // replacement: the records a rollback would have spent go here, or the next update's
        // rollback would put back the ones this update replaced.
        clearPriorRecords(resource);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        clearPriorRecords(resource);
        ReplacementCleanup.clear(resource);
    }

    /**
     * A replacement is undone through the cleanup record: the resource names the displaced cluster
     * or instance again and the replacement is deleted. The createOnly and roles records follow it
     * back, since {@link ReplacementCleanup} leaves {@code __Floci} attributes alone, even when the
     * replacement's delete fails, as the resource names the displaced one from then on. Without a
     * record the update was in place: a cluster's settings are put back from its snapshot, and an
     * instance's VPC security groups, and the rollback counts as done when the update changed nothing
     * else. A record carrying the {@code cluster} flag puts back a DB cluster's settings and its roles;
     * a role that cannot be put back fails the rollback and keeps the record, so a retry tries again.
     * A parameter group gets back its tags and the parameters the update changed, and a subnet group its
     * tags and its subnets. One whose tags alone were still to be put back is done with them.
     * Any other in-place change to an instance needs a snapshot this provisioner does not keep, so
     * the engine keeps reporting it as not rolled back.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean replaced;
        try {
            replaced = ReplacementCleanup.rollback(resource, this::delete);
        } finally {
            restorePriorRecords(resource);
        }
        if (replaced) {
            resource.getAttributes().remove(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
            return true;
        }
        boolean tagsRestored = restoreTags(resource);
        if (resource.getAttributes().containsKey(PARAMETERS_SNAPSHOT_ATTR)) {
            return restoreParameters(resource);
        }
        if (resource.getAttributes().containsKey(SUBNETS_SNAPSHOT_ATTR)) {
            return restoreSubnets(resource);
        }
        return tagsRestored || restoreDbInstanceInPlaceUpdate(resource);
    }

    private static void restorePriorRecords(StackResource resource) {
        DB_CLUSTER_CREATE_ONLY.restorePrior(resource);
        ASSOCIATED_ROLES.restorePrior(resource);
        DB_INSTANCE_STORAGE_ENCRYPTED.restorePrior(resource);
    }

    private static void clearPriorRecords(StackResource resource) {
        DB_CLUSTER_CREATE_ONLY.clearPrior(resource);
        ASSOCIATED_ROLES.clearPrior(resource);
        DB_INSTANCE_STORAGE_ENCRYPTED.clearPrior(resource);
        resource.getAttributes().remove(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
        resource.getAttributes().remove(PARAMETERS_SNAPSHOT_ATTR);
        resource.getAttributes().remove(TAGS_SNAPSHOT_ATTR);
        resource.getAttributes().remove(SUBNETS_SNAPSHOT_ATTR);
    }

    /**
     * Puts back the VPC security groups an update that kept the instance changed, and answers whether
     * that undid the whole update. The saved record is dropped only once the groups are back, so an
     * instance gone since the update fails the rollback, and a retried one tries again. A record
     * carrying the {@code cluster} flag puts back a DB cluster's settings the same way, and is kept
     * too when a role could not be put back.
     */
    private boolean restoreDbInstanceInPlaceUpdate(StackResource resource) {
        String saved = resource.getAttributes().get(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
        if (saved == null) {
            return false;
        }
        JsonNode prior;
        try {
            prior = MAPPER.readTree(saved);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the saved in-place update of "
                    + resource.getLogicalId(), e);
        }
        JsonNode groups = prior.path("vpcSecurityGroups");
        boolean otherChanges = JsonNodes.asBoolean(prior.path("otherChanges"), true);
        if (JsonNodes.asBoolean(prior.path("cluster"), false) && !prior.path("httpEndpoint").isMissingNode()) {
            if (!DbClusterInPlaceState.restore(rdsService, resource.getPhysicalId(), prior)) {
                return false;
            }
        } else if (groups.isArray()) {
            List<String> groupIds = new ArrayList<>();
            groups.forEach(group -> groupIds.add(JsonNodes.asText(group)));
            String region = JsonNodes.asText(prior.path("region"));
            if (JsonNodes.asBoolean(prior.path("cluster"), false)) {
                // a cluster record from before the settings were kept holds only the groups
                rdsService.setDbClusterRequestSettings(resource.getPhysicalId(), region, groupIds, null, null);
            } else {
                rdsService.setDbInstanceVpcSecurityGroups(region, resource.getPhysicalId(), groupIds);
            }
        }
        resource.getAttributes().remove(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
        return !otherChanges;
    }

    private void provisionDbSubnetGroup(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                        ProvisionContext ctx, String region) {
        String explicitName = resolveOptional(props, "DBSubnetGroupName", engine);
        // A stack an older build provisioned recorded the name as written; RDS names are lower case.
        String priorPhysicalId = ctx.isUpdate() && ctx.priorPhysicalId() != null
                ? RdsService.subnetGroupName(ctx.priorPhysicalId()) : null;
        String name;
        if (explicitName != null && !explicitName.isBlank()) {
            name = RdsService.subnetGroupName(explicitName);
        } else if (priorPhysicalId != null) {
            // No explicit name: keep the name RDS already has on file instead of generating a fresh
            // one on every update, which would otherwise orphan the previously provisioned group.
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }
        String description = firstNonBlank(resolveOptional(props, "DBSubnetGroupDescription", engine),
                "Managed by CloudFormation");
        // SubnetIds may be a literal array, or a list-valued intrinsic such as CDK's
        // Fn::Split over a cross-stack Fn::ImportValue when the source VPC exports its
        // subnet ids as one comma-joined value (issue #2937).
        List<String> subnetIds = props != null && props.has("SubnetIds")
                ? engine.resolveStringList(props.get("SubnetIds"))
                : new ArrayList<>();
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        // On UpdateStack, provision() is re-invoked for every resource regardless of whether its
        // properties actually changed, so a same-named group already on file must be reconciled in
        // place rather than re-created (createDbSubnetGroup throws DBSubnetGroupAlreadyExists).
        DbSubnetGroup existing = sameNameExistingResource(priorPhysicalId, name, n -> rdsService.getDbSubnetGroup(n, region));
        if (existing != null) {
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
            snapshot.set("subnetIds", MAPPER.valueToTree(existing.getSubnetIds()));
            r.getAttributes().put(SUBNETS_SNAPSHOT_ATTR, snapshot.toString());
        }
        DbSubnetGroup group = existing != null
                ? rdsService.modifyDbSubnetGroup(name, subnetIds, region)
                : rdsService.createDbSubnetGroup(name, description, subnetIds, region);
        r.setPhysicalId(group.getDbSubnetGroupName());
        r.getAttributes().put("DBSubnetGroupName", group.getDbSubnetGroupName());
        if (group.getDbSubnetGroupArn() != null) {
            r.getAttributes().put("DBSubnetGroupArn", group.getDbSubnetGroupArn());
        }
        applyTags(r, tags, ctx, existing == null, group.getDbSubnetGroupArn(), () -> restoreSubnets(r));
        deleteRenamedResource(priorPhysicalId, name, id -> rdsService.deleteDbSubnetGroup(id, region), "DB subnet group");
    }

    private boolean restoreSubnets(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SUBNETS_SNAPSHOT_ATTR);
        List<String> subnetIds = new ArrayList<>();
        snapshot.path("subnetIds").forEach(subnetId -> subnetIds.add(JsonNodes.asText(subnetId)));
        rdsService.modifyDbSubnetGroup(resource.getPhysicalId(), subnetIds,
                CfnRollback.snapshotText(snapshot, "region"));
        resource.getAttributes().remove(SUBNETS_SNAPSHOT_ATTR);
        return true;
    }

    /** The snapshot id of a Ref; a stack persisted before the provisioner holds the stub's bare id. */
    private static String clusterSnapshotId(String physicalId) {
        return AwsArnUtils.isArn(physicalId) ? AwsArnUtils.parse(physicalId).resourceId() : physicalId;
    }

    private void provisionClusterSnapshot(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                          ProvisionContext ctx, String region) {
        // The identifiers are createOnly, so a re-run of an unchanged resource keeps its snapshot;
        // Tags are writable and are brought to the template in place. A changed identifier replaces:
        // the new snapshot is taken from the new source and the old one goes once the update commits.
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        // No prior physical id (an update after a failed create): nothing to replace, just create.
        boolean update = ctx.isUpdate();
        boolean replaces = update
                && ctx.changes("AWS::RDS::ClusterSnapshot", props).requiresReplacement();
        Map<String, String> desired = parseCfnTags(props != null ? props.get("Tags") : null, engine);
        if (update && !replaces) {
            Map<String, String> current = rdsService.listTagsForResource(ctx.priorPhysicalId(), region);
            List<String> stale = ProvisionContext.staleTagKeys(current, desired);
            if (!stale.isEmpty()) {
                rdsService.removeTagsFromResource(ctx.priorPhysicalId(), stale, region);
            }
            if (!desired.isEmpty()) {
                rdsService.addTagsToResource(ctx.priorPhysicalId(), desired, region);
            }
        } else {
            String snapshotId = resolveOptional(props, "DBClusterSnapshotIdentifier", engine);
            if (replaces && clusterSnapshotId(ctx.priorPhysicalId()).equals(snapshotId)) {
                throw CfnExceptions.customNamedReplacement(snapshotId);
            }
            DbClusterSnapshot snapshot = rdsService.createDbClusterSnapshot(
                    snapshotId, resolveOptional(props, "DBClusterIdentifier", engine), desired, region);
            r.setPhysicalId(snapshot.getDbClusterSnapshotArn());
            r.getAttributes().put("DBClusterSnapshotArn", snapshot.getDbClusterSnapshotArn());
        }
        ReplacementCleanup.record(r, ctx, attributesBefore, replaces);
    }

    private void provisionDbParameterGroup(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                           ProvisionContext ctx, String region) {
        String explicitName = resolveOptional(props, "DBParameterGroupName", engine);
        String priorPhysicalId = r.getPhysicalId();
        String name;
        if (explicitName != null && !explicitName.isBlank()) {
            name = explicitName;
        } else if (priorPhysicalId != null) {
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }
        String description = CfnPropertyTypes.requireText("Description", resolveOptional(props, "Description", engine));
        String family = CfnPropertyTypes.requireText("Family", resolveOptional(props, "Family", engine));
        Map<String, String> parameters = resolveParameters(props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        // DBParameterGroupName, Family and Description are all immutable on real AWS (any change
        // replaces the resource), so a same-named group already on file only gets its parameters updated.
        DbParameterGroup existing = sameNameExistingResource(priorPhysicalId, name,
                n -> rdsService.getDbParameterGroup(n, region));
        DbParameterGroup group;
        if (existing != null) {
            group = existing;
        } else {
            group = rdsService.createDbParameterGroup(name, family, description, region);
        }
        r.setPhysicalId(group.getDbParameterGroupName());
        r.getAttributes().put("DBParameterGroupName", group.getDbParameterGroupName());
        if (group.getDbParameterGroupArn() != null) {
            r.getAttributes().put("DBParameterGroupArn", group.getDbParameterGroupArn());
        }
        applyParameters(r, parameters, ctx, existing == null ? null : existing.getParameters());
        applyTags(r, tags, ctx, existing == null, group.getDbParameterGroupArn(), () -> restoreParameters(r));
        deleteRenamedResource(priorPhysicalId, name, id -> rdsService.deleteDbParameterGroup(id, region),
                "DB parameter group");
    }

    private void provisionDbClusterParameterGroup(StackResource r, JsonNode props,
                                                  CloudFormationTemplateEngine engine,
                                                  ProvisionContext ctx, String region) {
        String explicitName = resolveOptional(props, "DBClusterParameterGroupName", engine);
        String priorPhysicalId = r.getPhysicalId();
        String name;
        if (explicitName != null && !explicitName.isBlank()) {
            name = explicitName;
        } else if (priorPhysicalId != null) {
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }
        String description = CfnPropertyTypes.requireText("Description", resolveOptional(props, "Description", engine));
        String family = CfnPropertyTypes.requireText("Family", resolveOptional(props, "Family", engine));
        Map<String, String> parameters = resolveParameters(props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (parameters == null) {
            throw CfnPropertyTypes.modelValidation("#: required key [Parameters] not found)");
        }

        // Same immutability rationale as provisionDbParameterGroup above.
        DbClusterParameterGroup existing = sameNameExistingResource(priorPhysicalId, name,
                n -> rdsService.getDbClusterParameterGroup(n, region));
        DbClusterParameterGroup group;
        if (existing != null) {
            group = existing;
        } else {
            group = rdsService.createDbClusterParameterGroup(name, family, description, region);
        }
        r.setPhysicalId(group.getDbClusterParameterGroupName());
        r.getAttributes().put("DBClusterParameterGroupName", group.getDbClusterParameterGroupName());
        applyParameters(r, parameters, ctx, existing == null ? null : existing.getParameters());
        applyTags(r, tags, ctx, existing == null, group.getDbClusterParameterGroupArn(), () -> restoreParameters(r));
        deleteRenamedResource(priorPhysicalId, name, id -> rdsService.deleteDbClusterParameterGroup(id, region),
                "DB cluster parameter group");
    }

    /**
     * Brings the tags of a subnet or parameter group to the template's, {@code desired}, leaving one added outside
     * the stack. A failure deletes a group this deployment created, and gives a kept one its tags back after
     * {@code undoChange}, which puts back what this update changed before the tags.
     */
    private void applyTags(StackResource r, Map<String, String> desired, ProvisionContext ctx, boolean created,
                           String arn, Runnable undoChange) {
        CfnRollback.guarded(r, ctx, created, () -> delete(r.getResourceType(), r.getPhysicalId(), ctx.region()),
                () -> {
                    undoChange.run();
                    restoreTags(r);
                },
                () -> {
                    Set<String> owned = created ? Set.of() : Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
                    Map<String, String> current = created
                            ? Map.of() : rdsService.listTagsForResource(arn, ctx.region());
                    if (Ec2Tags.changesOwned(owned, desired, current)) {
                        if (!created) {
                            snapshotTags(r, arn, ctx.region(), owned, desired, current);
                        }
                        writeTags(arn, ctx.region(), owned, desired);
                    }
                });
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desired);
    }

    private static void snapshotTags(StackResource r, String arn, String region, Set<String> owned,
                                     Map<String, String> desired, Map<String, String> current) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("arn", arn).put("region", region);
        Ec2Tags.snapshotOwned(snapshot, owned, desired, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(TAGS_SNAPSHOT_ATTR, snapshot.toString());
    }

    /** Puts back the tags the update changed, and answers whether there were any. */
    private boolean restoreTags(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, TAGS_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        writeTags(CfnRollback.snapshotText(snapshot, "arn"), CfnRollback.snapshotText(snapshot, "region"),
                Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
        resource.getAttributes().remove(TAGS_SNAPSHOT_ATTR);
        return true;
    }

    private void writeTags(String arn, String region, Set<String> managed, Map<String, String> desired) {
        CfnRollback.reconcileTags(managed, desired,
                dropped -> rdsService.removeTagsFromResource(arn, dropped, region),
                added -> rdsService.addTagsToResource(arn, added, region));
    }

    /**
     * Writes the template's parameters, {@code declared}, to the group and resets the dropped ones.
     * {@code current} is null for a group this deployment created, which a failure here deletes again. A kept
     * group's values are snapshotted first, so this failure or a later resource's puts them back.
     */
    private void applyParameters(StackResource r, Map<String, String> declared, ProvisionContext ctx,
                                 Map<String, String> current) {
        r.getAttributes().remove(PARAMETERS_SNAPSHOT_ATTR);
        boolean created = current == null;
        Map<String, String> desired = declared == null ? Map.of() : declared;
        Set<String> dropped = created ? Set.of() : droppedParameters(r, declared, current);
        if (!created) {
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
            Ec2Tags.snapshotOwned(snapshot, dropped, desired, current,
                    r.getAttributes().get(DEPLOYED_PARAMETERS_ATTR));
            r.getAttributes().put(PARAMETERS_SNAPSHOT_ATTR, snapshot.toString());
        }
        CfnRollback.guarded(r, ctx, created, () -> delete(r.getResourceType(), r.getPhysicalId(), ctx.region()),
                () -> restoreParameters(r), () -> reconcileParameters(r, ctx.region(), dropped, desired));
        r.getAttributes().put(DEPLOYED_PARAMETERS_ATTR, MAPPER.writeValueAsString(desired));
    }

    /**
     * The deployed parameters an update resets because its template omits them. As the AWS handlers do, a DB
     * parameter group keeps them all when the template has no {@code Parameters}, and a DB cluster parameter group
     * keeps one whose value was changed outside the stack.
     */
    private static Set<String> droppedParameters(StackResource r, Map<String, String> declared,
                                                 Map<String, String> current) {
        boolean cluster = DB_CLUSTER_PARAMETER_GROUP.equals(r.getResourceType());
        JsonNode deployed = CfnRollback.updateSnapshot(r, DEPLOYED_PARAMETERS_ATTR);
        Set<String> dropped = new LinkedHashSet<>();
        if (deployed == null || declared == null) {
            return dropped;
        }
        deployed.properties().forEach(parameter -> {
            String name = parameter.getKey();
            if (!declared.containsKey(name)
                    && (!cluster || JsonNodes.asText(parameter.getValue()).equals(current.get(name)))) {
                dropped.add(name);
            }
        });
        return dropped;
    }

    /** The template's {@code Parameters}, or null when it has none. */
    private static Map<String, String> resolveParameters(JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = props == null ? null : ctx.engine().resolveNodeOmittingNoValue(props.get("Parameters"));
        if (resolved == null || resolved.isNull() || resolved.isMissingNode()) {
            return null;
        }
        if (!resolved.isObject()) {
            throw new AwsException("ValidationError", "Parameters must be a map of parameter names to values", 400);
        }
        Map<String, String> parameters = new LinkedHashMap<>();
        resolved.properties().forEach(entry -> parameters.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return parameters;
    }

    private boolean restoreParameters(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, PARAMETERS_SNAPSHOT_ATTR);
        reconcileParameters(resource, CfnRollback.snapshotText(snapshot, "region"),
                Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        Ec2Tags.restoreRecord(resource, DEPLOYED_PARAMETERS_ATTR, snapshot);
        resource.getAttributes().remove(PARAMETERS_SNAPSHOT_ATTR);
        return true;
    }

    private void reconcileParameters(StackResource r, String region, Set<String> managed,
                                     Map<String, String> desired) {
        String name = r.getPhysicalId();
        if (DB_CLUSTER_PARAMETER_GROUP.equals(r.getResourceType())) {
            CfnRollback.reconcileTags(managed, desired,
                    dropped -> rdsService.resetDbClusterParameterGroup(name, false, dropped, region),
                    declared -> rdsService.modifyDbClusterParameterGroup(name, declared, null, region));
        } else {
            CfnRollback.reconcileTags(managed, desired,
                    dropped -> {
                        // ResetDBParameterGroup takes at most 20 names; CloudFormation resets in batches of 20
                        for (int from = 0; from < dropped.size(); from += RESET_PARAMETERS_BATCH) {
                            rdsService.resetDbParameterGroup(name, false,
                                    dropped.subList(from, Math.min(from + RESET_PARAMETERS_BATCH, dropped.size())),
                                    region);
                        }
                    },
                    declared -> rdsService.modifyDbParameterGroup(name, declared, null, region));
        }
    }

    /**
     * A DB instance on file under the same id is updated in place, unless {@code StorageEncrypted},
     * a createOnlyProperty of the {@code AWS::RDS::DBInstance} schema, changed (see
     * {@link #DB_INSTANCE_STORAGE_ENCRYPTED}): the replacement is created under a distinct physical
     * id and the displaced instance is deleted once the update commits, or kept when a later resource
     * fails the update, as {@code provisionDbCluster} does for a cluster. A custom-named instance is
     * refused that update, as CloudFormation refuses it.
     */
    private void provisionDbInstance(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                     ProvisionContext ctx, String region) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        String explicitId = resolveOptional(props, "DBInstanceIdentifier", engine);
        String priorPhysicalId = r.getPhysicalId();
        boolean customNamed = explicitId != null && !explicitId.isBlank();
        String id;
        if (customNamed) {
            id = explicitId;
        } else if (priorPhysicalId != null) {
            id = priorPhysicalId;
        } else {
            id = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }

        // provision() is re-invoked on every UpdateStack for every resource, so a same-id instance
        // already on file must be reconciled rather than re-created (createDbInstance throws
        // DBInstanceAlreadyExists). Password, IAM auth, subnet group, CA certificate, roles and VPC
        // security groups are reconciled here. modifyDbInstance also takes DBInstanceClass,
        // AllocatedStorage and EngineVersion now; threading them through an UpdateStack is a
        // separate change.
        List<DbRoleAssociation> roles = parseAssociatedRoles(props, engine);
        String clusterMember = resolveOptional(props, "DBClusterIdentifier", engine);
        if (!roles.isEmpty() && clusterMember != null && !clusterMember.isBlank()) {
            // The schema: "Amazon Aurora: Not applicable. The associated roles are managed by the DB cluster."
            throw new AwsException("ValidationError", "AssociatedRoles is not applicable to DB instance " + id
                    + ", a member of DB cluster " + clusterMember
                    + "; set AssociatedRoles on the AWS::RDS::DBCluster instead.", 400);
        }
        Boolean storageEncrypted = parseOptionalStrictBoolProp(props, "StorageEncrypted", engine);
        String encryptionRecord = String.valueOf(Boolean.TRUE.equals(storageEncrypted));
        List<String> vpcSecurityGroups = resolveStringList(props, "VPCSecurityGroups", engine);
        DbInstance instance = sameNameExistingResource(priorPhysicalId, id,
                name -> rdsService.getDbInstance(name, region));
        String recordedEncryption = DB_INSTANCE_STORAGE_ENCRYPTED.read(attributesBefore);
        if (recordedEncryption == null && instance != null && ctx.priorProperties() != null) {
            recordedEncryption = String.valueOf(
                    parseBoolProp(ctx.priorProperties(), "StorageEncrypted", ctx.priorEngine()));
        }
        boolean replacing = instance != null && recordedEncryption != null
                && !recordedEncryption.equals(encryptionRecord);
        if (replacing) {
            if (customNamed) {
                throw CfnExceptions.customNamedReplacement(id);
            }
            id = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
            LOG.infov("Replacing DB instance {0} with {1}: StorageEncrypted {2} -> {3}",
                    priorPhysicalId, id, recordedEncryption, encryptionRecord);
            instance = null;
        }
        boolean created = instance == null;
        String caCertificate = resolveOptional(props, "CACertificateIdentifier", engine);
        DbInstanceInPlaceState stateBefore = created ? null : DbInstanceInPlaceState.of(instance);
        String subnetGroupName = resolveOptional(props, "DBSubnetGroupName", engine);
        // Worked out and checked against the VPC the update leaves the instance in before anything
        // changes, so that nothing can fail between the changes a rollback cannot undo and the groups,
        // which it can.
        List<String> desiredGroups = created ? null
                : desiredVpcSecurityGroups(vpcSecurityGroups, clusterMember, id, subnetGroupName, ctx);
        if (desiredGroups != null) {
            rdsService.requireVpcSecurityGroupsFit(ctx.region(), id, subnetGroupName, desiredGroups);
        }
        if (instance != null) {
            instance = rdsService.modifyDbInstance(
                    id,
                    resolveDynamicReferences(resolveOptionalWithoutDynamicReferences(props, "MasterUserPassword", engine), region, true),
                    parseBoolProp(props, "EnableIAMDatabaseAuthentication", engine),
                    subnetGroupName, null, null, region, null,
                    DbInstanceSettings.unchanged().withCaCertificateIdentifier(caCertificate));
        } else {
            instance = rdsService.createDbInstance(
                    id,
                    resolveOptional(props, "Engine", engine),
                    resolveOptional(props, "EngineVersion", engine),
                    resolveDynamicReferences(resolveOptionalWithoutDynamicReferences(props, "MasterUsername", engine), region, false),
                    resolveDynamicReferences(resolveOptionalWithoutDynamicReferences(props, "MasterUserPassword", engine), region, true),
                    resolveOptional(props, "DBName", engine),
                    firstNonBlank(resolveOptional(props, "DBInstanceClass", engine), "db.t3.micro"),
                    parseIntProp(props, "AllocatedStorage", engine, 20),
                    parseBoolProp(props, "EnableIAMDatabaseAuthentication", engine),
                    resolveOptional(props, "DBParameterGroupName", engine),
                    subnetGroupName,
                    resolveOptional(props, "DBClusterIdentifier", engine),
                    null, false, false, null, Map.of(), vpcSecurityGroups, null, region, true,
                    new DbInstanceSettings(storageEncrypted, null, null, null, null, null)
                            .withCaCertificateIdentifier(caCertificate));
        }
        // The roles go on before a renamed instance's predecessor is deleted, so a refused list
        // deletes only the new instance and the stack still has the old one to roll back to. A
        // replaced instance is kept until the update commits instead.
        instance = reconcileInstanceRoles(r, instance, roles, created, region);
        ASSOCIATED_ROLES.record(r, ctx, attributesBefore, associatedRolesRecord(roles));
        if (created && !replacing) {
            deleteRenamedResource(priorPhysicalId, id, oldId -> rdsService.deleteDbInstance(oldId, region),
                    "DB instance");
        }
        r.setPhysicalId(instance.getDbInstanceIdentifier());
        r.getAttributes().put("DBInstanceIdentifier", instance.getDbInstanceIdentifier());
        if (instance.getEndpoint() != null) {
            r.getAttributes().put("Endpoint.Address", instance.getEndpoint().address());
            r.getAttributes().put("Endpoint.Port", String.valueOf(instance.getEndpoint().port()));
        }
        if (instance.getDbInstanceArn() != null) {
            r.getAttributes().put("DBInstanceArn", instance.getDbInstanceArn());
        }
        if (instance.getDbiResourceId() != null) {
            r.getAttributes().put("DbiResourceId", instance.getDbiResourceId());
        }
        RdsService.InstanceCertificate ca = rdsService.instanceCertificate(instance);
        r.getAttributes().put("CertificateDetails.CAIdentifier", ca.caIdentifier());
        if (ca.validTill() != null) {
            r.getAttributes().put("CertificateDetails.ValidTill", ca.validTill().toString());
        }
        if (created) {
            r.getAttributes().remove(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
        } else {
            reconcileInstanceSecurityGroups(r, instance, desiredGroups, stateBefore, ctx);
        }
        DB_INSTANCE_STORAGE_ENCRYPTED.record(r, ctx, attributesBefore, encryptionRecord);
        // A provision that left the resource with a new physical id for its StorageEncrypted replaced
        // the instance: the displaced one is deleted once the update commits, or kept if it rolls back.
        ReplacementCleanup.record(r, ctx, attributesBefore, replacing);
    }

    /**
     * The VPC security groups a kept instance should have, or null to leave them as they are. A
     * declared list is the groups, but a cluster member's groups are its cluster's: a template that
     * changes a member's list fails the update, as on AWS, where the handler sends the change to
     * ModifyDBInstance and RDS refuses it for a member. The change is read from the templates, each
     * resolved with its own deployment's parameters and resources (see {@link ProvisionContext}), as
     * there: a change made only through a parameter, or a group this update replaced, is one, and a
     * member a stack created before Floci applied the list still takes it. A list the
     * previous template declared and this one drops puts a standalone instance on the default security
     * group of the VPC {@code subnetGroupName} leaves it in, as AWS's handler does, and leaves them
     * when there is no such group, as there; a
     * cluster member keeps its groups, as there too. A list the stack never declared leaves groups set
     * outside it alone.
     */
    private List<String> desiredVpcSecurityGroups(List<String> declared, String clusterMember, String id,
                                                  String subnetGroupName, ProvisionContext ctx) {
        boolean member = clusterMember != null && !clusterMember.isBlank();
        if (!declared.isEmpty()) {
            if (member && ctx.priorProperties() != null && !Set.copyOf(declared).equals(
                    Set.copyOf(resolveStringList(ctx.priorProperties(), "VPCSecurityGroups", ctx.priorEngine())))) {
                throw new AwsException("InvalidParameterCombination", "The specified DB Instance is a member of a"
                        + " cluster. Modify vpc security group for the DB Cluster using the ModifyDbCluster API", 400);
            }
            return declared;
        }
        if (!ctx.previouslyDeclared("VPCSecurityGroups") || member) {
            return null;
        }
        List<String> defaultGroup = rdsService.defaultVpcSecurityGroupIds(ctx.region(), id, subnetGroupName);
        return defaultGroup.isEmpty() ? null : defaultGroup;
    }

    /**
     * Brings a kept instance's VPC security groups to {@code desired}, the last change of the update:
     * when an earlier step fails, the engine restores the resource without calling
     * {@link #rollbackUpdate}, so only a change made after every other one can be put back there.
     * What the instance had is saved first, with whether the update changed anything else, for
     * {@link #rollbackUpdate}, except the groups of an instance the update moved to another VPC: a
     * rollback does not move it back, and the old VPC's groups cannot go on it in the new one.
     */
    private void reconcileInstanceSecurityGroups(StackResource r, DbInstance instance, List<String> desired,
                                                 DbInstanceInPlaceState stateBefore, ProvisionContext ctx) {
        String id = instance.getDbInstanceIdentifier();
        List<String> groupsBefore = stateBefore.vpcSecurityGroups();
        boolean groupsChange = desired != null && !Set.copyOf(desired).equals(Set.copyOf(groupsBefore));
        ObjectNode saved = MAPPER.createObjectNode().put("region", ctx.region());
        if (groupsChange && Objects.equals(stateBefore.vpcId(), instance.getVpcId())) {
            ArrayNode priorGroups = saved.putArray("vpcSecurityGroups");
            groupsBefore.forEach(priorGroups::add);
        }
        saved.put("otherChanges", !stateBefore.sameSettingsAs(DbInstanceInPlaceState.of(instance)));
        r.getAttributes().put(DB_INSTANCE_PRIOR_IN_PLACE_ATTR, saved.toString());
        if (groupsChange) {
            rdsService.setDbInstanceVpcSecurityGroups(ctx.region(), id, desired);
        }
    }

    /**
     * What an update that keeps a DB instance can change on it: the settings it hands
     * {@code modifyDbInstance}, the roles, and the VPC security groups, copied so the instance's later
     * changes do not reach them. Only the groups have a rollback here.
     */
    private record DbInstanceInPlaceState(String masterPassword, boolean iamAuthentication, String subnetGroup,
                                          String vpcId, String caCertificate, Set<String> roles,
                                          List<String> vpcSecurityGroups) {

        static DbInstanceInPlaceState of(DbInstance instance) {
            Set<String> roles = new HashSet<>();
            for (DbRoleAssociation role : instance.getAssociatedRoles()) {
                roles.add(role.getRoleArn() + " " + blankToNull(role.getFeatureName()));
            }
            return new DbInstanceInPlaceState(instance.getMasterPassword(),
                    instance.isIamDatabaseAuthenticationEnabled(), instance.getDbSubnetGroupName(),
                    instance.getVpcId(), instance.getCaCertificateIdentifier(), roles,
                    List.copyOf(instance.getVpcSecurityGroupIds()));
        }

        /** Whether {@code other} has the same settings and roles, whatever its groups. */
        boolean sameSettingsAs(DbInstanceInPlaceState other) {
            return Objects.equals(masterPassword, other.masterPassword)
                    && iamAuthentication == other.iamAuthentication
                    && Objects.equals(subnetGroup, other.subnetGroup)
                    && Objects.equals(caCertificate, other.caCertificate)
                    && roles.equals(other.roles);
        }

        @Override
        public String toString() {
            return "DbInstanceInPlaceState[groups=" + vpcSecurityGroups + "]";
        }
    }

    /**
     * What an update that keeps a DB cluster can change on it, copied so the cluster's later changes
     * do not reach it, and put back by {@link #restore}, as CloudFormation sends the previous
     * template's declared values on rollback. The master password is saved too: rollback has the
     * resource and not the previous template to resolve it from, so the record holds it as the
     * cluster does. Scaling a cluster did not have is left in place, as CloudFormation sends nothing
     * for it.
     */
    private record DbClusterInPlaceState(String masterPassword, boolean iamAuthentication, Double minCapacity,
                                         Double maxCapacity, Integer secondsUntilAutoPause,
                                         List<String> vpcSecurityGroups, String backupWindow,
                                         String maintenanceWindow, boolean deletionProtection,
                                         boolean httpEndpoint, String liveBackupWindow,
                                         String liveMaintenanceWindow) {

        private static final List<String> DECLARED_RESTORED = List.of("MasterUserPassword",
                "EnableIAMDatabaseAuthentication", "DeletionProtection", "PreferredBackupWindow", "PreferredMaintenanceWindow");

        static DbClusterInPlaceState of(DbCluster c) {
            return new DbClusterInPlaceState(c.getMasterPassword(), c.isIamDatabaseAuthenticationEnabled(),
                    c.getServerlessV2MinCapacity(), c.getServerlessV2MaxCapacity(),
                    c.getServerlessV2SecondsUntilAutoPause(), List.copyOf(c.getVpcSecurityGroupIds()),
                    c.getPreferredBackupWindow(), c.getPreferredMaintenanceWindow(), c.isDeletionProtection(),
                    c.isHttpEndpointEnabled(), c.getPreferredBackupWindow(), c.getPreferredMaintenanceWindow());
        }

        /**
         * This state with the settings the previous template declared taken from it, as resolved by
         * the caller, instead of from the live cluster: an operator's change made outside the stack
         * is not what CloudFormation sends back on rollback. The live windows stay in the record to
         * settle an overlap (see {@link #restore}).
         */
        DbClusterInPlaceState declaring(String password, Boolean iam, String backup, String maintenance,
                                        Boolean protection, boolean endpoint) {
            return new DbClusterInPlaceState(password != null ? password : masterPassword,
                    iam != null ? iam : iamAuthentication, minCapacity, maxCapacity, secondsUntilAutoPause,
                    vpcSecurityGroups, backup != null ? backup : backupWindow,
                    maintenance != null ? maintenance : maintenanceWindow,
                    protection != null ? protection : deletionProtection, endpoint,
                    liveBackupWindow, liveMaintenanceWindow);
        }

        ObjectNode record(String region, ProvisionContext ctx, List<DbRoleAssociation> rolesAdded,
                          List<DbRoleAssociation> rolesRemoved, boolean otherChanges) {
            ObjectNode n = MAPPER.createObjectNode().put("region", region).put("cluster", true)
                    .put("otherChanges", otherChanges).put("password", masterPassword)
                    .put("iam", iamAuthentication).put("deletionProtection", deletionProtection)
                    .put("httpEndpoint", httpEndpoint);
            // A property the previous template did not declare is not sent back on rollback.
            for (String property : DECLARED_RESTORED) {
                n.put("declared" + property, ctx.previouslyDeclared(property));
            }
            n.put("min", minCapacity).put("max", maxCapacity).put("autoPause", secondsUntilAutoPause)
                    .put("backupWindow", backupWindow).put("maintenanceWindow", maintenanceWindow)
                    .put("liveBackupWindow", liveBackupWindow).put("liveMaintenanceWindow", liveMaintenanceWindow);
            ArrayNode groups = n.putArray("vpcSecurityGroups");
            vpcSecurityGroups.forEach(groups::add);
            // What this update itself added or removed, not a before-snapshot: restore() undoes
            // exactly that, so a role a third party associates while a sibling resource's failure
            // is still unwinding the stack is left alone rather than read as "not in the snapshot".
            ArrayNode added = n.putArray("rolesAdded");
            rolesAdded.forEach(role -> added.addObject().put("RoleArn", role.getRoleArn())
                    .put("FeatureName", role.getFeatureName()));
            ArrayNode removed = n.putArray("rolesRemoved");
            rolesRemoved.forEach(role -> removed.addObject().put("RoleArn", role.getRoleArn())
                    .put("FeatureName", role.getFeatureName()));
            return n;
        }

        /** Puts the settings and roles back; false when a role could not be, so the rollback has not completed. */
        static boolean restore(RdsService rds, String id, JsonNode p) {
            String region = JsonNodes.asText(p.path("region"));
            Double min = p.path("min").isNull() || p.path("min").isMissingNode() ? null : JsonNodes.doubleValue(p.path("min"));
            Double max = p.path("max").isNull() || p.path("max").isMissingNode() ? null : JsonNodes.doubleValue(p.path("max"));
            Integer autoPause = p.path("autoPause").isNull() || p.path("autoPause").isMissingNode() ? null : JsonNodes.intValue(p.path("autoPause"));
            // an unset scaling is skipped: modifyDbCluster rejects one on a cluster without Serverless v2
            boolean scaling = min != null && max != null;
            rds.modifyDbCluster(id, declared(p, "MasterUserPassword") ? textOrNull(p.path("password")) : null,
                    declared(p, "EnableIAMDatabaseAuthentication") ? JsonNodes.asBoolean(p.path("iam"), false) : null,
                    scaling ? min : null, scaling ? max : null, scaling ? autoPause : null, region);
            List<String> groups = new ArrayList<>();
            p.path("vpcSecurityGroups").forEach(g -> groups.add(JsonNodes.asText(g)));
            String backup = declared(p, "PreferredBackupWindow") ? textOrNull(p.path("backupWindow")) : null;
            String maintenance = declared(p, "PreferredMaintenanceWindow")
                    ? textOrNull(p.path("maintenanceWindow")) : null;
            DbCluster live = rds.getDbCluster(id, region);
            // Declared values return and undeclared ones stay, but a declared window that overlaps the
            // other one the update left behind cannot be set: the other goes back to what it was
            // before the update, which is what the update changed.
            if (maintenance == null && overlap(backup, live.getPreferredMaintenanceWindow())) {
                maintenance = textOrNull(p.path("liveMaintenanceWindow"));
            } else if (backup == null && overlap(live.getPreferredBackupWindow(), maintenance)) {
                backup = textOrNull(p.path("liveBackupWindow"));
            }
            rds.setDbClusterRequestSettings(id, region, groups, backup, maintenance);
            // a template that dropped DeletionProtection kept the stored value, so only a declared one is put back
            if (declared(p, "DeletionProtection")) {
                rds.setDeletionProtection(region, id, JsonNodes.asBoolean(p.path("deletionProtection"), false));
            }
            if (rds.getDbCluster(id, region).isHttpEndpointEnabled() != JsonNodes.asBoolean(p.path("httpEndpoint"), false)) {
                rds.setHttpEndpoint(region, id, JsonNodes.asBoolean(p.path("httpEndpoint"), false));
            }
            // the roles this update itself added come off and the ones it removed go back; a role
            // a third party associates or drops while a sibling resource's failure is still
            // unwinding the stack is left alone, as it was never this update's to touch
            boolean restored = true;
            for (DbRoleAssociation role : readAssociatedRoles(p.path("rolesAdded").toString())) {
                if (containsRole(rds.getDbCluster(id, region).getAssociatedRoles(), role)) {
                    restored &= undoStep(() -> rds.removeRoleFromDbCluster(region, id, role.getRoleArn(),
                            role.getFeatureName()), "remove", role, "DB cluster", id);
                }
            }
            for (DbRoleAssociation role : readAssociatedRoles(p.path("rolesRemoved").toString())) {
                if (!containsRole(rds.getDbCluster(id, region).getAssociatedRoles(), role)) {
                    restored &= undoStep(() -> rds.addRoleToDbCluster(region, id, role.getRoleArn(),
                            role.getFeatureName()), "restore", role, "DB cluster", id);
                }
            }
            return restored;
        }

        // a record from before the flags were kept restores, as it did
        private static boolean declared(JsonNode p, String property) {
            return JsonNodes.asBoolean(p.path("declared" + property), true);
        }

        private static boolean overlap(String backup, String maintenance) {
            return backup != null && maintenance != null && BackupWindows.overlap(backup, maintenance);
        }
    }

    /**
     * A DB cluster follows CloudFormation's replacement lifecycle. A change to any of the
     * createOnlyProperties in the {@code AWS::RDS::DBCluster} schema ({@code DBClusterIdentifier},
     * {@code EngineMode}, {@code StorageEncrypted} and {@code DatabaseName} against the cluster on
     * file, the rest against what the template said last time, see
     * {@link #DB_CLUSTER_RECORDED_CREATE_ONLY}) creates the replacement under a distinct physical
     * id first and leaves the displaced cluster standing: it is deleted once the stack update
     * commits ({@link #completeUpdate}), or the resource is pointed back at it and the replacement
     * is removed when a later resource fails the update ({@link #rollbackUpdate}). A cluster the
     * template names explicitly has no distinct id to move to, which is the update CloudFormation
     * refuses for a custom-named resource, so it is refused here the same way.
     */
    private void provisionDbCluster(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                    ProvisionContext ctx, String region) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        String explicitId = resolveOptional(props, "DBClusterIdentifier", engine);
        String priorPhysicalId = r.getPhysicalId();
        boolean customNamed = explicitId != null && !explicitId.isBlank();
        String id;
        if (customNamed) {
            id = explicitId;
        } else if (priorPhysicalId != null) {
            id = priorPhysicalId;
        } else {
            id = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }

        // Same re-invocation rationale as provisionDbInstance above; modifyDbCluster reconciles the
        // password, IAM auth and the Serverless v2 scaling.
        DbCluster cluster = sameNameExistingResource(priorPhysicalId, id,
                name -> rdsService.getDbCluster(name, region));
        String engineMode = resolveOptional(props, "EngineMode", engine);
        boolean storageEncrypted = parseBoolProp(props, "StorageEncrypted", engine);
        String databaseName = resolveOptional(props, "DatabaseName", engine);
        List<String> availabilityZones = resolveStringList(props, "AvailabilityZones", engine);
        Map<String, String> createOnly = dbClusterRecordedCreateOnly(props, engine);
        createOnly.put(DB_CLUSTER_AVAILABILITY_ZONES, availabilityZonesRecord(props, engine));
        Map<String, String> recorded = readDbClusterCreateOnly(DB_CLUSTER_CREATE_ONLY.read(attributesBefore));
        String recordedZones;
        if (recorded != null && recorded.containsKey(DB_CLUSTER_AVAILABILITY_ZONES)) {
            recordedZones = recorded.get(DB_CLUSTER_AVAILABILITY_ZONES);
        } else if (ctx.priorProperties() != null) {
            recordedZones = availabilityZonesRecord(ctx.priorProperties(), ctx.priorEngine());
        } else {
            recordedZones = null;
        }
        String replacementReason = cluster == null ? null : dbClusterReplacementReason(cluster,
                engineMode, storageEncrypted, databaseName, recorded, recordedZones, createOnly);
        if (replacementReason != null) {
            if (customNamed) {
                throw CfnExceptions.customNamedReplacement(id);
            }
            id = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
            LOG.infov("Replacing DB cluster {0} with {1}: {2}", priorPhysicalId, id, replacementReason);
            cluster = null;
        }
        List<DbRoleAssociation> roles = parseAssociatedRoles(props, engine);
        if (!roles.isEmpty()) {
            rdsService.validateClusterRoleAssociations(id, resolveOptional(props, "Engine", engine), roles);
        }
        boolean httpEndpoint = parseStrictBoolProp(props, "EnableHttpEndpoint", engine);
        if (httpEndpoint) {
            // Refused before a new cluster exists, rather than leaving one behind.
            RdsService.requireDataApiEngine(resolveOptional(props, "Engine", engine));
        }
        // null when the template drops it: an update then keeps the stored value, as AWS's null does
        Boolean requestedDeletionProtection = parseOptionalStrictBoolProp(props, "DeletionProtection", engine);
        boolean deletionProtection = Boolean.TRUE.equals(requestedDeletionProtection);
        boolean created = cluster == null;
        String backupWindow = resolveOptional(props, "PreferredBackupWindow", engine);
        String maintenanceWindow = resolveOptional(props, "PreferredMaintenanceWindow", engine);
        if (created) {
            // validated before the cluster exists, so a bad window leaves none behind
            String[] windows = BackupWindows.effectiveWindows(true, backupWindow, maintenanceWindow, null, null);
            backupWindow = windows[0];
            maintenanceWindow = windows[1];
        } else {
            // validated against the stored windows before the modify, so a bad window changes nothing
            BackupWindows.effectiveWindows(false, backupWindow, maintenanceWindow,
                    cluster.getPreferredBackupWindow(), cluster.getPreferredMaintenanceWindow());
        }
        List<String> securityGroupIds = resolveStringList(props, "VpcSecurityGroupIds", engine);
        // What an in-place update can change, copied before modifyDbCluster, for rollbackUpdate.
        DbClusterInPlaceState stateBefore = cluster == null ? null
                : declaredByPreviousTemplate(DbClusterInPlaceState.of(cluster), ctx, region);
        // the role changes the update made and has not undone, so a failed update puts them back
        RoleReconcile roleChanges = new RoleReconcile(null, new ArrayList<>(), new ArrayList<>());
        // the record cannot put a managed-password change back, so a rollback must not claim to have
        boolean managedPasswordChanged = false;
        try {
            if (cluster != null) {
                Boolean manageChange = manageMasterUserPasswordChange(props, ctx);
                // read before the call: the cluster object may be the one it modifies
                String secretBefore = cluster.getMasterUserSecretArn();
                String secretKeyBefore = cluster.getMasterUserSecretKmsKeyId();
                cluster = rdsService.modifyDbCluster(
                        id,
                        resolveDynamicReferences(resolveOptionalWithoutDynamicReferences(props, "MasterUserPassword", engine), region, true),
                        parseBoolProp(props, "EnableIAMDatabaseAuthentication", engine),
                        parseServerlessV2Capacity(props, "MinCapacity", engine),
                        parseServerlessV2Capacity(props, "MaxCapacity", engine),
                        parseServerlessV2SecondsUntilAutoPause(props, engine),
                        manageChange, masterUserSecretKmsKeyId(props, engine), region);
                managedPasswordChanged = !Objects.equals(secretBefore, cluster.getMasterUserSecretArn())
                        || !Objects.equals(secretKeyBefore, cluster.getMasterUserSecretKmsKeyId());
            } else {
                Double serverlessV2MinCapacity = parseServerlessV2Capacity(props, "MinCapacity", engine);
                Double serverlessV2MaxCapacity = parseServerlessV2Capacity(props, "MaxCapacity", engine);
                Integer serverlessV2SecondsUntilAutoPause =
                        parseServerlessV2SecondsUntilAutoPause(props, engine);
                String engineName = resolveOptional(props, "Engine", engine);
                String engineVersion = resolveOptional(props, "EngineVersion", engine);
                String masterUsername = resolveDynamicReferences(
                        resolveOptionalWithoutDynamicReferences(props, "MasterUsername", engine), region, false);
                String masterPassword = resolveDynamicReferences(
                        resolveOptionalWithoutDynamicReferences(props, "MasterUserPassword", engine), region, true);
                boolean iamEnabled = parseBoolProp(props, "EnableIAMDatabaseAuthentication", engine);
                String parameterGroup = resolveOptional(props, "DBClusterParameterGroupName", engine);
                String subnetGroup = resolveOptional(props, "DBSubnetGroupName", engine);
                // checked before the cluster exists, so a zone outside the subnet group leaves none behind
                List<String> zones = rdsService.requireClusterAvailabilityZones(region, subnetGroup, null,
                        availabilityZones);
                cluster = rdsService.createDbCluster(id, engineName, engineVersion, masterUsername,
                        masterPassword, databaseName, iamEnabled, parameterGroup, subnetGroup,
                        RdsService.clusterWriterZone(null, false, zones), false, region,
                        serverlessV2MinCapacity, serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause,
                        Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "ManageMasterUserPassword")),
                        masterUserSecretKmsKeyId(props, engine), engineMode, storageEncrypted, null, deletionProtection);
                if (!zones.isEmpty()) {
                    cluster = rdsService.setClusterAvailabilityZones(region, cluster.getDbClusterIdentifier(), zones);
                }
            }
            r.getAttributes().remove(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
            if (securityGroupIds.isEmpty()) {
                // A list the previous template declared and this one drops puts the cluster on its VPC's
                // default group, as AWS's handler does, and leaves them when there is none. Groups the
                // stack never declared, and the other settings, keep what is stored.
                List<String> defaultGroup = !created && ctx.previouslyDeclared("VpcSecurityGroupIds")
                        ? rdsService.defaultClusterVpcSecurityGroupIds(region, cluster.getDbClusterIdentifier())
                        : List.of();
                securityGroupIds = defaultGroup.isEmpty() ? null : defaultGroup;
            }
            rdsService.setDbClusterRequestSettings(cluster.getDbClusterIdentifier(), region,
                    securityGroupIds, backupWindow, maintenanceWindow);
            RoleReconcile roleChange = reconcileClusterRoles(r, cluster, roles, created, region, roleChanges);
            cluster = roleChange.cluster();
            if (!created) {
                // Recorded after the roles settle, not before: restore() undoes exactly what this
                // update added or removed, not a diff against a prior snapshot a third party could
                // have changed by the time a sibling resource's failure triggers a stack rollback.
                r.getAttributes().put(DB_INSTANCE_PRIOR_IN_PLACE_ATTR,
                        stateBefore.record(region, ctx, roleChange.added(), roleChange.removed(),
                                managedPasswordChanged).toString());
            }
            ASSOCIATED_ROLES.record(r, ctx, attributesBefore, associatedRolesRecord(roles));
            // EnableHttpEndpoint updates with no interruption; a template that leaves it out wants it off.
            if (httpEndpoint != cluster.isHttpEndpointEnabled()) {
                cluster = rdsService.setHttpEndpoint(region, cluster.getDbClusterIdentifier(), httpEndpoint);
            }
            if (requestedDeletionProtection != null && deletionProtection != cluster.isDeletionProtection()) {
                cluster = rdsService.setDeletionProtection(region, cluster.getDbClusterIdentifier(), deletionProtection);
            }
        } catch (RuntimeException e) {
            if (!created) {
                restoreFailedClusterUpdate(r, stateBefore, ctx, region, id, roleChanges, managedPasswordChanged, e);
            }
            throw e;
        }
        r.setPhysicalId(cluster.getDbClusterIdentifier());
        r.getAttributes().put("DBClusterIdentifier", cluster.getDbClusterIdentifier());
        if (cluster.getEndpoint() != null) {
            r.getAttributes().put("Endpoint.Address", cluster.getEndpoint().address());
            r.getAttributes().put("Endpoint.Port", String.valueOf(cluster.getEndpoint().port()));
        }
        if (cluster.getReaderEndpoint() != null) {
            r.getAttributes().put("ReadEndpoint.Address", cluster.getReaderEndpoint().address());
        }
        if (cluster.getDbClusterArn() != null) {
            r.getAttributes().put("DBClusterArn", cluster.getDbClusterArn());
        }
        if (cluster.getDbClusterResourceId() != null) {
            r.getAttributes().put("DBClusterResourceId", cluster.getDbClusterResourceId());
        }
        if (cluster.getMasterUserSecretArn() != null) {
            r.getAttributes().put("MasterUserSecret.SecretArn", cluster.getMasterUserSecretArn());
        } else {
            r.getAttributes().remove("MasterUserSecret.SecretArn");
        }
        recordDbClusterCreateOnly(r, ctx, attributesBefore, createOnly);
        // A provision that left the resource with a new physical id replaced the cluster: the
        // displaced one is deleted once the update commits, or restored if the update rolls back.
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    /**
     * {@code live} with the settings the previous template declared taken from that template, resolved
     * with the previous deployment's parameters, so a rollback puts back what CloudFormation sends and
     * not a value changed outside the stack. A setting it did not declare keeps the live value.
     */
    private DbClusterInPlaceState declaredByPreviousTemplate(DbClusterInPlaceState live, ProvisionContext ctx,
                                                             String region) {
        JsonNode prior = ctx.priorProperties();
        CloudFormationTemplateEngine priorEngine = ctx.priorEngine();
        if (prior == null) {
            return live;
        }
        return live.declaring(
                ctx.previouslyDeclared("MasterUserPassword")
                        ? previousPassword(prior, priorEngine, region) : null,
                ctx.previouslyDeclared("EnableIAMDatabaseAuthentication")
                        ? parseBoolProp(prior, "EnableIAMDatabaseAuthentication", priorEngine) : null,
                ctx.previouslyDeclared("PreferredBackupWindow")
                        ? resolveOptional(prior, "PreferredBackupWindow", priorEngine) : null,
                ctx.previouslyDeclared("PreferredMaintenanceWindow")
                        ? resolveOptional(prior, "PreferredMaintenanceWindow", priorEngine) : null,
                ctx.previouslyDeclared("DeletionProtection")
                        ? parseOptionalStrictBoolProp(prior, "DeletionProtection", priorEngine) : null,
                // provisioning reads an omitted EnableHttpEndpoint as off, so that is what rolls back
                ctx.previouslyDeclared("EnableHttpEndpoint")
                        && parseStrictBoolProp(prior, "EnableHttpEndpoint", priorEngine));
    }

    /**
     * The previous template's password, or null when its reference no longer resolves: this update
     * does not touch that password, so an unresolvable one keeps the live value instead of failing it.
     */
    private String previousPassword(JsonNode prior, CloudFormationTemplateEngine priorEngine, String region) {
        try {
            return resolveDynamicReferences(
                    resolveOptionalWithoutDynamicReferences(prior, "MasterUserPassword", priorEngine), region, true);
        } catch (AwsException | IllegalStateException ignored) {
            // an unresolvable reference (gone secret, lost JSON key, binary-only) is not this
            // update's to fail: the live password stays
            return null;
        }
    }

    /**
     * The template's {@code AssociatedRoles}, in order, with {@code Fn::If} resolved around the list
     * and its entries. An absent property, or one that resolves to {@code AWS::NoValue}, is an empty
     * list; any other value that is not a list of objects is a {@code ValidationError}, so a
     * malformed property never reads as "no roles" and removes the ones the stack declared.
     */
    private List<DbRoleAssociation> parseAssociatedRoles(JsonNode props, CloudFormationTemplateEngine engine) {
        List<DbRoleAssociation> roles = new ArrayList<>();
        if (props == null || !props.has("AssociatedRoles")) {
            return roles;
        }
        JsonNode list = engine.resolveNodeOmittingNoValue(props.get("AssociatedRoles"));
        if (list == null || list.isMissingNode()) {
            return roles;
        }
        if (!list.isArray()) {
            throw new AwsException("ValidationError", "AssociatedRoles must be a list of roles.", 400);
        }
        for (JsonNode role : list) {
            if (role == null || role.isMissingNode()) {
                continue;
            }
            if (!role.isObject()) {
                throw new AwsException("ValidationError",
                        "Each AssociatedRoles entry must be an object with a RoleArn.", 400);
            }
            roles.add(new DbRoleAssociation(textOrNull(role.get("RoleArn")), textOrNull(role.get("FeatureName"))));
        }
        return roles;
    }

    private static String textOrNull(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : JsonNodes.asText(node);
    }

    /**
     * Brings a cluster's roles in line with the template. A new cluster takes them all in one step,
     * and is deleted again if they are refused, so a failed resource leaves no cluster behind. On an
     * update the roles the last template declared and this one does not are removed, and the ones
     * this template adds are associated.
     */
    private RoleReconcile reconcileClusterRoles(StackResource r, DbCluster cluster, List<DbRoleAssociation> roles,
                                                boolean created, String region, RoleReconcile changes) {
        String id = cluster.getDbClusterIdentifier();
        if (created) {
            if (!roles.isEmpty()) {
                try {
                    cluster = rdsService.addRolesToNewDbCluster(region, id, roles);
                } catch (AwsException e) {
                    rdsService.discardCreatedCluster(region, id, cluster.isDeletionProtection(), e);
                    throw e;
                }
            }
            return new RoleReconcile(cluster, List.of(), List.of());
        }
        List<DbRoleAssociation> removed = changes.removed();
        List<DbRoleAssociation> added = changes.added();
        try {
            List<DbRoleAssociation> current = cluster.getAssociatedRoles();
            for (DbRoleAssociation dropped : droppedRoles(r, roles)) {
                if (containsRole(current, dropped)) {
                    cluster = rdsService.removeRoleFromDbCluster(region, id, dropped.getRoleArn(),
                            dropped.getFeatureName());
                    removed.add(dropped);
                }
            }
            // A role the last template already declared is left as it is. One the template newly
            // declares is always added, so a role attached by hand first fails the update with
            // DBClusterRoleAlreadyExists, as it does on AWS.
            List<DbRoleAssociation> declared = readAssociatedRoles(ASSOCIATED_ROLES.read(r.getAttributes()));
            for (DbRoleAssociation role : roles) {
                if (!containsRole(declared, role) || !containsRole(cluster.getAssociatedRoles(), role)) {
                    cluster = rdsService.addRoleToDbCluster(region, id, role.getRoleArn(), role.getFeatureName());
                    added.add(role);
                }
            }
        } catch (AwsException e) {
            undoClusterRoleChanges(id, region, added, removed);
            throw e;
        }
        return new RoleReconcile(cluster, added, removed);
    }

    /** What {@link #reconcileClusterRoles} actually did: the roles it added and the ones it removed. */
    private record RoleReconcile(DbCluster cluster, List<DbRoleAssociation> added, List<DbRoleAssociation> removed) {
    }

    /** As {@link #reconcileClusterRoles}, for an instance; each role is added on its own. */
    private DbInstance reconcileInstanceRoles(StackResource r, DbInstance instance, List<DbRoleAssociation> roles,
                                              boolean created, String region) {
        String id = instance.getDbInstanceIdentifier();
        if (created) {
            try {
                for (DbRoleAssociation role : roles) {
                    instance = addInstanceRole(instance, id, role, region);
                }
            } catch (AwsException e) {
                rdsService.deleteDbInstance(id, region);
                throw e;
            }
        } else {
            List<DbRoleAssociation> removed = new ArrayList<>();
            List<DbRoleAssociation> added = new ArrayList<>();
            try {
                List<DbRoleAssociation> current = instance.getAssociatedRoles();
                for (DbRoleAssociation dropped : droppedRoles(r, roles)) {
                    if (containsRole(current, dropped)) {
                        instance = rdsService.removeRoleFromDbInstance(region, id, dropped.getRoleArn(),
                                dropped.getFeatureName());
                        removed.add(dropped);
                    }
                }
                for (DbRoleAssociation role : roles) {
                    if (!containsRole(instance.getAssociatedRoles(), role)) {
                        instance = addInstanceRole(instance, id, role, region);
                        if (containsRole(instance.getAssociatedRoles(), role)) {
                            added.add(role);
                        }
                    }
                }
            } catch (AwsException e) {
                undoInstanceRoleChanges(id, region, added, removed);
                throw e;
            }
        }
        return instance;
    }

    /**
     * Puts a cluster's roles back as they were before a failed update: the roles it added are
     * removed and the ones it removed are added again, so the cluster matches the record the stack
     * restores and a retry starts from there. A step that fails here is logged and the rest go on,
     * so the original refusal is what the stack reports.
     */
    private void undoClusterRoleChanges(String id, String region, List<DbRoleAssociation> added,
                                        List<DbRoleAssociation> removed) {
        added.removeIf(role -> undoStep(() -> rdsService.removeRoleFromDbCluster(region, id, role.getRoleArn(),
                role.getFeatureName()), "remove", role, "DB cluster", id));
        removed.removeIf(role -> undoStep(() -> rdsService.addRoleToDbCluster(region, id, role.getRoleArn(),
                role.getFeatureName()), "restore", role, "DB cluster", id));
    }

    /**
     * Puts a failed in-place cluster update back at once, because the engine drops a failed attempt's
     * record: the settings from {@code stateBefore} and the role changes not yet undone. A cluster
     * that cannot be put back fails the rollback, as {@code UPDATE_ROLLBACK_FAILED}, and its record is
     * carried to the restored resource for a retry.
     */
    private void restoreFailedClusterUpdate(StackResource r, DbClusterInPlaceState stateBefore, ProvisionContext ctx,
                                            String region, String id, RoleReconcile roleChanges,
                                            boolean managedPasswordChanged, RuntimeException failure) {
        ObjectNode record = stateBefore.record(region, ctx, roleChanges.added(), roleChanges.removed(),
                managedPasswordChanged);
        boolean restored;
        try {
            restored = DbClusterInPlaceState.restore(rdsService, id, record);
        } catch (RuntimeException restoreFailure) {
            LOG.warnv("Could not restore DB cluster {0} after a failed update: {1}", id, restoreFailure.getMessage());
            restored = false;
        }
        // a managed-password change is not put back, so the rollback has not completed
        restored &= !managedPasswordChanged;
        if (!restored) {
            // kept, and carried to the restored resource, so ContinueUpdateRollback can try again
            r.getAttributes().put(DB_INSTANCE_PRIOR_IN_PLACE_ATTR, record.toString());
            r.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                    "Could not restore DB cluster after failed update: " + failure.getMessage());
        }
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, DB_INSTANCE_PRIOR_IN_PLACE_ATTR,
                PARAMETERS_SNAPSHOT_ATTR, TAGS_SNAPSHOT_ATTR, SUBNETS_SNAPSHOT_ATTR);
    }

    /** As {@link #undoClusterRoleChanges}, for an instance. */
    private void undoInstanceRoleChanges(String id, String region, List<DbRoleAssociation> added,
                                         List<DbRoleAssociation> removed) {
        for (DbRoleAssociation role : added) {
            undoStep(() -> rdsService.removeRoleFromDbInstance(region, id, role.getRoleArn(), role.getFeatureName()),
                    "remove", role, "DB instance", id);
        }
        for (DbRoleAssociation role : removed) {
            undoStep(() -> rdsService.addRoleToDbInstance(region, id, role.getRoleArn(), role.getFeatureName()),
                    "restore", role, "DB instance", id);
        }
    }

    private static boolean undoStep(Runnable step, String verb, DbRoleAssociation role, String kind, String id) {
        try {
            step.run();
            return true;
        } catch (AwsException e) {
            LOG.warnv("Could not {0} role {1} on {2} {3} while undoing a failed update: {4}",
                    verb, role.getRoleArn(), kind, id, e.getMessage());
            return false;
        }
    }

    /**
     * Associates one instance role. AWS's {@code AWS::RDS::DBInstance} handler ignores
     * {@code DBInstanceRoleAlreadyExists}, so a role or feature the list repeats, or one already on
     * the instance, is skipped rather than failing the resource.
     */
    private DbInstance addInstanceRole(DbInstance instance, String id, DbRoleAssociation role, String region) {
        try {
            return rdsService.addRoleToDbInstance(region, id, role.getRoleArn(), role.getFeatureName());
        } catch (AwsException e) {
            if ("DBInstanceRoleAlreadyExists".equals(e.getErrorCode())) {
                return instance;
            }
            throw e;
        }
    }

    /** The roles the last template declared that this one does not. */
    private static List<DbRoleAssociation> droppedRoles(StackResource r, List<DbRoleAssociation> roles) {
        List<DbRoleAssociation> dropped = new ArrayList<>();
        for (DbRoleAssociation previous : readAssociatedRoles(ASSOCIATED_ROLES.read(r.getAttributes()))) {
            if (!containsRole(roles, previous)) {
                dropped.add(previous);
            }
        }
        return dropped;
    }

    /** Whether {@code roles} holds {@code role}: the same RoleArn for the same feature, or both without one. */
    private static boolean containsRole(List<DbRoleAssociation> roles, DbRoleAssociation role) {
        return roles.stream().anyMatch(candidate -> Objects.equals(candidate.getRoleArn(), role.getRoleArn())
                && Objects.equals(blankToNull(candidate.getFeatureName()), blankToNull(role.getFeatureName())));
    }

    private static String associatedRolesRecord(List<DbRoleAssociation> roles) {
        ArrayNode record = MAPPER.createArrayNode();
        for (DbRoleAssociation role : roles) {
            ObjectNode entry = record.addObject().put("RoleArn", role.getRoleArn());
            if (blankToNull(role.getFeatureName()) != null) {
                entry.put("FeatureName", role.getFeatureName());
            }
        }
        return record.toString();
    }

    private static List<DbRoleAssociation> readAssociatedRoles(String raw) {
        List<DbRoleAssociation> roles = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return roles;
        }
        try {
            for (JsonNode entry : MAPPER.readTree(raw)) {
                roles.add(new DbRoleAssociation(JsonNodes.asText(entry.path("RoleArn"), null),
                        JsonNodes.asText(entry.path("FeatureName"), null)));
            }
        } catch (JacksonException e) {
            LOG.warnv("Ignoring unreadable AssociatedRoles record: {0}", raw);
        }
        return roles;
    }

    /**
     * Why the template's createOnly properties call for a replacement of the cluster on file, or
     * null when they describe it. {@code EngineMode}, {@code StorageEncrypted} and
     * {@code DatabaseName} are read from the cluster itself: a template without {@code EngineMode}
     * means the RDS default {@code provisioned}, and a cluster persisted before the mode was tracked
     * reports no mode at all, which is the same default. The rest are read from the record the last
     * provision left ({@link #DB_CLUSTER_RECORDED_CREATE_ONLY}); a resource without one predates
     * the record, and nothing on file can say what it was created with, so it is kept.
     * {@code recordedZones} is the {@link #DB_CLUSTER_AVAILABILITY_ZONES} record, or the prior
     * template's when the record has none, and null when neither says.
     */
    private static String dbClusterReplacementReason(DbCluster existing, String engineMode,
                                                     boolean storageEncrypted, String databaseName,
                                                     Map<String, String> recorded, String recordedZones,
                                                     Map<String, String> desired) {
        List<String> changed = new ArrayList<>();
        String desiredMode = firstNonBlank(engineMode, "provisioned");
        String currentMode = firstNonBlank(existing.getEngineMode(), "provisioned");
        if (!desiredMode.equalsIgnoreCase(currentMode)) {
            changed.add("EngineMode " + currentMode + " -> " + desiredMode);
        }
        if (existing.isStorageEncrypted() != storageEncrypted) {
            changed.add("StorageEncrypted " + existing.isStorageEncrypted() + " -> " + storageEncrypted);
        }
        String currentDatabase = firstNonBlank(existing.getDatabaseName(), null);
        String desiredDatabase = firstNonBlank(databaseName, null);
        if (!Objects.equals(currentDatabase, desiredDatabase)) {
            changed.add("DatabaseName " + currentDatabase + " -> " + desiredDatabase);
        }
        if (recorded != null) {
            for (String property : DB_CLUSTER_RECORDED_CREATE_ONLY) {
                if (!Objects.equals(recorded.get(property), desired.get(property))) {
                    changed.add(property + " " + recorded.get(property) + " -> " + desired.get(property));
                }
            }
        }
        String desiredZones = desired.get(DB_CLUSTER_AVAILABILITY_ZONES);
        if (recordedZones != null && !recordedZones.equals(desiredZones)) {
            changed.add("AvailabilityZones " + recordedZones + " -> " + desiredZones);
        }
        return changed.isEmpty() ? null : String.join(", ", changed);
    }

    /**
     * The template's values for {@link #DB_CLUSTER_RECORDED_CREATE_ONLY}: a value only when set,
     * booleans normalised to {@code true}/{@code false}, and the ones with a fixed default of false
     * recorded as false when absent (see {@link #DB_CLUSTER_BOOLEAN_CREATE_ONLY}).
     */
    private Map<String, String> dbClusterRecordedCreateOnly(JsonNode props,
                                                            CloudFormationTemplateEngine engine) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String property : DB_CLUSTER_RECORDED_CREATE_ONLY) {
            String value = resolveOptional(props, property, engine);
            boolean set = value != null && !value.isBlank();
            if (DB_CLUSTER_BOOLEAN_CREATE_ONLY.contains(property)) {
                if (set) {
                    values.put(property, String.valueOf(Boolean.parseBoolean(value.trim())));
                } else if (DB_CLUSTER_DEFAULT_FALSE_CREATE_ONLY.contains(property)) {
                    values.put(property, "false");
                }
            } else if (set) {
                values.put(property, value);
            }
        }
        return values;
    }

    /** The {@link #DB_CLUSTER_AVAILABILITY_ZONES} record of {@code props}. */
    private String availabilityZonesRecord(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode declared = props.get("AvailabilityZones");
        if (declared == null || declared.isNull()) {
            return "";
        }
        ArrayNode zones = MAPPER.createArrayNode();
        resolveStringList(props, "AvailabilityZones", engine).forEach(zones::add);
        return zones.toString();
    }

    /**
     * Writes the createOnly record the next update compares against. An update that leaves it as it
     * was writes nothing. One that changed it (a replacement, or the first record of a resource that
     * predates it) keeps the previous record beside it until the update commits, so
     * {@link #rollbackUpdate} can put it back.
     */
    private static void recordDbClusterCreateOnly(StackResource r, ProvisionContext ctx,
                                                  Map<String, String> attributesBefore,
                                                  Map<String, String> createOnly) {
        Map<String, String> recorded = readDbClusterCreateOnly(DB_CLUSTER_CREATE_ONLY.read(attributesBefore));
        if (ctx.isUpdate() && createOnly.equals(recorded)) {
            return;
        }
        ObjectNode record = MAPPER.createObjectNode();
        createOnly.forEach(record::put);
        DB_CLUSTER_CREATE_ONLY.record(r, ctx, attributesBefore, record.toString());
    }

    /** The record as a map, or null when the resource carries none or it cannot be read. */
    private static Map<String, String> readDbClusterCreateOnly(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (!node.isObject()) {
                return null;
            }
            Map<String, String> values = new LinkedHashMap<>();
            node.properties().iterator().forEachRemaining(e -> values.put(e.getKey(), JsonNodes.asText(e.getValue())));
            return values;
        } catch (Exception e) {
            LOG.warnv("Ignoring unreadable DB cluster createOnly record: {0}", raw);
            return null;
        }
    }

    private Double parseServerlessV2Capacity(JsonNode props, String field,
                                             CloudFormationTemplateEngine engine) {
        JsonNode config = props.get("ServerlessV2ScalingConfiguration");
        if (config == null || config.isNull()) {
            return null;
        }
        String resolved = resolveOptional(config, field, engine);
        if (resolved == null || resolved.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(resolved.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "ServerlessV2ScalingConfiguration " + field + " must be a number.", 400);
        }
    }

    private Integer parseServerlessV2SecondsUntilAutoPause(
            JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode config = props.get("ServerlessV2ScalingConfiguration");
        if (config == null || config.isNull()) {
            return null;
        }
        String resolved = resolveOptional(config, "SecondsUntilAutoPause", engine);
        if (resolved == null || resolved.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(resolved.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "ServerlessV2ScalingConfiguration SecondsUntilAutoPause must be an integer.", 400);
        }
    }

    private void provisionDbProxy(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                  String region) {
        String name = resolveOptional(props, "DBProxyName", engine);
        String engineFamily = resolveOptional(props, "EngineFamily", engine);
        String defaultAuthScheme = resolveOptional(props, "DefaultAuthScheme", engine);
        if (defaultAuthScheme == null) {
            defaultAuthScheme = "NONE";
        } else if (defaultAuthScheme.isBlank()) {
            throw new AwsException("InvalidParameterValue",
                    "DefaultAuthScheme must be NONE or IAM_AUTH.", 400);
        }
        String endpointNetworkType = resolveOptional(props, "EndpointNetworkType", engine);
        String targetConnectionNetworkType = resolveOptional(
                props, "TargetConnectionNetworkType", engine);
        validateDbProxyNetworkType(endpointNetworkType,
                "EndpointNetworkType", true, "IPV4, IPV6, or DUAL");
        validateDbProxyNetworkType(targetConnectionNetworkType,
                "TargetConnectionNetworkType", false, "IPV4 or IPV6");
        boolean requireTls = parseBoolProp(props, "RequireTLS", engine);
        boolean debugLogging = parseBoolProp(props, "DebugLogging", engine);
        Integer configuredIdleClientTimeout = parseOptionalIntProp(props, "IdleClientTimeout", engine);
        int idleClientTimeout = configuredIdleClientTimeout != null ? configuredIdleClientTimeout : 1800;
        String roleArn = resolveOptional(props, "RoleArn", engine);
        List<String> subnetIds = resolveStringList(props, "VpcSubnetIds", engine);
        if (subnetIds.stream().distinct().count() < 2) {
            throw new AwsException("InvalidParameterValue",
                    "AWS::RDS::DBProxy VpcSubnetIds must contain at least two distinct subnet IDs.", 400);
        }
        List<String> sgIds = resolveStringList(props, "VpcSecurityGroupIds", engine);
        List<DbProxyAuth> auth = parseProxyAuth(props, engine);
        boolean iamAuth = "IAM_AUTH".equalsIgnoreCase(defaultAuthScheme)
                || auth.stream().anyMatch(a ->
                "REQUIRED".equalsIgnoreCase(a.getIamAuth())
                        || "ENABLED".equalsIgnoreCase(a.getIamAuth()));
        Map<String, String> tags = parseCfnTags(props != null ? props.get("Tags") : null, engine);
        DbProxy proxy = r.getPhysicalId() == null
                ? rdsService.createDbProxy(name, engineFamily, requireTls, iamAuth,
                defaultAuthScheme, roleArn, subnetIds, sgIds, auth, idleClientTimeout,
                debugLogging, tags, region, endpointNetworkType, targetConnectionNetworkType)
                : updateDbProxy(r, name, engineFamily, defaultAuthScheme, requireTls,
                idleClientTimeout, debugLogging, roleArn, subnetIds, sgIds, auth, tags, region,
                endpointNetworkType, targetConnectionNetworkType);
        r.setPhysicalId(proxy.getDbProxyName());              // Ref -> DBProxyName
        r.getAttributes().put("Endpoint", proxy.getEndpoint());   // GetAtt "Endpoint" (bare host)
        r.getAttributes().put("DBProxyArn", proxy.getDbProxyArn());
        if (proxy.getVpcId() != null) {
            r.getAttributes().put("VpcId", proxy.getVpcId());
        }
    }

    private DbProxy updateDbProxy(
            StackResource resource, String name, String engineFamily, String defaultAuthScheme,
            boolean requireTls, int idleClientTimeout, boolean debugLogging, String roleArn,
            List<String> subnetIds, List<String> securityGroupIds, List<DbProxyAuth> auth,
            Map<String, String> tags, String region, String endpointNetworkType,
            String targetConnectionNetworkType) {
        DbProxy existing = rdsService.getDbProxy(resource.getPhysicalId(), region);
        // ModifyDBProxy has no EndpointNetworkType/TargetConnectionNetworkType parameters; AWS
        // documents both as requiring CloudFormation replacement, same as DBProxyName, EngineFamily,
        // and VpcSubnetIds.
        String effectiveEndpointNetworkType = endpointNetworkType != null && !endpointNetworkType.isBlank()
                ? endpointNetworkType.toUpperCase() : "IPV4";
        String effectiveTargetConnectionNetworkType =
                targetConnectionNetworkType != null && !targetConnectionNetworkType.isBlank()
                ? targetConnectionNetworkType.toUpperCase() : "IPV4";
        String existingEndpointNetworkType = existing.getEndpointNetworkType() != null
                ? existing.getEndpointNetworkType() : "IPV4";
        String existingTargetConnectionNetworkType = existing.getTargetConnectionNetworkType() != null
                ? existing.getTargetConnectionNetworkType() : "IPV4";
        if (!Objects.equals(existing.getDbProxyName(), name)
                || engineFamily == null
                || !existing.getEngineFamily().equalsIgnoreCase(engineFamily)
                || !Set.copyOf(existing.getVpcSubnetIds()).equals(Set.copyOf(subnetIds))
                || !existingEndpointNetworkType.equalsIgnoreCase(effectiveEndpointNetworkType)
                || !existingTargetConnectionNetworkType.equalsIgnoreCase(effectiveTargetConnectionNetworkType)) {
            throw new AwsException("UnsupportedOperation",
                    "Changing DBProxyName, EngineFamily, VpcSubnetIds, EndpointNetworkType, or "
                            + "TargetConnectionNetworkType requires CloudFormation replacement, "
                            + "which is not yet supported by Floci.", 400);
        }
        return rdsService.modifyDbProxy(existing.getDbProxyName(), defaultAuthScheme, auth,
                requireTls, idleClientTimeout, debugLogging, roleArn,
                securityGroupIds, tags, region);
    }

    private void provisionDbProxyTargetGroup(StackResource r, JsonNode props,
                                             CloudFormationTemplateEngine engine, String region) {
        String dbProxyName = resolveOptional(props, "DBProxyName", engine);
        String targetGroupName = resolveOptional(props, "TargetGroupName", engine);
        if (!"default".equals(targetGroupName)) {
            throw new AwsException("InvalidParameterValue",
                    "AWS::RDS::DBProxyTargetGroup TargetGroupName must be default.", 400);
        }
        List<String> clusterIds = resolveStringList(props, "DBClusterIdentifiers", engine);
        List<String> instanceIds = resolveStringList(props, "DBInstanceIdentifiers", engine);
        Integer maxConn = null;
        Integer maxIdle = null;
        Integer connectionBorrowTimeout = null;
        String initQuery = null;
        List<String> sessionPinningFilters = List.of();
        if (props != null && props.has("ConnectionPoolConfigurationInfo")) {
            JsonNode cpc = props.get("ConnectionPoolConfigurationInfo");
            maxConn = parseOptionalIntProp(cpc, "MaxConnectionsPercent", engine);
            maxIdle = parseOptionalIntProp(cpc, "MaxIdleConnectionsPercent", engine);
            connectionBorrowTimeout = parseOptionalIntProp(cpc, "ConnectionBorrowTimeout", engine);
            initQuery = resolveOptional(cpc, "InitQuery", engine);
            sessionPinningFilters = resolveStringList(cpc, "SessionPinningFilters", engine);
        }
        if (maxIdle != null && maxConn == null) {
            throw new AwsException("InvalidParameterValue",
                    "MaxConnectionsPercent is required when MaxIdleConnectionsPercent is specified.",
                    400);
        }
        if (r.getPhysicalId() != null) {
            DbProxyTargetGroup existing = rdsService.getDbProxyTargetGroupByArn(r.getPhysicalId(), region);
            if (!Objects.equals(existing.getDbProxyName(), dbProxyName)
                    || !Objects.equals(existing.getTargetGroupName(), targetGroupName)) {
                throw new AwsException("UnsupportedOperation",
                        "Changing DBProxyName or TargetGroupName requires CloudFormation replacement.",
                        400);
            }
        }
        DbProxy proxy = rdsService.getDbProxy(dbProxyName, region);
        int effectiveMaxConnections = maxConn != null ? maxConn
                : ("SQLSERVER".equals(proxy.getEngineFamily()) ? 10 : 100);
        int effectiveMaxIdle = maxIdle != null ? maxIdle : effectiveMaxConnections / 2;
        int effectiveBorrowTimeout = connectionBorrowTimeout != null ? connectionBorrowTimeout : 120;
        DbProxyTargetGroup tg = rdsService.reconcileDbProxyTargetGroup(
                dbProxyName, targetGroupName, clusterIds, instanceIds,
                effectiveMaxConnections, effectiveMaxIdle, effectiveBorrowTimeout,
                initQuery, sessionPinningFilters, region);
        r.setPhysicalId(tg.getTargetGroupArn());              // Ref -> TargetGroupArn
        r.getAttributes().put("TargetGroupArn", tg.getTargetGroupArn());
        r.getAttributes().put("DBProxyName", tg.getDbProxyName());
    }

    private List<DbProxyAuth> parseProxyAuth(JsonNode props, CloudFormationTemplateEngine engine) {
        List<DbProxyAuth> auth = new ArrayList<>();
        if (props != null && props.has("Auth") && props.get("Auth").isArray()) {
            for (JsonNode a : props.get("Auth")) {
                DbProxyAuth entry = new DbProxyAuth();
                entry.setAuthScheme(resolveOptional(a, "AuthScheme", engine));
                entry.setSecretArn(resolveOptional(a, "SecretArn", engine));
                entry.setIamAuth(resolveOptional(a, "IAMAuth", engine));
                entry.setClientPasswordAuthType(resolveOptional(a, "ClientPasswordAuthType", engine));
                entry.setDescription(resolveOptional(a, "Description", engine));
                entry.setUserName(resolveOptional(a, "UserName", engine));
                auth.add(entry);
            }
        }
        return auth;
    }

    private void validateDbProxyNetworkType(
            String value, String propertyName, boolean dualAllowed, String validValues) {
        if (value == null || "IPV4".equalsIgnoreCase(value)) {
            return;
        }
        boolean supportedAwsValue = "IPV6".equalsIgnoreCase(value)
                || (dualAllowed && "DUAL".equalsIgnoreCase(value));
        if (value.isBlank() || !supportedAwsValue) {
            throw new AwsException("InvalidParameterValue",
                    propertyName + " must be " + validValues + ".", 400);
        }
    }

    private void deleteDbProxySafe(String name, String region) {
        try {
            rdsService.deleteDbProxy(name, region);
        } catch (AwsException e) {
            if (!"DBProxyNotFoundFault".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("DB proxy already gone, treating as deleted: {0}", name);
        }
    }

    private void clearDbProxyTargetGroupSafe(String targetGroupArn, String region) {
        try {
            rdsService.clearDbProxyTargetGroupByArn(targetGroupArn, region);
        } catch (AwsException e) {
            if (!"DBProxyTargetGroupNotFoundFault".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("DB proxy target group already gone, treating as deleted: {0}", targetGroupArn);
        }
    }

    private static String firstNonBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private Integer parseOptionalIntProp(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        String value = resolveOptional(props, name, engine);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " must be an integer.", 400);
        }
    }

    /**
     * A Boolean property read strictly: absent, or resolving to {@code AWS::NoValue}, is false; true
     * and false (in any case, as JSON booleans or strings) are themselves; anything else is a
     * {@code ValidationError} rather than a silent false.
     */
    private boolean parseStrictBoolProp(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        return Boolean.TRUE.equals(parseOptionalStrictBoolProp(props, name, engine));
    }

    /** As {@link #parseStrictBoolProp}, with null for a property the template leaves out. */
    private Boolean parseOptionalStrictBoolProp(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name)) {
            return null;
        }
        JsonNode value = engine.resolveNodeOmittingNoValue(props.get(name));
        if (value == null || value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        String text = JsonNodes.asText(value);
        if ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)) {
            return Boolean.parseBoolean(text);
        }
        throw new AwsException("ValidationError", name + " must be true or false, not " + text + ".", 400);
    }

    /**
     * What an update sends for {@code ManageMasterUserPassword}, as the AWS handler does: true when the
     * template sets it, false when it turns it off (set to false over a previous value that was not
     * false, or dropped after a true), and null, meaning leave it as it is, otherwise.
     */
    private Boolean manageMasterUserPasswordChange(JsonNode props, ProvisionContext ctx) {
        Boolean desired = ctx.resolveOptionalBoolean(props, "ManageMasterUserPassword");
        Boolean previous = ProvisionContext.resolveOptionalBoolean(
                ctx.priorProperties(), "ManageMasterUserPassword", ctx.priorEngine());
        if (Boolean.TRUE.equals(desired)) {
            return Boolean.TRUE;
        }
        boolean turnsOff = desired == null ? Boolean.TRUE.equals(previous) : !Boolean.FALSE.equals(previous);
        return turnsOff ? Boolean.FALSE : null;
    }

    /** The {@code MasterUserSecret.KmsKeyId} property, which is where the template names the secret's key. */
    private String masterUserSecretKmsKeyId(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode secret = props == null ? null : engine.resolveNodeOmittingNoValue(props.get("MasterUserSecret"));
        return secret == null || !secret.has("KmsKeyId") ? null
                : resolveOptional(secret, "KmsKeyId", engine);
    }

    private boolean parseBoolProp(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        return Boolean.parseBoolean(resolveOptional(props, name, engine));
    }

    // ── helpers copied from the monolith, which keeps its own copies for the types still there ──

    private String resolveOptional(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return engine.resolve(props.get(name));
    }

    private List<String> resolveStringList(JsonNode props, String field, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(field)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(engine.resolveStringList(props.get(field)));
    }

    /**
     * Resolves a property without the engine's general dynamic-reference stage, for the two RDS
     * master-credential properties that resolve their own references with {@code ssm-secure}
     * allowed. The general stage rejects {@code ssm-secure}, so running it first would fail the
     * one case AWS permits it. Mirrors the monolith helper of the same name.
     */
    private String resolveOptionalWithoutDynamicReferences(JsonNode props, String name,
                                                           CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return engine.resolveWithoutDynamicReferences(props.get(name));
    }

    private String resolveDynamicReferences(String value, String region, boolean allowSsmSecure) {
        return dynamicReferences.resolveDynamicReferences(value, region, allowSsmSecure);
    }

    private Map<String, String> parseCfnTags(JsonNode tagsNode, CloudFormationTemplateEngine engine) {
        tagsNode = engine.resolveNode(tagsNode);
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull() || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = engine.resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            String value = JsonNodes.asText(resolved.path("Value"), "");
            if (key != null) {
                out.put(key, value);
            }
        }
        return out;
    }

    private <T> T sameNameExistingResource(String priorPhysicalId, String name,
                                           Function<String, T> lookup) {
        if (priorPhysicalId == null || !priorPhysicalId.equals(name)) {
            return null;
        }
        try {
            return lookup.apply(name);
        } catch (AwsException notFound) {
            // Expected when the resource was deleted out of band since the prior update; the
            // caller falls back to creating it fresh under the same name.
            LOG.debugv(notFound, "No existing {0} found on file, falling back to create", name);
            return null;
        }
    }

    private void deleteRenamedResource(String priorPhysicalId, String newName,
                                       Consumer<String> delete, String resourceKind) {
        if (priorPhysicalId == null || priorPhysicalId.equals(newName)) {
            return;
        }
        try {
            delete.accept(priorPhysicalId);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Failed to delete renamed {0} {1} after replacement by {2}",
                    resourceKind, priorPhysicalId, newName);
        }
    }

    private int parseIntProp(JsonNode props, String name, CloudFormationTemplateEngine engine, int fallback) {
        String value = resolveOptional(props, name, engine);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            LOG.debugv(e, "Non-numeric {0} value {1}; falling back to {2}", name, value, fallback);
            return fallback;
        }
    }
}

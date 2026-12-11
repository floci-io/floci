package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codedeploy.CodeDeployService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::CodeDeploy::DeploymentGroup} through CodeDeploy's CreateDeploymentGroup.
 * {@code Ref} is the group's name. ApplicationName and DeploymentGroupName are create-only, so a
 * change to either replaces the group; any other change rewrites the group's whole configuration
 * in place, from a snapshot that a failed stack update restores.
 */
@ApplicationScoped
public class CodeDeployDeploymentGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::CodeDeploy::DeploymentGroup";
    private static final int NAME_MAX_LENGTH = 100;
    /** The application of every group this resource created, by group name: a delete needs both. */
    static final String APPLICATIONS_ATTR = "__FlociCodeDeployGroupApplications";
    /** The settings and tags an in-place update is about to change, for {@link #rollbackUpdate} to put back. */
    static final String SNAPSHOT_ATTR = "__FlociCodeDeployGroupUpdateSnapshot";
    /** The tag keys the template that provisioned the group set: the next update drops the ones it omits. */
    static final String TAG_KEYS_ATTR = "__FlociCodeDeployGroupTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Logger LOG = Logger.getLogger(CodeDeployDeploymentGroupCfnProvisioner.class);

    /** The template properties CreateDeploymentGroup takes, by their CodeDeploy request member. */
    private static final Map<String, String> FIELDS = Map.ofEntries(
            Map.entry("AlarmConfiguration", "alarmConfiguration"),
            Map.entry("AutoRollbackConfiguration", "autoRollbackConfiguration"),
            Map.entry("AutoScalingGroups", "autoScalingGroups"),
            Map.entry("BlueGreenDeploymentConfiguration", "blueGreenDeploymentConfiguration"),
            Map.entry("DeploymentStyle", "deploymentStyle"),
            Map.entry("ECSServices", "ecsServices"),
            Map.entry("Ec2TagFilters", "ec2TagFilters"),
            Map.entry("Ec2TagSet", "ec2TagSet"),
            Map.entry("LoadBalancerInfo", "loadBalancerInfo"),
            Map.entry("OnPremisesInstanceTagFilters", "onPremisesInstanceTagFilters"),
            Map.entry("OnPremisesTagSet", "onPremisesTagSet"),
            Map.entry("OutdatedInstancesStrategy", "outdatedInstancesStrategy"),
            Map.entry("TerminationHookEnabled", "terminationHookEnabled"),
            Map.entry("TriggerConfigurations", "triggerConfigurations"));
    /** Tag filters keep CodeDeploy's capitalised Key, Value and Type members. */
    private static final Set<String> TAG_FILTER_LISTS = Set.of(
            "Ec2TagFilters", "OnPremisesInstanceTagFilters", "Ec2TagGroup", "OnPremisesTagGroup");
    /** A tag set's groups are objects in the template and bare lists in the API. */
    private static final Map<String, String> TAG_SET_GROUPS = Map.of(
            "Ec2TagSetList", "Ec2TagGroup", "OnPremisesTagSetList", "OnPremisesTagGroup");
    private static final Set<String> BOOLEAN_MEMBERS = Set.of("Enabled", "IgnorePollAlarmFailure",
            "TerminationHookEnabled");
    private static final Set<String> INTEGER_MEMBERS = Set.of("WaitTimeInMinutes", "TerminationWaitTimeInMinutes");

    private final CodeDeployService codeDeployService;

    @Inject
    public CodeDeployDeploymentGroupCfnProvisioner(CodeDeployService codeDeployService) {
        this.codeDeployService = codeDeployService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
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
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, deleter(resource));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /** Keeps the snapshot of an in-place undo that failed, for ContinueUpdateRollback to retry. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    /**
     * A replacement or a stub migration is undone through the cleanup record, and an in-place update
     * from the settings and tags snapshotted before it. The snapshot survives a failed restore for
     * ContinueUpdateRollback to retry.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, deleter(resource))) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        restore(snapshot);
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        JsonNode resolved = props == null ? MAPPER.createObjectNode() : ctx.engine().resolveNodeOmittingNoValue(props);
        String application = required(resolved, "ApplicationName");
        String serviceRole = required(resolved, "ServiceRoleArn");
        String configName = ctx.resolveOptionalWritten(resolved, "DeploymentConfigName");
        String explicitName = ctx.resolveOptionalWritten(resolved, "DeploymentGroupName");
        Map<String, Object> fields = fields(resolved);
        Map<String, String> tags = ctx.resolveTags(resolved, "Tags");

        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        String name = ctx.changes(TYPE, props, explicitName, resource.getLogicalId(), NAME_MAX_LENGTH, false,
                UnaryOperator.identity(), stub).name();
        Map<String, String> applications = applications(resource);
        boolean inPlace = ctx.reusesPriorEntity(name) && !stub;
        if (inPlace && !application.equals(applications.getOrDefault(name, application))) {
            // The application moved where the engine's change could not see it: still a replacement.
            if (explicitName != null) {
                throw CfnExceptions.customNamedReplacement(name);
            }
            name = ctx.generatePhysicalName(resource.getLogicalId(), NAME_MAX_LENGTH, false);
            inPlace = false;
        }
        if (inPlace) {
            updateInPlace(resource, ctx, application, name, configName, serviceRole, fields, tags);
        } else {
            codeDeployService.createDeploymentGroup(ctx.region(), application, name, configName, serviceRole,
                    fields, tagList(tags));
        }
        Ec2Tags.recordKeys(resource, TAG_KEYS_ATTR, tags);
        applications.put(name, application);
        resource.getAttributes().put(APPLICATIONS_ATTR, MAPPER.writeValueAsString(applications));
        resource.setPhysicalId(name);
        if (stub) {
            // The type has no Arn attribute; a rollback puts the stub's back from the cleanup record.
            resource.getAttributes().remove("Arn");
        }
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    /**
     * Rewrites the group's configuration to the template's, clearing what the template leaves out,
     * and its stack-owned tags. The live settings and touched tags are snapshotted first, so a later
     * resource's failure restores them without re-resolving the previous template, and a failure
     * here puts them back before it propagates.
     */
    private void updateInPlace(StackResource resource, ProvisionContext ctx, String application, String name,
                               String configName, String serviceRole, Map<String, Object> fields,
                               Map<String, String> tags) {
        String arn = codeDeployService.deploymentGroupArn(ctx.region(), application, name);
        Map<String, String> current = new HashMap<>();
        codeDeployService.listTagsForResource(arn).forEach(t -> current.put(t.get("Key"), t.get("Value")));
        Set<String> owned = Ec2Tags.ownedKeys(resource, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", ctx.region());
        snapshot.set("group", MAPPER.valueToTree(codeDeployService.getDeploymentGroup(ctx.region(), application, name)));
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, resource.getAttributes().get(TAG_KEYS_ATTR));
        resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(resource, ctx, false, () -> { }, () -> {
            restore(snapshot);
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }, () -> {
            codeDeployService.replaceDeploymentGroupSettings(ctx.region(), application, name, configName,
                    serviceRole, fields);
            reconcileTags(arn, Ec2Tags.touched(owned, tags), tags);
        });
    }

    private void restore(JsonNode snapshot) {
        String region = JsonNodes.asText(snapshot.path("region"));
        JsonNode group = snapshot.path("group");
        String application = JsonNodes.asText(group.path("applicationName"));
        String name = JsonNodes.asText(group.path("deploymentGroupName"));
        Map<String, Object> fields = new HashMap<>();
        for (String member : FIELDS.values()) {
            if (group.hasNonNull(member)) {
                fields.put(member, MAPPER.treeToValue(group.get(member), Object.class));
            }
        }
        codeDeployService.replaceDeploymentGroupSettings(region, application, name,
                JsonNodes.asText(group.path("deploymentConfigName"), null),
                JsonNodes.asText(group.path("serviceRoleArn"), null), fields);
        List<String> touched = new ArrayList<>();
        snapshot.path("touched").forEach(key -> touched.add(JsonNodes.asText(key)));
        reconcileTags(codeDeployService.deploymentGroupArn(region, application, name), touched,
                CfnRollback.snapshotTags(snapshot));
    }

    @Override
    public void delete(StackResource resource, String region) {
        deleter(resource).delete(TYPE, resource.getPhysicalId(), region);
    }

    /** Deletes a group this resource created; a stub's id or an unknown name created nothing. */
    private ReplacementCleanup.Deleter deleter(StackResource resource) {
        return (resourceType, name, region) -> {
            String application = applications(resource).get(name);
            if (application == null) {
                LOG.debugv("No CodeDeploy deployment group to delete for {0} ({1}): the stack created none",
                        resource.getLogicalId(), name);
                return;
            }
            CfnDeletes.safeDelete("CodeDeploy deployment group", name,
                    () -> codeDeployService.deleteDeploymentGroup(region, application, name),
                    "DeploymentGroupDoesNotExistException", "ApplicationDoesNotExistException");
        };
    }

    private static Map<String, String> applications(StackResource resource) {
        Map<String, String> applications = new LinkedHashMap<>();
        String stored = resource.getAttributes().get(APPLICATIONS_ATTR);
        if (stored == null) {
            return applications;
        }
        try {
            MAPPER.readTree(stored).properties().forEach(e -> applications.put(e.getKey(), JsonNodes.asText(e.getValue())));
        } catch (JacksonException e) {
            throw new IllegalStateException("Invalid stored " + APPLICATIONS_ATTR + " on " + resource.getLogicalId(), e);
        }
        return applications;
    }

    private static String required(JsonNode props, String name) {
        JsonNode value = props.get(name);
        if (value == null || value.isNull() || JsonNodes.asText(value).isBlank()) {
            throw CfnPropertyTypes.modelValidation("#: required key [" + name + "] not found)");
        }
        return JsonNodes.asText(value);
    }

    private static Map<String, Object> fields(JsonNode props) {
        Map<String, Object> fields = new HashMap<>();
        FIELDS.forEach((property, member) -> {
            JsonNode value = props.get(property);
            if (value != null && !value.isNull()) {
                fields.put(member, toApi(property, value));
            }
        });
        return fields;
    }

    /** The CodeDeploy request form of a template value: lower-camel members, typed scalars. */
    private static Object toApi(String property, JsonNode value) {
        if (value.isObject()) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> member : value.properties()) {
                String key = member.getKey();
                if (member.getValue().isNull()) {
                    continue;
                }
                String group = TAG_SET_GROUPS.get(key);
                Object converted = group != null ? tagSetGroups(group, member.getValue()) : toApi(key, member.getValue());
                result.put(Character.toLowerCase(key.charAt(0)) + key.substring(1), converted);
            }
            return result;
        }
        if (value.isArray()) {
            List<Object> result = new ArrayList<>();
            for (JsonNode element : value) {
                result.add(TAG_FILTER_LISTS.contains(property) ? tagFilter(element) : toApi(property, element));
            }
            return result;
        }
        String text = JsonNodes.asText(value);
        if (BOOLEAN_MEMBERS.contains(property)) {
            if (!"true".equalsIgnoreCase(text) && !"false".equalsIgnoreCase(text)) {
                throw new AwsException("ValidationError", property + " must be a boolean", 400);
            }
            return Boolean.parseBoolean(text);
        }
        if (INTEGER_MEMBERS.contains(property)) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError", property + " must be an integer", 400);
            }
        }
        return text;
    }

    private static List<Object> tagSetGroups(String groupProperty, JsonNode groups) {
        List<Object> result = new ArrayList<>();
        for (JsonNode group : groups) {
            result.add(toApi(groupProperty, group.path(groupProperty)));
        }
        return result;
    }

    private static Map<String, String> tagFilter(JsonNode filter) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String member : List.of("Key", "Value", "Type")) {
            if (filter.hasNonNull(member)) {
                result.put(member, JsonNodes.asText(filter.get(member)));
            }
        }
        return result;
    }

    /** Only the keys the stack owns or declares are changed, so a tag added outside the stack stays. */
    private void reconcileTags(String arn, Collection<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> codeDeployService.untagResource(arn, dropped),
                added -> codeDeployService.tagResource(arn, tagList(added)));
    }

    private static List<Map<String, String>> tagList(Map<String, String> tags) {
        return tags.entrySet().stream().map(e -> Map.of("Key", e.getKey(), "Value", e.getValue())).toList();
    }
}

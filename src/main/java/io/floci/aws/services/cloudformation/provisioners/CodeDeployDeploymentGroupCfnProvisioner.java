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

import java.util.ArrayList;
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
 * in place, which is why a failed stack update rolls back by replaying the previous properties.
 */
@ApplicationScoped
public class CodeDeployDeploymentGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::CodeDeploy::DeploymentGroup";
    private static final int NAME_MAX_LENGTH = 100;
    /** The application of every group this resource created, by group name: a delete needs both. */
    static final String APPLICATIONS_ATTR = "__FlociCodeDeployGroupApplications";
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

    /** An in-place update writes the group's whole configuration and tag set in one pass. */
    @Override
    public boolean rollsBackByPreviousProperties(String resourceType) {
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
        return ReplacementCleanup.complete(resource, deleter(resource));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, deleter(resource));
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        JsonNode resolved = props == null ? MAPPER.createObjectNode() : ctx.engine().resolveNodeOmittingNoValue(props);
        String application = required(resolved, "ApplicationName");
        String serviceRole = required(resolved, "ServiceRoleArn");
        String configName = ctx.resolveOptionalWritten(resolved, "DeploymentConfigName");
        Map<String, Object> fields = fields(resolved);
        Map<String, String> tags = ctx.resolveTags(resolved, "Tags");

        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        String name = ctx.changes(TYPE, props, ctx.resolveOptionalWritten(resolved, "DeploymentGroupName"),
                resource.getLogicalId(), NAME_MAX_LENGTH, false, UnaryOperator.identity(), stub).name();
        if (ctx.reusesPriorEntity(name) && !stub) {
            codeDeployService.replaceDeploymentGroupSettings(ctx.region(), application, name, configName,
                    serviceRole, fields);
            reconcileTags(codeDeployService.deploymentGroupArn(ctx.region(), application, name), tags);
        } else {
            codeDeployService.createDeploymentGroup(ctx.region(), application, name, configName, serviceRole,
                    fields, tagList(tags));
        }
        Map<String, String> applications = applications(resource);
        applications.put(name, application);
        resource.getAttributes().put(APPLICATIONS_ATTR, MAPPER.writeValueAsString(applications));
        resource.setPhysicalId(name);
        if (stub) {
            // The type has no Arn attribute; a rollback puts the stub's back from the cleanup record.
            resource.getAttributes().remove("Arn");
        }
        ReplacementCleanup.record(resource, ctx, attributesBefore);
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

    /** Drives the group's tags to the template's: CloudFormation removes a key the template dropped. */
    private void reconcileTags(String arn, Map<String, String> desired) {
        Map<String, String> current = new HashMap<>();
        codeDeployService.listTagsForResource(arn).forEach(t -> current.put(t.get("Key"), t.get("Value")));
        List<String> stale = ProvisionContext.staleTagKeys(current, desired);
        if (!stale.isEmpty()) {
            codeDeployService.untagResource(arn, stale);
        }
        if (!desired.isEmpty()) {
            codeDeployService.tagResource(arn, tagList(desired));
        }
    }

    private static List<Map<String, String>> tagList(Map<String, String> tags) {
        return tags.entrySet().stream().map(e -> Map.of("Key", e.getKey(), "Value", e.getValue())).toList();
    }
}

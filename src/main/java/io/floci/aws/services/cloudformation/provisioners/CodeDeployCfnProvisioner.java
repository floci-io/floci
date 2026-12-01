package io.floci.aws.services.cloudformation.provisioners;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codedeploy.CodeDeployService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Provisions CodeDeploy applications and deployment configurations. Both use the name for Ref. */
@ApplicationScoped
public class CodeDeployCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::CodeDeploy::Application";
    private static final String CONFIG = "AWS::CodeDeploy::DeploymentConfig";
    private static final int CONFIG_NAME_MAX_LENGTH = 100;
    private static final String CONFIGURATION_ATTR = CfnRollback.USES_ATTR_PREFIX + "CodeDeployConfiguration";
    private static final String UNCHANGED_CONFIG_ATTR = "__FlociCodeDeployUnchangedConfiguration";
    private static final int APPLICATION_NAME_MAX_LENGTH = 100;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** The tags an in-place update is about to change, for {@link #rollbackUpdate} to put back. */
    static final String SNAPSHOT_ATTR = "__FlociCodeDeployApplicationUpdateSnapshot";
    /** The tag keys the template that provisioned the application set: the next update drops the ones it omits. */
    static final String TAG_KEYS_ATTR = "__FlociCodeDeployTagKeys";

    private static final Map<String, Set<String>> CONFIG_MEMBERS = Map.of(
            "MinimumHealthyHosts", Set.of("Type", "Value"),
            "MinimumHealthyHostsPerZone", Set.of("Type", "Value"),
            "TrafficRoutingConfig", Set.of("Type", "TimeBasedCanary", "TimeBasedLinear"),
            "TimeBasedCanary", Set.of("CanaryInterval", "CanaryPercentage"),
            "TimeBasedLinear", Set.of("LinearInterval", "LinearPercentage"),
            "ZonalConfig", Set.of("FirstZoneMonitorDurationInSeconds", "MonitorDurationInSeconds",
                    "MinimumHealthyHostsPerZone"));
    private static final Map<String, Set<String>> CONFIG_REQUIRED = Map.of(
            "MinimumHealthyHosts", Set.of("Type", "Value"),
            "MinimumHealthyHostsPerZone", Set.of("Type", "Value"),
            "TrafficRoutingConfig", Set.of("Type"),
            "TimeBasedCanary", Set.of("CanaryInterval", "CanaryPercentage"),
            "TimeBasedLinear", Set.of("LinearInterval", "LinearPercentage"));
    private static final Set<String> CONFIG_INTEGER_FIELDS = Set.of(
            "Value", "CanaryInterval", "CanaryPercentage", "LinearInterval", "LinearPercentage");
    private static final Set<String> CONFIG_LONG_FIELDS = Set.of(
            "FirstZoneMonitorDurationInSeconds", "MonitorDurationInSeconds");

    private final CodeDeployService codeDeployService;

    @Inject
    public CodeDeployCfnProvisioner(CodeDeployService codeDeployService) {
        this.codeDeployService = codeDeployService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE, CONFIG);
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
        clearUpdateSnapshot(resource);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        clearUpdateSnapshot(resource);
        ReplacementCleanup.clear(resource);
    }

    private static void clearUpdateSnapshot(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        resource.getAttributes().remove(UNCHANGED_CONFIG_ATTR);
    }

    /**
     * A replacement or a stub migration is undone through the cleanup record, and an in-place update
     * from the tag snapshot taken before it. An unchanged deployment configuration has no backing
     * changes to undo. The tag snapshot survives a failed restore for ContinueUpdateRollback to retry.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        if (CONFIG.equals(resource.getResourceType())) {
            return resource.getAttributes().remove(UNCHANGED_CONFIG_ATTR) != null;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        // An application the update created because the prior one was gone is deleted instead.
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, null,
                (createdId, region) -> delete(TYPE, createdId, region))) {
            return true;
        }
        restoreTags(snapshot);
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        clearUpdateSnapshot(r);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        if (CONFIG.equals(r.getResourceType())) {
            provisionConfiguration(r, props, ctx);
        } else {
            provisionApplication(r, props, ctx, attributesBefore);
        }
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    private void provisionApplication(StackResource r, JsonNode props, ProvisionContext ctx,
                                      Map<String, String> attributesBefore) {
        String explicitName = ctx.resolveOptionalWritten(props, "ApplicationName");
        boolean hasExplicitName = explicitName != null;
        String priorPhysicalId = ctx.priorPhysicalId();

        // ApplicationName and ComputePlatform are create-only; only tags update in place.
        boolean replaces = ctx.isUpdate() && ctx.changes(TYPE, props).requiresReplacement();
        if (replaces && hasExplicitName && explicitName.equals(priorPhysicalId)) {
            throw CfnExceptions.customNamedReplacement(explicitName);
        }
        String name;
        if (hasExplicitName) {
            name = explicitName;
        } else if (ctx.isUpdate() && !replaces) {
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), APPLICATION_NAME_MAX_LENGTH, false);
        }

        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // A stack from before this type had a provisioner, or deployed while CodeDeploy was disabled,
        // holds the dispatcher's stub, which names no application: taking over its id is a create.
        boolean stub = CfnResourceDispatcher.isStub(priorPhysicalId, attributesBefore);
        r.setPhysicalId(name);
        boolean reuses = ctx.reusesPriorEntity(name) && !stub;
        if (reuses && applicationExists(ctx.region(), name)) {
            updateTagsInPlace(r, ctx, name, tags);
        } else {
            codeDeployService.createApplication(ctx.region(), name, ctx.resolveOptionalWritten(props, "ComputePlatform"),
                    toTagList(tags));
            if (reuses) {
                // The application the update started from is gone, so this one is the update's to undo.
                CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
            }
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        if (stub) {
            // The type has no Arn attribute; a rollback puts the stub's back from the cleanup record.
            r.getAttributes().remove("Arn");
        }
    }

    private void provisionConfiguration(StackResource resource, JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = props == null ? MAPPER.createObjectNode() : ctx.engine().resolveNodeOmittingNoValue(props);
        String explicitName = ctx.resolveOptionalWritten(resolved, "DeploymentConfigName");
        if (explicitName != null && (explicitName.isBlank() || explicitName.length() > CONFIG_NAME_MAX_LENGTH)) {
            throw invalid("DeploymentConfigName must be nonblank and at most 100 characters");
        }
        String platform = ctx.resolveOrDefault(resolved, "ComputePlatform", "Server");
        Map<String, Object> hosts = configurationObject(resolved.get("MinimumHealthyHosts"), "MinimumHealthyHosts");
        Map<String, Object> traffic = configurationObject(resolved.get("TrafficRoutingConfig"), "TrafficRoutingConfig");
        Map<String, Object> zones = configurationObject(resolved.get("ZonalConfig"), "ZonalConfig");
        // The API receives the same integer for 25 and "25". Keep that effective configuration across updates.
        ObjectNode desired = MAPPER.createObjectNode().put("computePlatform", platform);
        desired.set("minimumHealthyHosts", MAPPER.valueToTree(hosts));
        desired.set("trafficRoutingConfig", MAPPER.valueToTree(traffic));
        desired.set("zonalConfig", MAPPER.valueToTree(zones));
        String settings = desired.toString();
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes());
        String name = ctx.stablePhysicalName(explicitName, resource.getLogicalId(), CONFIG_NAME_MAX_LENGTH, false);
        if (ctx.isUpdate() && !stub && ctx.reusesPriorEntity(name)) {
            boolean nameRemoved = ctx.changes(CONFIG, props).dropped().contains("DeploymentConfigName");
            if (!nameRemoved && settings.equals(resource.getAttributes().get(CONFIGURATION_ATTR))) {
                codeDeployService.getDeploymentConfig(ctx.region(), name);
                resource.getAttributes().put(UNCHANGED_CONFIG_ATTR, "true");
                return;
            }
            if (explicitName != null) {
                throw CfnExceptions.customNamedReplacement(explicitName);
            }
            name = ctx.generatePhysicalName(resource.getLogicalId(), CONFIG_NAME_MAX_LENGTH, false);
        } else if (stub && explicitName == null) {
            name = ctx.generatePhysicalName(resource.getLogicalId(), CONFIG_NAME_MAX_LENGTH, false);
        }
        codeDeployService.createDeploymentConfig(ctx.region(), name, hosts, platform, traffic, zones);
        resource.getAttributes().put(CONFIGURATION_ATTR, settings);
        resource.setPhysicalId(name);
        if (stub) {
            resource.getAttributes().remove("Arn");
        }
    }

    /** CodeDeploy uses lower-camel member names and 64-bit integers for zone monitoring durations. */
    private static Map<String, Object> configurationObject(JsonNode value, String property) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isObject()) {
            throw invalid(property + " must be an object");
        }
        for (String required : CONFIG_REQUIRED.getOrDefault(property, Set.of())) {
            if (!value.hasNonNull(required)) {
                throw invalid(property + "." + required + " is required");
            }
        }
        Map<String, Object> result = new TreeMap<>();
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            String key = member.getKey();
            if (!CONFIG_MEMBERS.get(property).contains(key)) {
                throw invalid(property + " does not support " + key);
            }
            if (!member.getValue().isNull()) {
                String apiName = Character.toLowerCase(key.charAt(0)) + key.substring(1);
                result.put(apiName, configurationValue(member.getValue(), key));
            }
        }
        return result;
    }

    private static Object configurationValue(JsonNode value, String property) {
        if (CONFIG_MEMBERS.containsKey(property)) {
            return configurationObject(value, property);
        }
        if (value.isContainerNode() || value.isNull()) {
            throw invalid(property + " must be a scalar");
        }
        try {
            if (CONFIG_INTEGER_FIELDS.contains(property)) {
                return configurationInteger(property, Integer.parseInt(value.asText()));
            }
            if (CONFIG_LONG_FIELDS.contains(property)) {
                return Long.parseLong(value.asText());
            }
        } catch (NumberFormatException invalidNumber) {
            throw invalid(property + " must be a valid integer");
        }
        return value.asText();
    }

    private static int configurationInteger(String property, int value) {
        if (("CanaryPercentage".equals(property) || "LinearPercentage".equals(property))
                && (value < 1 || value > 99)) {
            throw invalid(property + " must be between 1 and 99");
        }
        if (("CanaryInterval".equals(property) || "LinearInterval".equals(property)) && value < 0) {
            throw invalid(property + " must be nonnegative");
        }
        return value;
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    /**
     * The update handler the registry schema gives the type: a tag change and nothing else. Only the
     * keys the previous template or this one sets are the stack's to change or drop, so a tag added
     * outside the stack stays, as on AWS. The tags those keys hold are snapshotted first, so a later
     * resource's failure rolls them back, and a failure here puts them back before it propagates.
     */
    private void updateTagsInPlace(StackResource r, ProvisionContext ctx, String name, Map<String, String> desired) {
        String arn = codeDeployService.applicationArn(ctx.region(), name);
        Map<String, String> current = new HashMap<>();
        codeDeployService.listTagsForResource(arn).forEach(t -> current.put(t.get("Key"), t.get("Value")));
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", name);
        snapshot.put("region", ctx.region());
        Ec2Tags.snapshotOwned(snapshot, owned, desired, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreTags(snapshot),
                () -> reconcileTags(arn, Ec2Tags.touched(owned, desired), desired));
    }

    /** Whether the application an update starts from still exists; any failure but not-found propagates. */
    private boolean applicationExists(String region, String name) {
        try {
            codeDeployService.getApplication(region, name);
            return true;
        } catch (AwsException e) {
            if ("ApplicationDoesNotExistException".equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    private void restoreTags(JsonNode snapshot) {
        List<String> touched = new ArrayList<>();
        snapshot.path("touched").forEach(key -> touched.add(key.asText()));
        String arn = codeDeployService.applicationArn(snapshot.path("region").asText(), snapshot.path("name").asText());
        reconcileTags(arn, touched, CfnRollback.snapshotTags(snapshot));
    }

    private void reconcileTags(String arn, Collection<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> codeDeployService.untagResource(arn, dropped),
                added -> codeDeployService.tagResource(arn, toTagList(added)));
    }

    private static List<Map<String, String>> toTagList(Map<String, String> tags) {
        return tags.entrySet().stream().map(e -> Map.of("Key", e.getKey(), "Value", e.getValue())).toList();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (CONFIG.equals(resourceType)) {
            CfnDeletes.safeDelete("CodeDeploy deployment configuration", physicalId,
                    () -> codeDeployService.deleteDeploymentConfig(region, physicalId),
                    "DeploymentConfigDoesNotExistException");
            return;
        }
        CfnDeletes.safeDelete("CodeDeploy application", physicalId,
                () -> codeDeployService.deleteApplication(region, physicalId), "ApplicationDoesNotExistException");
    }
}

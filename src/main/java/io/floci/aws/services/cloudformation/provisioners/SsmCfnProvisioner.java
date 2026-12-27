package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.Parameter;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Provisions {@code AWS::SSM::Parameter}. The parameter name is the physical id and {@code Ref}, without the
 * surrounding spaces {@code PutParameter} strips before it stores the parameter. A prior physical id recorded
 * with those spaces is a different name, so the update replaces that parameter.
 *
 * <p>A create, and the replacement a changed name makes, is one {@code PutParameter} that carries
 * the template's tags and does not overwrite, as AWS's handler sends it: a name that already exists
 * outside the stack fails the resource instead of being overwritten or adopted. Both a create and an
 * update send the template's description, allowed pattern, tier, data type and policies, and leave out
 * the ones the template does not have, so SSM decides what an omitted one means. An update that keeps
 * the name overwrites the parameter and drives the template's tags, after keeping what it changes on
 * the resource, so a failed stack update can put it back. A replacement leaves the displaced
 * parameter to the {@link ReplacementCleanup} record: deleted once the update commits, unless
 * {@code UpdateReplacePolicy} is {@code Retain}, and named again when the update rolls back.
 */
@ApplicationScoped
public class SsmCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::SSM::Parameter";
    private static final int PARAMETER_NAME_MAX_LENGTH = 2048;
    private static final String SSM_TEMPLATE_TAG_KEYS_ATTR = "FlociSsmTemplateTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final SsmService ssmService;

    public SsmCfnProvisioner(SsmService ssmService) {
        this.ssmService = ssmService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "Name"),
                r.getLogicalId(), PARAMETER_NAME_MAX_LENGTH, false, SsmService::withoutSurroundingSpaces);
        String name = change.name();
        String value = ctx.resolveOptional(props, "Value");
        if (value == null) {
            value = "";
        }
        String type = ctx.resolveOptional(props, "Type");
        if (type == null) {
            type = "String";
        }
        String description = ctx.resolveOptionalWritten(props, "Description");
        String allowedPattern = ctx.resolveOptionalWritten(props, "AllowedPattern");
        String tier = ctx.resolveOptionalWritten(props, "Tier");
        String dataType = ctx.resolveOptionalWritten(props, "DataType");
        List<JsonNode> policies = SsmService.parsePolicies(ctx.resolveOptionalWritten(props, "Policies"));
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        SsmService.validateTagKeys(tags);
        // A dispatcher stub created nothing, so a parameter that takes over its id is a create.
        boolean inPlace = ctx.isUpdate() && !change.replaces()
                && !CfnResourceDispatcher.isStub(name, attributesBefore);
        if (inPlace) {
            snapshotBeforeUpdate(r, name, attributesBefore, tags.keySet(), ctx);
        }
        ssmService.putParameter(name, value, type, description, inPlace, inPlace ? null : tags, null,
                allowedPattern, tier, policies, dataType, null, ctx.region());
        if (inPlace) {
            reconcileTags(name, templateTagKeys(attributesBefore), tags, ctx.region());
        }
        r.setPhysicalId(name);
        r.getAttributes().put("Name", name);
        r.getAttributes().put("Type", type);
        r.getAttributes().put("Value", value);
        r.getAttributes().put("Arn", AwsArnUtils.Arn.of("ssm", ctx.region(), ctx.accountId(),
                SsmService.parameterResource(name)).toString());
        // Tag keys cannot contain a comma, so the sorted keys join losslessly.
        if (tags.isEmpty()) {
            r.getAttributes().remove(SSM_TEMPLATE_TAG_KEYS_ATTR);
        } else {
            r.getAttributes().put(SSM_TEMPLATE_TAG_KEYS_ATTR, String.join(",", new TreeSet<>(tags.keySet())));
        }
        ReplacementCleanup.record(r, ctx, attributesBefore, change.replaces());
    }

    /**
     * Keeps what an update in place is about to change, so {@link #rollbackUpdate} can put it back:
     * the parameter's value and settings, the tags of the keys the previous template or this one
     * manages, and the resource's attributes. Reading it first also fails the update of a parameter
     * deleted outside the stack with {@code ParameterNotFound} before anything is written, as AWS's
     * handler checks that the parameter exists.
     */
    private void snapshotBeforeUpdate(StackResource r, String name, Map<String, String> attributesBefore,
                                      Set<String> desiredTagKeys, ProvisionContext ctx) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", ctx.region());
        snapshot.put("name", name);
        ObjectNode attributes = snapshot.putObject("attributes");
        attributesBefore.forEach((key, attribute) -> {
            if (!key.startsWith("__Floci") && attribute != null) {
                attributes.put(key, attribute);
            }
        });
        Parameter current = ssmService.getParameter(name, ctx.region());
        snapshot.put("value", current.getValue());
        snapshot.put("type", current.getType());
        snapshot.put("description", current.getDescription());
        snapshot.put("keyId", current.getKeyId());
        snapshot.put("allowedPattern", current.getAllowedPattern());
        if (ctx.previouslyDeclared("DataType")) {
            snapshot.put("dataType", current.getDataType());
        }
        if (ctx.previouslyDeclared("Policies")) {
            snapshot.putArray("policies").addAll(current.getPolicies() == null ? List.of() : current.getPolicies());
        }
        Set<String> managedKeys = new TreeSet<>(templateTagKeys(attributesBefore));
        managedKeys.addAll(desiredTagKeys);
        CfnRollback.putTagSnapshot(snapshot, managedKeys, current.getTags() == null ? Map.of() : current.getTags());
        r.getAttributes().put(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    /**
     * Applies {@code desired} and removes the {@code managedKeys} it does not hold, so a tag added
     * outside the template stays, as in AWS. The overwriting put keeps the parameter's existing tags,
     * and a parameter provisioned before the keys were recorded has none to drop.
     */
    private void reconcileTags(String name, Collection<String> managedKeys, Map<String, String> desired,
                               String region) {
        List<String> dropped = managedKeys.stream()
                .filter(key -> !desired.containsKey(key))
                .toList();
        if (!dropped.isEmpty()) {
            ssmService.removeTagsFromResource(name, dropped, region);
        }
        if (!desired.isEmpty()) {
            ssmService.addTagsToResource(name, desired, region);
        }
    }

    /** The tag keys the template that provisioned the resource set. */
    private static List<String> templateTagKeys(Map<String, String> attributes) {
        String keys = attributes.get(SSM_TEMPLATE_TAG_KEYS_ATTR);
        return keys == null || keys.isEmpty() ? List.of() : Arrays.asList(keys.split(","));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        // ParameterNotFound is SSM's own code for a parameter that is already gone.
        CfnDeletes.safeDelete("SSM parameter", physicalId,
                () -> ssmService.deleteParameter(physicalId, region), "ParameterNotFound");
    }

    /**
     * An update in place that failed after its snapshot may already have changed the parameter, so
     * the engine keeps this attempt for {@link #rollbackUpdate} instead of putting the previous
     * resource back over it. A failure before the snapshot changed nothing and is left to the engine.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    /**
     * The engine calls this for every resource once a stack update commits, but {@link #clearUpdate}
     * only after a replacement's cleanup, so an in-place update's snapshot is dropped here: the update
     * committed and nothing will roll it back.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * A replacement is undone through the cleanup record, and an update in place from the snapshot
     * taken before it. Like AWS's rollback, which runs its update handler, the restore needs the
     * parameter to exist: one deleted outside the stack fails it with {@code ParameterNotFound}. The
     * value and settings go back with one overwrite, which SSM keeps as a new version, unless the
     * parameter already holds them; the managed tags go back to the values they had, and the resource
     * gets back the attributes it had. The snapshot is spent only once the restore succeeded, so a
     * restore that throws leaves it for ContinueUpdateRollback to retry. With neither on the resource
     * there is nothing to restore from.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        String raw = resource.getAttributes().get(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return false;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the SSM parameter update snapshot for "
                    + resource.getLogicalId(), e);
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        String name = JsonNodes.asText(snapshot.path("name"));
        restore(ssmService.getParameter(name, region), snapshot, name, region);
        resource.getAttributes().keySet().removeIf(key -> !key.startsWith("__Floci"));
        snapshot.path("attributes").properties()
                .forEach(attribute -> resource.getAttributes().put(attribute.getKey(), JsonNodes.asText(attribute.getValue())));
        resource.getAttributes().remove(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * Puts the snapshot's value, settings and managed tags back on the parameter. As in AWS, a data type or
     * policies the previous template did not declare stay as the update left them, because the put names
     * none, and so does the tier: SSM cannot move an advanced parameter back to standard.
     */
    private void restore(Parameter current, JsonNode snapshot, String name, String region) {
        String value = JsonNodes.asText(snapshot.path("value"));
        String type = snapshot.path("type").stringValue(null);
        String description = snapshot.path("description").stringValue(null);
        String keyId = snapshot.path("keyId").stringValue(null);
        String allowedPattern = snapshot.path("allowedPattern").stringValue(null);
        String dataType = snapshot.path("dataType").stringValue(null);
        List<JsonNode> policies = null;
        if (snapshot.has("policies")) {
            policies = new ArrayList<>();
            snapshot.path("policies").forEach(policies::add);
        }
        boolean unchanged = value.equals(current.getValue()) && Objects.equals(type, current.getType())
                && Objects.equals(description, current.getDescription())
                && Objects.equals(keyId, current.getKeyId())
                && Objects.equals(allowedPattern, current.getAllowedPattern())
                && (dataType == null || dataType.equals(current.getDataType()))
                && (policies == null || policies.equals(Objects.requireNonNullElse(current.getPolicies(), List.of())));
        if (!unchanged) {
            ssmService.restoreParameter(name, value, type, description, keyId, allowedPattern, policies, dataType,
                    region);
        }
        reconcileTags(name, CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot), region);
    }
}

package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Tag reconciliation shared by the EC2 provisioners ({@code Ec2InstanceCfnProvisioner},
 * {@code Ec2SecurityGroupCfnProvisioner}, {@code Ec2VpcCfnProvisioner}, {@code Ec2FlowLogCfnProvisioner}
 * and, for the ownership record, {@code Ec2NetworkCfnProvisioner}) and by the EKS, KMS, IAM role,
 * CodeDeploy, Verified Permissions, EMR and SES ones. They drive it from the desired tags they resolved, most via
 * {@link ProvisionContext#resolveTags}; the reconcile itself is identical: an update changes only
 * the keys the stack owns, recorded by {@link #recordKeys}, and keeps a tag added outside the stack,
 * as AWS does.
 */
final class Ec2Tags {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private Ec2Tags() {
    }

    static List<Tag> validatedTags(Map<String, String> desired) {
        List<Tag> tags = desired.entrySet().stream()
                .map(entry -> new Tag(entry.getKey(), entry.getValue())).toList();
        Ec2Service.validateUserTagKeys(tags);
        return tags;
    }

    /**
     * The user tags EC2 currently holds for the resource, keyed by tag key in DescribeTags order.
     * Reserved {@code aws:} keys are never part of the user tag set, so neither
     * {@link #reconcileOwned} nor a rollback snapshot taken from this map can try to write one.
     */
    static Map<String, String> current(Ec2Service ec2Service, String region, String resourceId) {
        Map<String, String> current = new LinkedHashMap<>();
        for (Map<String, String> entry : ec2Service.describeTags(region, Map.of("resource-id", List.of(resourceId)))) {
            if (!Ec2Service.isAwsTagKey(entry.get("key"))) {
                current.put(entry.get("key"), entry.get("value"));
            }
        }
        return current;
    }

    /**
     * Brings the keys a template owns to {@code desired} and leaves every other tag alone, as AWS
     * keeps a tag added outside the stack: removes the {@code owned} keys {@code desired} no longer
     * declares, then creates or overwrites the declared ones. {@code owned} is the key set the
     * last deployment wrote, or the keys an update touched when a rollback restores them. Returns
     * whether any of those tags were anything other than {@code desired} before.
     */
    static boolean reconcileOwned(Ec2Service ec2Service, String region, String resourceId, Set<String> owned,
                                  Map<String, String> desired) {
        // Validated here too, so a reserved key is refused before the resource is read.
        validatedTags(desired);
        return reconcileOwned(ec2Service, region, resourceId, owned, desired, current(ec2Service, region, resourceId));
    }

    /** As above, for a caller that already read {@code current} with {@link #current}, so it is read once. */
    static boolean reconcileOwned(Ec2Service ec2Service, String region, String resourceId, Set<String> owned,
                                  Map<String, String> desired, Map<String, String> current) {
        List<Tag> add = validatedTags(desired);
        boolean changed = changesOwnedTags(owned, desired, current);
        List<Tag> remove = new ArrayList<>();
        for (String key : owned) {
            if (!desired.containsKey(key) && current.containsKey(key)) {
                remove.add(new Tag(key, current.get(key)));
            }
        }
        if (!remove.isEmpty()) {
            ec2Service.deleteTags(region, List.of(resourceId), remove);
        }
        if (!add.isEmpty()) {
            ec2Service.createTags(region, List.of(resourceId), add);
        }
        return changed;
    }

    /**
     * The keys the last deployment recorded in {@code recordAttr}. A resource provisioned before
     * that was recorded falls back to the previous template's keys, resolved with the previous
     * deployment's parameters, conditions and mappings, and the physical ids and attributes the
     * update started from (see {@link ProvisionContext}), so a key taken from a parameter reads as
     * that deployment wrote it. Recorded rather than re-resolved, because a key taken from a dynamic
     * reference, an export or another stack's output still resolves to its current value there.
     */
    static Set<String> ownedKeys(StackResource r, String recordAttr, ProvisionContext ctx) {
        String recorded = r.getAttributes().get(recordAttr);
        if (recorded == null) {
            return ProvisionContext.resolveTags(ctx.priorProperties(), "Tags", ctx.priorEngine()).keySet();
        }
        Set<String> keys = new LinkedHashSet<>();
        try {
            MAPPER.readTree(recorded).forEach(key -> keys.add(JsonNodes.asText(key)));
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable tag keys on " + r.getLogicalId(), e);
        }
        return keys;
    }

    /**
     * Records the keys this deployment resolved and wrote, as a JSON array: the keys the stack owns.
     * An empty array is recorded too, so only a resource provisioned before records were kept falls
     * back to the previous template, which reads a value from outside the stack as it is now.
     */
    static void recordKeys(StackResource r, String recordAttr, Map<String, String> desired) {
        ArrayNode keys = MAPPER.createArrayNode();
        desired.keySet().forEach(keys::add);
        r.getAttributes().put(recordAttr, keys.toString());
    }

    /**
     * Whether an update to {@code desired} changes a tag or the owned key set. A change of ownership
     * alone (taking over a key that already holds the declared value) still needs the record put
     * back, so it counts as a change too.
     */
    static boolean changesOwned(Set<String> owned, Map<String, String> desired, Map<String, String> current) {
        return !owned.equals(desired.keySet()) || changesOwnedTags(owned, desired, current);
    }

    private static boolean changesOwnedTags(Set<String> owned, Map<String, String> desired,
                                            Map<String, String> current) {
        return touched(owned, desired).stream().anyMatch(key -> desired.containsKey(key)
                ? !current.containsKey(key) || !Objects.equals(desired.get(key), current.get(key))
                : current.containsKey(key));
    }

    /**
     * Records in {@code snapshot} what {@link #restoreOwned} needs: the keys an update touches (the
     * owned ones and the declared ones), the values they had, and the ownership record the update
     * replaces. Tags outside the touched set are never written, so they are not recorded either.
     */
    static void snapshotOwned(ObjectNode snapshot, Set<String> owned, Map<String, String> desired,
                              Map<String, String> current, String priorRecord) {
        Set<String> touched = touched(owned, desired);
        touched.forEach(snapshot.putArray("touched")::add);
        ObjectNode tags = snapshot.putObject("tags");
        CfnRollback.valuesOf(current, touched).forEach(tags::put);
        snapshot.put("tagKeys", priorRecord);
    }

    /**
     * Puts the touched keys back from a {@link #snapshotOwned} snapshot: a key the resource had gets
     * its value again, and a key the update added is removed. The ownership record goes back too.
     */
    static void restoreOwned(Ec2Service ec2Service, String region, String resourceId, StackResource r,
                             String recordAttr, JsonNode snapshot) {
        Map<String, String> priorTags = new LinkedHashMap<>();
        // EC2 accepts a tag with no value; asText() would turn the saved null into the text "null".
        snapshot.path("tags").properties().forEach(f -> priorTags.put(f.getKey(),
                f.getValue().isNull() ? null : JsonNodes.asText(f.getValue())));
        reconcileOwned(ec2Service, region, resourceId, touchedKeys(snapshot), priorTags);
        restoreRecord(r, recordAttr, snapshot);
    }

    /** The keys a {@link #snapshotOwned} snapshot says its update touched; empty when it has none. */
    static Set<String> touchedKeys(JsonNode snapshot) {
        Set<String> touched = new LinkedHashSet<>();
        snapshot.path("touched").forEach(key -> touched.add(JsonNodes.asText(key)));
        return touched;
    }

    /** Puts back the ownership record a snapshot carries in {@code tagKeys}, or its absence. */
    static void restoreRecord(StackResource r, String recordAttr, JsonNode snapshot) {
        String tagKeys = CfnRollback.snapshotText(snapshot, "tagKeys");
        if (tagKeys == null) {
            r.getAttributes().remove(recordAttr);
        } else {
            r.getAttributes().put(recordAttr, tagKeys);
        }
    }

    static Set<String> touched(Set<String> owned, Map<String, String> desired) {
        Set<String> touched = new LinkedHashSet<>(owned);
        touched.addAll(desired.keySet());
        return touched;
    }
}

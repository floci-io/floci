package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Provisions {@code AWS::KMS::Key} and {@code AWS::KMS::Alias}. */
@ApplicationScoped
public class KmsCfnProvisioner implements CfnResourceProvisioner {

    private static final String KEY = "AWS::KMS::Key";
    private static final String ALIAS = "AWS::KMS::Alias";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT_ATTR = CfnRollback.KMS_KEY_UPDATE_SNAPSHOT_ATTR;
    /** The tag keys the template that provisioned the key set, resolved then: the next update drops the ones it omits. */
    static final String TAG_KEYS_ATTR = "__FlociKmsTagKeys";
    /** The PendingWindowInDays the template declares, which only the key's delete uses; absent when it has none. */
    static final String PENDING_WINDOW_ATTR = "__FlociKmsPendingWindowInDays";
    /**
     * The properties AWS refuses to change on an existing key: the update request fails whatever
     * UpdateReplacePolicy says, so a changed one never replaces the key.
     */
    private static final List<String> IMMUTABLE = List.of("KeySpec", "KeyUsage", "MultiRegion", "Origin");
    private static final String PENDING_IMPORT = "PendingImport";
    /** KMS's shortest deletion window, used to retire a key a failed create or update left behind. */
    private static final int MIN_DELETION_WINDOW_DAYS = 7;

    private final KmsService kmsService;

    public KmsCfnProvisioner(KmsService kmsService) {
        this.kmsService = kmsService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(KEY, ALIAS);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case KEY -> provisionKey(r, props, ctx);
            case ALIAS -> provisionAlias(r, props, ctx);
            default -> throw new IllegalStateException(
                    "KmsCfnProvisioner cannot provision " + r.getResourceType());
        }
    }

    private void provisionKey(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT_ATTR);
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names
        // no key, so the key is created as on a first deploy.
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        KmsKey existing = ctx.isUpdate() && !stub ? liveKey(ctx.priorPhysicalId(), ctx.region()) : null;
        if (existing != null) {
            updateInPlace(r, props, ctx, existing);
            return;
        }
        createKey(r, props, ctx);
        if (ctx.isUpdate() && !stub) {
            // The key the update started from is gone, so this one is the update's to undo. A stub
            // never named a key, and LeafCfnProvisionerTest pins the attributes of that case.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        }
    }

    /** Creates the key with the properties its create call takes, then applies Enabled and the rotation settings. */
    private void createKey(StackResource r, JsonNode props, ProvisionContext ctx) {
        // Unstripped: createKey reads the reserved override-id tag, then drops it.
        Map<String, String> tags = parseCfnTags(props != null ? props.get("Tags") : null, ctx);
        boolean multiRegion = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "MultiRegion"));
        String origin = ctx.resolveOptional(props, "Origin");
        String description = ctx.resolveOptional(props, "Description");
        String usage = ctx.resolveOptional(props, "KeyUsage");
        String spec = ctx.resolveOptional(props, "KeySpec");
        String policy = keyPolicy(props, ctx);
        Boolean rotation = ctx.resolveOptionalBoolean(props, "EnableKeyRotation");
        Integer rotationPeriod = rotationPeriod(props, ctx);
        String pendingWindow = pendingWindow(props, ctx);
        // Resolved with the rest, before the key is stored: an invalid value must not leave a key behind.
        Boolean enabled = ctx.resolveOptionalBoolean(props, "Enabled");
        // The shorter overload is the same call with the origin and multi-region defaults.
        KmsKey key = origin == null && !multiRegion
                ? kmsService.createKey(description, usage, spec, policy, tags, ctx.region())
                : kmsService.createKey(description, usage, spec, policy, tags, origin, multiRegion, ctx.region());
        String keyId = key.getKeyId();
        r.setPhysicalId(keyId);
        r.getAttributes().put("Arn", key.getArn());
        r.getAttributes().put("KeyId", keyId);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, ReservedTags.stripReservedTags(tags));
        recordPendingWindow(r, pendingWindow);
        // A step that fails after the key is stored schedules it for deletion: a key cannot be removed outright.
        CfnRollback.guarded(r, ctx, true,
                () -> kmsService.scheduleKeyDeletion(keyId, MIN_DELETION_WINDOW_DAYS, ctx.region()),
                () -> { }, () -> {
                    if (rotation != null && rotation) {
                        kmsService.enableKeyRotation(keyId, rotationPeriod, ctx.region());
                    }
                    // A key imported later (Origin EXTERNAL) starts disabled, which is what Enabled false asks for.
                    if (enabled != null && !enabled && key.isEnabled()) {
                        kmsService.disableKey(keyId, ctx.region());
                    }
                });
    }

    /** The template's RotationPeriodInDays, or null: one outside KMS's range is refused, rotation on or off. */
    private static Integer rotationPeriod(JsonNode props, ProvisionContext ctx) {
        Integer period = ctx.resolveOptionalInt(props, "RotationPeriodInDays");
        KmsService.requireRotationPeriodInRange(period);
        return period;
    }

    /** The template's PendingWindowInDays, or null when it has none: one KMS does not take is refused. */
    private static String pendingWindow(JsonNode props, ProvisionContext ctx) {
        Integer days = ctx.resolveOptionalInt(props, "PendingWindowInDays");
        return days == null ? null : String.valueOf(KmsService.pendingWindowInDays(days));
    }

    private static void recordPendingWindow(StackResource r, String days) {
        if (days == null) {
            r.getAttributes().remove(PENDING_WINDOW_ATTR);
        } else {
            r.getAttributes().put(PENDING_WINDOW_ATTR, days);
        }
    }

    /** The template's KeyPolicy as JSON, or null when it has none, which keeps the key's current policy. */
    private static String keyPolicy(JsonNode props, ProvisionContext ctx) {
        String policy = props == null ? null : ctx.engine().resolveJsonAttributeStrict(props.path("KeyPolicy"));
        return policy == null || policy.isBlank() ? null : policy;
    }

    /** The key an update starts from, or null when it is gone and the update creates one. */
    private KmsKey liveKey(String keyId, String region) {
        return CfnLookups.findOrNull("KMS key", keyId,
                () -> kmsService.describeKey(keyId, region), "NotFoundException");
    }

    /**
     * The update AWS makes: the mutable properties go through the calls KMS offers for them and the
     * key keeps its id. KeySpec, KeyUsage, MultiRegion and Origin cannot change on an existing key,
     * so an update that changes one fails before anything is written.
     */
    private void updateInPlace(StackResource r, JsonNode props, ProvisionContext ctx, KmsKey key) {
        PropertyChanges changes = ctx.changes(KEY, props);
        for (String name : IMMUTABLE) {
            PropertyChanges.Kind kind = changes.kindOf(name);
            if (kind == null || kind == PropertyChanges.Kind.UNCHANGED || sameAsLive(name, key, props, ctx)) {
                continue;
            }
            throw new AwsException("ValidationError", "Update of " + name + " on " + KEY + " "
                    + r.getLogicalId() + " is not allowed: a KMS key cannot change its " + name
                    + " after it is created.", 400);
        }
        String keyId = key.getKeyId();
        String region = ctx.region();
        // A property the template drops goes back to its create default; one it never declared keeps
        // the value set outside the stack (null: leave as is).
        Set<String> dropped = changes.dropped();
        String description = ctx.resolveOptional(props, "Description");
        if (description == null && dropped.contains("Description")) {
            description = "";
        }
        Boolean enabled = ctx.resolveOptionalBoolean(props, "Enabled");
        if (enabled == null && dropped.contains("Enabled")) {
            // A key waiting for its key material keeps its state.
            enabled = PENDING_IMPORT.equals(key.getKeyState()) ? key.isEnabled() : Boolean.TRUE;
        }
        Boolean rotation = ctx.resolveOptionalBoolean(props, "EnableKeyRotation");
        if (rotation == null && dropped.contains("EnableKeyRotation")) {
            rotation = Boolean.FALSE;
        }
        Integer rotationPeriod = rotationPeriod(props, ctx);
        if (rotationPeriod == null && dropped.contains("RotationPeriodInDays")) {
            rotationPeriod = KmsService.DEFAULT_ROTATION_PERIOD_DAYS;
        }
        Map<String, String> desiredTags = ReservedTags.stripReservedTags(
                parseCfnTags(props != null ? props.get("Tags") : null, ctx));
        // Only the keys the previous template or this one sets are the stack's to change or drop.
        Set<String> priorTagKeys = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Set<String> managedTagKeys = new TreeSet<>(priorTagKeys);
        managedTagKeys.addAll(desiredTags.keySet());
        // Resolved before the snapshot: a template that cannot be read changes nothing.
        String policy = keyPolicy(props, ctx);
        String pendingWindow = pendingWindow(props, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("keyId", keyId);
        snapshot.put("region", region);
        snapshot.put("description", key.getDescription());
        snapshot.put("policy", key.getPolicy());
        snapshot.put("enabled", key.isEnabled());
        snapshot.put("rotation", key.isKeyRotationEnabled());
        snapshot.put("rotationPeriod", kmsService.getKeyRotationStatus(keyId, region).rotationPeriodInDays());
        snapshot.put("pendingWindow", r.getAttributes().get(PENDING_WINDOW_ATTR));
        Ec2Tags.snapshotOwned(snapshot, priorTagKeys, desiredTags, key.getTags(), r.getAttributes().get(TAG_KEYS_ATTR));
        r.setPhysicalId(keyId);
        r.getAttributes().put("Arn", key.getArn());
        r.getAttributes().put("KeyId", keyId);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        String finalDescription = description;
        Boolean finalEnabled = enabled;
        Boolean finalRotation = rotation;
        Integer finalRotationPeriod = rotationPeriod;
        // A dropped KeyPolicy keeps the current policy: no AWS documentation says it resets to the default.
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(snapshot), () ->
                converge(key, finalDescription, policy, finalEnabled, finalRotation, finalRotationPeriod,
                        desiredTags, managedTagKeys, region));
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
        recordPendingWindow(r, pendingWindow);
    }

    /**
     * Drives {@code key} to the given state, calling only what differs: the one path both an update
     * and its rollback take. A null {@code description}, {@code policy}, {@code enabled},
     * {@code rotation} or {@code period} leaves that setting as it is, and a period
     * applies only while rotation is on; only {@code managedTagKeys}
     * absent from {@code tags} are removed, so a tag added outside the stack stays.
     */
    private void converge(KmsKey key, String description, String policy, Boolean wantEnabled, Boolean wantRotation,
                          Integer wantPeriod, Map<String, String> tags, Collection<String> managedTagKeys,
                          String region) {
        String keyId = key.getKeyId();
        // Read before the first call: the service may change the stored key object in place.
        boolean enabledNow = key.isEnabled();
        boolean rotationNow = key.isKeyRotationEnabled();
        Integer periodNow = kmsService.getKeyRotationStatus(keyId, region).rotationPeriodInDays();
        String descriptionNow = key.getDescription();
        String policyNow = key.getPolicy();
        boolean enabled = wantEnabled == null ? enabledNow : wantEnabled;
        boolean rotation = wantRotation == null ? rotationNow : wantRotation;
        if (description != null && !Objects.equals(description, descriptionNow)) {
            kmsService.updateKeyDescription(keyId, description, region);
        }
        if (policy != null && !policy.equals(policyNow)) {
            kmsService.putKeyPolicy(keyId, policy, region);
        }
        // Rotation changes need an enabled key: enable first, and disable only after rotation is set.
        if (enabled && !enabledNow) {
            kmsService.enableKey(keyId, region);
        }
        boolean periodDiffers = wantPeriod != null && !wantPeriod.equals(periodNow);
        if (rotation && (!rotationNow || periodDiffers)) {
            kmsService.enableKeyRotation(keyId, wantPeriod, region);
        } else if (!rotation && rotationNow) {
            kmsService.disableKeyRotation(keyId, region);
        }
        if (!enabled && enabledNow) {
            kmsService.disableKey(keyId, region);
        }
        CfnRollback.reconcileTags(managedTagKeys, tags, dropped -> kmsService.untagResource(keyId, dropped, region),
                added -> kmsService.tagResource(keyId, added, region));
    }

    /**
     * Whether the requested value of an immutable property is the one the key has. An absent value
     * names the property's default (KeySpec SYMMETRIC_DEFAULT, KeyUsage ENCRYPT_DECRYPT, MultiRegion
     * false, Origin AWS_KMS), so adding or dropping a default is not a change.
     */
    private static boolean sameAsLive(String name, KmsKey key, JsonNode props, ProvisionContext ctx) {
        return switch (name) {
            // A key stored before these fields existed holds null, which means the default.
            case "KeySpec" -> orDefault(key.getKeySpec() == null ? null : key.getKeySpec().name(),
                    "SYMMETRIC_DEFAULT").equalsIgnoreCase(
                    orDefault(ctx.resolveOptional(props, "KeySpec"), "SYMMETRIC_DEFAULT"));
            case "KeyUsage" -> orDefault(key.getKeyUsage() == null ? null : key.getKeyUsage().name(),
                    "ENCRYPT_DECRYPT").equalsIgnoreCase(
                    orDefault(ctx.resolveOptional(props, "KeyUsage"), "ENCRYPT_DECRYPT"));
            case "MultiRegion" -> Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "MultiRegion"))
                    == key.isMultiRegion();
            case "Origin" -> orDefault(ctx.resolveOptional(props, "Origin"), "AWS_KMS").equals(orDefault(key.getOrigin(), "AWS_KMS"));
            default -> false;
        };
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private void restore(JsonNode snapshot) {
        String keyId = JsonNodes.asText(snapshot.path("keyId"));
        String region = JsonNodes.asText(snapshot.path("region"));
        String description = CfnRollback.snapshotText(snapshot, "description");
        converge(kmsService.describeKey(keyId, region), description == null ? "" : description,
                CfnRollback.snapshotText(snapshot, "policy"), JsonNodes.asBoolean(snapshot.path("enabled"), false),
                JsonNodes.asBoolean(snapshot.path("rotation"), false), snapshotPeriod(snapshot),
                CfnRollback.snapshotTags(snapshot),
                Ec2Tags.touchedKeys(snapshot), region);
    }

    private static Integer snapshotPeriod(JsonNode snapshot) {
        JsonNode period = snapshot.path("rotationPeriod");
        return period.isNumber() ? period.intValue() : null;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        // A key the update created because the prior one was gone is scheduled for deletion instead.
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, "KeyId",
                (createdId, region) -> kmsService.scheduleKeyDeletion(createdId, MIN_DELETION_WINDOW_DAYS, region))) {
            resource.getAttributes().remove("Arn");
            return true;
        }
        // Spent only once the restore succeeded: one that throws leaves it for the next attempt.
        restore(snapshot);
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
        recordPendingWindow(resource, CfnRollback.snapshotText(snapshot, "pendingWindow"));
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::deleteDisplaced);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    private void deleteDisplaced(String resourceType, String physicalId, String region) {
        if (KEY.equals(resourceType)) {
            scheduleDeletion(physicalId, MIN_DELETION_WINDOW_DAYS, region);
        } else {
            delete(resourceType, physicalId, region);
        }
    }

    /**
     * Creates the alias, or points it at its new target where an update keeps its name, through the KMS operation
     * CloudFormation calls, whose request is checked as KMS checks it for an alias in a member that takes none: the
     * properties of the resource are that request's members.
     */
    private void provisionAlias(StackResource r, JsonNode props, ProvisionContext ctx) {
        String aliasName = ctx.resolveOptional(props, "AliasName");
        String targetKeyId = ctx.resolveOptional(props, "TargetKeyId");
        if (aliasName != null && targetKeyId != null) {
            boolean retarget = ctx.isUpdate() && aliasName.equals(ctx.priorPhysicalId());
            KmsService.refuseAliases(retarget ? "UpdateAlias" : "CreateAlias",
                    member -> ctx.resolveOptional(props, member));
            try {
                if (retarget) {
                    kmsService.updateAlias(aliasName, targetKeyId, ctx.region());
                } else {
                    kmsService.createAlias(aliasName, targetKeyId, ctx.region());
                }
            } catch (KmsService.ManagedKeyRefusal refusal) {
                throw refusal.of(CfnHandlerPermissions.call(ALIAS, retarget ? CfnHandlerPermissions.Handler.UPDATE
                        : CfnHandlerPermissions.Handler.CREATE));
            }
        }
        r.setPhysicalId(aliasName != null
                ? aliasName
                : "alias/cfn-" + UUID.randomUUID().toString().substring(0, 8));
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (KEY.equals(resource.getResourceType())) {
            String declared = resource.getAttributes().get(PENDING_WINDOW_ATTR);
            scheduleDeletion(resource.getPhysicalId(),
                    KmsService.pendingWindowInDays(declared == null ? null : Integer.valueOf(declared)), region);
        } else {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (KEY.equals(resourceType)) {
            scheduleDeletion(physicalId, KmsService.pendingWindowInDays(null), region);
        } else {
            try {
                kmsService.deleteAlias(physicalId, region);
            } catch (KmsService.ManagedKeyRefusal refusal) {
                throw refusal.of(CfnHandlerPermissions.call(ALIAS, CfnHandlerPermissions.Handler.DELETE));
            }
        }
    }

    /** ScheduleKeyDeletion only raises KMSInvalidStateException for a key already pending deletion. */
    private void scheduleDeletion(String keyId, int days, String region) {
        CfnDeletes.safeDelete("KMS key", keyId, () -> kmsService.scheduleKeyDeletion(keyId, days, region),
                "NotFoundException", "KMSInvalidStateException");
    }

    /**
     * Kept rather than delegating to {@link ProvisionContext#resolveTags}, which is not
     * equivalent: it skips a blank key this keeps and orders entries by insertion rather than hash.
     */
    private Map<String, String> parseCfnTags(JsonNode tagsNode, ProvisionContext ctx) {
        tagsNode = ctx.engine().resolveNode(tagsNode);
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull() || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = ctx.engine().resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            String value = JsonNodes.asText(resolved.path("Value"), "");
            if (key != null) {
                out.put(key, value);
            }
        }
        return out;
    }
}

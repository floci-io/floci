package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.ArchivingOptions;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.DashboardOptions;
import io.floci.aws.services.ses.model.DeliveryOptions;
import io.floci.aws.services.ses.model.GuardianOptions;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.SuppressionOptions;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.TrackingOptions;
import io.floci.aws.services.ses.model.VdmOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@ApplicationScoped
public class SesCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::SES::EmailIdentity";
    private static final String CONFIGURATION_SET_TYPE = "AWS::SES::ConfigurationSet";
    private static final String DEFAULT_KEY_LENGTH = "RSA_2048_BIT";
    private static final String MANAGED_TAGS_ATTR = "__FlociSesManagedTags";
    private static final String UPDATE_SNAPSHOT_ATTR = "__FlociSesUpdateSnapshot";
    /** The configuration set tag keys the stack owns; the suffix makes a replacement revert restore it. */
    private static final String CONFIGURATION_SET_TAG_KEYS_ATTR = "__FlociSesConfigurationSetTagKeys";
    private static final Set<String> CONFIGURATION_SET_PROPERTIES = Set.of("Name", "Tags", "TrackingOptions",
            "DeliveryOptions", "ReputationOptions", "SendingOptions", "SuppressionOptions", "VdmOptions",
            "ArchivingOptions");
    private static final Logger LOG = Logger.getLogger(SesCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            // Jackson 2 found the parameter-names module on the classpath.
            .enable(MapperFeature.DETECT_PARAMETER_NAMES)
            .build();
    private final SesService sesService;
    private final SesIdentityService identityService;
    private final SesConfigurationSetService configurationSets;

    @Inject
    public SesCfnProvisioner(SesService sesService, SesIdentityService identityService,
                             SesConfigurationSetService configurationSets) {
        this.sesService = sesService;
        this.identityService = identityService;
        this.configurationSets = configurationSets;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE, CONFIGURATION_SET_TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        switch (resource.getResourceType()) {
            case CONFIGURATION_SET_TYPE -> provisionConfigurationSet(resource, props, ctx);
            case TYPE -> provisionIdentity(resource, props, ctx);
            default -> throw invalid("Unsupported SES resource type " + resource.getResourceType() + ".");
        }
    }

    private void provisionIdentity(StackResource resource, JsonNode props, ProvisionContext ctx) {
        Properties desired = readProperties(props, ctx);
        boolean recoveredSnapshot = false;
        if (resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)) {
            // A previous rollback may have failed to persist the last successful identity. Restore
            // it before either an in-place update or replacement can overwrite its snapshot.
            rollbackUpdate(resource);
            recoveredSnapshot = true;
            ctx = ctx.withPriorPhysicalId(resource.getPhysicalId());
        }
        String identityName = desired.identity();
        boolean updating = ctx.reusesPriorEntity(identityName);
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        boolean created = false;
        try {
            Identity identity;
            if (updating) {
                identity = identityService.getIdentityVerificationAttributes(identityName, ctx.region());
                if (identity == null) {
                    throw new AwsException("NotFoundException", "Email identity " + identityName
                            + " does not exist.", 404);
                }
                snapshotUpdate(resource, identity, ctx);
            } else {
                identity = sesService.createEmailIdentity(identityName, desired.configurationSet(),
                        desired.tags(), ctx.region());
                created = true;
            }
            reconcile(resource, identity, desired, ctx);
            Identity current = identityService.getIdentityVerificationAttributes(identityName, ctx.region());
            if (current == null) {
                throw new AwsException("NotFoundException", "Email identity " + identityName + " does not exist.", 404);
            }
            resource.setPhysicalId(identityName);
            populateDkimAttributes(resource, current);
            resource.getAttributes().put(MANAGED_TAGS_ATTR, MAPPER.valueToTree(desired.tags()).toString());
            ReplacementCleanup.record(resource, ctx, attributesBefore);
            if (ctx.isUpdate() && !updating) {
                ObjectNode snapshot = MAPPER.createObjectNode();
                snapshot.put("managedTags", attributesBefore.get(MANAGED_TAGS_ATTR));
                resource.getAttributes().put(UPDATE_SNAPSHOT_ATTR, snapshot.toString());
            }
        } catch (RuntimeException failure) {
            if (!updating && created) {
                try {
                    sesService.deleteIdentity(identityName, ctx.region());
                    resource.setPhysicalId(ctx.priorPhysicalId());
                    resource.getAttributes().clear();
                    resource.getAttributes().putAll(attributesBefore);
                } catch (RuntimeException cleanupFailure) {
                    if (!ctx.isUpdate()) {
                        resource.setPhysicalId(identityName);
                        resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
                    }
                    ReplacementCleanup.recordOrphan(resource, identityName, TYPE, ctx.region());
                    failure.addSuppressed(cleanupFailure);
                }
            }
            if (recoveredSnapshot && !resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)) {
                // The prior recovery already restored the live identity. Keep the attempted
                // resource so the rollback walker does not put the stale snapshot back over it.
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            }
            throw failure;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (CONFIGURATION_SET_TYPE.equals(resourceType)) {
            CfnDeletes.safeDelete("SES configuration set", physicalId,
                    () -> sesService.deleteConfigurationSet(physicalId, region), "ConfigurationSetDoesNotExist");
        } else {
            sesService.deleteIdentity(physicalId, region);
        }
    }

    private void provisionConfigurationSet(StackResource resource, JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = props == null ? null : ctx.engine().resolveNodeOmittingNoValue(props);
        if (resolved != null && !resolved.isObject()) {
            throw invalid("Properties must be an object.");
        }
        ConfigurationSetProperties desired = readConfigurationSetProperties(resolved, ctx);
        String explicitName = desired.name();
        if (explicitName != null && explicitName.isBlank()) {
            throw invalid("Name must not be empty.");
        }
        boolean declaredReplacement = ctx.isUpdate()
                && ctx.changes(CONFIGURATION_SET_TYPE, props).requiresReplacement();
        String name = declaredReplacement && explicitName == null
                ? ctx.generatePhysicalName(resource.getLogicalId(), 64, false)
                : ctx.stablePhysicalName(explicitName, resource.getLogicalId(), 64, false);
        boolean replacing = ctx.isUpdate()
                && (declaredReplacement || !name.equals(ctx.priorPhysicalId()));
        if (replacing && name.equals(ctx.priorPhysicalId())) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        if (resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)) {
            // A previous rollback did not finish: put the last committed options back before
            // this update snapshots them again.
            restoreConfigurationSet(resource);
            resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
        }

        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        boolean priorStub = ctx.isUpdate()
                && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        boolean created = !ctx.reusesPriorEntity(name) || priorStub;
        if (created) {
            sesService.createConfigurationSet(desired.toConfigurationSet(name), ctx.region());
        } else {
            updateConfigurationSet(resource, name, desired, ctx.changes(CONFIGURATION_SET_TYPE, props).dropped(),
                    ctx);
        }
        resource.setPhysicalId(name);
        Ec2Tags.recordKeys(resource, CONFIGURATION_SET_TAG_KEYS_ATTR, desired.tags());
        ReplacementCleanup.record(resource, ctx, attributesBefore, replacing);
    }

    /**
     * An in-place update: each option the template declares is driven to its value, one the
     * previous template declared and this one drops goes back to what a set created without it
     * has, and one the stack never declared keeps the value set outside the stack. Only the tag
     * keys the stack owns, or now declares, are changed.
     *
     * <p>The writes are worked out first and the snapshot records only what they change: the prior
     * value of each option field written and of each tag key added, changed or removed. A rollback
     * then leaves every other option and tag as it finds it. The tag change is checked as SES's
     * {@code TagResource} checks it, against the resulting set, before anything is written, so a tag
     * that check refuses fails the update with nothing changed.
     */
    private void updateConfigurationSet(StackResource resource, String name, ConfigurationSetProperties desired,
                                        Set<String> dropped, ProvisionContext ctx) {
        String region = ctx.region();
        ConfigurationSet current = configurationSets.get(name, region);
        ObjectNode priorOptions = MAPPER.createObjectNode();
        List<Runnable> optionWrites = new ArrayList<>();

        if (applies("TrackingOptions", desired, dropped)
                && !sameTracking(current.getTrackingOptions(), desired.tracking())) {
            priorOptions.set("TrackingOptions", MAPPER.valueToTree(current.getTrackingOptions()));
            optionWrites.add(() -> sesService.setConfigurationSetTrackingOptions(name, desired.tracking(), region));
        }
        if (applies("DeliveryOptions", desired, dropped)
                && !sameDelivery(current.getDeliveryOptions(), desired.delivery())) {
            priorOptions.set("DeliveryOptions", MAPPER.valueToTree(current.getDeliveryOptions()));
            optionWrites.add(() -> sesService.setConfigurationSetDeliveryOptions(name, desired.delivery(), region));
        }
        if (applies("ReputationOptions", desired, dropped)) {
            boolean enabled = desired.reputationMetricsEnabled() == null || desired.reputationMetricsEnabled();
            if (enabled != current.isReputationMetricsEnabledEffective()) {
                priorOptions.set("ReputationMetricsEnabled", MAPPER.valueToTree(current.getReputationMetricsEnabled()));
                optionWrites.add(() -> configurationSets.setReputationMetricsEnabled(name, enabled, region));
            }
        }
        if (applies("SendingOptions", desired, dropped)) {
            boolean enabled = desired.sendingEnabled() == null || desired.sendingEnabled();
            if (enabled != current.isSendingEnabledEffective()) {
                priorOptions.set("SendingEnabled", MAPPER.valueToTree(current.getSendingEnabled()));
                optionWrites.add(() -> configurationSets.setSendingEnabled(name, enabled, region));
            }
        }
        if (applies("SuppressionOptions", desired, dropped)) {
            List<String> stored = current.getSuppressionOptions() == null
                    ? null : current.getSuppressionOptions().getSuppressedReasons();
            List<String> wanted = desired.suppressedReasons();
            if (wanted == null ? stored != null : !wanted.equals(stored)) {
                priorOptions.set("SuppressionOptions", MAPPER.valueToTree(current.getSuppressionOptions()));
                optionWrites.add(() -> {
                    if (wanted == null) {
                        // No suppression options: the set falls back to the account-level list.
                        ConfigurationSet cleared = configurationSets.get(name, region);
                        cleared.setSuppressionOptions(null);
                        configurationSets.save(cleared, region);
                    } else {
                        configurationSets.putSuppressionOptions(name, wanted, region);
                    }
                });
            }
        }
        if (applies("VdmOptions", desired, dropped) && !sameTree(current.getVdmOptions(), desired.vdm())) {
            priorOptions.set("VdmOptions", MAPPER.valueToTree(current.getVdmOptions()));
            optionWrites.add(() -> configurationSets.setVdmOptions(name, desired.vdm(), region));
        }
        if (applies("ArchivingOptions", desired, dropped)
                && !sameTree(current.getArchivingOptions(), desired.archiving())) {
            priorOptions.set("ArchivingOptions", MAPPER.valueToTree(current.getArchivingOptions()));
            optionWrites.add(() -> configurationSets.setArchivingOptions(name, desired.archiving(), region));
        }

        Map<String, String> currentTags = new LinkedHashMap<>();
        for (Tag tag : current.getTags()) {
            currentTags.put(tag.key(), tag.value());
        }
        ObjectNode priorTags = MAPPER.createObjectNode();
        List<Tag> changedTags = new ArrayList<>();
        desired.tags().forEach((key, value) -> {
            if (!value.equals(currentTags.get(key))) {
                changedTags.add(new Tag(key, value));
                priorTags.put(key, currentTags.get(key));
            }
        });
        List<String> staleTagKeys = new ArrayList<>();
        for (String key : Ec2Tags.ownedKeys(resource, CONFIGURATION_SET_TAG_KEYS_ATTR, ctx)) {
            if (!desired.tags().containsKey(key) && currentTags.containsKey(key)) {
                staleTagKeys.add(key);
                priorTags.put(key, currentTags.get(key));
            }
        }

        // Checked before anything is written, and against the final set: the untag runs first, so a
        // set at the 50-tag ceiling can swap a key without passing through 51 tags.
        sesService.checkTagChange(current.getTags(), staleTagKeys, changedTags);

        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", name);
        snapshot.put("region", region);
        snapshot.put("tagKeys", resource.getAttributes().get(CONFIGURATION_SET_TAG_KEYS_ATTR));
        snapshot.set("options", priorOptions);
        snapshot.set("tags", priorTags);
        resource.getAttributes().put(UPDATE_SNAPSHOT_ATTR, snapshot.toString());

        String arn = configurationSetArn(name, region, ctx.accountId());
        if (!staleTagKeys.isEmpty()) {
            sesService.untagResource(arn, region, staleTagKeys);
        }
        if (!changedTags.isEmpty()) {
            sesService.tagResource(arn, region, changedTags);
        }
        optionWrites.forEach(Runnable::run);
    }

    private String configurationSetArn(String name, String region, String accountId) {
        return AwsArnUtils.Arn.of("ses", region, accountId, "configuration-set/" + name).toString();
    }

    private boolean applies(String property, ConfigurationSetProperties desired, Set<String> dropped) {
        return desired.declared().contains(property) || dropped.contains(property);
    }

    private boolean sameTree(Object left, Object right) {
        if (left == null || right == null) {
            return left == right;
        }
        return MAPPER.valueToTree(left).equals(MAPPER.valueToTree(right));
    }

    /** MessageThreading is not a CloudFormation property, and the service keeps the stored one. */
    private boolean sameTracking(TrackingOptions stored, TrackingOptions wanted) {
        TrackingOptions left = stored == null ? new TrackingOptions() : stored;
        TrackingOptions right = wanted == null ? new TrackingOptions() : wanted;
        return same(left.getCustomRedirectDomain(), right.getCustomRedirectDomain())
                && same(left.getHttpsPolicy(), right.getHttpsPolicy());
    }

    /** SharedPoolDeliveryMode is not a CloudFormation property, and the service keeps the stored one. */
    private boolean sameDelivery(DeliveryOptions stored, DeliveryOptions wanted) {
        DeliveryOptions left = stored == null ? new DeliveryOptions() : stored;
        DeliveryOptions right = wanted == null ? new DeliveryOptions() : wanted;
        return same(left.getTlsPolicy(), right.getTlsPolicy())
                && same(left.getSendingPoolName(), right.getSendingPoolName())
                && Objects.equals(left.getMaxDeliverySeconds(), right.getMaxDeliverySeconds());
    }

    /**
     * Puts back what an in-place update changed, from its snapshot: each option field it wrote and
     * each tag key it added, changed or removed. Other options, other tags and event destinations
     * keep whatever value they have now, including one set outside the stack meanwhile.
     */
    private void restoreConfigurationSet(StackResource resource) {
        JsonNode snapshot = readSnapshot(resource);
        if (snapshot == null || !snapshot.has("options")) {
            return;
        }
        String name = JsonNodes.asText(snapshot.path("name"));
        String region = JsonNodes.asText(snapshot.path("region"));
        ConfigurationSet live = configurationSets.get(name, region);
        JsonNode options = snapshot.path("options");
        TrackingOptions priorTracking = null;
        try {
            if (options.has("TrackingOptions")) {
                priorTracking = MAPPER.treeToValue(options.get("TrackingOptions"), TrackingOptions.class);
            }
            if (options.has("DeliveryOptions")) {
                live.setDeliveryOptions(MAPPER.treeToValue(options.get("DeliveryOptions"), DeliveryOptions.class));
            }
            if (options.has("ReputationMetricsEnabled")) {
                live.setReputationMetricsEnabled(MAPPER.treeToValue(options.get("ReputationMetricsEnabled"),
                        Boolean.class));
            }
            if (options.has("SendingEnabled")) {
                live.setSendingEnabled(MAPPER.treeToValue(options.get("SendingEnabled"), Boolean.class));
            }
            if (options.has("SuppressionOptions")) {
                live.setSuppressionOptions(MAPPER.treeToValue(options.get("SuppressionOptions"),
                        SuppressionOptions.class));
            }
            if (options.has("VdmOptions")) {
                live.setVdmOptions(MAPPER.treeToValue(options.get("VdmOptions"), VdmOptions.class));
            }
            if (options.has("ArchivingOptions")) {
                live.setArchivingOptions(MAPPER.treeToValue(options.get("ArchivingOptions"),
                        ArchivingOptions.class));
            }
        } catch (Exception failure) {
            throw new IllegalStateException("Could not read SES configuration set update snapshot", failure);
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (Tag tag : live.getTags()) {
            tags.put(tag.key(), tag.value());
        }
        // Keys the update added go first, then removed and changed keys get their values back, so
        // the set never holds more tags than before the update, whichever step failed.
        snapshot.path("tags").properties().forEach(entry -> {
            if (entry.getValue().isNull()) {
                tags.remove(entry.getKey());
            }
        });
        snapshot.path("tags").properties().forEach(entry -> {
            if (!entry.getValue().isNull()) {
                tags.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
            }
        });
        live.setTags(toTagList(tags));
        configurationSets.save(live, region);
        if (options.has("TrackingOptions")) {
            configurationSets.replaceTrackingOptions(name, priorTracking, region);
        }
        JsonNode tagKeys = snapshot.path("tagKeys");
        if (tagKeys.isString()) {
            resource.getAttributes().put(CONFIGURATION_SET_TAG_KEYS_ATTR, tagKeys.stringValue(null));
        } else {
            resource.getAttributes().remove(CONFIGURATION_SET_TAG_KEYS_ATTR);
        }
    }

    private static List<Tag> toTagList(Map<String, String> tags) {
        List<Tag> list = new ArrayList<>();
        tags.forEach((key, value) -> list.add(new Tag(key, value)));
        return list;
    }

    /**
     * Reads the properties against the registry schema's shapes. The option values themselves
     * (enums, ranges, a verified redirect domain, an existing dedicated IP pool) are checked by
     * the SES service, as the CloudFormation handler leaves them to the API.
     */
    private ConfigurationSetProperties readConfigurationSetProperties(JsonNode resolved, ProvisionContext ctx) {
        if (resolved == null) {
            return new ConfigurationSetProperties(null, Set.of(), new LinkedHashMap<>(), null, null, null, null,
                    null, null, null);
        }
        validateKeys(resolved, CONFIGURATION_SET_PROPERTIES, "Properties");
        Set<String> declared = new HashSet<>();
        resolved.propertyNames().forEach(field -> {
            if (!resolved.get(field).isNull()) {
                declared.add(field);
            }
        });
        String name = optionalText(resolved, "Name");

        JsonNode trackingNode = child(resolved, "TrackingOptions", Set.of("CustomRedirectDomain", "HttpsPolicy"));
        TrackingOptions tracking = null;
        if (trackingNode != null) {
            tracking = new TrackingOptions();
            tracking.setCustomRedirectDomain(optionalText(trackingNode, "CustomRedirectDomain"));
            tracking.setHttpsPolicy(optionalText(trackingNode, "HttpsPolicy"));
            if (tracking.getCustomRedirectDomain() == null && tracking.getHttpsPolicy() == null) {
                tracking = null;
            }
        }

        JsonNode deliveryNode = child(resolved, "DeliveryOptions",
                Set.of("TlsPolicy", "SendingPoolName", "MaxDeliverySeconds"));
        DeliveryOptions delivery = null;
        if (deliveryNode != null) {
            delivery = new DeliveryOptions();
            delivery.setTlsPolicy(optionalText(deliveryNode, "TlsPolicy"));
            delivery.setSendingPoolName(optionalText(deliveryNode, "SendingPoolName"));
            delivery.setMaxDeliverySeconds(optionalWholeNumber(deliveryNode, "MaxDeliverySeconds"));
            if (delivery.getTlsPolicy() == null && delivery.getSendingPoolName() == null
                    && delivery.getMaxDeliverySeconds() == null) {
                delivery = null;
            }
        }

        JsonNode reputationNode = child(resolved, "ReputationOptions", Set.of("ReputationMetricsEnabled"));
        Boolean reputation = reputationNode == null
                ? null : ctx.resolveOptionalBoolean(reputationNode, "ReputationMetricsEnabled");
        JsonNode sendingNode = child(resolved, "SendingOptions", Set.of("SendingEnabled"));
        Boolean sending = sendingNode == null ? null : ctx.resolveOptionalBoolean(sendingNode, "SendingEnabled");

        JsonNode suppressionNode = child(resolved, "SuppressionOptions",
                Set.of("SuppressedReasons", "ValidationOptions"));
        List<String> suppressedReasons = null;
        if (suppressionNode != null) {
            suppressedReasons = optionalStringList(suppressionNode, "SuppressedReasons");
            if (suppressedReasons == null) {
                suppressedReasons = List.of();
            }
            JsonNode validation = suppressionNode.get("ValidationOptions");
            if (validation != null && !validation.isNull()) {
                if (!validation.isObject()) {
                    throw invalid("ValidationOptions must be an object.");
                }
                LOG.warnv("SES configuration set {0}: SuppressionOptions.ValidationOptions is not emulated "
                        + "and is ignored", name);
            }
        }

        JsonNode vdmNode = child(resolved, "VdmOptions", Set.of("DashboardOptions", "GuardianOptions"));
        VdmOptions vdm = null;
        if (vdmNode != null) {
            JsonNode dashboardNode = child(vdmNode, "DashboardOptions", Set.of("EngagementMetrics"));
            JsonNode guardianNode = child(vdmNode, "GuardianOptions", Set.of("OptimizedSharedDelivery"));
            if (dashboardNode != null) {
                DashboardOptions dashboard = new DashboardOptions();
                dashboard.setEngagementMetrics(requiredText(dashboardNode.get("EngagementMetrics"),
                        "DashboardOptions.EngagementMetrics"));
                vdm = new VdmOptions();
                vdm.setDashboardOptions(dashboard);
            }
            if (guardianNode != null) {
                GuardianOptions guardian = new GuardianOptions();
                guardian.setOptimizedSharedDelivery(requiredText(guardianNode.get("OptimizedSharedDelivery"),
                        "GuardianOptions.OptimizedSharedDelivery"));
                vdm = vdm == null ? new VdmOptions() : vdm;
                vdm.setGuardianOptions(guardian);
            }
        }

        JsonNode archivingNode = child(resolved, "ArchivingOptions", Set.of("ArchiveArn"));
        ArchivingOptions archiving = null;
        if (archivingNode != null && optionalText(archivingNode, "ArchiveArn") != null) {
            archiving = new ArchivingOptions();
            archiving.setArchiveArn(optionalText(archivingNode, "ArchiveArn"));
        }

        Map<String, String> tags = new LinkedHashMap<>();
        for (Tag tag : parseTags(resolved.get("Tags"))) {
            tags.put(tag.key(), tag.value());
        }
        if (tags.size() > 50) {
            throw invalid("Tags must have at most 50 items.");
        }
        return new ConfigurationSetProperties(name, declared, tags, tracking, delivery, reputation, sending,
                suppressedReasons, vdm, archiving);
    }

    /** A nested object of an already-resolved node, or null when absent or null. */
    private JsonNode child(JsonNode parent, String name, Set<String> allowed) {
        JsonNode node = parent.get(name);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw invalid(name + " must be an object.");
        }
        validateKeys(node, allowed, name);
        return node;
    }

    /** A schema number SES stores as a long: a JSON number or numeric string with no fraction. */
    private Long optionalWholeNumber(JsonNode object, String name) {
        JsonNode node = object.get(name);
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            BigDecimal value = node.isNumber() ? node.decimalValue() : node.isString()
                    ? new BigDecimal(node.stringValue(null).trim()) : null;
            if (value != null) {
                return value.longValueExact();
            }
        } catch (NumberFormatException | ArithmeticException expected) {
            // Not a whole number: reported as the same validation error below.
        }
        throw invalid(name + " must be a whole number.");
    }

    private List<String> optionalStringList(JsonNode object, String name) {
        JsonNode node = object.get(name);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw invalid(name + " must be an array.");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            values.add(text(item, name + " item"));
        }
        return values;
    }

    @Override
    public void delete(StackResource resource, String region) {
        UpdateCleanupResult cleanup = ReplacementCleanup.complete(resource, this::delete);
        if (cleanup.applicable() && !cleanup.complete()) {
            throw new AwsException("InternalFailure",
                    "Could not delete displaced SES resource " + cleanup.previousPhysicalId()
                            + ": " + cleanup.failureReason(), 500);
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
        resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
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
        if ("UPDATE_FAILED".equals(resource.getStatus())
                && resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)) {
            throw new AwsException("InternalFailure",
                    "SES identity rollback is still pending for " + resource.getPhysicalId(), 500);
        }
        UpdateCleanupResult cleanup = ReplacementCleanup.complete(resource, this::delete);
        if (!cleanup.applicable() && resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return cleanup;
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearDeleteCleanup(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        // Orphan cleanup is additive ownership, not a mutation of the prior identity. A completed
        // recovery also keeps the attempted resource when a replacement then fails, so the engine
        // must not restore the stale snapshot from the previous resource object.
        return resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)
                || resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
    }

    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return "UPDATE_FAILED".equals(resource.getStatus())
                && resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (CONFIGURATION_SET_TYPE.equals(resource.getResourceType())) {
            if (!ReplacementCleanup.rollback(resource, this::delete)) {
                restoreConfigurationSet(resource);
            }
            resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
            return true;
        }
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            restoreManagedTags(resource, readSnapshot(resource));
            resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
            return true;
        }
        JsonNode snapshot = readSnapshot(resource);
        if (snapshot == null) {
            return false;
        }
        if (!snapshot.has("identity")) {
            restoreManagedTags(resource, snapshot);
            resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
            return true;
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        try {
            Identity previous = MAPPER.treeToValue(snapshot.path("identity"), Identity.class);
            identityService.save(previous, region);
            populateDkimAttributes(resource, previous);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not restore SES identity update snapshot", failure);
        }
        restoreManagedTags(resource, snapshot);
        resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private void restoreManagedTags(StackResource resource, JsonNode snapshot) {
        JsonNode managedTags = snapshot == null ? null : snapshot.path("managedTags");
        if (managedTags != null && managedTags.isString()) {
            resource.getAttributes().put(MANAGED_TAGS_ATTR, managedTags.stringValue(null));
        } else {
            resource.getAttributes().remove(MANAGED_TAGS_ATTR);
        }
    }

    private void snapshotUpdate(StackResource resource, Identity identity, ProvisionContext ctx) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.set("identity", MAPPER.valueToTree(identity));
        snapshot.put("region", ctx.region());
        snapshot.put("managedTags", resource.getAttributes().get(MANAGED_TAGS_ATTR));
        resource.getAttributes().put(UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private JsonNode readSnapshot(StackResource resource) {
        String raw = resource.getAttributes().get(UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return null;
        }
        try {
            return MAPPER.readTree(raw);
        } catch (Exception failure) {
            throw new IllegalStateException("Invalid SES identity update snapshot", failure);
        }
    }

    private void reconcile(StackResource resource, Identity current, Properties desired, ProvisionContext ctx) {
        String identityName = desired.identity();
        String region = ctx.region();
        if (!same(current.getConfigurationSetName(), desired.configurationSet())) {
            sesService.setEmailIdentityConfigurationSet(identityName, desired.configurationSet(), region);
        }

        if ("Domain".equals(current.getIdentityType())) {
            String keyLength = desired.nextSigningKeyLength() == null
                    ? DEFAULT_KEY_LENGTH : desired.nextSigningKeyLength();
            if (!keyLength.equals(current.getDkimNextSigningKeyLength())) {
                identityService.putDkimSigningAttributes(identityName, "AWS_SES", null, keyLength, region);
            }
        }

        boolean signingEnabled = desired.signingEnabled() != null
                ? desired.signingEnabled() : "Domain".equals(current.getIdentityType());
        if (current.isDkimEnabled() != signingEnabled) {
            identityService.setDkimAttributes(identityName, signingEnabled, region);
        }

        String mailFromDomain = desired.mailFromDomain();
        String currentMailFromDomain = current.getMailFromDomain();
        String behavior = desired.behaviorOnMxFailure() == null
                ? "UseDefaultValue" : desired.behaviorOnMxFailure();
        if (!same(currentMailFromDomain, mailFromDomain)
                || (mailFromDomain != null && !behavior.equals(current.getBehaviorOnMxFailure()))) {
            identityService.setMailFromDomain(identityName,
                    mailFromDomain == null ? "" : mailFromDomain, behavior, region);
        }

        boolean forwarding = desired.emailForwardingEnabled() == null || desired.emailForwardingEnabled();
        if (current.isFeedbackForwardingEnabled() != forwarding) {
            identityService.setFeedbackForwardingEnabled(identityName, forwarding, region);
        }

        reconcileTags(resource, identityName, desired.tags(), ctx);
    }

    private void reconcileTags(StackResource resource, String identityName, List<Tag> desired, ProvisionContext ctx) {
        String arn = identityArn(identityName, ctx.region(), ctx.accountId());
        List<Tag> current = sesService.listResourceTags(arn, ctx.region());
        List<Tag> previouslyManaged = managedTags(resource, ctx.reusesPriorEntity(identityName), current);
        Map<String, String> desiredByKey = new HashMap<>();
        for (Tag tag : desired) {
            desiredByKey.put(tag.key(), tag.value());
        }
        List<String> staleKeys = new ArrayList<>();
        Map<String, String> currentByKey = new HashMap<>();
        for (Tag tag : current) {
            currentByKey.put(tag.key(), tag.value());
        }
        for (Tag tag : previouslyManaged) {
            if (!desiredByKey.containsKey(tag.key()) && currentByKey.containsKey(tag.key())) {
                staleKeys.add(tag.key());
            }
        }
        if (!staleKeys.isEmpty()) {
            sesService.untagResource(arn, ctx.region(), staleKeys);
        }
        List<Tag> changed = new ArrayList<>();
        for (Tag tag : desired) {
            if (!tag.value().equals(currentByKey.get(tag.key()))) {
                changed.add(tag);
            }
        }
        if (!changed.isEmpty()) {
            sesService.tagResource(arn, ctx.region(), changed);
        }
    }

    private List<Tag> managedTags(StackResource resource, boolean updating, List<Tag> current) {
        if (!updating) {
            return current;
        }
        String raw = resource.getAttributes().get(MANAGED_TAGS_ATTR);
        if (raw == null) {
            return List.of();
        }
        try {
            JsonNode stored = MAPPER.readTree(raw);
            List<Tag> tags = new ArrayList<>();
            for (JsonNode tag : stored) {
                tags.add(new Tag(JsonNodes.asText(tag.path("Key")), JsonNodes.asText(tag.path("Value"))));
            }
            return tags;
        } catch (Exception failure) {
            throw new IllegalStateException("Invalid SES identity managed tags", failure);
        }
    }

    private String identityArn(String identityName, String region, String accountId) {
        return AwsArnUtils.Arn.of("ses", region, accountId, "identity/" + identityName).toString();
    }

    private void populateDkimAttributes(StackResource resource, Identity identity) {
        List<String> tokens = identity != null && "Domain".equals(identity.getIdentityType())
                && "AWS_SES".equals(identity.getDkimSigningAttributesOrigin())
                && identity.getDkimTokens() != null ? identity.getDkimTokens() : List.of();
        String[] names = new String[3];
        String[] values = new String[3];
        for (int index = 0; index < 3; index++) {
            String token = index < tokens.size() ? tokens.get(index) : null;
            names[index] = token == null ? "" : token + "._domainkey." + identity.getIdentity();
            values[index] = token == null ? "" : token + "." + SesIdentityService.DKIM_SIGNING_HOSTED_ZONE;
        }
        resource.getAttributes().put("DkimDNSTokenName1", names[0]);
        resource.getAttributes().put("DkimDNSTokenName2", names[1]);
        resource.getAttributes().put("DkimDNSTokenName3", names[2]);
        resource.getAttributes().put("DkimDNSTokenValue1", values[0]);
        resource.getAttributes().put("DkimDNSTokenValue2", values[1]);
        resource.getAttributes().put("DkimDNSTokenValue3", values[2]);
    }

    private Properties readProperties(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.isObject()) {
            throw invalid("EmailIdentity is required.");
        }
        validateKeys(props, Set.of("EmailIdentity", "ConfigurationSetAttributes", "DkimSigningAttributes",
                "DkimAttributes", "MailFromAttributes", "FeedbackAttributes", "Tags"), "Properties");
        String identity = requiredText(ctx.engine().resolveNode(props.get("EmailIdentity")), "EmailIdentity");
        JsonNode config = object(props, "ConfigurationSetAttributes", Set.of("ConfigurationSetName"), ctx);
        String configurationSet = optionalText(config, "ConfigurationSetName");
        if (configurationSet != null && configurationSet.isEmpty()) {
            configurationSet = null;
        }

        JsonNode signing = object(props, "DkimSigningAttributes",
                Set.of("DomainSigningSelector", "DomainSigningPrivateKey", "NextSigningKeyLength"), ctx);
        if (optionalText(signing, "DomainSigningSelector") != null
                || optionalText(signing, "DomainSigningPrivateKey") != null) {
            throw invalid("BYODKIM is not supported by this CloudFormation resource.");
        }
        String keyLength = optionalText(signing, "NextSigningKeyLength");
        if (keyLength != null && !Set.of("RSA_1024_BIT", DEFAULT_KEY_LENGTH).contains(keyLength)) {
            throw invalid("NextSigningKeyLength must be RSA_1024_BIT or RSA_2048_BIT.");
        }
        if (identity.contains("@") && keyLength != null) {
            throw invalid("DkimSigningAttributes requires a domain identity.");
        }

        JsonNode dkim = object(props, "DkimAttributes", Set.of("SigningEnabled"), ctx);
        Boolean signingEnabled = optionalBoolean(dkim, "SigningEnabled");
        JsonNode mailFrom = object(props, "MailFromAttributes",
                Set.of("MailFromDomain", "BehaviorOnMxFailure"), ctx);
        String mailFromDomain = optionalText(mailFrom, "MailFromDomain");
        if (mailFromDomain != null && mailFromDomain.isEmpty()) {
            mailFromDomain = null;
        }
        String behavior = optionalText(mailFrom, "BehaviorOnMxFailure");
        if (behavior != null) {
            behavior = switch (behavior) {
                case "USE_DEFAULT_VALUE" -> "UseDefaultValue";
                case "REJECT_MESSAGE" -> "RejectMessage";
                default -> throw invalid("BehaviorOnMxFailure must be USE_DEFAULT_VALUE or REJECT_MESSAGE.");
            };
            if (mailFromDomain == null) {
                throw invalid("MailFromDomain is required when BehaviorOnMxFailure is set.");
            }
        }
        JsonNode feedback = object(props, "FeedbackAttributes", Set.of("EmailForwardingEnabled"), ctx);
        Boolean forwarding = optionalBoolean(feedback, "EmailForwardingEnabled");
        return new Properties(identity, configurationSet, keyLength, signingEnabled, mailFromDomain,
                behavior, forwarding, readTags(props, ctx));
    }

    private List<Tag> readTags(JsonNode props, ProvisionContext ctx) {
        if (!props.has("Tags")) {
            return List.of();
        }
        return parseTags(ctx.engine().resolveNodeOmittingNoValue(props.get("Tags")));
    }

    private List<Tag> parseTags(JsonNode tags) {
        if (tags == null || tags.isNull() || tags.isMissingNode()) {
            return List.of();
        }
        if (!tags.isArray()) {
            throw invalid("Tags must be an array.");
        }
        List<Tag> parsed = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (JsonNode tag : tags) {
            if (!tag.isObject()) {
                throw invalid("Each tag must be an object.");
            }
            validateKeys(tag, Set.of("Key", "Value"), "Tag");
            String key = requiredText(tag.get("Key"), "Tag.Key");
            String value = text(tag.get("Value"), "Tag.Value");
            if (!keys.add(key)) {
                throw invalid("Duplicate tag key: " + key);
            }
            parsed.add(new Tag(key, value));
        }
        return parsed;
    }

    private JsonNode object(JsonNode props, String name, Set<String> allowed, ProvisionContext ctx) {
        if (props == null || !props.has(name)) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNodeOmittingNoValue(props.get(name));
        if (resolved == null || resolved.isNull() || resolved.isMissingNode()) {
            return null;
        }
        if (!resolved.isObject()) {
            throw invalid(name + " must be an object.");
        }
        validateKeys(resolved, allowed, name);
        return resolved;
    }

    private void validateKeys(JsonNode object, Set<String> allowed, String name) {
        Iterator<String> fields = object.propertyNames().iterator();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!allowed.contains(field)) {
                throw invalid(name + " has unsupported property " + field + ".");
            }
        }
    }

    private String optionalText(JsonNode props, String name) {
        return props == null || !props.has(name) || props.get(name).isNull()
                ? null : text(props.get(name), name);
    }

    private String requiredText(JsonNode node, String name) {
        String value = text(node, name);
        if (value.isBlank()) {
            throw invalid(name + " must not be empty.");
        }
        return value;
    }

    private String text(JsonNode node, String name) {
        if (node == null || !node.isString()) {
            throw invalid(name + " must be a string.");
        }
        return node.stringValue(null);
    }

    private Boolean optionalBoolean(JsonNode props, String name) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode node = props.get(name);
        if (!node.isBoolean()) {
            throw invalid(name + " must be a boolean.");
        }
        return node.booleanValue(false);
    }

    private boolean same(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    private record Properties(String identity, String configurationSet, String nextSigningKeyLength,
                              Boolean signingEnabled, String mailFromDomain, String behaviorOnMxFailure,
                              Boolean emailForwardingEnabled, List<Tag> tags) {}

    /**
     * A configuration set as the template declares it. {@code declared} names the top-level
     * properties present, so an empty option object still counts as declared; a null option means
     * the set has none.
     */
    private record ConfigurationSetProperties(String name, Set<String> declared, Map<String, String> tags,
                                              TrackingOptions tracking, DeliveryOptions delivery,
                                              Boolean reputationMetricsEnabled, Boolean sendingEnabled,
                                              List<String> suppressedReasons, VdmOptions vdm,
                                              ArchivingOptions archiving) {

        ConfigurationSet toConfigurationSet(String physicalName) {
            ConfigurationSet set = new ConfigurationSet(physicalName);
            set.setTags(toTagList(tags));
            set.setTrackingOptions(tracking);
            set.setDeliveryOptions(delivery);
            set.setReputationMetricsEnabled(reputationMetricsEnabled);
            set.setSendingEnabled(sendingEnabled);
            if (suppressedReasons != null) {
                SuppressionOptions suppression = new SuppressionOptions();
                suppression.setSuppressedReasons(new ArrayList<>(suppressedReasons));
                set.setSuppressionOptions(suppression);
            }
            set.setVdmOptions(vdm);
            set.setArchivingOptions(archiving);
            return set;
        }
    }
}

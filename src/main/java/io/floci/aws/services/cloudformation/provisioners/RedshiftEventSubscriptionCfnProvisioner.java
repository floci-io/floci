package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.EventSubscription;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

@ApplicationScoped
public class RedshiftEventSubscriptionCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Redshift::EventSubscription";
    private static final int SUBSCRIPTION_NAME_MAX_LENGTH = 255;
    private static final String UPDATE_SNAPSHOT = CfnRollback.USES_ATTR_PREFIX + "RedshiftEventSubscriptionUpdate";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final RedshiftService redshift;

    @Inject
    public RedshiftEventSubscriptionCfnProvisioner(RedshiftService redshift) {
        this.redshift = redshift;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        String explicitName = ctx.resolveOptional(props, "SubscriptionName");
        if (explicitName == null || explicitName.isBlank()) {
            throw new AwsException("ValidationError", "SubscriptionName is required.", 400);
        }
        NamedChange change = ctx.changes(TYPE, props, explicitName, resource.getLogicalId(),
                SUBSCRIPTION_NAME_MAX_LENGTH, false, UnaryOperator.identity());
        String name = change.name();
        boolean inPlace = ctx.isUpdate() && !change.replaces();
        String topic = ctx.resolveOptional(props, "SnsTopicArn");
        String type = ctx.resolveOptional(props, "SourceType");
        List<String> ids = ctx.resolveStringList(props, "SourceIds");
        List<String> categories = ctx.resolveStringList(props, "EventCategories");
        String severity = ctx.resolveOptional(props, "Severity");
        String enabledValue = ctx.resolveOptional(props, "Enabled");
        Boolean enabled = enabledValue == null ? true : Boolean.valueOf(enabledValue);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Map<String, String> attributesBefore = Map.copyOf(resource.getAttributes());
        if (inPlace) {
            EventSubscription prior = redshift.describeEventSubscriptions(name, null, null, null, null).items().getFirst();
            resource.getAttributes().put(UPDATE_SNAPSHOT, snapshot(prior, attributesBefore).toString());
        }
        EventSubscription subscription = inPlace
                ? redshift.reconcileEventSubscription(name, topic, type, ids, categories, severity, enabled, tags)
                : redshift.createEventSubscription(name, topic, type, ids, categories, severity, enabled, tags);
        resource.setPhysicalId(subscription.getCustSubscriptionId());
        resource.getAttributes().put("CustomerAwsId", subscription.getCustomerAwsId());
        resource.getAttributes().put("CustSubscriptionId", subscription.getCustSubscriptionId());
        resource.getAttributes().put("Status", subscription.getStatus());
        resource.getAttributes().put("SubscriptionCreationTime", subscription.getSubscriptionCreationTime().toString());
        resource.getAttributes().put("SourceIdsList", array(subscription.getSourceIdsList()).toString());
        resource.getAttributes().put("EventCategoriesList", array(subscription.getEventCategoriesList()).toString());
        if (ctx.isUpdate()) {
            ReplacementCleanup.record(resource, ctx, attributesBefore, change.replaces());
        }
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(TYPE, Set.of("SourceIdsList", "EventCategoriesList"));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Redshift event subscription", physicalId,
                () -> redshift.deleteEventSubscription(physicalId), "SubscriptionNotFound");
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
        resource.getAttributes().remove(UPDATE_SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        String raw = resource.getAttributes().get(UPDATE_SNAPSHOT);
        if (raw == null) {
            return false;
        }
        try {
            JsonNode snapshot = MAPPER.readTree(raw);
            Map<String, String> tags = new LinkedHashMap<>();
            snapshot.path("tags").properties().iterator().forEachRemaining(entry -> tags.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
            redshift.restoreEventSubscription(resource.getPhysicalId(), JsonNodes.asText(snapshot.path("topic")),
                    JsonNodes.asText(snapshot.path("type"), null), readStrings(snapshot.path("ids")),
                    readStrings(snapshot.path("categories")), JsonNodes.asText(snapshot.path("severity"), null),
                    JsonNodes.asBoolean(snapshot.path("enabled"), false), tags, JsonNodes.asText(snapshot.path("status")));
            resource.getAttributes().clear();
            snapshot.path("attributes").properties().iterator().forEachRemaining(entry ->
                    resource.getAttributes().put(entry.getKey(), JsonNodes.asText(entry.getValue())));
            return true;
        } catch (JacksonException e) {
            throw new IllegalStateException("Invalid Redshift event subscription update snapshot", e);
        }
    }

    private static ObjectNode snapshot(EventSubscription subscription, Map<String, String> attributes) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("topic", subscription.getSnsTopicArn());
        snapshot.put("type", subscription.getSourceType());
        snapshot.put("severity", subscription.getSeverity());
        snapshot.put("enabled", subscription.isEnabled());
        snapshot.put("status", subscription.getStatus());
        snapshot.set("ids", array(subscription.getSourceIdsList()));
        snapshot.set("categories", array(subscription.getEventCategoriesList()));
        ObjectNode tags = snapshot.putObject("tags");
        subscription.getTags().forEach(tags::put);
        snapshot.set("attributes", MAPPER.valueToTree(attributes));
        return snapshot;
    }

    private static List<String> readStrings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(member -> values.add(JsonNodes.asText(member)));
        return values;
    }

    private static ArrayNode array(List<String> values) {
        ArrayNode array = MAPPER.createArrayNode();
        values.forEach(array::add);
        return array;
    }

}

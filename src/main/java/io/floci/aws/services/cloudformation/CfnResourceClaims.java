package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Prevents two logical resources in one stack from claiming the same primary identifier.
 * Keeps prior identities reserved for the duration of a stack update.
 */
final class CfnResourceClaims {
    private static final Logger LOG = Logger.getLogger(CfnResourceClaims.class);
    private static final Map<String, List<String>> IDENTIFIERS = CfnCreateOnlyProperties.load(
            "cloudformation/primary-identifiers.json", new TypeReference<>() {});
    private static final Set<String> EXEMPT_TYPES = Set.of(
            "AWS::Scheduler::Schedule", // Schedules live per group, but the identifier names only Name.
            "AWS::Batch::JobDefinition"); // Registering the same name creates a separate revision.
    /** What an omitted identifier member stands for, where that is one fixed entity and not a generated name. */
    private static final Map<String, Map<String, String>> OMITTED_MEANS = Map.of(
            "AWS::Events::EventBusPolicy", Map.of("EventBusName", "default"));
    /** Types that manage the entity of another type, under the same identifier. */
    private static final Map<String, String> SAME_ENTITY = Map.of(
            "AWS::DynamoDB::GlobalTable", "AWS::DynamoDB::Table");
    /** An identifier the template sets but that did not resolve: unlike an absent one, it may be any value. */
    private static final Identity UNRESOLVED = new Identity("", List.of());
    private final ConcurrentHashMap<Identity, Claim> claims = new ConcurrentHashMap<>();
    private final Map<String, Identity> previousIdentities = new HashMap<>();

    void seed(Map<String, StackResource> previous, JsonNode definitions, CloudFormationTemplateEngine engine) {
        if (engine == null) {
            LOG.warnv("Previous deployment is unavailable; its resource identities could not be resolved");
            previous.keySet().forEach(logicalId -> previousIdentities.put(logicalId, UNRESOLVED));
            return;
        }
        for (StackResource resource : previous.values()) {
            JsonNode definition = definitions.path(resource.getLogicalId());
            String type = JsonNodes.asText(definition.path("Type"));
            String physicalId = resource.getPhysicalId();
            if (physicalId != null && !physicalId.isBlank() && type.equals(resource.getResourceType())) {
                Identity identity = identity(type, resource.getLogicalId(), definition.path("Properties"), engine);
                if (identity != null) {
                    previousIdentities.put(resource.getLogicalId(), identity);
                    if (identity != UNRESOLVED) {
                        claims.putIfAbsent(identity, new Claim(resource.getLogicalId(), physicalId));
                    }
                }
            }
        }
    }

    String claim(Identity identity, String logicalId, String priorId, Map<String, StackResource> resources) {
        Identity previous = previousIdentities.get(logicalId);
        if (identity == null || identity == UNRESOLVED || identity.equals(previous)) {
            return null;
        }
        Claim holder = claims.putIfAbsent(identity, new Claim(logicalId, null));
        if (holder == null || holder.logicalId().equals(logicalId)) {
            return null;
        }
        String physicalId = holder.physicalId();
        if (physicalId == null) {
            physicalId = resources.get(holder.logicalId()).getPhysicalId();
        }
        // Whether an unresolved identifier changed is unknown: the resource may share the holder's entity since an
        // earlier deployment, which stays updatable. A different physical ID shows that it moves onto that entity now.
        if (previous == UNRESOLVED && (physicalId == null || physicalId.equals(priorId))) {
            return null;
        }
        return physicalId == null || physicalId.isBlank() ? String.join("|", identity.values()) : physicalId;
    }

    static Identity identity(String type, String logicalId, JsonNode template, CloudFormationTemplateEngine engine) {
        List<String> pointers = IDENTIFIERS.get(type);
        if (pointers == null || EXEMPT_TYPES.contains(type)) {
            return null;
        }
        List<String> values = new ArrayList<>();
        try {
            // An Fn::If can stand for the whole Properties block, so its members are read from the chosen branch.
            JsonNode props = engine.omitNoValue(template);
            for (String pointer : pointers) {
                String omitted = OMITTED_MEANS.getOrDefault(type, Map.of()).get(pointer);
                if (omitted != null && props.at("/" + pointer).isMissingNode()) {
                    values.add(omitted);
                    continue;
                }
                JsonNode value = engine.resolveKnownNode(props.at("/" + pointer));
                if (value == null) {
                    LOG.warnv("Primary identifier of {0} ({1}) could not be resolved at {2}; duplicates are not checked", logicalId, type, pointer);
                    return UNRESOLVED;
                }
                if (!(value.isString() || value.isNumber() || value.isBoolean()) || JsonNodes.asText(value).isBlank()) {
                    return null;
                }
                values.add(JsonNodes.asText(value));
            }
            return new Identity(SAME_ENTITY.getOrDefault(type, type), values);
        } catch (RuntimeException e) {
            // The previous template is read again here: a secret key deleted since then must not fail the update
            // that removes its resource, and in the current template provisioning reports the same failure.
            LOG.warnv(e, "Primary identifier of {0} ({1}) could not be resolved; duplicates are not checked", logicalId, type);
            return UNRESOLVED;
        }
    }

    record Identity(String type, List<String> values) {}

    private record Claim(String logicalId, String physicalId) {}
}

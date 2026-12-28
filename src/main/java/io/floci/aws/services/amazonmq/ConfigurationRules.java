package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.amazonmq.model.MqEngine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What the Amazon MQ developer guide says a configuration can hold, from the vendored
 * {@code aws/amazonmq-configurations.json}, which {@code tools/aws/fetch_amazonmq_configurations.py} copies.
 */
final class ConfigurationRules {

    private static final JsonNode RULES = VendoredResources.read("aws/amazonmq-configurations.json",
            "Amazon MQ configuration rules", input -> new ObjectMapper().readTree(input));
    private static final Map<MqEngine, List<String>> ENGINE_VERSIONS = engineVersions();
    private static final Map<String, Optional<Set<String>>> ELEMENTS = elements();
    private static final Set<String> SECTION_KEYS = Set.copyOf(JsonNodes.asTexts(RULES.get("sectionKeys")));

    private ConfigurationRules() {
    }

    /** The versions Amazon MQ offers the engine in, newest first. */
    static List<String> versionsOf(MqEngine engine) {
        return ENGINE_VERSIONS.get(engine);
    }

    static boolean permitsElement(String element) {
        return ELEMENTS.containsKey(element);
    }

    /** Whether a permitted element can carry the attribute: any, on an element the guide lists no attributes of. */
    static boolean permitsAttribute(String element, String attribute) {
        return ELEMENTS.get(element).map(attributes -> attributes.contains(attribute)).orElse(true);
    }

    /** Whether an instance type's section of a RabbitMQ configuration can set the key. */
    static boolean permitsInSection(String key) {
        return SECTION_KEYS.contains(key);
    }

    private static Map<MqEngine, List<String>> engineVersions() {
        Map<MqEngine, List<String>> versions = new EnumMap<>(MqEngine.class);
        for (MqEngine engine : MqEngine.values()) {
            versions.put(engine, List.copyOf(JsonNodes.asTexts(RULES.get("engineVersions").get(engine.name()))));
        }
        return versions;
    }

    private static Map<String, Optional<Set<String>>> elements() {
        Map<String, Optional<Set<String>>> elements = new HashMap<>();
        RULES.get("elements").properties().forEach(entry -> elements.put(entry.getKey(), entry.getValue().isNull()
                ? Optional.empty() : Optional.of(Set.copyOf(JsonNodes.asTexts(entry.getValue())))));
        return Map.copyOf(elements);
    }
}

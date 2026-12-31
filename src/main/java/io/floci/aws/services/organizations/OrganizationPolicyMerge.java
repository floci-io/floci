package io.floci.aws.services.organizations;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Merges the policies of a management policy type into an effective policy, by the inheritance operators the
 * Organizations user guide describes. Levels are added from the root down, each with its policies in the order they
 * were attached: a lower level changes what it inherits as far as the levels above allow, while of two policies of
 * one level that assign the same setting the one attached first counts.
 */
final class OrganizationPolicyMerge {

    private static final String ASSIGN = "@@assign";
    private static final String APPEND = "@@append";
    private static final String REMOVE = "@@remove";
    private static final String ALLOWED_FOR_CHILDREN = "@@operators_allowed_for_child_policies";
    private static final String ALL = "@@all";
    private static final Set<String> VALUE_OPERATORS = Set.of(ASSIGN, APPEND, REMOVE);
    /** The key of a tag policy whose members are policy keys, which AWS compares without regard to case. */
    private static final String TAGS = "tags";

    private final Setting root = new Setting();
    private int level;

    /** A place in the policy tree: a setting with a value, or a key with others below it. */
    private static final class Setting {
        private final Map<String, Setting> members = new LinkedHashMap<>();
        private Set<String> allowed = VALUE_OPERATORS;
        /** What the policies of the current level leave to the levels below it; it does not bind the level itself. */
        private Set<String> allowedBelow = VALUE_OPERATORS;
        private JsonNode value;
        private int assignedAt;
        private boolean emptyObject;
    }

    void addLevel(List<ObjectNode> policies) {
        level++;
        for (ObjectNode policy : policies) {
            merge(root, policy, false);
        }
        closeLevel(root);
    }

    ObjectNode effectivePolicy() {
        return render(root) instanceof ObjectNode policy ? policy : JsonNodeFactory.instance.objectNode();
    }

    private void merge(Setting setting, ObjectNode policy, boolean ignoreCase) {
        setting.emptyObject |= policy.isEmpty();
        if (policy.has(ALLOWED_FOR_CHILDREN)) {
            setting.allowedBelow = intersection(setting.allowedBelow, operators(policy.get(ALLOWED_FOR_CHILDREN)));
        }
        if (policy.has(ASSIGN)) {
            assign(setting, policy.get(ASSIGN));
        }
        if (policy.has(APPEND) && setting.allowed.contains(APPEND)) {
            append(setting, policy.get(APPEND));
        }
        if (policy.has(REMOVE) && setting.allowed.contains(REMOVE)) {
            remove(setting, policy.get(REMOVE));
        }
        policy.properties().stream().filter(member -> !member.getKey().startsWith("@@"))
                .forEach(member -> mergeMember(setting, member.getKey(), member.getValue(), ignoreCase));
    }

    private void mergeMember(Setting setting, String name, JsonNode content, boolean ignoreCase) {
        Setting member = member(setting, name, ignoreCase);
        if (member == null) {
            // A new key extends the list of keys, so it takes an operator that can add to it.
            if (!setting.allowed.contains(ASSIGN) && !setting.allowed.contains(APPEND)) {
                return;
            }
            member = new Setting();
            setting.members.put(name, member);
        }
        if (content instanceof ObjectNode object) {
            merge(member, object, setting == root && TAGS.equals(name));
        } else {
            assign(member, content);
        }
    }

    private static Setting member(Setting setting, String name, boolean ignoreCase) {
        Setting exact = setting.members.get(name);
        if (exact != null || !ignoreCase) {
            return exact;
        }
        return setting.members.entrySet().stream().filter(member -> member.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue).findFirst().orElse(null);
    }

    private void assign(Setting setting, JsonNode value) {
        if (setting.allowed.contains(ASSIGN) && setting.assignedAt != level) {
            setting.value = value.deepCopy();
            setting.assignedAt = level;
        }
    }

    private static void append(Setting setting, JsonNode values) {
        if (setting.value != null && !setting.value.isArray()) {
            return;
        }
        Set<JsonNode> merged = new LinkedHashSet<>();
        if (setting.value != null) {
            setting.value.forEach(merged::add);
        }
        elements(values).forEach(merged::add);
        setting.value = array(merged);
    }

    private static void remove(Setting setting, JsonNode values) {
        if (setting.value == null || !setting.value.isArray()) {
            return;
        }
        Set<JsonNode> kept = new LinkedHashSet<>();
        setting.value.forEach(kept::add);
        if (kept.removeAll(Set.copyOf(elements(values)))) {
            setting.value = kept.isEmpty() ? null : array(kept);
        }
    }

    private static List<JsonNode> elements(JsonNode values) {
        return values.isArray() ? values.valueStream().distinct().toList() : List.of(values);
    }

    private static ArrayNode array(Set<JsonNode> values) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        values.forEach(array::add);
        return array;
    }

    /** The operators a child control names; {@code @@none}, which is no operator, leaves none. */
    private static Set<String> operators(JsonNode control) {
        Set<String> operators = new HashSet<>();
        for (JsonNode operator : elements(control)) {
            String name = JsonNodes.asText(operator);
            if (ALL.equals(name)) {
                return VALUE_OPERATORS;
            }
            operators.add(name);
        }
        return intersection(VALUE_OPERATORS, operators);
    }

    private static Set<String> intersection(Set<String> one, Set<String> other) {
        Set<String> both = new HashSet<>(one);
        both.retainAll(other);
        return both;
    }

    private static void closeLevel(Setting setting) {
        setting.allowed = setting.allowedBelow;
        setting.members.values().forEach(OrganizationPolicyMerge::closeLevel);
    }

    /** The setting without its operators; null when nothing is left of it. */
    private static JsonNode render(Setting setting) {
        if (setting.value != null) {
            return setting.value;
        }
        ObjectNode object = JsonNodeFactory.instance.objectNode();
        setting.members.forEach((name, member) -> {
            JsonNode rendered = render(member);
            if (rendered != null) {
                object.set(name, rendered);
            }
        });
        return object.isEmpty() && !setting.emptyObject ? null : object;
    }
}

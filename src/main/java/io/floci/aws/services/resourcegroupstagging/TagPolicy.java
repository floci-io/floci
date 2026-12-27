package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.StarWildcard;
import io.floci.aws.services.resourcegroupstagging.model.RequiredTag;
import io.floci.aws.services.resourcegroupstagging.model.TagCompliance;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** An account's effective tag policy, read by the rules of the Organizations user guide. */
final class TagPolicy {

    /**
     * What the policy says of a tag.
     *
     * @param anyCapitalization whether the policy requires the tag and gives it no capitalization
     * @param values the values it accepts, null for any
     */
    private record Tag(String key, boolean anyCapitalization, List<String> values, Set<String> requiredFor) {
    }

    private final List<Tag> tags = new ArrayList<>();

    TagPolicy(JsonNode effectivePolicy) {
        for (Map.Entry<String, JsonNode> entry : effectivePolicy.path("tags").properties()) {
            JsonNode tag = entry.getValue();
            Set<String> requiredFor = new HashSet<>();
            for (JsonNode type : tag.path("report_required_tag_for")) {
                requiredFor.addAll(TagPolicyResourceTypes.requiredTagTypes(JsonNodes.asText(type)));
            }
            // A policy that sets no capitalization for a key means the lowercase one.
            String key = JsonNodes.asText(tag.path("tag_key"), null);
            tags.add(new Tag(key == null ? entry.getKey().toLowerCase(Locale.ROOT) : key,
                    key == null && tag.has("report_required_tag_for"),
                    tag.has("tag_value")
                            ? tag.get("tag_value").valueStream().map(JsonNodes::asText).toList() : null,
                    requiredFor));
        }
    }

    /** The keys required on each type of resource, in the order of the types' names. */
    List<RequiredTag> requiredTags() {
        Map<String, Set<String>> keysByType = new TreeMap<>();
        for (Tag tag : tags) {
            for (String type : tag.requiredFor()) {
                keysByType.computeIfAbsent(type, ignored -> new TreeSet<>()).add(tag.key());
            }
        }
        List<RequiredTag> required = new ArrayList<>();
        keysByType.forEach((type, keys) -> required.add(new RequiredTag(type,
                TagPolicyResourceTypes.cloudFormationTypes(type), List.copyOf(keys))));
        return required;
    }

    /** Whether the tags of a resource of {@code types} comply. A resource without tags always does. */
    TagCompliance check(Collection<String> types, Map<String, String> resourceTags) {
        List<String> noncompliantKeys = new ArrayList<>();
        List<String> noncompliantValues = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        if (resourceTags.isEmpty()) {
            return new TagCompliance(noncompliantKeys, noncompliantValues, missing);
        }
        for (Tag tag : tags) {
            boolean present = false;
            boolean noncompliant = false;
            for (Map.Entry<String, String> given : new TreeMap<>(resourceTags).entrySet()) {
                if (!given.getKey().equalsIgnoreCase(tag.key())) {
                    continue;
                }
                if (tag.anyCapitalization() || given.getKey().equals(tag.key())) {
                    present = true;
                } else {
                    noncompliantKeys.add(given.getKey());
                    noncompliant = true;
                }
                noncompliant |= tag.values() != null && tag.values().stream()
                        .noneMatch(value -> StarWildcard.matches(value, given.getValue()));
            }
            if (noncompliant) {
                noncompliantValues.add(tag.key());
            }
            if (!present && types.stream().anyMatch(tag.requiredFor()::contains)) {
                missing.add(tag.key());
            }
        }
        return new TagCompliance(noncompliantKeys, noncompliantValues, missing);
    }
}

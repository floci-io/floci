package io.floci.aws.services.cloudformation.provisioners;

import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * The writable properties of each supported resource type that Floci accepts and does not apply, read from
 * {@value #RESOURCE_NAME}. {@code CfnSchemaCoverageTest} keeps that file complete: every writable property in a
 * supported type's registry schema that its provisioner never hands to the service has a row there with the
 * reason, and a row is deleted once the property is applied. A property read only to weigh a template against
 * the rules of its type is named in {@code CfnSchemaCoverageTest}'s {@code CHECK_ONLY_READS} and keeps its row.
 *
 * <p>A row whose reason starts with "rejected" is left out. Such a property fails the resource with a
 * ValidationError of its own rather than being ignored, and keeps that error.
 */
final class CfnIgnoredProperties {

    static final String RESOURCE_NAME = "cloudformation/writable-property-gaps.tsv";

    private static final class Holder {
        static final Map<String, SortedSet<String>> BY_TYPE = load();
    }

    private CfnIgnoredProperties() {
    }

    /** The properties of {@code resourceType} that Floci accepts and does not apply, in name order. */
    static SortedSet<String> of(String resourceType) {
        return Holder.BY_TYPE.getOrDefault(resourceType, Collections.emptySortedSet());
    }

    /**
     * The properties {@code properties} gives a value that Floci accepts and does not apply for
     * {@code resourceType}, in name order. A stack hands its provisioner the properties with every
     * {@code AWS::NoValue} already left out, so a member that is present and not null was set.
     */
    static List<String> setIn(String resourceType, JsonNode properties) {
        SortedSet<String> ignored = of(resourceType);
        if (ignored.isEmpty() || properties == null || !properties.isObject()) {
            return List.of();
        }
        List<String> set = new ArrayList<>();
        for (String property : ignored) {
            JsonNode value = properties.get(property);
            if (value != null && !value.isNull() && !value.isMissingNode()) {
                set.add(property);
            }
        }
        return set;
    }

    private static Map<String, SortedSet<String>> load() {
        InputStream in = CfnIgnoredProperties.class.getClassLoader().getResourceAsStream(RESOURCE_NAME);
        if (in == null) {
            throw new IllegalStateException(RESOURCE_NAME + " is not on the classpath");
        }
        Map<String, SortedSet<String>> byType = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\t", 3);
                if (parts.length < 3) {
                    throw new IllegalStateException("Expected 'type<TAB>property<TAB>reason' in " + RESOURCE_NAME
                            + " but found: " + line);
                }
                if (parts[2].startsWith("rejected")) {
                    continue;
                }
                byType.computeIfAbsent(parts[0], type -> new TreeSet<>()).add(parts[1]);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + RESOURCE_NAME, e);
        }
        Map<String, SortedSet<String>> frozen = new HashMap<>();
        byType.forEach((type, properties) -> frozen.put(type, Collections.unmodifiableSortedSet(properties)));
        return Map.copyOf(frozen);
    }
}

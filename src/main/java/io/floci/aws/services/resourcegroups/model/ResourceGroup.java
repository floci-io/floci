package io.floci.aws.services.resourcegroups.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * A stored group. {@code resourceQuery} holds the {@code Type} and {@code Query} of a group defined by a resource
 * query, and is null for a service-configured group, which keeps its membership in {@code members}.
 */
@RegisterForReflection
public record ResourceGroup(String name, String arn, String description, Map<String, String> tags,
                            List<Map<String, Object>> configuration, List<String> members, String generation,
                            Map<String, String> resourceQuery) {
    public ResourceGroup withMembers(List<String> updated) {
        return new ResourceGroup(name, arn, description, tags, configuration, List.copyOf(updated), generation,
                resourceQuery);
    }
}

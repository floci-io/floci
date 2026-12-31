package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * An AWS resource or another service whose connection details the environments connected to it get as variables.
 *
 * @param resource  the {@code ResourceConfiguration}, null for a custom integration without one
 * @param variables by the key they have in the integration
 * @param createdAt in seconds since the epoch, as is {@code updatedAt}, which is null until it is changed
 */
@RegisterForReflection
public record Gen3Integration(String region, String name, String arn, String typeId, ObjectNode resource,
                              Map<String, Variable> variables, double createdAt, Double updatedAt,
                              Map<String, String> tags) {

    /**
     * @param value    null for one that has none, such as the model of an integration that pins none
     * @param override the key environments get it under, null for its own
     */
    @RegisterForReflection
    public record Variable(String value, String type, String override) {
    }

    public Gen3Integration with(ObjectNode changedResource, Map<String, Variable> changed, double now) {
        return new Gen3Integration(region, name, arn, typeId, changedResource, changed, createdAt, now, tags);
    }

    public Gen3Integration withTags(Map<String, String> changed) {
        return new Gen3Integration(region, name, arn, typeId, resource, variables, createdAt, updatedAt, changed);
    }
}

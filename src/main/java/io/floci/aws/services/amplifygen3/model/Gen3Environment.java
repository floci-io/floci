package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * An environment of an app.
 *
 * @param type      {@code PRODUCTION}, {@code PREVIEW} or {@code CUSTOM}
 * @param createdAt in seconds since the epoch, as is {@code updatedAt}
 * @param settings  the role and the configurations it has, as {@code GetEnvironment} answers them
 * @param variables the environment variables by key
 */
@RegisterForReflection
public record Gen3Environment(String name, String arn, String type, double createdAt, double updatedAt,
                              ObjectNode settings, Map<String, String> tags, Map<String, Variable> variables) {

    /** An environment variable; {@code comment} is null when it has none. */
    @RegisterForReflection
    public record Variable(String value, String type, String scope, String comment) {
    }

    public Gen3Environment withSettings(ObjectNode changed, double now) {
        return new Gen3Environment(name, arn, type, createdAt, now, changed, tags, variables);
    }

    public Gen3Environment withTags(Map<String, String> changed) {
        return new Gen3Environment(name, arn, type, createdAt, updatedAt, settings, changed, variables);
    }

    public Gen3Environment withVariables(Map<String, Variable> changed) {
        return new Gen3Environment(name, arn, type, createdAt, updatedAt, settings, tags, changed);
    }
}

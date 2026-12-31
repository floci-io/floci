package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.TreeMap;

/**
 * An app with its environments by name.
 *
 * @param createdAt in seconds since the epoch, as is {@code updatedAt}
 * @param settings  the {@code SourceConfig}, {@code Web} and {@code Backend} it has, as {@code GetApp} answers them
 */
@RegisterForReflection
public record Gen3App(String name, String arn, double createdAt, double updatedAt, ObjectNode settings,
                      Map<String, String> tags, Map<String, Gen3Environment> environments) {

    public Gen3App withSettings(ObjectNode changed, double now) {
        return new Gen3App(name, arn, createdAt, now, changed, tags, environments);
    }

    public Gen3App withTags(Map<String, String> changed) {
        return new Gen3App(name, arn, createdAt, updatedAt, settings, changed, environments);
    }

    public Gen3App withEnvironment(Gen3Environment environment) {
        Map<String, Gen3Environment> changed = new TreeMap<>(environments);
        changed.put(environment.name(), environment);
        return new Gen3App(name, arn, createdAt, updatedAt, settings, tags, changed);
    }

    public Gen3App withoutEnvironment(String environmentName) {
        Map<String, Gen3Environment> changed = new TreeMap<>(environments);
        changed.remove(environmentName);
        return new Gen3App(name, arn, createdAt, updatedAt, settings, tags, changed);
    }
}

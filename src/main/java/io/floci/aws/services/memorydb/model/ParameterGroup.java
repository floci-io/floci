package io.floci.aws.services.memorydb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/** A parameter group. {@code parameters} holds only the values a caller set: the others are the family's defaults. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record ParameterGroup(String name, String family, String description, String arn,
                             Map<String, String> parameters, Map<String, String> tags) {

    public ParameterGroup {
        parameters = parameters == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parameters);
        tags = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }

    public ParameterGroup withParameters(Map<String, String> changed) {
        return new ParameterGroup(name, family, description, arn, changed, tags);
    }

    public ParameterGroup withTags(Map<String, String> changed) {
        return new ParameterGroup(name, family, description, arn, parameters, changed);
    }
}

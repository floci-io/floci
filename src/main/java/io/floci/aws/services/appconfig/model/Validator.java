package io.floci.aws.services.appconfig.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** What a configuration profile checks a configuration with: a JSON Schema, or the ARN of a Lambda function. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record Validator(@JsonProperty("Type") String type, @JsonProperty("Content") String content) {

    public static final String JSON_SCHEMA = "JSON_SCHEMA";
    public static final String LAMBDA = "LAMBDA";
}

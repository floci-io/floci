package io.floci.aws.core.common;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

@RegisterForReflection
public record AwsErrorResponseWithItem(@JsonProperty("__type") String type, @JsonProperty("message") String message, 
    @JsonProperty("Item") JsonNode item) {
}
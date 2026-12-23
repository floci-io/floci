package io.floci.aws.services.mwaa.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

/** {@code InvokeRestApi}'s body. {@code queryParameters} and {@code body} are free-form JSON documents. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record InvokeRestApiRequest(
        @JsonProperty("Path") String path,
        @JsonProperty("Method") String method,
        @JsonProperty("QueryParameters") JsonNode queryParameters,
        @JsonProperty("Body") JsonNode body) {
}

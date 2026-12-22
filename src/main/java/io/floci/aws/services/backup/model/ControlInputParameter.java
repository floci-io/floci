package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** One name-value pair of a framework control, as sent. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ControlInputParameter(
        @JsonProperty("ParameterName") String parameterName,
        @JsonProperty("ParameterValue") String parameterValue) {
}

package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * A control of an AWS Backup Audit Manager framework. {@code controlInputParameters} is empty, never null, when none
 * were sent, and {@code controlScope} is null when no scope was sent: that is how DescribeFramework answers them.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.ALWAYS)
public record FrameworkControl(
        @JsonProperty("ControlInputParameters") List<ControlInputParameter> controlInputParameters,
        @JsonProperty("ControlName") String controlName,
        @JsonProperty("ControlScope") ControlScope controlScope) {
}

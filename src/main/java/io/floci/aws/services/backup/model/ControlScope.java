package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/** The scope of a framework control. AWS answers a member that was not sent as null, so each is kept as sent. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ControlScope(
        @JsonProperty("ComplianceResourceIds") List<String> complianceResourceIds,
        @JsonProperty("ComplianceResourceTypes") List<String> complianceResourceTypes,
        @JsonProperty("Tags") Map<String, String> tags) {
}

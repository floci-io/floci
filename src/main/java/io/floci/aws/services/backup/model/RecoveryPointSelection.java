package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** Which recovery points a restore testing plan draws from, in the member order AWS answers. */
@RegisterForReflection
public record RecoveryPointSelection(
        @JsonProperty("Algorithm") String algorithm,
        @JsonProperty("ExcludeVaults") List<String> excludeVaults,
        @JsonProperty("IncludeVaults") List<String> includeVaults,
        @JsonProperty("RecoveryPointTypes") List<String> recoveryPointTypes,
        @JsonProperty("SelectionWindowDays") Integer selectionWindowDays) {
}

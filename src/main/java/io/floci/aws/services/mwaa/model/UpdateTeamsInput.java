package io.floci.aws.services.mwaa.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/** What {@code UpdateEnvironment} changes about an environment's teams; the ones it does not name stay. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UpdateTeamsInput(
        @JsonProperty("AddOrUpdate") Map<String, TeamConfig> addOrUpdate,
        @JsonProperty("Remove") List<String> remove) {
}

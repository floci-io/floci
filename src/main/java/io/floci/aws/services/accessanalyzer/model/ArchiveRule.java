package io.floci.aws.services.accessanalyzer.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;

/**
 * An archive rule of an analyzer.
 *
 * @param createdWith   the filter the rule was created with, which a repeat of that request is told by
 * @param creationToken the client token of the request that created the rule, or null when it gave none
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ArchiveRule(String ruleName, JsonNode filter, Instant createdAt, Instant updatedAt,
                          JsonNode createdWith, String creationToken) {

    public ArchiveRule withFilter(JsonNode changed, Instant at) {
        return new ArchiveRule(ruleName, changed, createdAt, at, createdWith, creationToken);
    }
}

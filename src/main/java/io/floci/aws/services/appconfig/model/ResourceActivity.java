package io.floci.aws.services.appconfig.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * When an environment or a configuration profile was created and when a configuration was last read through it, as
 * ISO 8601 instants. Deletion protection reads both. {@code createdAt} is null for a resource stored before Floci
 * kept it, {@code lastReadAt} for one nothing read.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ResourceActivity(String createdAt, String lastReadAt) {
}

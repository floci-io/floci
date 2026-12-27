package io.floci.aws.services.s3vectors.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A metadata key an index is full-text searchable by.
 *
 * @param language the code of the language its text is analyzed in, null for the standard analyzer
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TextSearchConfiguration(String metadataKey, String language) {}

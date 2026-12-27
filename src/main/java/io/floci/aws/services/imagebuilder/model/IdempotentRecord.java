package io.floci.aws.services.imagebuilder.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Stored idempotency entry for a clientToken on create or update. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record IdempotentRecord(
        String operation,
        String requestDigest,
        String arn,
        String clientToken) {
}

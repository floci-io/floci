package io.floci.aws.services.imagebuilder.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** Stored idempotency entry for a clientToken on create or update. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record IdempotentRecord(
        String operation,
        String requestDigest,
        String arn,
        String clientToken,
        boolean deleted) {

    public IdempotentRecord markDeleted() {
        return new IdempotentRecord(operation, requestDigest, arn, clientToken, true);
    }
}

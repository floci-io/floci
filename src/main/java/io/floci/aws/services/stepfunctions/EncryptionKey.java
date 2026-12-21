package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.Optional;

/**
 * The customer managed key a state machine's or an activity's data is encrypted with, as its encryption configuration
 * names it, and the ARN of that state machine or activity, which Step Functions sends KMS as the encryption context.
 */
record EncryptionKey(String keyId, String resourceArn) {

    private static final String CUSTOMER_MANAGED = "CUSTOMER_MANAGED_KMS_KEY";

    /** The key {@code configuration} encrypts {@code resourceArn} with; empty under an AWS owned key. */
    static Optional<EncryptionKey> of(JsonNode configuration, String resourceArn) {
        return keyId(configuration).map(keyId -> new EncryptionKey(keyId, resourceArn));
    }

    /** The customer managed key {@code configuration} names; empty under an AWS owned key. */
    static Optional<String> keyId(JsonNode configuration) {
        if (configuration == null
                || !CUSTOMER_MANAGED.equals(JsonNodes.asText(configuration.path("type"), null))) {
            return Optional.empty();
        }
        return Optional.ofNullable(JsonNodes.asText(configuration.path("kmsKeyId"), null));
    }
}

package io.floci.aws.services.kms.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The last successful cryptographic operation a KMS key performed, and when, in epoch milliseconds, as GetKeyLastUsage
 * gives it. Kept apart from the key, one value for each key replaced by the next use, since every use writes one.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class KmsKeyLastUse {
    private String operation;
    private long date;

    public KmsKeyLastUse() {
    }

    public KmsKeyLastUse(String operation, long date) {
        this.operation = operation;
        this.date = date;
    }

    public String getOperation() { return operation; }
    public void setOperation(String operation) { this.operation = operation; }

    public long getDate() { return date; }
    public void setDate(long date) { this.date = date; }
}

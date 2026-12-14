package io.floci.aws.services.kms.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The last successful cryptographic operation a KMS key performed, and when, in epoch milliseconds, with the ID of the
 * KMS request that performed it and of its CloudTrail event, as GetKeyLastUsage gives them. Kept apart from the key,
 * one value for each key replaced by the next use, since every use writes one. A use stored before Floci recorded these
 * IDs has neither: both are null.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class KmsKeyLastUse {
    private String operation;
    private long date;
    private String kmsRequestId;
    private String cloudTrailEventId;

    public KmsKeyLastUse() {
    }

    public KmsKeyLastUse(String operation, long date, String kmsRequestId, String cloudTrailEventId) {
        this.operation = operation;
        this.date = date;
        this.kmsRequestId = kmsRequestId;
        this.cloudTrailEventId = cloudTrailEventId;
    }

    public String getOperation() { return operation; }
    public void setOperation(String operation) { this.operation = operation; }

    public long getDate() { return date; }
    public void setDate(long date) { this.date = date; }

    public String getKmsRequestId() { return kmsRequestId; }
    public void setKmsRequestId(String kmsRequestId) { this.kmsRequestId = kmsRequestId; }

    public String getCloudTrailEventId() { return cloudTrailEventId; }
    public void setCloudTrailEventId(String cloudTrailEventId) { this.cloudTrailEventId = cloudTrailEventId; }
}

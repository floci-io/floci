package io.floci.aws.services.ce;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * A cost allocation tag whose status was changed: a tag key of the account's resources is inactive, with no record,
 * until it is activated. {@code lastUsed} is the month a resource last carried the key, as known at the last change.
 */
@RegisterForReflection
record CostAllocationTag(String tagKey, String status, Instant lastUpdated, Instant lastUsed) {

    static final String ACTIVE = "Active";
    static final String INACTIVE = "Inactive";

    /** The tag as a key in use that was never activated has it. */
    static CostAllocationTag unchanged(String tagKey) {
        return new CostAllocationTag(tagKey, INACTIVE, null, null);
    }

    CostAllocationTag usedIn(Instant month) {
        return new CostAllocationTag(tagKey, status, lastUpdated, month);
    }

    CostAllocationTag changedTo(String changed, Instant when) {
        return new CostAllocationTag(tagKey, changed, when, lastUsed);
    }

    /** AWS defines the keys starting with {@code aws:}; every other one is the user's. */
    String type() {
        return tagKey.startsWith("aws:") ? "AWSGenerated" : "UserDefined";
    }
}

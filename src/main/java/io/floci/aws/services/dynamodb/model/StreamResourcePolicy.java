package io.floci.aws.services.dynamodb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The resource-based policy of one stream of a table. The policy is null when none is attached, and
 * the revision id outlives a delete so the next policy never reuses it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class StreamResourcePolicy {

    private String policy;
    private String revisionId;

    public StreamResourcePolicy() {
    }

    public StreamResourcePolicy(String policy, String revisionId) {
        this.policy = policy;
        this.revisionId = revisionId;
    }

    public String getPolicy() { return policy; }
    public void setPolicy(String policy) { this.policy = policy; }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }
}

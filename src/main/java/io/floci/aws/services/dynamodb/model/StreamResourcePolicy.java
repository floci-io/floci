package io.floci.aws.services.dynamodb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * The resource-based policy of one stream of a table. The policy is null when none is attached, and
 * the revision id outlives a delete so the next policy never reuses it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class StreamResourcePolicy {

    private String policy;
    private String revisionId;
    /**
     * The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
     * the policy is saved. Left out of a stored record when empty.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> principalIds;

    public StreamResourcePolicy() {
    }

    public StreamResourcePolicy(String policy, String revisionId) {
        this(policy, revisionId, null);
    }

    public StreamResourcePolicy(String policy, String revisionId, Map<String, String> principalIds) {
        this.policy = policy;
        this.revisionId = revisionId;
        this.principalIds = principalIds;
    }

    public String getPolicy() { return policy; }
    public void setPolicy(String policy) { this.policy = policy; }

    public Map<String, String> getPrincipalIds() { return principalIds; }
    public void setPrincipalIds(Map<String, String> principalIds) { this.principalIds = principalIds; }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }
}

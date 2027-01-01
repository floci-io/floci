package io.floci.aws.services.msk.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/** A cluster's policy as PutClusterPolicy kept it, and the version that put gave it. */
@RegisterForReflection
public class MskClusterPolicy {

    private String policy;
    private String currentVersion;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> policyPrincipalIds;

    public MskClusterPolicy() {
    }

    public MskClusterPolicy(String policy, String currentVersion) {
        this.policy = policy;
        this.currentVersion = currentVersion;
    }

    public Map<String, String> getPolicyPrincipalIds() {
        return policyPrincipalIds;
    }

    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public String getPolicy() {
        return policy;
    }

    public void setPolicy(String policy) {
        this.policy = policy;
    }

    public String getCurrentVersion() {
        return currentVersion;
    }

    public void setCurrentVersion(String currentVersion) {
        this.currentVersion = currentVersion;
    }
}

package io.floci.aws.services.msk.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** A cluster's policy as PutClusterPolicy kept it, and the version that put gave it. */
@RegisterForReflection
public class MskClusterPolicy {

    private String policy;
    private String currentVersion;

    public MskClusterPolicy() {
    }

    public MskClusterPolicy(String policy, String currentVersion) {
        this.policy = policy;
        this.currentVersion = currentVersion;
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

package io.floci.aws.services.iam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A single source-to-target key mapping on a trusted identity propagation {@link ContextProvider}.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ContextProviderKeyDefinition {

    private String sourceKey;
    private String targetKey;

    public ContextProviderKeyDefinition() {}

    public ContextProviderKeyDefinition(String sourceKey, String targetKey) {
        this.sourceKey = sourceKey;
        this.targetKey = targetKey;
    }

    public String getSourceKey() { return sourceKey; }
    public void setSourceKey(String sourceKey) { this.sourceKey = sourceKey; }

    public String getTargetKey() { return targetKey; }
    public void setTargetKey(String targetKey) { this.targetKey = targetKey; }
}

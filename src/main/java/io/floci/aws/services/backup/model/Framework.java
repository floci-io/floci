package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** An AWS Backup Audit Manager framework, as stored. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Framework {

    @JsonProperty("FrameworkName")
    private String frameworkName;

    @JsonProperty("FrameworkArn")
    private String frameworkArn;

    @JsonProperty("FrameworkDescription")
    private String frameworkDescription;

    @JsonProperty("FrameworkControls")
    private List<FrameworkControl> frameworkControls = new ArrayList<>();

    @JsonProperty("CreationTimeMillis")
    private long creationTimeMillis;

    @JsonProperty("IdempotencyToken")
    private String idempotencyToken;

    @JsonProperty("Tags")
    private Map<String, String> tags = new HashMap<>();

    public String getFrameworkName() {
        return frameworkName;
    }

    public void setFrameworkName(String frameworkName) {
        this.frameworkName = frameworkName;
    }

    public String getFrameworkArn() {
        return frameworkArn;
    }

    public void setFrameworkArn(String frameworkArn) {
        this.frameworkArn = frameworkArn;
    }

    public String getFrameworkDescription() {
        return frameworkDescription;
    }

    public void setFrameworkDescription(String frameworkDescription) {
        this.frameworkDescription = frameworkDescription;
    }

    public List<FrameworkControl> getFrameworkControls() {
        return frameworkControls;
    }

    public void setFrameworkControls(List<FrameworkControl> frameworkControls) {
        this.frameworkControls = frameworkControls;
    }

    public long getCreationTimeMillis() {
        return creationTimeMillis;
    }

    public void setCreationTimeMillis(long creationTimeMillis) {
        this.creationTimeMillis = creationTimeMillis;
    }

    public String getIdempotencyToken() {
        return idempotencyToken;
    }

    public void setIdempotencyToken(String idempotencyToken) {
        this.idempotencyToken = idempotencyToken;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }
}

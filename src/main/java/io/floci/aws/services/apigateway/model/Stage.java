package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.HashMap;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
@RegisterForReflection
public class Stage {

    private String stageName;
    private String deploymentId;
    private String description;
    // Storage only. The REST controller renders Stage fields explicitly.
    @JsonProperty("incarnation")
    private String incarnation;
    private Map<String, String> variables = new HashMap<>();
    private Map<String, MethodSetting> methodSettings = new HashMap<>();
    /** Stage-level cache switch; a method's own cachingEnabled only applies when this is on. */
    private boolean cacheClusterEnabled;
    private String cacheClusterSize;
    private String cacheClusterStatus = "NOT_AVAILABLE";
    private AccessLogSettings accessLogSettings;
    private boolean tracingEnabled;
    private Map<String, String> tags = new HashMap<>();

    @RegisterForReflection
    public record AccessLogSettings(String destinationArn, String format) {}

    public String incarnation() {
        return incarnation;
    }

    public void setIncarnation(String incarnation) {
        this.incarnation = incarnation;
    }

    /** A detached stage for updating scalar fields without mutating the stored value first. */
    public Stage copy() {
        Stage copy = new Stage();
        copy.incarnation = incarnation;
        copy.stageName = stageName;
        copy.deploymentId = deploymentId;
        copy.description = description;
        copy.variables = new HashMap<>(variables);
        copy.methodSettings = new HashMap<>(methodSettings);
        copy.cacheClusterEnabled = cacheClusterEnabled;
        copy.cacheClusterSize = cacheClusterSize;
        copy.cacheClusterStatus = cacheClusterStatus;
        copy.accessLogSettings = accessLogSettings;
        copy.tracingEnabled = tracingEnabled;
        copy.tags = new HashMap<>(tags);
        copy.createdDate = createdDate;
        copy.lastUpdatedDate = lastUpdatedDate;
        return copy;
    }

    public AccessLogSettings getAccessLogSettings() {
        return accessLogSettings;
    }

    public void setAccessLogSettings(AccessLogSettings accessLogSettings) {
        this.accessLogSettings = accessLogSettings;
    }

    public boolean isTracingEnabled() {
        return tracingEnabled;
    }

    public void setTracingEnabled(boolean tracingEnabled) {
        this.tracingEnabled = tracingEnabled;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? tags : new HashMap<>();
    }

    public boolean isCacheClusterEnabled() {
        return cacheClusterEnabled;
    }

    public void setCacheClusterEnabled(boolean cacheClusterEnabled) {
        this.cacheClusterEnabled = cacheClusterEnabled;
        this.cacheClusterStatus = cacheClusterEnabled ? "AVAILABLE" : "NOT_AVAILABLE";
    }

    public String getCacheClusterSize() {
        return cacheClusterSize;
    }

    public void setCacheClusterSize(String cacheClusterSize) {
        this.cacheClusterSize = cacheClusterSize;
    }

    public String getCacheClusterStatus() {
        return cacheClusterStatus;
    }

    public void setCacheClusterStatus(String cacheClusterStatus) {
        this.cacheClusterStatus = cacheClusterStatus;
    }
    private long createdDate;
    private long lastUpdatedDate;

    public String getStageName() {
        return stageName;
    }

    public void setStageName(String stageName) {
        this.stageName = stageName;
    }

    public String getDeploymentId() {
        return deploymentId;
    }

    public void setDeploymentId(String deploymentId) {
        this.deploymentId = deploymentId;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Map<String, String> getVariables() {
        return variables;
    }

    public void setVariables(Map<String, String> variables) {
        this.variables = variables != null ? variables : new HashMap<>();
    }

    public Map<String, MethodSetting> getMethodSettings() {
        return methodSettings;
    }

    public void setMethodSettings(Map<String, MethodSetting> methodSettings) {
        this.methodSettings = methodSettings != null ? methodSettings : new HashMap<>();
    }

    public long getCreatedDate() {
        return createdDate;
    }

    public void setCreatedDate(long createdDate) {
        this.createdDate = createdDate;
    }

    public long getLastUpdatedDate() {
        return lastUpdatedDate;
    }

    public void setLastUpdatedDate(long lastUpdatedDate) {
        this.lastUpdatedDate = lastUpdatedDate;
    }
}

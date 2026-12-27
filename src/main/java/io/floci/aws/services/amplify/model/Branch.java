package io.floci.aws.services.amplify.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A branch of an Amplify app, with the members of the API's {@code Branch}. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonIgnoreProperties(ignoreUnknown = true)
public class Branch {

    private String branchArn;
    private String branchName;
    private String description;
    private Map<String, String> tags = new HashMap<>();
    private String stage = "NONE";
    private String displayName;
    private boolean enableNotification;
    private double createTime;
    private double updateTime;
    private Map<String, String> environmentVariables;
    private boolean enableAutoBuild = true;
    private Boolean enableSkewProtection;
    private List<String> customDomains;
    private String framework;
    private String activeJobId;
    private String totalNumberOfJobs = "0";
    private int lastJobNumber;
    private boolean enableBasicAuth;
    private boolean enablePerformanceMode;
    private String basicAuthCredentials;
    private String buildSpec;
    private String ttl = "5";
    private boolean enablePullRequestPreview;
    private String pullRequestEnvironmentName;
    private String backendEnvironmentArn;
    private Backend backend = new Backend(null);
    private String computeRoleArn;

    public String getBranchArn() {
        return branchArn;
    }

    public void setBranchArn(String branchArn) {
        this.branchArn = branchArn;
    }

    public String getBranchName() {
        return branchName;
    }

    public void setBranchName(String branchName) {
        this.branchName = branchName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }

    public String getStage() {
        return stage;
    }

    public void setStage(String stage) {
        this.stage = stage;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public boolean isEnableNotification() {
        return enableNotification;
    }

    public void setEnableNotification(boolean enableNotification) {
        this.enableNotification = enableNotification;
    }

    public double getCreateTime() {
        return createTime;
    }

    public void setCreateTime(double createTime) {
        this.createTime = createTime;
    }

    public double getUpdateTime() {
        return updateTime;
    }

    public void setUpdateTime(double updateTime) {
        this.updateTime = updateTime;
    }

    public Map<String, String> getEnvironmentVariables() {
        return environmentVariables;
    }

    public void setEnvironmentVariables(Map<String, String> environmentVariables) {
        this.environmentVariables = environmentVariables;
    }

    public boolean isEnableAutoBuild() {
        return enableAutoBuild;
    }

    public void setEnableAutoBuild(boolean enableAutoBuild) {
        this.enableAutoBuild = enableAutoBuild;
    }

    public Boolean getEnableSkewProtection() {
        return enableSkewProtection;
    }

    public void setEnableSkewProtection(Boolean enableSkewProtection) {
        this.enableSkewProtection = enableSkewProtection;
    }

    public List<String> getCustomDomains() {
        return customDomains;
    }

    public void setCustomDomains(List<String> customDomains) {
        this.customDomains = customDomains;
    }

    public String getFramework() {
        return framework;
    }

    public void setFramework(String framework) {
        this.framework = framework;
    }

    public String getActiveJobId() {
        return activeJobId;
    }

    public void setActiveJobId(String activeJobId) {
        this.activeJobId = activeJobId;
    }

    public String getTotalNumberOfJobs() {
        return totalNumberOfJobs;
    }

    public void setTotalNumberOfJobs(String totalNumberOfJobs) {
        this.totalNumberOfJobs = totalNumberOfJobs;
    }

    /** The number of the branch's last job, deleted ones included. Kept here, not a member of the API's branch. */
    public int getLastJobNumber() {
        return lastJobNumber;
    }

    public void setLastJobNumber(int lastJobNumber) {
        this.lastJobNumber = lastJobNumber;
    }

    public boolean isEnableBasicAuth() {
        return enableBasicAuth;
    }

    public void setEnableBasicAuth(boolean enableBasicAuth) {
        this.enableBasicAuth = enableBasicAuth;
    }

    public boolean isEnablePerformanceMode() {
        return enablePerformanceMode;
    }

    public void setEnablePerformanceMode(boolean enablePerformanceMode) {
        this.enablePerformanceMode = enablePerformanceMode;
    }

    public String getBasicAuthCredentials() {
        return basicAuthCredentials;
    }

    public void setBasicAuthCredentials(String basicAuthCredentials) {
        this.basicAuthCredentials = basicAuthCredentials;
    }

    public String getBuildSpec() {
        return buildSpec;
    }

    public void setBuildSpec(String buildSpec) {
        this.buildSpec = buildSpec;
    }

    public String getTtl() {
        return ttl;
    }

    public void setTtl(String ttl) {
        this.ttl = ttl;
    }

    public boolean isEnablePullRequestPreview() {
        return enablePullRequestPreview;
    }

    public void setEnablePullRequestPreview(boolean enablePullRequestPreview) {
        this.enablePullRequestPreview = enablePullRequestPreview;
    }

    public String getPullRequestEnvironmentName() {
        return pullRequestEnvironmentName;
    }

    public void setPullRequestEnvironmentName(String pullRequestEnvironmentName) {
        this.pullRequestEnvironmentName = pullRequestEnvironmentName;
    }

    public String getBackendEnvironmentArn() {
        return backendEnvironmentArn;
    }

    public void setBackendEnvironmentArn(String backendEnvironmentArn) {
        this.backendEnvironmentArn = backendEnvironmentArn;
    }

    public Backend getBackend() {
        return backend;
    }

    public void setBackend(Backend backend) {
        this.backend = backend;
    }

    public String getComputeRoleArn() {
        return computeRoleArn;
    }

    public void setComputeRoleArn(String computeRoleArn) {
        this.computeRoleArn = computeRoleArn;
    }
}

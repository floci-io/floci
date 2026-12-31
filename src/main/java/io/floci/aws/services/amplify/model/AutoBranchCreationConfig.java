package io.floci.aws.services.amplify.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/** What a branch an app creates automatically starts with. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonIgnoreProperties(ignoreUnknown = true)
public class AutoBranchCreationConfig {

    private String stage = "NONE";
    private String framework;
    private boolean enableAutoBuild;
    private Map<String, String> environmentVariables;
    private String basicAuthCredentials;
    private boolean enableBasicAuth;
    private boolean enablePerformanceMode;
    private String buildSpec;
    private boolean enablePullRequestPreview;
    private String pullRequestEnvironmentName;

    public String getStage() {
        return stage;
    }

    public void setStage(String stage) {
        this.stage = stage;
    }

    public String getFramework() {
        return framework;
    }

    public void setFramework(String framework) {
        this.framework = framework;
    }

    public boolean isEnableAutoBuild() {
        return enableAutoBuild;
    }

    public void setEnableAutoBuild(boolean enableAutoBuild) {
        this.enableAutoBuild = enableAutoBuild;
    }

    public Map<String, String> getEnvironmentVariables() {
        return environmentVariables;
    }

    public void setEnvironmentVariables(Map<String, String> environmentVariables) {
        this.environmentVariables = environmentVariables;
    }

    public String getBasicAuthCredentials() {
        return basicAuthCredentials;
    }

    public void setBasicAuthCredentials(String basicAuthCredentials) {
        this.basicAuthCredentials = basicAuthCredentials;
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

    public String getBuildSpec() {
        return buildSpec;
    }

    public void setBuildSpec(String buildSpec) {
        this.buildSpec = buildSpec;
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
}

package io.floci.aws.services.amplify.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** An Amplify app, with the members of the API's {@code App}. A repository token is never kept, as AWS keeps none. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonIgnoreProperties(ignoreUnknown = true)
public class App {

    private String appId;
    private String appArn;
    private String name;
    private Map<String, String> tags = new HashMap<>();
    private String description;
    private String repository;
    private String platform = "WEB";
    private double createTime;
    private double updateTime;
    private String computeRoleArn;
    private String iamServiceRoleArn;
    private Map<String, String> environmentVariables;
    private String defaultDomain;
    private boolean enableBranchAutoBuild;
    private boolean enableBranchAutoDeletion;
    private boolean enableBasicAuth;
    private String basicAuthCredentials;
    private List<CustomRule> customRules = new ArrayList<>();
    private String buildSpec;
    private String customHeaders = "";
    private boolean enableAutoBranchCreation;
    private List<String> autoBranchCreationPatterns;
    private AutoBranchCreationConfig autoBranchCreationConfig;
    private String repositoryCloneMethod;
    private CacheConfig cacheConfig = new CacheConfig("AMPLIFY_MANAGED_NO_COOKIES");
    private JobConfig jobConfig = new JobConfig("STANDARD_8GB");

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public String getAppArn() {
        return appArn;
    }

    public void setAppArn(String appArn) {
        this.appArn = appArn;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getRepository() {
        return repository;
    }

    public void setRepository(String repository) {
        this.repository = repository;
    }

    public String getPlatform() {
        return platform;
    }

    public void setPlatform(String platform) {
        this.platform = platform;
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

    public String getComputeRoleArn() {
        return computeRoleArn;
    }

    public void setComputeRoleArn(String computeRoleArn) {
        this.computeRoleArn = computeRoleArn;
    }

    public String getIamServiceRoleArn() {
        return iamServiceRoleArn;
    }

    public void setIamServiceRoleArn(String iamServiceRoleArn) {
        this.iamServiceRoleArn = iamServiceRoleArn;
    }

    public Map<String, String> getEnvironmentVariables() {
        return environmentVariables;
    }

    public void setEnvironmentVariables(Map<String, String> environmentVariables) {
        this.environmentVariables = environmentVariables;
    }

    public String getDefaultDomain() {
        return defaultDomain;
    }

    public void setDefaultDomain(String defaultDomain) {
        this.defaultDomain = defaultDomain;
    }

    public boolean isEnableBranchAutoBuild() {
        return enableBranchAutoBuild;
    }

    public void setEnableBranchAutoBuild(boolean enableBranchAutoBuild) {
        this.enableBranchAutoBuild = enableBranchAutoBuild;
    }

    public boolean isEnableBranchAutoDeletion() {
        return enableBranchAutoDeletion;
    }

    public void setEnableBranchAutoDeletion(boolean enableBranchAutoDeletion) {
        this.enableBranchAutoDeletion = enableBranchAutoDeletion;
    }

    public boolean isEnableBasicAuth() {
        return enableBasicAuth;
    }

    public void setEnableBasicAuth(boolean enableBasicAuth) {
        this.enableBasicAuth = enableBasicAuth;
    }

    public String getBasicAuthCredentials() {
        return basicAuthCredentials;
    }

    public void setBasicAuthCredentials(String basicAuthCredentials) {
        this.basicAuthCredentials = basicAuthCredentials;
    }

    public List<CustomRule> getCustomRules() {
        return customRules;
    }

    public void setCustomRules(List<CustomRule> customRules) {
        this.customRules = customRules;
    }

    public String getBuildSpec() {
        return buildSpec;
    }

    public void setBuildSpec(String buildSpec) {
        this.buildSpec = buildSpec;
    }

    public String getCustomHeaders() {
        return customHeaders;
    }

    public void setCustomHeaders(String customHeaders) {
        this.customHeaders = customHeaders;
    }

    public boolean isEnableAutoBranchCreation() {
        return enableAutoBranchCreation;
    }

    public void setEnableAutoBranchCreation(boolean enableAutoBranchCreation) {
        this.enableAutoBranchCreation = enableAutoBranchCreation;
    }

    public List<String> getAutoBranchCreationPatterns() {
        return autoBranchCreationPatterns;
    }

    public void setAutoBranchCreationPatterns(List<String> autoBranchCreationPatterns) {
        this.autoBranchCreationPatterns = autoBranchCreationPatterns;
    }

    public AutoBranchCreationConfig getAutoBranchCreationConfig() {
        return autoBranchCreationConfig;
    }

    public void setAutoBranchCreationConfig(AutoBranchCreationConfig autoBranchCreationConfig) {
        this.autoBranchCreationConfig = autoBranchCreationConfig;
    }

    public String getRepositoryCloneMethod() {
        return repositoryCloneMethod;
    }

    public void setRepositoryCloneMethod(String repositoryCloneMethod) {
        this.repositoryCloneMethod = repositoryCloneMethod;
    }

    public CacheConfig getCacheConfig() {
        return cacheConfig;
    }

    public void setCacheConfig(CacheConfig cacheConfig) {
        this.cacheConfig = cacheConfig;
    }

    public JobConfig getJobConfig() {
        return jobConfig;
    }

    public void setJobConfig(JobConfig jobConfig) {
        this.jobConfig = jobConfig;
    }
}

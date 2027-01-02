package io.floci.aws.services.bedrock.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Map;

/**
 * A batch inference job, as {@code GetModelInvocationJob} answers it, with its tags. A stored instance is never
 * changed: a change is made on a {@link #copy()} that replaces it.
 */
@RegisterForReflection
public class ModelInvocationJob {

    private String jobArn;
    private String jobName;
    private String modelId;
    private String modelInvocationType;
    private String clientRequestToken;
    private String roleArn;
    private String status;
    private String message;
    private Instant submitTime;
    private Instant lastModifiedTime;
    private Instant endTime;
    private Instant jobExpirationTime;
    private Integer timeoutDurationInHours;
    private JsonNode inputDataConfig;
    private JsonNode outputDataConfig;
    private JsonNode vpcConfig;
    private long totalRecordCount;
    private long processedRecordCount;
    private long successRecordCount;
    private long errorRecordCount;
    private Map<String, String> tags;

    public ModelInvocationJob copy() {
        ModelInvocationJob copy = new ModelInvocationJob();
        copy.jobArn = jobArn;
        copy.jobName = jobName;
        copy.modelId = modelId;
        copy.modelInvocationType = modelInvocationType;
        copy.clientRequestToken = clientRequestToken;
        copy.roleArn = roleArn;
        copy.status = status;
        copy.message = message;
        copy.submitTime = submitTime;
        copy.lastModifiedTime = lastModifiedTime;
        copy.endTime = endTime;
        copy.jobExpirationTime = jobExpirationTime;
        copy.timeoutDurationInHours = timeoutDurationInHours;
        copy.inputDataConfig = inputDataConfig;
        copy.outputDataConfig = outputDataConfig;
        copy.vpcConfig = vpcConfig;
        copy.totalRecordCount = totalRecordCount;
        copy.processedRecordCount = processedRecordCount;
        copy.successRecordCount = successRecordCount;
        copy.errorRecordCount = errorRecordCount;
        copy.tags = tags;
        return copy;
    }

    public String getJobArn() {
        return jobArn;
    }

    public void setJobArn(String jobArn) {
        this.jobArn = jobArn;
    }

    public String getJobName() {
        return jobName;
    }

    public void setJobName(String jobName) {
        this.jobName = jobName;
    }

    public String getModelId() {
        return modelId;
    }

    public void setModelId(String modelId) {
        this.modelId = modelId;
    }

    public String getModelInvocationType() {
        return modelInvocationType;
    }

    public void setModelInvocationType(String modelInvocationType) {
        this.modelInvocationType = modelInvocationType;
    }

    public String getClientRequestToken() {
        return clientRequestToken;
    }

    public void setClientRequestToken(String clientRequestToken) {
        this.clientRequestToken = clientRequestToken;
    }

    public String getRoleArn() {
        return roleArn;
    }

    public void setRoleArn(String roleArn) {
        this.roleArn = roleArn;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public Instant getSubmitTime() {
        return submitTime;
    }

    public void setSubmitTime(Instant submitTime) {
        this.submitTime = submitTime;
    }

    public Instant getLastModifiedTime() {
        return lastModifiedTime;
    }

    public void setLastModifiedTime(Instant lastModifiedTime) {
        this.lastModifiedTime = lastModifiedTime;
    }

    public Instant getEndTime() {
        return endTime;
    }

    public void setEndTime(Instant endTime) {
        this.endTime = endTime;
    }

    public Instant getJobExpirationTime() {
        return jobExpirationTime;
    }

    public void setJobExpirationTime(Instant jobExpirationTime) {
        this.jobExpirationTime = jobExpirationTime;
    }

    public Integer getTimeoutDurationInHours() {
        return timeoutDurationInHours;
    }

    public void setTimeoutDurationInHours(Integer timeoutDurationInHours) {
        this.timeoutDurationInHours = timeoutDurationInHours;
    }

    public JsonNode getInputDataConfig() {
        return inputDataConfig;
    }

    public void setInputDataConfig(JsonNode inputDataConfig) {
        this.inputDataConfig = inputDataConfig;
    }

    public JsonNode getOutputDataConfig() {
        return outputDataConfig;
    }

    public void setOutputDataConfig(JsonNode outputDataConfig) {
        this.outputDataConfig = outputDataConfig;
    }

    public JsonNode getVpcConfig() {
        return vpcConfig;
    }

    public void setVpcConfig(JsonNode vpcConfig) {
        this.vpcConfig = vpcConfig;
    }

    public long getTotalRecordCount() {
        return totalRecordCount;
    }

    public void setTotalRecordCount(long totalRecordCount) {
        this.totalRecordCount = totalRecordCount;
    }

    public long getProcessedRecordCount() {
        return processedRecordCount;
    }

    public void setProcessedRecordCount(long processedRecordCount) {
        this.processedRecordCount = processedRecordCount;
    }

    public long getSuccessRecordCount() {
        return successRecordCount;
    }

    public void setSuccessRecordCount(long successRecordCount) {
        this.successRecordCount = successRecordCount;
    }

    public long getErrorRecordCount() {
        return errorRecordCount;
    }

    public void setErrorRecordCount(long errorRecordCount) {
        this.errorRecordCount = errorRecordCount;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }
}

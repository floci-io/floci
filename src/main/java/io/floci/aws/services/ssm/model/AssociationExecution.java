package io.floci.aws.services.ssm.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AssociationExecution {

    @JsonProperty("AssociationId")
    private String associationId;

    @JsonProperty("AssociationVersion")
    private String associationVersion;

    @JsonProperty("ExecutionId")
    private String executionId;

    @JsonProperty("Status")
    private String status;

    @JsonProperty("DetailedStatus")
    private String detailedStatus;

    @JsonProperty("CreatedTime")
    private Instant createdTime;

    @JsonProperty("LastExecutionDate")
    private Instant lastExecutionDate;

    @JsonProperty("ResourceCountByStatus")
    private String resourceCountByStatus;

    @JsonProperty("Region")
    private String region;

    public AssociationExecution() {}

    public String getAssociationId() {
        return associationId;
    }

    public void setAssociationId(String associationId) {
        this.associationId = associationId;
    }

    public String getAssociationVersion() {
        return associationVersion;
    }

    public void setAssociationVersion(String associationVersion) {
        this.associationVersion = associationVersion;
    }

    public String getExecutionId() {
        return executionId;
    }

    public void setExecutionId(String executionId) {
        this.executionId = executionId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getDetailedStatus() {
        return detailedStatus;
    }

    public void setDetailedStatus(String detailedStatus) {
        this.detailedStatus = detailedStatus;
    }

    public Instant getCreatedTime() {
        return createdTime;
    }

    public void setCreatedTime(Instant createdTime) {
        this.createdTime = createdTime;
    }

    public Instant getLastExecutionDate() {
        return lastExecutionDate;
    }

    public void setLastExecutionDate(Instant lastExecutionDate) {
        this.lastExecutionDate = lastExecutionDate;
    }

    public String getResourceCountByStatus() {
        return resourceCountByStatus;
    }

    public void setResourceCountByStatus(String resourceCountByStatus) {
        this.resourceCountByStatus = resourceCountByStatus;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }
}

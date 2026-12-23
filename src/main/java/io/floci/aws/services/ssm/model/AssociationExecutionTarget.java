package io.floci.aws.services.ssm.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AssociationExecutionTarget {

    @JsonProperty("AssociationId")
    private String associationId;

    @JsonProperty("AssociationVersion")
    private String associationVersion;

    @JsonProperty("ExecutionId")
    private String executionId;

    @JsonProperty("ResourceId")
    private String resourceId;

    @JsonProperty("ResourceType")
    private String resourceType;

    @JsonProperty("Status")
    private String status;

    @JsonProperty("DetailedStatus")
    private String detailedStatus;

    @JsonProperty("LastExecutionDate")
    private Instant lastExecutionDate;

    @JsonProperty("ExecutionSummary")
    private String executionSummary;

    @JsonProperty("ErrorCode")
    private String errorCode;

    @JsonProperty("OutputSourceId")
    private String outputSourceId;

    @JsonProperty("OutputSourceType")
    private String outputSourceType;

    @JsonProperty("DocumentName")
    private String documentName;

    @JsonProperty("DocumentVersion")
    private String documentVersion;

    @JsonProperty("AssociationName")
    private String associationName;

    @JsonProperty("ComplianceSeverity")
    private String complianceSeverity;

    @JsonProperty("Region")
    private String region;

    public AssociationExecutionTarget() {}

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

    public String getResourceId() {
        return resourceId;
    }

    public void setResourceId(String resourceId) {
        this.resourceId = resourceId;
    }

    public String getResourceType() {
        return resourceType;
    }

    public void setResourceType(String resourceType) {
        this.resourceType = resourceType;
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

    public Instant getLastExecutionDate() {
        return lastExecutionDate;
    }

    public void setLastExecutionDate(Instant lastExecutionDate) {
        this.lastExecutionDate = lastExecutionDate;
    }

    public String getExecutionSummary() {
        return executionSummary;
    }

    public void setExecutionSummary(String executionSummary) {
        this.executionSummary = executionSummary;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public String getOutputSourceId() {
        return outputSourceId;
    }

    public void setOutputSourceId(String outputSourceId) {
        this.outputSourceId = outputSourceId;
    }

    public String getOutputSourceType() {
        return outputSourceType;
    }

    public void setOutputSourceType(String outputSourceType) {
        this.outputSourceType = outputSourceType;
    }

    public String getDocumentName() {
        return documentName;
    }

    public void setDocumentName(String documentName) {
        this.documentName = documentName;
    }

    public String getDocumentVersion() {
        return documentVersion;
    }

    public void setDocumentVersion(String documentVersion) {
        this.documentVersion = documentVersion;
    }

    public String getAssociationName() {
        return associationName;
    }

    public void setAssociationName(String associationName) {
        this.associationName = associationName;
    }

    public String getComplianceSeverity() {
        return complianceSeverity;
    }

    public void setComplianceSeverity(String complianceSeverity) {
        this.complianceSeverity = complianceSeverity;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }
}

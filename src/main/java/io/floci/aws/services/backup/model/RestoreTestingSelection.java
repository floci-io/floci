package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/** The resources of one type a restore testing plan restores, as stored. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class RestoreTestingSelection {

    @JsonProperty("RestoreTestingSelectionName")
    private String restoreTestingSelectionName;

    @JsonProperty("RestoreTestingPlanName")
    private String restoreTestingPlanName;

    @JsonProperty("CreatorRequestId")
    private String creatorRequestId;

    @JsonProperty("IamRoleArn")
    private String iamRoleArn;

    @JsonProperty("ProtectedResourceType")
    private String protectedResourceType;

    @JsonProperty("ProtectedResourceArns")
    private List<String> protectedResourceArns;

    @JsonProperty("ProtectedResourceConditions")
    private ProtectedResourceConditions protectedResourceConditions;

    @JsonProperty("RestoreMetadataOverrides")
    private Map<String, String> restoreMetadataOverrides;

    @JsonProperty("ValidationWindowHours")
    private int validationWindowHours;

    @JsonProperty("CreationTimeMillis")
    private long creationTimeMillis;

    @JsonProperty("LastUpdateTimeMillis")
    private long lastUpdateTimeMillis;

    public String getRestoreTestingSelectionName() {
        return restoreTestingSelectionName;
    }

    public void setRestoreTestingSelectionName(String restoreTestingSelectionName) {
        this.restoreTestingSelectionName = restoreTestingSelectionName;
    }

    public String getRestoreTestingPlanName() {
        return restoreTestingPlanName;
    }

    public void setRestoreTestingPlanName(String restoreTestingPlanName) {
        this.restoreTestingPlanName = restoreTestingPlanName;
    }

    public String getCreatorRequestId() {
        return creatorRequestId;
    }

    public void setCreatorRequestId(String creatorRequestId) {
        this.creatorRequestId = creatorRequestId;
    }

    public String getIamRoleArn() {
        return iamRoleArn;
    }

    public void setIamRoleArn(String iamRoleArn) {
        this.iamRoleArn = iamRoleArn;
    }

    public String getProtectedResourceType() {
        return protectedResourceType;
    }

    public void setProtectedResourceType(String protectedResourceType) {
        this.protectedResourceType = protectedResourceType;
    }

    public List<String> getProtectedResourceArns() {
        return protectedResourceArns;
    }

    public void setProtectedResourceArns(List<String> protectedResourceArns) {
        this.protectedResourceArns = protectedResourceArns;
    }

    public ProtectedResourceConditions getProtectedResourceConditions() {
        return protectedResourceConditions;
    }

    public void setProtectedResourceConditions(ProtectedResourceConditions protectedResourceConditions) {
        this.protectedResourceConditions = protectedResourceConditions;
    }

    public Map<String, String> getRestoreMetadataOverrides() {
        return restoreMetadataOverrides;
    }

    public void setRestoreMetadataOverrides(Map<String, String> restoreMetadataOverrides) {
        this.restoreMetadataOverrides = restoreMetadataOverrides;
    }

    public int getValidationWindowHours() {
        return validationWindowHours;
    }

    public void setValidationWindowHours(int validationWindowHours) {
        this.validationWindowHours = validationWindowHours;
    }

    public long getCreationTimeMillis() {
        return creationTimeMillis;
    }

    public void setCreationTimeMillis(long creationTimeMillis) {
        this.creationTimeMillis = creationTimeMillis;
    }

    public long getLastUpdateTimeMillis() {
        return lastUpdateTimeMillis;
    }

    public void setLastUpdateTimeMillis(long lastUpdateTimeMillis) {
        this.lastUpdateTimeMillis = lastUpdateTimeMillis;
    }
}

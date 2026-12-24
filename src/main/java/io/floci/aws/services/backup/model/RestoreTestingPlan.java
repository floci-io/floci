package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.HashMap;
import java.util.Map;

/** An AWS Backup restore testing plan, as stored. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class RestoreTestingPlan {

    @JsonProperty("RestoreTestingPlanName")
    private String restoreTestingPlanName;

    @JsonProperty("RestoreTestingPlanArn")
    private String restoreTestingPlanArn;

    @JsonProperty("CreatorRequestId")
    private String creatorRequestId;

    @JsonProperty("RecoveryPointSelection")
    private RecoveryPointSelection recoveryPointSelection;

    @JsonProperty("ScheduleExpression")
    private String scheduleExpression;

    @JsonProperty("ScheduleExpressionTimezone")
    private String scheduleExpressionTimezone;

    @JsonProperty("StartWindowHours")
    private int startWindowHours;

    @JsonProperty("CreationTimeMillis")
    private long creationTimeMillis;

    @JsonProperty("LastUpdateTimeMillis")
    private long lastUpdateTimeMillis;

    @JsonProperty("Tags")
    private Map<String, String> tags = new HashMap<>();

    public String getRestoreTestingPlanName() {
        return restoreTestingPlanName;
    }

    public void setRestoreTestingPlanName(String restoreTestingPlanName) {
        this.restoreTestingPlanName = restoreTestingPlanName;
    }

    public String getRestoreTestingPlanArn() {
        return restoreTestingPlanArn;
    }

    public void setRestoreTestingPlanArn(String restoreTestingPlanArn) {
        this.restoreTestingPlanArn = restoreTestingPlanArn;
    }

    public String getCreatorRequestId() {
        return creatorRequestId;
    }

    public void setCreatorRequestId(String creatorRequestId) {
        this.creatorRequestId = creatorRequestId;
    }

    public RecoveryPointSelection getRecoveryPointSelection() {
        return recoveryPointSelection;
    }

    public void setRecoveryPointSelection(RecoveryPointSelection recoveryPointSelection) {
        this.recoveryPointSelection = recoveryPointSelection;
    }

    public String getScheduleExpression() {
        return scheduleExpression;
    }

    public void setScheduleExpression(String scheduleExpression) {
        this.scheduleExpression = scheduleExpression;
    }

    public String getScheduleExpressionTimezone() {
        return scheduleExpressionTimezone;
    }

    public void setScheduleExpressionTimezone(String scheduleExpressionTimezone) {
        this.scheduleExpressionTimezone = scheduleExpressionTimezone;
    }

    public int getStartWindowHours() {
        return startWindowHours;
    }

    public void setStartWindowHours(int startWindowHours) {
        this.startWindowHours = startWindowHours;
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

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }
}

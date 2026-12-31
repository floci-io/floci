package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * What UpdateWorkspaceConfiguration set on a workspace. A member never set is null, and the workspace has AMP's
 * default for it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class WorkspaceConfiguration {

    private String workspaceId;
    private List<LabelSetLimit> limitsPerLabelSet;
    private Integer retentionPeriodInDays;
    private Integer outOfOrderTimeWindowInSeconds;
    private Integer ruleQueryOffsetInSeconds;
    private String updateClientToken;

    public WorkspaceConfiguration() {
    }

    public String getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }

    public List<LabelSetLimit> getLimitsPerLabelSet() { return limitsPerLabelSet; }
    public void setLimitsPerLabelSet(List<LabelSetLimit> limitsPerLabelSet) {
        this.limitsPerLabelSet = limitsPerLabelSet != null ? List.copyOf(limitsPerLabelSet) : null;
    }

    public Integer getRetentionPeriodInDays() { return retentionPeriodInDays; }
    public void setRetentionPeriodInDays(Integer retentionPeriodInDays) {
        this.retentionPeriodInDays = retentionPeriodInDays;
    }

    public Integer getOutOfOrderTimeWindowInSeconds() { return outOfOrderTimeWindowInSeconds; }
    public void setOutOfOrderTimeWindowInSeconds(Integer outOfOrderTimeWindowInSeconds) {
        this.outOfOrderTimeWindowInSeconds = outOfOrderTimeWindowInSeconds;
    }

    public Integer getRuleQueryOffsetInSeconds() { return ruleQueryOffsetInSeconds; }
    public void setRuleQueryOffsetInSeconds(Integer ruleQueryOffsetInSeconds) {
        this.ruleQueryOffsetInSeconds = ruleQueryOffsetInSeconds;
    }

    /** The clientToken of the update that last wrote this configuration, null for none. */
    public String getUpdateClientToken() { return updateClientToken; }
    public void setUpdateClientToken(String updateClientToken) { this.updateClientToken = updateClientToken; }
}

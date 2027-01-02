package io.floci.aws.services.stepfunctions.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.EpochSeconds;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A distributed Map run, keyed by its Map run ARN. It is written when the run starts and again when it
 * ends, however it ends, so the {@code mapRunArn} of a {@code MapRunStarted} event resolves through
 * {@code DescribeMapRun}. A Map cancels the remaining items on the first failure, so a failed run
 * reports those as aborted.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class MapRun {
    private String mapRunArn;
    private String status;
    /** The execution of the state machine whose Map state opened this run. */
    private String executionArn;
    private double startDate;
    private double stopDate;
    /** Items of the run, which is also the number of child executions it ran. */
    private int itemCount;
    private int runningCount;
    private int succeededCount;
    private int failedCount;
    private int executionCount;
    private int runningExecutionCount;
    private int succeededExecutionCount;
    private int failedExecutionCount;

    private long toleratedFailureCount;
    private double toleratedFailurePercentage;

    /** The run's MaxConcurrency, with an unbounded Map held as Integer.MAX_VALUE. */
    private int maxConcurrency;

    private int redriveCount;
    private Double redriveDate;
    /** Items whose earlier child execution did not succeed and that wait to be redriven. */
    private int pendingRedriveCount;
    private int pendingRedriveExecutionCount;

    public String getMapRunArn() { return mapRunArn; }
    public void setMapRunArn(String mapRunArn) { this.mapRunArn = mapRunArn; }

    /** Ends the run as {@code status}, now. */
    public void end(String status) {
        this.status = status;
        this.stopDate = EpochSeconds.fromMillis(System.currentTimeMillis());
    }

    /** The state machine the items run as: the Map's own, named after its state machine and its label. */
    public String stateMachineArn() {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(mapRunArn);
        String labeledName = arn.resource().substring("mapRun:".length(), arn.resource().lastIndexOf(':'));
        return new AwsArnUtils.Arn(arn.partition(), arn.service(), arn.region(), arn.accountId(),
                "stateMachine:" + labeledName).toString();
    }

    public String getExecutionArn() { return executionArn; }
    public void setExecutionArn(String executionArn) { this.executionArn = executionArn; }

    public double getStartDate() { return startDate; }
    public void setStartDate(double startDate) { this.startDate = startDate; }

    public double getStopDate() { return stopDate; }
    public void setStopDate(double stopDate) { this.stopDate = stopDate; }

    public int getItemCount() { return itemCount; }
    public void setItemCount(int itemCount) { this.itemCount = itemCount; }
    /** A run recorded before the status was kept is one whose every item succeeded. */
    public String getStatus() { return status == null ? "SUCCEEDED" : status; }
    public void setStatus(String status) { this.status = status; }
    public int getRunningCount() { return runningCount; }
    public void setRunningCount(int runningCount) { this.runningCount = runningCount; }
    public int getSucceededCount() { return status == null ? itemCount : succeededCount; }
    public void setSucceededCount(int succeededCount) { this.succeededCount = succeededCount; }
    public int getFailedCount() { return failedCount; }
    public void setFailedCount(int failedCount) { this.failedCount = failedCount; }

    public long getToleratedFailureCount() { return toleratedFailureCount; }
    public void setToleratedFailureCount(long count) { this.toleratedFailureCount = count; }
    public double getToleratedFailurePercentage() { return toleratedFailurePercentage; }
    public void setToleratedFailurePercentage(double percentage) { this.toleratedFailurePercentage = percentage; }

    public int getExecutionCount() { return executionCount; }
    public void setExecutionCount(int executionCount) { this.executionCount = executionCount; }
    public int getRunningExecutionCount() { return runningExecutionCount; }
    public void setRunningExecutionCount(int count) { this.runningExecutionCount = count; }
    public int getSucceededExecutionCount() { return status == null ? executionCount : succeededExecutionCount; }
    public void setSucceededExecutionCount(int count) { this.succeededExecutionCount = count; }
    public int getFailedExecutionCount() { return failedExecutionCount; }
    public void setFailedExecutionCount(int count) { this.failedExecutionCount = count; }

    public int getMaxConcurrency() { return maxConcurrency; }
    public void setMaxConcurrency(int maxConcurrency) { this.maxConcurrency = maxConcurrency; }

    public int getRedriveCount() { return redriveCount; }
    public void setRedriveCount(int redriveCount) { this.redriveCount = redriveCount; }
    /** When the run was last redriven, null when it never was. */
    public Double getRedriveDate() { return redriveDate; }
    public void setRedriveDate(Double redriveDate) { this.redriveDate = redriveDate; }
    public int getPendingRedriveCount() { return pendingRedriveCount; }
    public void setPendingRedriveCount(int count) { this.pendingRedriveCount = count; }
    public int getPendingRedriveExecutionCount() { return pendingRedriveExecutionCount; }
    public void setPendingRedriveExecutionCount(int count) { this.pendingRedriveExecutionCount = count; }
}

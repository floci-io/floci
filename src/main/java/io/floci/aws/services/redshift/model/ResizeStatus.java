package io.floci.aws.services.redshift.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
public class ResizeStatus {
    private String targetNodeType;
    private int targetNumberOfNodes;
    private String targetClusterType;
    private String status;
    private String resizeType;
    private String message;
    private boolean allowCancelResize;
    private double avgResizeRateInMegaBytesPerSecond;
    private long totalResizeDataInMegaBytes;
    private long progressInMegaBytes;
    private long elapsedTimeInSeconds;
    private long estimatedTimeToCompletionInSeconds;
    private double dataTransferProgressPercent;

    public ResizeStatus() {
    }

    public String getTargetNodeType() {
        return targetNodeType;
    }

    public void setTargetNodeType(String targetNodeType) {
        this.targetNodeType = targetNodeType;
    }

    public int getTargetNumberOfNodes() {
        return targetNumberOfNodes;
    }

    public void setTargetNumberOfNodes(int targetNumberOfNodes) {
        this.targetNumberOfNodes = targetNumberOfNodes;
    }

    public String getTargetClusterType() {
        return targetClusterType;
    }

    public void setTargetClusterType(String targetClusterType) {
        this.targetClusterType = targetClusterType;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getResizeType() {
        return resizeType;
    }

    public void setResizeType(String resizeType) {
        this.resizeType = resizeType;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public boolean isAllowCancelResize() {
        return allowCancelResize;
    }

    public void setAllowCancelResize(boolean allowCancelResize) {
        this.allowCancelResize = allowCancelResize;
    }

    public double getAvgResizeRateInMegaBytesPerSecond() {
        return avgResizeRateInMegaBytesPerSecond;
    }

    public void setAvgResizeRateInMegaBytesPerSecond(double avgResizeRateInMegaBytesPerSecond) {
        this.avgResizeRateInMegaBytesPerSecond = avgResizeRateInMegaBytesPerSecond;
    }

    public long getTotalResizeDataInMegaBytes() {
        return totalResizeDataInMegaBytes;
    }

    public void setTotalResizeDataInMegaBytes(long totalResizeDataInMegaBytes) {
        this.totalResizeDataInMegaBytes = totalResizeDataInMegaBytes;
    }

    public long getProgressInMegaBytes() {
        return progressInMegaBytes;
    }

    public void setProgressInMegaBytes(long progressInMegaBytes) {
        this.progressInMegaBytes = progressInMegaBytes;
    }

    public long getElapsedTimeInSeconds() {
        return elapsedTimeInSeconds;
    }

    public void setElapsedTimeInSeconds(long elapsedTimeInSeconds) {
        this.elapsedTimeInSeconds = elapsedTimeInSeconds;
    }

    public long getEstimatedTimeToCompletionInSeconds() {
        return estimatedTimeToCompletionInSeconds;
    }

    public void setEstimatedTimeToCompletionInSeconds(long estimatedTimeToCompletionInSeconds) {
        this.estimatedTimeToCompletionInSeconds = estimatedTimeToCompletionInSeconds;
    }

    public double getDataTransferProgressPercent() {
        return dataTransferProgressPercent;
    }

    public void setDataTransferProgressPercent(double dataTransferProgressPercent) {
        this.dataTransferProgressPercent = dataTransferProgressPercent;
    }
}

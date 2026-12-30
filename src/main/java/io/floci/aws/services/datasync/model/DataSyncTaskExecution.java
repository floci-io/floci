package io.floci.aws.services.datasync.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** One run of a task. {@code sequence} orders the runs of an account as they were started. */
@RegisterForReflection
public class DataSyncTaskExecution implements DataSyncTaggable {

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_CANCELLING = "CANCELLING";
    public static final String STATUS_LAUNCHING = "LAUNCHING";
    public static final String STATUS_PREPARING = "PREPARING";
    public static final String STATUS_TRANSFERRING = "TRANSFERRING";
    public static final String STATUS_VERIFYING = "VERIFYING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_ERROR = "ERROR";

    private String taskExecutionArn;
    private String taskArn;
    private long sequence;
    private String status;
    private String taskMode;
    private JsonNode options;
    private JsonNode excludes;
    private JsonNode includes;
    private Instant startTime;
    private Instant launchTime;
    private Instant endTime;
    private DataSyncPhase prepare = DataSyncPhase.PENDING;
    private DataSyncPhase transfer = DataSyncPhase.PENDING;
    private DataSyncPhase verify = DataSyncPhase.PENDING;
    private DataSyncTransferCounters counters = DataSyncTransferCounters.NONE;
    private String errorCode;
    private String errorDetail;
    private volatile Map<String, String> tags = new LinkedHashMap<>();

    @JsonIgnore
    public boolean isFinished() {
        return STATUS_SUCCESS.equals(status) || STATUS_ERROR.equals(status);
    }

    public String getTaskExecutionArn() {
        return taskExecutionArn;
    }

    public void setTaskExecutionArn(String taskExecutionArn) {
        this.taskExecutionArn = taskExecutionArn;
    }

    public String getTaskArn() {
        return taskArn;
    }

    public void setTaskArn(String taskArn) {
        this.taskArn = taskArn;
    }

    public long getSequence() {
        return sequence;
    }

    public void setSequence(long sequence) {
        this.sequence = sequence;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getTaskMode() {
        return taskMode;
    }

    public void setTaskMode(String taskMode) {
        this.taskMode = taskMode;
    }

    public JsonNode getOptions() {
        return options;
    }

    public void setOptions(JsonNode options) {
        this.options = options;
    }

    public JsonNode getExcludes() {
        return excludes;
    }

    public void setExcludes(JsonNode excludes) {
        this.excludes = excludes;
    }

    public JsonNode getIncludes() {
        return includes;
    }

    public void setIncludes(JsonNode includes) {
        this.includes = includes;
    }

    public Instant getStartTime() {
        return startTime;
    }

    public void setStartTime(Instant startTime) {
        this.startTime = startTime;
    }

    public Instant getLaunchTime() {
        return launchTime;
    }

    public void setLaunchTime(Instant launchTime) {
        this.launchTime = launchTime;
    }

    public Instant getEndTime() {
        return endTime;
    }

    public void setEndTime(Instant endTime) {
        this.endTime = endTime;
    }

    public DataSyncPhase getPrepare() {
        return prepare;
    }

    public void setPrepare(DataSyncPhase prepare) {
        this.prepare = prepare;
    }

    public DataSyncPhase getTransfer() {
        return transfer;
    }

    public void setTransfer(DataSyncPhase transfer) {
        this.transfer = transfer;
    }

    public DataSyncPhase getVerify() {
        return verify;
    }

    public void setVerify(DataSyncPhase verify) {
        this.verify = verify;
    }

    public DataSyncTransferCounters getCounters() {
        return counters;
    }

    public void setCounters(DataSyncTransferCounters counters) {
        this.counters = counters;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public String getErrorDetail() {
        return errorDetail;
    }

    public void setErrorDetail(String errorDetail) {
        this.errorDetail = errorDetail;
    }

    @Override
    public Map<String, String> getTags() {
        return tags;
    }

    @Override
    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? tags : new LinkedHashMap<>();
    }
}

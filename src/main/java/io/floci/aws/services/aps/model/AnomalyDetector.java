package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;

/**
 * An anomaly detector of a workspace: its query and Random Cut Forest settings ({@code configuration}), how often it
 * evaluates, what it does when the query has no data ({@code missingDataAction}), the labels it adds to what it writes,
 * and its status. The unions AMP echoes back as they were given, {@code configuration} and {@code missingDataAction},
 * are kept as the JSON of the request that set them, checked by the generated request shapes. {@code revision} names
 * the Create or Put that configured the detector, new each time, so an evaluation that started before a Put, or before
 * the detector was deleted and put again under its ID, never settles the status the later request set.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AnomalyDetector {

    private String anomalyDetectorId;
    private String workspaceId;
    private String arn;
    private String alias;
    private int evaluationIntervalInSeconds;
    private String missingDataAction;
    private String configuration;
    private Map<String, String> labels;
    private String status;
    private String statusReason;
    private Instant createdAt;
    private Instant modifiedAt;
    private volatile Map<String, String> tags;
    private String revision;

    public AnomalyDetector() {
    }

    public String getAnomalyDetectorId() { return anomalyDetectorId; }
    public void setAnomalyDetectorId(String anomalyDetectorId) { this.anomalyDetectorId = anomalyDetectorId; }

    public String getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public String getAlias() { return alias; }
    public void setAlias(String alias) { this.alias = alias; }

    public int getEvaluationIntervalInSeconds() { return evaluationIntervalInSeconds; }
    public void setEvaluationIntervalInSeconds(int evaluationIntervalInSeconds) {
        this.evaluationIntervalInSeconds = evaluationIntervalInSeconds;
    }

    public String getMissingDataAction() { return missingDataAction; }
    public void setMissingDataAction(String missingDataAction) { this.missingDataAction = missingDataAction; }

    public String getConfiguration() { return configuration; }
    public void setConfiguration(String configuration) { this.configuration = configuration; }

    public Map<String, String> getLabels() { return labels; }
    public void setLabels(Map<String, String> labels) { this.labels = labels; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getModifiedAt() { return modifiedAt; }
    public void setModifiedAt(Instant modifiedAt) { this.modifiedAt = modifiedAt; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    public String getRevision() { return revision; }
    public void setRevision(String revision) { this.revision = revision; }
}

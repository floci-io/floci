package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * A workspace's logging configuration: the log group its ruler and Alertmanager events go to, and its status. A stored
 * one is never changed: an update stores a new one, so {@code CortexLogShipper} always reads a whole configuration.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class LoggingConfiguration {

    private String workspaceId;
    private String logGroupArn;
    private String status;
    private String statusReason;
    private String clientToken;
    private Instant createdAt;
    private Instant modifiedAt;

    public LoggingConfiguration() {
    }

    public String getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }

    public String getLogGroupArn() { return logGroupArn; }
    public void setLogGroupArn(String logGroupArn) { this.logGroupArn = logGroupArn; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }

    /** The token of the request that created it, so a retry of that request answers it rather than a second one. */
    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getModifiedAt() { return modifiedAt; }
    public void setModifiedAt(Instant modifiedAt) { this.modifiedAt = modifiedAt; }
}

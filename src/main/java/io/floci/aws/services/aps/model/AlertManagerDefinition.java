package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/** A workspace's alert manager definition: its file as the client sent it, base64-encoded, and its status. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AlertManagerDefinition {

    private String workspaceId;
    private String status;
    private String statusReason;
    private String encodedData;
    private Instant createdAt;
    private Instant modifiedAt;

    public AlertManagerDefinition() {
    }

    public String getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }

    public String getEncodedData() { return encodedData; }
    public void setEncodedData(String encodedData) { this.encodedData = encodedData; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getModifiedAt() { return modifiedAt; }
    public void setModifiedAt(Instant modifiedAt) { this.modifiedAt = modifiedAt; }
}

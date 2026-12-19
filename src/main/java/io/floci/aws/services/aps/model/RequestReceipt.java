package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * What a workspace request answered: the status, its reason and the revision it made, as far as the operation answers
 * them. Kept under the request's client token, with what it asked, so a retry of it answers the same and changes
 * nothing, however late it comes.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class RequestReceipt {

    private String request;
    private String status;
    private String statusReason;
    private String revisionId;

    public RequestReceipt() {
    }

    public RequestReceipt(String status, String statusReason, String revisionId) {
        this.status = status;
        this.statusReason = statusReason;
        this.revisionId = revisionId;
    }

    /** What the request asked, so the same token with another request is told apart. */
    public String getRequest() { return request; }
    public void setRequest(String request) { this.request = request; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }
}

package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * What a workspace, scraper or anomaly detector request answered: the status, its reason, the revision it made, the
 * resource it created and the tags it answered, as far as the operation answers them. Kept under the request's client token, with what it asked, so a retry
 * of it answers the same and changes nothing, however late it comes.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class RequestReceipt {

    private String request;
    private String status;
    private String statusReason;
    private String revisionId;
    private String resourceId;
    private Map<String, String> tags;
    private boolean pending;
    private String mark;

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

    /** The ID of the resource the request created, for a create. */
    public String getResourceId() { return resourceId; }
    public void setResourceId(String resourceId) { this.resourceId = resourceId; }

    /** The tags the request answered, for an operation whose answer has them. */
    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    /**
     * Whether the request has yet to answer: kept so before it runs, so a stop before it is answered leaves a receipt
     * its retry runs again, rather than none.
     */
    public boolean isPending() { return pending; }
    public void setPending(boolean pending) { this.pending = pending; }

    /** What a pending request's resource was like before it ran, for its retry to tell what it did; null for none. */
    public String getMark() { return mark; }
    public void setMark(String mark) { this.mark = mark; }
}

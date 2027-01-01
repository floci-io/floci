package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/** A workspace's resource-based policy: the document as the client sent it, and the revision it is. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class WorkspacePolicy {

    private String workspaceId;
    private String policyDocument;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> policyPrincipalIds;
    private String revisionId;
    private String status;

    public WorkspacePolicy() {
    }

    public String getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }

    public String getPolicyDocument() { return policyDocument; }
    public void setPolicyDocument(String policyDocument) { this.policyDocument = policyDocument; }

    public Map<String, String> getPolicyPrincipalIds() { return policyPrincipalIds; }
    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
}

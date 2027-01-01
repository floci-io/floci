package io.floci.aws.services.cloudwatch.logs.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ResourcePolicy {

    private String policyName;
    private String policyDocument;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> policyPrincipalIds;
    private long lastUpdatedTime;
    private String resourceArn;
    private String revisionId;

    public ResourcePolicy() {}

    public String getPolicyName() { return policyName; }
    public void setPolicyName(String policyName) { this.policyName = policyName; }

    public String getPolicyDocument() { return policyDocument; }
    public void setPolicyDocument(String policyDocument) { this.policyDocument = policyDocument; }

    public Map<String, String> getPolicyPrincipalIds() { return policyPrincipalIds; }
    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public long getLastUpdatedTime() { return lastUpdatedTime; }
    public void setLastUpdatedTime(long lastUpdatedTime) { this.lastUpdatedTime = lastUpdatedTime; }

    public String getResourceArn() { return resourceArn; }
    public void setResourceArn(String resourceArn) { this.resourceArn = resourceArn; }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }
}

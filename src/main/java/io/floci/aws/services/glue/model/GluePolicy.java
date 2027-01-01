package io.floci.aws.services.glue.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;

/**
 * The Data Catalog resource policy as GetResourcePolicy returns it, and as each entry of
 * GetResourcePolicies (the {@code GluePolicy} structure of the API reference).
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class GluePolicy {
    @JsonProperty("PolicyInJson")
    private String policyInJson;

    @JsonProperty("PolicyHash")
    private String policyHash;

    @JsonProperty("CreateTime")
    @JsonFormat(shape = JsonFormat.Shape.NUMBER)
    private Instant createTime;

    @JsonProperty("UpdateTime")
    @JsonFormat(shape = JsonFormat.Shape.NUMBER)
    private Instant updateTime;

    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Stored only: a policy GetResourcePolicy returns leaves it null, so it is not written.
    @JsonProperty("PrincipalIds")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> principalIds;

    public String getPolicyInJson() { return policyInJson; }
    public void setPolicyInJson(String policyInJson) { this.policyInJson = policyInJson; }

    public String getPolicyHash() { return policyHash; }
    public void setPolicyHash(String policyHash) { this.policyHash = policyHash; }

    public Instant getCreateTime() { return createTime; }
    public void setCreateTime(Instant createTime) { this.createTime = createTime; }

    public Map<String, String> getPrincipalIds() { return principalIds; }
    public void setPrincipalIds(Map<String, String> principalIds) { this.principalIds = principalIds; }

    public Instant getUpdateTime() { return updateTime; }
    public void setUpdateTime(Instant updateTime) { this.updateTime = updateTime; }
}

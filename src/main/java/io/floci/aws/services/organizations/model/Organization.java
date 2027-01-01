package io.floci.aws.services.organizations.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Domain model for an AWS Organization.
 *
 * <p>The organization is the anchor for every other Organizations resource: accounts, OUs and
 * policies all carry its id, which is what lets a member account resolve the organization it
 * belongs to without knowing the management account up front.
 */
@RegisterForReflection
public class Organization {

    /** The name AWS Organizations gives the structure describing an organization, which {@link #description} is. */
    public static final String STRUCTURE = "Organization";

    private String id;
    private String arn;
    private String featureSet;
    private String masterAccountId;
    private String masterAccountArn;
    private String masterAccountEmail;
    private Instant createdTimestamp;
    private Root root = new Root();

    /** Service principal to the timestamp trusted access was enabled, in insertion order. */
    private Map<String, Instant> enabledServicePrincipals = new LinkedHashMap<>();

    private String resourcePolicyId;
    private String resourcePolicyArn;
    private String resourcePolicyContent;
    // The unique id the resource policy keeps each role or user it names by, by the ARN it names it with, as IAM reads
    // them when the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> resourcePolicyPrincipalIds;
    private Map<String, String> resourcePolicyTags = new LinkedHashMap<>();

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getArn() {
        return arn;
    }

    public void setArn(String arn) {
        this.arn = arn;
    }

    public String getFeatureSet() {
        return featureSet;
    }

    public void setFeatureSet(String featureSet) {
        this.featureSet = featureSet;
    }

    public String getMasterAccountId() {
        return masterAccountId;
    }

    public void setMasterAccountId(String masterAccountId) {
        this.masterAccountId = masterAccountId;
    }

    public String getMasterAccountArn() {
        return masterAccountArn;
    }

    public void setMasterAccountArn(String masterAccountArn) {
        this.masterAccountArn = masterAccountArn;
    }

    public String getMasterAccountEmail() {
        return masterAccountEmail;
    }

    public void setMasterAccountEmail(String masterAccountEmail) {
        this.masterAccountEmail = masterAccountEmail;
    }

    public Instant getCreatedTimestamp() {
        return createdTimestamp;
    }

    public void setCreatedTimestamp(Instant createdTimestamp) {
        this.createdTimestamp = createdTimestamp;
    }

    public Root getRoot() {
        return root;
    }

    public void setRoot(Root root) {
        this.root = root;
    }

    public Map<String, Instant> getEnabledServicePrincipals() {
        return enabledServicePrincipals;
    }

    public void setEnabledServicePrincipals(Map<String, Instant> enabledServicePrincipals) {
        this.enabledServicePrincipals = enabledServicePrincipals;
    }

    public String getResourcePolicyId() {
        return resourcePolicyId;
    }

    public void setResourcePolicyId(String resourcePolicyId) {
        this.resourcePolicyId = resourcePolicyId;
    }

    public String getResourcePolicyArn() {
        return resourcePolicyArn;
    }

    public void setResourcePolicyArn(String resourcePolicyArn) {
        this.resourcePolicyArn = resourcePolicyArn;
    }

    public String getResourcePolicyContent() {
        return resourcePolicyContent;
    }

    public Map<String, String> getResourcePolicyPrincipalIds() {
        return resourcePolicyPrincipalIds;
    }

    public void setResourcePolicyPrincipalIds(Map<String, String> resourcePolicyPrincipalIds) {
        this.resourcePolicyPrincipalIds = resourcePolicyPrincipalIds;
    }

    public void setResourcePolicyContent(String resourcePolicyContent) {
        this.resourcePolicyContent = resourcePolicyContent;
    }

    public Map<String, String> getResourcePolicyTags() {
        return resourcePolicyTags;
    }

    public void setResourcePolicyTags(Map<String, String> resourcePolicyTags) {
        this.resourcePolicyTags = resourcePolicyTags;
    }

    /**
     * The organization's text members as {@code DescribeOrganization} gives them, by the name its {@code Organization}
     * gives each, a member the organization holds no value for mapped to null. The members a policy evaluated for one
     * of its principals reads by name ({@code aws:PrincipalOrgMasterAccountId}, its {@code MasterAccountId}) are read
     * from here, so they are what the organization's description says.
     */
    public Map<String, String> description() {
        Map<String, String> described = new LinkedHashMap<>();
        described.put("Id", id);
        described.put("Arn", arn);
        described.put("FeatureSet", featureSet);
        described.put("MasterAccountArn", masterAccountArn);
        described.put("MasterAccountId", masterAccountId);
        described.put("MasterAccountEmail", masterAccountEmail);
        return described;
    }
}

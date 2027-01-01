package io.floci.aws.services.codeartifact.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class CodeArtifactRepository {
    private String name;
    private String domainName;
    private String domainOwner;
    private String administratorAccount;
    private String region;
    private String arn;
    private String description;
    private List<String> upstreams = new ArrayList<>();
    private List<ExternalConnection> externalConnections = new ArrayList<>();
    private long createdTime;
    private Map<String, String> tags = new LinkedHashMap<>();
    private String policyDocument;
    private String policyRevision;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> policyPrincipalIds;
    /**
     * The sidecar-backed id for each package format this repository has been used through (keyed
     * by format name, e.g. {@code "maven"}), unique per creation so a deleted-and-recreated
     * repository of the same name never inherits a previous repository's leftover artifacts for
     * that format. What the id actually names depends on the format's sidecar shape: a Reposilite
     * repository name for {@code maven} (one shared container, many named repositories inside
     * it). Internal; never surfaced in the public API response.
     */
    private Map<String, String> sidecarContainerIds = new LinkedHashMap<>();

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDomainName() {
        return domainName;
    }

    public void setDomainName(String domainName) {
        this.domainName = domainName;
    }

    public String getDomainOwner() {
        return domainOwner;
    }

    public void setDomainOwner(String domainOwner) {
        this.domainOwner = domainOwner;
    }

    public String getAdministratorAccount() {
        return administratorAccount;
    }

    public void setAdministratorAccount(String administratorAccount) {
        this.administratorAccount = administratorAccount;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getArn() {
        return arn;
    }

    public void setArn(String arn) {
        this.arn = arn;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public List<String> getUpstreams() {
        return Collections.unmodifiableList(upstreams);
    }

    public void setUpstreams(List<String> upstreams) {
        this.upstreams = upstreams;
    }

    public List<ExternalConnection> getExternalConnections() {
        return Collections.unmodifiableList(externalConnections);
    }

    public void setExternalConnections(List<ExternalConnection> externalConnections) {
        this.externalConnections = externalConnections;
    }

    public long getCreatedTime() {
        return createdTime;
    }

    public void setCreatedTime(long createdTime) {
        this.createdTime = createdTime;
    }

    public Map<String, String> getTags() {
        return Collections.unmodifiableMap(tags);
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }

    public String getPolicyDocument() {
        return policyDocument;
    }

    public void setPolicyDocument(String policyDocument) {
        this.policyDocument = policyDocument;
    }

    public Map<String, String> getPolicyPrincipalIds() {
        return policyPrincipalIds;
    }

    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public String getPolicyRevision() {
        return policyRevision;
    }

    public void setPolicyRevision(String policyRevision) {
        this.policyRevision = policyRevision;
    }

    public Map<String, String> getSidecarContainerIds() {
        return Collections.unmodifiableMap(sidecarContainerIds);
    }

    public void setSidecarContainerIds(Map<String, String> sidecarContainerIds) {
        this.sidecarContainerIds = sidecarContainerIds;
    }
}

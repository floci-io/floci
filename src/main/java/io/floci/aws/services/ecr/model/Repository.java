package io.floci.aws.services.ecr.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Mutable ECR repository entity for Jackson serialization/deserialization.
 *
 * @see <a href="https://docs.aws.amazon.com/AmazonECR/latest/APIReference/API_Repository.html">AWS ECR Repository</a>
 */
@RegisterForReflection
public class Repository {
    private String repositoryArn;
    private String registryId;
    private String repositoryName;
    private String repositoryUri;
    private String registryRepositoryName;
    private Instant createdAt;
    private String imageTagMutability = "MUTABLE";
    private List<RepositoryCreationTemplate.ExclusionFilter> imageTagMutabilityExclusionFilters = List.of();
    private boolean scanOnPush;
    private String encryptionType = "AES256";
    private String kmsKey;
    private String lifecyclePolicyText;
    private String repositoryPolicyText;
    /**
     * The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
     * the policy is saved. Left out of a stored record when empty.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> policyPrincipalIds;
    private volatile Map<String, String> tags = new HashMap<>();

    public Repository() {}

    public String getRepositoryArn() { return repositoryArn; }
    public void setRepositoryArn(String repositoryArn) { this.repositoryArn = repositoryArn; }

    public String getRegistryId() { return registryId; }
    public void setRegistryId(String registryId) { this.registryId = registryId; }

    public String getRepositoryName() { return repositoryName; }
    public void setRepositoryName(String repositoryName) { this.repositoryName = repositoryName; }

    public String getRepositoryUri() { return repositoryUri; }
    public void setRepositoryUri(String repositoryUri) { this.repositoryUri = repositoryUri; }

    public String getRegistryRepositoryName() { return registryRepositoryName; }
    public void setRegistryRepositoryName(String registryRepositoryName) {
        this.registryRepositoryName = registryRepositoryName;
    }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public String getImageTagMutability() { return imageTagMutability; }
    public void setImageTagMutability(String imageTagMutability) { this.imageTagMutability = imageTagMutability; }

    public List<RepositoryCreationTemplate.ExclusionFilter> getImageTagMutabilityExclusionFilters() {
        return imageTagMutabilityExclusionFilters;
    }

    public void setImageTagMutabilityExclusionFilters(List<RepositoryCreationTemplate.ExclusionFilter> filters) {
        imageTagMutabilityExclusionFilters = filters == null ? List.of() : List.copyOf(filters);
    }

    public boolean isScanOnPush() { return scanOnPush; }
    public void setScanOnPush(boolean scanOnPush) { this.scanOnPush = scanOnPush; }

    public String getEncryptionType() { return encryptionType; }
    public void setEncryptionType(String encryptionType) { this.encryptionType = encryptionType; }

    public String getKmsKey() { return kmsKey; }
    public void setKmsKey(String kmsKey) { this.kmsKey = kmsKey; }

    public String getLifecyclePolicyText() { return lifecyclePolicyText; }
    public void setLifecyclePolicyText(String lifecyclePolicyText) { this.lifecyclePolicyText = lifecyclePolicyText; }

    public Map<String, String> getPolicyPrincipalIds() { return policyPrincipalIds; }
    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public String getRepositoryPolicyText() { return repositoryPolicyText; }
    public void setRepositoryPolicyText(String repositoryPolicyText) { this.repositoryPolicyText = repositoryPolicyText; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags == null ? new HashMap<>() : tags; }
}

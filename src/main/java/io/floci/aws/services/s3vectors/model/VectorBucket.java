package io.floci.aws.services.s3vectors.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RegisterForReflection
public class VectorBucket {
    private Instant creationTime;
    private volatile Map<String, String> tags = new ConcurrentHashMap<>();
    private String vectorBucketName;
    private String vectorBucketArn;
    private Object encryptionConfiguration;
    private String policy;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> policyPrincipalIds;
    private String defaultIndexMode;
    private VectorBucketLogging logging;
    private Map<String, VectorIndex> indexes = new ConcurrentHashMap<>();

    public VectorBucket() {}

    public VectorBucket(String vectorBucketName, String vectorBucketArn, Object encryptionConfiguration) {
        this.vectorBucketName = vectorBucketName;
        this.vectorBucketArn = vectorBucketArn;
        this.encryptionConfiguration = encryptionConfiguration;
    }

    public Instant getCreationTime() { return creationTime; }
    public void setCreationTime(Instant creationTime) { this.creationTime = creationTime; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    public String getVectorBucketName() { return vectorBucketName; }
    public void setVectorBucketName(String vectorBucketName) { this.vectorBucketName = vectorBucketName; }

    public String getVectorBucketArn() { return vectorBucketArn; }
    public void setVectorBucketArn(String vectorBucketArn) { this.vectorBucketArn = vectorBucketArn; }

    public Object getEncryptionConfiguration() { return encryptionConfiguration; }
    public void setEncryptionConfiguration(Object encryptionConfiguration) { this.encryptionConfiguration = encryptionConfiguration; }

    public Map<String, String> getPolicyPrincipalIds() { return policyPrincipalIds; }
    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public String getPolicy() { return policy; }
    public void setPolicy(String policy) { this.policy = policy; }

    /** The mode a new index of the bucket gets, {@code CLASSIC} or {@code ENHANCED}. */
    public String getDefaultIndexMode() { return defaultIndexMode; }
    public void setDefaultIndexMode(String defaultIndexMode) { this.defaultIndexMode = defaultIndexMode; }

    /** Where the bucket's server access logs go, or null when it does not log. */
    public VectorBucketLogging getLogging() { return logging; }
    public void setLogging(VectorBucketLogging logging) { this.logging = logging; }

    public Map<String, VectorIndex> getIndexes() { return indexes; }
    public void setIndexes(Map<String, VectorIndex> indexes) { this.indexes = indexes; }
}

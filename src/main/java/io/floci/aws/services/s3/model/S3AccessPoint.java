package io.floci.aws.services.s3.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class S3AccessPoint {

    private String name;
    private String accountId;
    private String region;
    private String partition;
    private String bucket;
    private String bucketAccountId;
    private String alias;
    private String networkOrigin;
    private String vpcId;
    private String publicAccessBlockConfiguration;
    private String policy;
    /** The unique id each role or user the policy names was kept by when it was put, by its ARN. */
    private Map<String, String> policyPrincipalIds;
    private Instant creationDate;
    private Map<String, String> tags = new LinkedHashMap<>();

    public S3AccessPoint() {
    }

    public S3AccessPoint(String name, String accountId, String region, String bucket,
                         String bucketAccountId, String alias, String networkOrigin,
                         String vpcId, String publicAccessBlockConfiguration) {
        this(name, accountId, region, AwsRegions.partitionFor(region), bucket,
                bucketAccountId, alias, networkOrigin, vpcId, publicAccessBlockConfiguration);
    }

    public S3AccessPoint(String name, String accountId, String region, String partition, String bucket,
                         String bucketAccountId, String alias, String networkOrigin,
                         String vpcId, String publicAccessBlockConfiguration) {
        this.name = name;
        this.accountId = accountId;
        this.region = region;
        this.partition = partition;
        this.bucket = bucket;
        this.bucketAccountId = bucketAccountId;
        this.alias = alias;
        this.networkOrigin = networkOrigin;
        this.vpcId = vpcId;
        this.publicAccessBlockConfiguration = publicAccessBlockConfiguration;
        this.creationDate = Instant.now();
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getPartition() {
        return partition;
    }

    public void setPartition(String partition) {
        this.partition = partition;
    }

    public String getBucket() {
        return bucket;
    }

    public void setBucket(String bucket) {
        this.bucket = bucket;
    }

    public String getBucketAccountId() {
        return bucketAccountId;
    }

    public void setBucketAccountId(String bucketAccountId) {
        this.bucketAccountId = bucketAccountId;
    }

    public String getAlias() {
        return alias;
    }

    public void setAlias(String alias) {
        this.alias = alias;
    }

    public String getNetworkOrigin() {
        return networkOrigin;
    }

    public void setNetworkOrigin(String networkOrigin) {
        this.networkOrigin = networkOrigin;
    }

    public String getVpcId() {
        return vpcId;
    }

    public void setVpcId(String vpcId) {
        this.vpcId = vpcId;
    }

    public String getPublicAccessBlockConfiguration() {
        return publicAccessBlockConfiguration;
    }

    public void setPublicAccessBlockConfiguration(String publicAccessBlockConfiguration) {
        this.publicAccessBlockConfiguration = publicAccessBlockConfiguration;
    }

    public String getPolicy() {
        return policy;
    }

    public void setPolicy(String policy) {
        this.policy = policy;
    }

    public Map<String, String> getPolicyPrincipalIds() {
        return policyPrincipalIds;
    }

    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public Instant getCreationDate() {
        return creationDate;
    }

    public void setCreationDate(Instant creationDate) {
        this.creationDate = creationDate;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? tags : new LinkedHashMap<>();
    }

    public String arn() {
        String effectivePartition = (partition != null && !partition.isBlank())
                ? partition : AwsRegions.partitionFor(region);
        return new AwsArnUtils.Arn(effectivePartition, "s3", region, accountId, "accesspoint/" + name).toString();
    }

    public String objectArn(String key) {
        return arn() + "/object/" + key;
    }
}

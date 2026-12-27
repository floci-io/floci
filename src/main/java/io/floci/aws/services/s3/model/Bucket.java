package io.floci.aws.services.s3.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.XmlParser;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Bucket {

    private String name;
    private Instant creationDate;
    private String versioningStatus; // null (never enabled), "Enabled", "Suspended"
    private String loggingConfiguration;
    private Map<String, String> tags;
    private NotificationConfiguration notificationConfiguration;
    private boolean objectLockEnabled;
    private ObjectLockRetention defaultRetention; // null if no default rule
    private String policy;
    /** The unique id each role or user the policy names was kept by when it was put, by its ARN. */
    private Map<String, String> policyPrincipalIds;
    private String corsConfiguration;
    private String lifecycleConfiguration;
    private String transitionDefaultMinimumObjectSize; // x-amz-transition-default-minimum-object-size header value
    private String acl; // XML representation or JSON stub
    private String encryptionConfiguration; // XML string
    private String replicationConfiguration; // XML string
    private String publicAccessBlockConfiguration; // XML string
    private boolean publicAccessBlockDeleted;
    private String ownershipControlsConfiguration; // XML string
    @JsonIgnore
    private boolean ownershipEnforced;
    /** Set once the purge of the owning account has deleted the bucket, for a request that still holds it. */
    @JsonIgnore
    private boolean purged;
    private String requestPaymentPayer; // "BucketOwner" (default) or "Requester"; null until first PUT
    private String accelerateStatus; // "Enabled" or "Suspended"; null until first PUT
    private String abacStatus; // "Enabled" or "Disabled"; null until the first PutBucketAbac, read as "Disabled"
    private String region;
    private String locationConstraint; // legacy "EU" creation constraint reported by GetBucketLocation
    private boolean serviceOwned;
    private WebsiteConfiguration websiteConfiguration;
    /** CloudWatch request metrics configurations, keyed by the id they were stored under. */
    private Map<String, String> metricsConfigurations;
    /** Intelligent-Tiering configurations, keyed by the id they were stored under. */
    private Map<String, String> intelligentTieringConfigurations;
    /** Storage class analysis configurations, keyed by the id they were stored under. */
    private Map<String, String> analyticsConfigurations;
    /** Inventory configurations, keyed by the id they were stored under. */
    private Map<String, String> inventoryConfigurations;

    public Bucket() {
        this.tags = new HashMap<>();
    }

    public Bucket(String name) {
        this.name = name;
        this.creationDate = Instant.now();
        this.tags = new HashMap<>();
    }

    @JsonIgnore
    public boolean isPurged() { return purged; }
    @JsonIgnore
    public void setPurged(boolean purged) { this.purged = purged; }

    public boolean isServiceOwned() { return serviceOwned; }
    public void setServiceOwned(boolean serviceOwned) { this.serviceOwned = serviceOwned; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public Instant getCreationDate() { return creationDate; }
    public void setCreationDate(Instant creationDate) { this.creationDate = creationDate; }

    public String getVersioningStatus() { return versioningStatus; }
    public void setVersioningStatus(String versioningStatus) { this.versioningStatus = versioningStatus; }

    public String getLoggingConfiguration() {
        return loggingConfiguration;
    }

    public void setLoggingConfiguration(String loggingConfiguration) {
        this.loggingConfiguration = loggingConfiguration;
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    public boolean isVersioningEnabled() { return "Enabled".equals(versioningStatus); }

    public NotificationConfiguration getNotificationConfiguration() { return notificationConfiguration; }
    public void setNotificationConfiguration(NotificationConfiguration notificationConfiguration) {
        this.notificationConfiguration = notificationConfiguration;
    }

    public boolean isObjectLockEnabled() { return objectLockEnabled; }
    public void setObjectLockEnabled(boolean objectLockEnabled) { this.objectLockEnabled = objectLockEnabled; }
    public void setBucketObjectLockEnabled() { this.objectLockEnabled = true; }

    public ObjectLockRetention getDefaultRetention() { return defaultRetention; }
    public void setDefaultRetention(ObjectLockRetention defaultRetention) { this.defaultRetention = defaultRetention; }

    public String getPolicy() { return policy; }
    public void setPolicy(String policy) { this.policy = policy; }

    public Map<String, String> getPolicyPrincipalIds() { return policyPrincipalIds; }
    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public String getCorsConfiguration() { return corsConfiguration; }
    public void setCorsConfiguration(String corsConfiguration) { this.corsConfiguration = corsConfiguration; }

    public String getLifecycleConfiguration() { return lifecycleConfiguration; }
    public void setLifecycleConfiguration(String lifecycleConfiguration) { this.lifecycleConfiguration = lifecycleConfiguration; }

    public String getTransitionDefaultMinimumObjectSize() { return transitionDefaultMinimumObjectSize; }
    public void setTransitionDefaultMinimumObjectSize(String transitionDefaultMinimumObjectSize) {
        this.transitionDefaultMinimumObjectSize = transitionDefaultMinimumObjectSize;
    }

    public String getAcl() { return acl; }
    public void setAcl(String acl) { this.acl = acl; }

    public String getEncryptionConfiguration() { return encryptionConfiguration; }
    public void setEncryptionConfiguration(String encryptionConfiguration) { this.encryptionConfiguration = encryptionConfiguration; }

    public String getReplicationConfiguration() { return replicationConfiguration; }
    public void setReplicationConfiguration(String replicationConfiguration) { this.replicationConfiguration = replicationConfiguration; }

    public String getPublicAccessBlockConfiguration() { return publicAccessBlockConfiguration; }
    public void setPublicAccessBlockConfiguration(String publicAccessBlockConfiguration) {
        this.publicAccessBlockConfiguration = publicAccessBlockConfiguration;
    }

    /** True once DeletePublicAccessBlock removed the configuration; a never-configured bucket is false. */
    public boolean isPublicAccessBlockDeleted() { return publicAccessBlockDeleted; }
    public void setPublicAccessBlockDeleted(boolean publicAccessBlockDeleted) {
        this.publicAccessBlockDeleted = publicAccessBlockDeleted;
    }

    public String getOwnershipControlsConfiguration() { return ownershipControlsConfiguration; }
    public void setOwnershipControlsConfiguration(String ownershipControlsConfiguration) {
        this.ownershipControlsConfiguration = ownershipControlsConfiguration;
        this.ownershipEnforced = ownershipControlsConfiguration != null
                && XmlParser.containsValue(ownershipControlsConfiguration, "ObjectOwnership", "BucketOwnerEnforced");
    }

    @JsonIgnore
    public boolean isObjectOwnershipEnforced() {
        return ownershipEnforced;
    }

    public String getRequestPaymentPayer() { return requestPaymentPayer; }
    public void setRequestPaymentPayer(String requestPaymentPayer) { this.requestPaymentPayer = requestPaymentPayer; }

    public String getAbacStatus() { return abacStatus; }
    public void setAbacStatus(String abacStatus) { this.abacStatus = abacStatus; }

    public String getAccelerateStatus() { return accelerateStatus; }
    public void setAccelerateStatus(String accelerateStatus) { this.accelerateStatus = accelerateStatus; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public String getLocationConstraint() { return locationConstraint; }
    public void setLocationConstraint(String locationConstraint) { this.locationConstraint = locationConstraint; }

    public WebsiteConfiguration getWebsiteConfiguration() { return websiteConfiguration; }
    public void setWebsiteConfiguration(WebsiteConfiguration websiteConfiguration) { this.websiteConfiguration = websiteConfiguration; }

    public Map<String, String> getMetricsConfigurations() { return metricsConfigurations; }
    public void setMetricsConfigurations(Map<String, String> metricsConfigurations) { this.metricsConfigurations = metricsConfigurations; }

    public Map<String, String> getIntelligentTieringConfigurations() { return intelligentTieringConfigurations; }
    public void setIntelligentTieringConfigurations(Map<String, String> intelligentTieringConfigurations) {
        this.intelligentTieringConfigurations = intelligentTieringConfigurations;
    }

    public Map<String, String> getAnalyticsConfigurations() { return analyticsConfigurations; }
    public void setAnalyticsConfigurations(Map<String, String> analyticsConfigurations) {
        this.analyticsConfigurations = analyticsConfigurations;
    }

    public Map<String, String> getInventoryConfigurations() { return inventoryConfigurations; }
    public void setInventoryConfigurations(Map<String, String> inventoryConfigurations) {
        this.inventoryConfigurations = inventoryConfigurations;
    }
}

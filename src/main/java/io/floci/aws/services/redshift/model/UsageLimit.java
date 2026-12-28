package io.floci.aws.services.redshift.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A usage limit of a provisioned cluster. Floci stores and echoes it but does not meter usage, so
 * {@code breachAction} never fires. {@code region} is the Region of its cluster, which no AWS response shows.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class UsageLimit {

    private String usageLimitId;
    private String clusterIdentifier;
    private String region;
    private String featureType;
    private String limitType;
    private long amount;
    private String period;
    private String breachAction;
    private Map<String, String> tags = new LinkedHashMap<>();

    public UsageLimit() {
    }

    public UsageLimit(UsageLimit other) {
        this.usageLimitId = other.usageLimitId;
        this.clusterIdentifier = other.clusterIdentifier;
        this.region = other.region;
        this.featureType = other.featureType;
        this.limitType = other.limitType;
        this.amount = other.amount;
        this.period = other.period;
        this.breachAction = other.breachAction;
        this.tags = new LinkedHashMap<>(other.tags);
    }

    public String getUsageLimitId() {
        return usageLimitId;
    }

    public void setUsageLimitId(String usageLimitId) {
        this.usageLimitId = usageLimitId;
    }

    public String getClusterIdentifier() {
        return clusterIdentifier;
    }

    public void setClusterIdentifier(String clusterIdentifier) {
        this.clusterIdentifier = clusterIdentifier;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getFeatureType() {
        return featureType;
    }

    public void setFeatureType(String featureType) {
        this.featureType = featureType;
    }

    public String getLimitType() {
        return limitType;
    }

    public void setLimitType(String limitType) {
        this.limitType = limitType;
    }

    public long getAmount() {
        return amount;
    }

    public void setAmount(long amount) {
        this.amount = amount;
    }

    public String getPeriod() {
        return period;
    }

    public void setPeriod(String period) {
        this.period = period;
    }

    public String getBreachAction() {
        return breachAction;
    }

    public void setBreachAction(String breachAction) {
        this.breachAction = breachAction;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }
}

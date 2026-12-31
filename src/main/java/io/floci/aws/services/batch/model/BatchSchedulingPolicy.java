package io.floci.aws.services.batch.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class BatchSchedulingPolicy {
    private String name;
    private String arn;
    private boolean quotaShare;
    private int shareDecaySeconds;
    private int computeReservation;
    private List<BatchShareAttributes> shareDistribution = new ArrayList<>();
    private String idleResourceAssignmentStrategy;
    private Map<String, String> tags = new HashMap<>();
    private String region;
    private String accountId;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getArn() {
        return arn;
    }

    public void setArn(String arn) {
        this.arn = arn;
    }

    public boolean isQuotaShare() {
        return quotaShare;
    }

    public void setQuotaShare(boolean quotaShare) {
        this.quotaShare = quotaShare;
    }

    public int getShareDecaySeconds() {
        return shareDecaySeconds;
    }

    public void setShareDecaySeconds(int shareDecaySeconds) {
        this.shareDecaySeconds = shareDecaySeconds;
    }

    public int getComputeReservation() {
        return computeReservation;
    }

    public void setComputeReservation(int computeReservation) {
        this.computeReservation = computeReservation;
    }

    public List<BatchShareAttributes> getShareDistribution() {
        return shareDistribution;
    }

    public void setShareDistribution(List<BatchShareAttributes> shareDistribution) {
        this.shareDistribution = shareDistribution != null ? shareDistribution : new ArrayList<>();
    }

    public String getIdleResourceAssignmentStrategy() {
        return idleResourceAssignmentStrategy;
    }

    public void setIdleResourceAssignmentStrategy(String idleResourceAssignmentStrategy) {
        this.idleResourceAssignmentStrategy = idleResourceAssignmentStrategy;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? tags : new HashMap<>();
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
    }
}

package io.floci.aws.services.rolesanywhere.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Profile {

    private String profileId;
    private String profileArn;
    private String name;
    private boolean requireInstanceProperties;
    private boolean enabled;
    private String createdBy;
    private String sessionPolicy;
    private List<String> roleArns = new ArrayList<>();
    private List<String> managedPolicyArns = new ArrayList<>();
    private String createdAt;
    private String updatedAt;
    private int durationSeconds;
    private boolean acceptRoleSessionName;
    private List<AttributeMapping> attributeMappings = new ArrayList<>();
    private String aliasName;
    private String aliasArn;
    @JsonIgnore
    private String previousAliasName;
    private TipConfiguration tipConfiguration;
    private Map<String, String> tags = new LinkedHashMap<>();

    public Profile() {
    }

    public String getProfileId() {
        return profileId;
    }

    public void setProfileId(String profileId) {
        this.profileId = profileId;
    }

    public String getProfileArn() {
        return profileArn;
    }

    public void setProfileArn(String profileArn) {
        this.profileArn = profileArn;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public boolean isRequireInstanceProperties() {
        return requireInstanceProperties;
    }

    public void setRequireInstanceProperties(boolean requireInstanceProperties) {
        this.requireInstanceProperties = requireInstanceProperties;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public String getSessionPolicy() {
        return sessionPolicy;
    }

    public void setSessionPolicy(String sessionPolicy) {
        this.sessionPolicy = sessionPolicy;
    }

    public List<String> getRoleArns() {
        return roleArns;
    }

    public void setRoleArns(List<String> roleArns) {
        this.roleArns = roleArns;
    }

    public List<String> getManagedPolicyArns() {
        return managedPolicyArns;
    }

    public void setManagedPolicyArns(List<String> managedPolicyArns) {
        this.managedPolicyArns = managedPolicyArns;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public String getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(String updatedAt) {
        this.updatedAt = updatedAt;
    }

    public int getDurationSeconds() {
        return durationSeconds;
    }

    public void setDurationSeconds(int durationSeconds) {
        this.durationSeconds = durationSeconds;
    }

    public boolean isAcceptRoleSessionName() {
        return acceptRoleSessionName;
    }

    public void setAcceptRoleSessionName(boolean acceptRoleSessionName) {
        this.acceptRoleSessionName = acceptRoleSessionName;
    }

    public List<AttributeMapping> getAttributeMappings() {
        return attributeMappings;
    }

    public void setAttributeMappings(List<AttributeMapping> attributeMappings) {
        this.attributeMappings = attributeMappings;
    }

    public String getAliasName() {
        return aliasName;
    }

    public void setAliasName(String aliasName) {
        this.aliasName = aliasName;
    }

    public String getAliasArn() {
        return aliasArn;
    }

    public void setAliasArn(String aliasArn) {
        this.aliasArn = aliasArn;
    }

    public String getPreviousAliasName() {
        return previousAliasName;
    }

    public void setPreviousAliasName(String previousAliasName) {
        this.previousAliasName = previousAliasName;
    }

    public TipConfiguration getTipConfiguration() {
        return tipConfiguration;
    }

    public void setTipConfiguration(TipConfiguration tipConfiguration) {
        this.tipConfiguration = tipConfiguration;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }
}

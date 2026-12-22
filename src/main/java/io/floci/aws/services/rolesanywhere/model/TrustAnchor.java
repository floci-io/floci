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
public class TrustAnchor {

    private String trustAnchorId;
    private String trustAnchorArn;
    private String name;
    private Source source;
    private boolean enabled;
    private String createdAt;
    private String updatedAt;
    private List<NotificationSettingDetail> notificationSettings = new ArrayList<>();
    private Map<String, String> tags = new LinkedHashMap<>();
    private String aliasName;
    private String aliasArn;
    @JsonIgnore
    private String previousAliasName;
    private Boolean crlDpRevocationEnabled;

    public TrustAnchor() {
    }

    public String getTrustAnchorId() {
        return trustAnchorId;
    }

    public void setTrustAnchorId(String trustAnchorId) {
        this.trustAnchorId = trustAnchorId;
    }

    public String getTrustAnchorArn() {
        return trustAnchorArn;
    }

    public void setTrustAnchorArn(String trustAnchorArn) {
        this.trustAnchorArn = trustAnchorArn;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Source getSource() {
        return source;
    }

    public void setSource(Source source) {
        this.source = source;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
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

    public List<NotificationSettingDetail> getNotificationSettings() {
        return notificationSettings;
    }

    public void setNotificationSettings(List<NotificationSettingDetail> notificationSettings) {
        this.notificationSettings = notificationSettings;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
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

    public Boolean getCrlDpRevocationEnabled() {
        return crlDpRevocationEnabled;
    }

    public void setCrlDpRevocationEnabled(Boolean crlDpRevocationEnabled) {
        this.crlDpRevocationEnabled = crlDpRevocationEnabled;
    }
}

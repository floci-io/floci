package io.floci.aws.services.rolesanywhere.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Subject {

    private String subjectId;
    private String subjectArn;
    private boolean enabled;
    private String x509Subject;
    private String lastSeenAt;
    private String createdAt;
    private String updatedAt;
    private List<CredentialSummary> credentials = new ArrayList<>();
    private List<InstanceProperty> instanceProperties = new ArrayList<>();

    public Subject() {
    }

    public String getSubjectId() {
        return subjectId;
    }

    public void setSubjectId(String subjectId) {
        this.subjectId = subjectId;
    }

    public String getSubjectArn() {
        return subjectArn;
    }

    public void setSubjectArn(String subjectArn) {
        this.subjectArn = subjectArn;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getX509Subject() {
        return x509Subject;
    }

    public void setX509Subject(String x509Subject) {
        this.x509Subject = x509Subject;
    }

    public String getLastSeenAt() {
        return lastSeenAt;
    }

    public void setLastSeenAt(String lastSeenAt) {
        this.lastSeenAt = lastSeenAt;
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

    public List<CredentialSummary> getCredentials() {
        return credentials;
    }

    public void setCredentials(List<CredentialSummary> credentials) {
        this.credentials = credentials;
    }

    public List<InstanceProperty> getInstanceProperties() {
        return instanceProperties;
    }

    public void setInstanceProperties(List<InstanceProperty> instanceProperties) {
        this.instanceProperties = instanceProperties;
    }
}

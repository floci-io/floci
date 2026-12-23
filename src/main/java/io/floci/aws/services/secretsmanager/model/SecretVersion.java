package io.floci.aws.services.secretsmanager.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SecretVersion {

    private String versionId;
    private String secretString;
    private String secretBinary;
    private List<String> versionStages;
    private Instant createdDate;
    private Instant lastAccessedDate;
    /**
     * The ARN of the key of the account that encrypts this version; null under the AWS managed key, and then left out
     * of what is stored, which stays as it was before versions recorded it.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String encryptionKeyArn;

    public SecretVersion() {
    }

    public String getVersionId() {
        return versionId;
    }

    public void setVersionId(String versionId) {
        this.versionId = versionId;
    }

    public String getSecretString() {
        return secretString;
    }

    public void setSecretString(String secretString) {
        this.secretString = secretString;
    }

    public String getSecretBinary() {
        return secretBinary;
    }

    public void setSecretBinary(String secretBinary) {
        this.secretBinary = secretBinary;
    }

    public List<String> getVersionStages() {
        return versionStages;
    }

    public void setVersionStages(List<String> versionStages) {
        this.versionStages = versionStages;
    }

    public Instant getCreatedDate() {
        return createdDate;
    }

    public void setCreatedDate(Instant createdDate) {
        this.createdDate = createdDate;
    }

    public Instant getLastAccessedDate() {
        return lastAccessedDate;
    }

    public void setLastAccessedDate(Instant lastAccessedDate) {
        this.lastAccessedDate = lastAccessedDate;
    }

    public String getEncryptionKeyArn() {
        return encryptionKeyArn;
    }

    public void setEncryptionKeyArn(String encryptionKeyArn) {
        this.encryptionKeyArn = encryptionKeyArn;
    }
}

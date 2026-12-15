package io.floci.aws.services.lambda.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * Represents a single published version of a Lambda layer.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class LambdaLayerVersion {

    private String layerName;
    private String layerArn;
    private String layerVersionArn;
    private long version;
    private String description;
    private String licenseInfo;
    private List<String> compatibleRuntimes;
    private List<String> compatibleArchitectures;
    private String createdDate;
    private long codeSizeBytes;
    private String codeSha256;
    private String codeLocalPath;
    private boolean archiveStored;
    /**
     * The statements of the version's resource-based policy, in the order they were added: null for a version no
     * permission was ever added to, empty for one whose every statement was removed, which Lambda tells apart ("No
     * policy is associated with the given resource." against "Layer version ... does not have any resource policy.").
     */
    private List<Map<String, Object>> policy;
    /** The policy's revision, new on each change of it; null for a version no permission was ever added to. */
    private String policyRevisionId;

    public LambdaLayerVersion() {
    }

    public List<Map<String, Object>> getPolicy() { return policy; }
    public void setPolicy(List<Map<String, Object>> policy) { this.policy = policy; }

    public String getPolicyRevisionId() { return policyRevisionId; }
    public void setPolicyRevisionId(String policyRevisionId) { this.policyRevisionId = policyRevisionId; }

    public boolean isArchiveStored() { return archiveStored; }
    public void setArchiveStored(boolean archiveStored) { this.archiveStored = archiveStored; }

    public String getLayerName() { return layerName; }
    public void setLayerName(String layerName) { this.layerName = layerName; }

    public String getLayerArn() { return layerArn; }
    public void setLayerArn(String layerArn) { this.layerArn = layerArn; }

    public String getLayerVersionArn() { return layerVersionArn; }
    public void setLayerVersionArn(String layerVersionArn) { this.layerVersionArn = layerVersionArn; }

    public long getVersion() { return version; }
    public void setVersion(long version) { this.version = version; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getLicenseInfo() { return licenseInfo; }
    public void setLicenseInfo(String licenseInfo) { this.licenseInfo = licenseInfo; }

    public List<String> getCompatibleRuntimes() { return compatibleRuntimes; }
    public void setCompatibleRuntimes(List<String> compatibleRuntimes) { this.compatibleRuntimes = compatibleRuntimes; }

    public List<String> getCompatibleArchitectures() { return compatibleArchitectures; }
    public void setCompatibleArchitectures(List<String> compatibleArchitectures) { this.compatibleArchitectures = compatibleArchitectures; }

    public String getCreatedDate() { return createdDate; }
    public void setCreatedDate(String createdDate) { this.createdDate = createdDate; }

    public long getCodeSizeBytes() { return codeSizeBytes; }
    public void setCodeSizeBytes(long codeSizeBytes) { this.codeSizeBytes = codeSizeBytes; }

    public String getCodeSha256() { return codeSha256; }
    public void setCodeSha256(String codeSha256) { this.codeSha256 = codeSha256; }

    public String getCodeLocalPath() { return codeLocalPath; }
    public void setCodeLocalPath(String codeLocalPath) { this.codeLocalPath = codeLocalPath; }
}

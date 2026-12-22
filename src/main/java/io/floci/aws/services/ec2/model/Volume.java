package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Volume {

    private String volumeId;
    private String volumeType;        // gp2, gp3, io1, io2, st1, sc1, standard
    private int size;                  // GiB
    private String state;             // creating, available, in-use, deleting, deleted, error
    private String availabilityZone;
    private boolean encrypted;
    private String kmsKeyId;          // the KMS key an encrypted volume was created with, as given; null when none
    // 0 for none, which Describe leaves out, and so does the volume's ec2:VolumeIops key that IAM reads from it.
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    private int iops;
    private Integer throughput;        // MiB/s; only meaningful for gp3 (null otherwise)
    private String snapshotId;
    private Instant createTime;
    private Boolean multiAttachEnabled;
    private String region;
    private List<Tag> tags = new ArrayList<>();
    private List<VolumeAttachment> attachments = new ArrayList<>();
    // The CreateVolume ClientToken and the request it came with, kept so a retry can be told
    // apart from another request that reuses the token.
    private String clientToken;
    private List<String> requestParameters = new ArrayList<>();
    private Map<String, String> requestTags = new LinkedHashMap<>();
    // The snapshot whose data is still to be copied into the volume's backing file; null once it is, and for a
    // volume made from none or from a snapshot that holds no data.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String restoreSnapshotId;

    public Volume() {}

    public String getVolumeId() { return volumeId; }
    public void setVolumeId(String volumeId) { this.volumeId = volumeId; }

    public String getVolumeType() { return volumeType; }
    public void setVolumeType(String volumeType) { this.volumeType = volumeType; }

    public int getSize() { return size; }
    public void setSize(int size) { this.size = size; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getAvailabilityZone() { return availabilityZone; }
    public void setAvailabilityZone(String availabilityZone) { this.availabilityZone = availabilityZone; }

    public boolean isEncrypted() { return encrypted; }
    public void setEncrypted(boolean encrypted) { this.encrypted = encrypted; }

    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }

    public int getIops() { return iops; }
    public void setIops(int iops) { this.iops = iops; }

    public Integer getThroughput() { return throughput; }
    public void setThroughput(Integer throughput) { this.throughput = throughput; }

    public String getSnapshotId() { return snapshotId; }
    public void setSnapshotId(String snapshotId) { this.snapshotId = snapshotId; }

    public Instant getCreateTime() { return createTime; }
    public void setCreateTime(Instant createTime) { this.createTime = createTime; }

    public Boolean getMultiAttachEnabled() { return multiAttachEnabled; }
    public void setMultiAttachEnabled(Boolean multiAttachEnabled) { this.multiAttachEnabled = multiAttachEnabled; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public List<Tag> getTags() { return tags; }
    public void setTags(List<Tag> tags) { this.tags = tags; }

    public List<VolumeAttachment> getAttachments() { return attachments; }
    public void setAttachments(List<VolumeAttachment> attachments) { this.attachments = attachments; }

    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }

    public String getRestoreSnapshotId() { return restoreSnapshotId; }
    public void setRestoreSnapshotId(String restoreSnapshotId) { this.restoreSnapshotId = restoreSnapshotId; }

    public List<String> getRequestParameters() { return requestParameters; }
    public void setRequestParameters(List<String> value) { requestParameters = new ArrayList<>(value); }

    public Map<String, String> getRequestTags() { return requestTags; }
    public void setRequestTags(Map<String, String> requestTags) { this.requestTags = requestTags; }
}

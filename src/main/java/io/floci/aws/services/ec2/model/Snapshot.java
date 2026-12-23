package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Snapshot {

    private String snapshotId;
    private String volumeId;
    private Integer volumeSize;
    private String ownerId;
    private String state = "completed";
    private String description;
    private Instant startTime;
    private String progress = "100%";
    private boolean encrypted;
    private String region;
    private List<Tag> tags = new ArrayList<>();
    /**
     * Whether Floci keeps the volume's data for this snapshot, so a volume made from it starts with that data. False
     * for a snapshot taken without volume block devices, of an instance's root volume, or by CreateImage, and for
     * every record stored before snapshots held data: a volume made from one of those starts empty.
     */
    private boolean holdsData;
    /** Why the snapshot is in the {@code error} state; null otherwise. */
    private String stateMessage;

    public Snapshot() {}

    public String getSnapshotId() { return snapshotId; }
    public void setSnapshotId(String snapshotId) { this.snapshotId = snapshotId; }

    public String getVolumeId() { return volumeId; }
    public void setVolumeId(String volumeId) { this.volumeId = volumeId; }

    public Integer getVolumeSize() { return volumeSize; }
    public void setVolumeSize(Integer volumeSize) { this.volumeSize = volumeSize; }

    public String getOwnerId() { return ownerId; }
    public void setOwnerId(String ownerId) { this.ownerId = ownerId; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public Instant getStartTime() { return startTime; }
    public void setStartTime(Instant startTime) { this.startTime = startTime; }

    public String getProgress() { return progress; }
    public void setProgress(String progress) { this.progress = progress; }

    public boolean isEncrypted() { return encrypted; }
    public void setEncrypted(boolean encrypted) { this.encrypted = encrypted; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public List<Tag> getTags() { return tags; }
    public void setTags(List<Tag> tags) { this.tags = tags; }
    public boolean isHoldsData() { return holdsData; }
    public void setHoldsData(boolean holdsData) { this.holdsData = holdsData; }
    public String getStateMessage() { return stateMessage; }
    public void setStateMessage(String stateMessage) { this.stateMessage = stateMessage; }
}

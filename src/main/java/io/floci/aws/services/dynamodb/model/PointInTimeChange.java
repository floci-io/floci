package io.floci.aws.services.dynamodb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;

/**
 * One item change to a table with point-in-time recovery enabled. {@code oldItem} is what the change
 * replaced, null when it created the item. With a {@code block} it stands for the changes packed in it, and has the
 * sequence and time of the oldest.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class PointInTimeChange {

    public static final int CURRENT_ITEM_KEY_VERSION = 1;

    private long sequence;
    private Instant time;
    private String itemKey;
    private JsonNode oldItem;
    private int itemKeyVersion;
    // Earliest time this history is complete from after a size cap dropped older changes.
    private Instant historyStartDateTime;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private PointInTimeBlock block;

    public PointInTimeChange() {
    }

    public PointInTimeChange(long sequence, Instant time, String itemKey, JsonNode oldItem) {
        this.sequence = sequence;
        this.time = time;
        this.itemKey = itemKey;
        this.oldItem = oldItem;
        this.itemKeyVersion = CURRENT_ITEM_KEY_VERSION;
    }

    public static PointInTimeChange ofBlock(long sequence, Instant time, PointInTimeBlock block) {
        PointInTimeChange change = new PointInTimeChange(sequence, time, null, null);
        change.block = block;
        return change;
    }

    public PointInTimeBlock getBlock() { return block; }
    public void setBlock(PointInTimeBlock block) { this.block = block; }

    public long getSequence() { return sequence; }
    public void setSequence(long sequence) { this.sequence = sequence; }

    public Instant getTime() { return time; }
    public void setTime(Instant time) { this.time = time; }

    public String getItemKey() { return itemKey; }
    public void setItemKey(String itemKey) { this.itemKey = itemKey; }

    public int getItemKeyVersion() { return itemKeyVersion; }
    public void setItemKeyVersion(int itemKeyVersion) { this.itemKeyVersion = itemKeyVersion; }

    public JsonNode getOldItem() { return oldItem; }
    // Jackson reads a stored null into a JsonNode as NullNode.
    public void setOldItem(JsonNode oldItem) { this.oldItem = oldItem != null && oldItem.isNull() ? null : oldItem; }

    public Instant getHistoryStartDateTime() { return historyStartDateTime; }
    public void setHistoryStartDateTime(Instant historyStartDateTime) {
        this.historyStartDateTime = historyStartDateTime;
    }
}

package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.HexFormat;
import java.util.NavigableMap;

/**
 * A text key that sorts like the key values in it: it starts with a partition, and each value follows as the hex
 * digits of its sortable bytes behind a separator. The separator sorts before every digit, so a value comes before
 * the longer ones it starts. The keys of the items of a table are built here, and in the package {@code v1} those of
 * the rows of its indexes too.
 */
public final class DynamoDbSortableKey {

    private static final char SEPARATOR = '#';
    // The next character after the separator, which sorts before every digit too.
    private static final char AFTER_SEPARATOR = '$';

    private static final int USUAL_VALUES = 200;

    private final StringBuilder text;

    public DynamoDbSortableKey(String partition) {
        this.text = new StringBuilder(partition.length() + USUAL_VALUES).append(partition);
    }

    /** Adds a key value. A missing one sorts before all others. */
    public DynamoDbSortableKey add(JsonNode value) {
        return add(value == null ? new byte[0] : DynamoDbKeyHash.bytesOf(value));
    }

    public DynamoDbSortableKey add(byte[] bytes) {
        text.append(SEPARATOR);
        HexFormat.of().formatHex(text, bytes);
        return this;
    }

    /** The position before or after every key that starts with the values added so far, this one included. */
    public String position(boolean before) {
        return before ? text() : text() + AFTER_SEPARATOR;
    }

    /** The key with a text at its end that tells it apart from an equal one. The text itself is not sortable. */
    public String textWith(String distinction) {
        return text() + SEPARATOR + distinction;
    }

    public String text() {
        return text.toString();
    }

    /** A read-only view of the entries between two positions, in the read direction from the first to the second. */
    public static <V> NavigableMap<String, V> range(NavigableMap<String, V> entries, String from, String to,
                                             boolean forward) {
        return Collections.unmodifiableNavigableMap(forward ? entries.subMap(from, true, to, false)
                : entries.subMap(to, true, from, false).descendingMap());
    }
}

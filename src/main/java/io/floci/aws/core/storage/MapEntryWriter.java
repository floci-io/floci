package io.floci.aws.core.storage;

import java.util.Map;
import java.util.function.Function;

/**
 * A store whose values are maps and that can persist one entry of a value without rewriting the
 * rest of it. A caller that changes a single entry of a large value (one DynamoDB item of a table)
 * uses these instead of {@link StorageBackend#put}, which hands the backend the whole value.
 *
 * @param <E> the type of one map entry's value
 */
public interface MapEntryWriter<E> {

    /** Sets {@code entryKey} in the map stored under {@code key}, creating the map when absent. */
    void putEntry(String key, String entryKey, E entryValue);

    /** Removes {@code entryKey} from the map stored under {@code key}; a missing map stays missing. */
    void removeEntry(String key, String entryKey);

    /**
     * For a caller that has every map itself, in another form: from now on the store keeps only the keys of the
     * entries, and asks for the map when it writes or returns some of it.
     *
     * @param maps the map of a key as it is now, or {@code null} when it is gone. It can be ahead of the entries the
     *             store was told of, never behind
     */
    void keepOnlyKeys(Function<String, Map<String, E>> maps);
}

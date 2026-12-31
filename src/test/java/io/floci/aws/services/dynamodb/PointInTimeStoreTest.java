package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import org.xerial.snappy.SnappyInputStream;
import org.xerial.snappy.SnappyOutputStream;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** The answers are the same whether no change is packed, some are or all. The blocks are compressed with Snappy here. */
@ParameterizedClass
@ValueSource(ints = {Integer.MAX_VALUE, 250, 1})
class PointInTimeStoreTest {

    private static final Instant START = Instant.parse("2026-02-15T10:00:00Z");

    private final InMemoryStorage<String, PointInTimeChange> backend = new InMemoryStorage<>();
    private final PointInTimeHistory history = new PointInTimeHistory("000000000000", "us-east-1::Items");
    private final PointInTimeStore store;

    PointInTimeStoreTest(int blockBytes) {
        store = new PointInTimeStore(backend, "000000000000", false, new SnappyCompression(), blockBytes);
        record(1, "a", null);
        record(2, "b", null);
        record(3, "a", "a1");
        record(4, "c", null);
        record(5, "b", "b1");
        record(6, "a", "a2");
        record(7, "a", "a3");
    }

    @Test
    void theFirstChangeOfEachItemAfterATimeIsFound() {
        PointInTimeStore.FirstChanges changes = store.firstChangesAfter(START.plusSeconds(3), history.entriesFrom(0));

        assertEquals(Map.of("a", 5L, "b", 4L, "c", 3L), changes.firstAfter().entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().getSequence())));
        assertEquals(Set.of(), changes.unchangedSince());
        assertEquals(item("a2"), changes.firstAfter().get("a").getOldItem());
    }

    @Test
    void itemsWithoutALaterChangeAreNamed() {
        PointInTimeStore.FirstChanges changes = store.firstChangesAfter(START.plusSeconds(6), history.entriesFrom(0));

        assertEquals(Set.of("a"), changes.firstAfter().keySet());
        assertEquals(Set.of("b", "c"), changes.unchangedSince());
    }

    @Test
    void changesAreReadFromATimeAndFromASequence() {
        assertEquals(List.of(3L, 4L, 5L, 6L),
                sequences(store.changesFrom(START.plusSeconds(4), history.entriesFrom(0))));
        assertEquals(List.of(4L, 5L, 6L), sequences(store.changesFrom(4, history)));
        assertEquals(List.of(), sequences(store.changesFrom(7, history)));
    }

    @Test
    void aStoredHistoryIsLoadedAsItWas() {
        PointInTimeHistory loaded = store.load().iterator().next();

        assertEquals("000000000000", loaded.accountId());
        assertEquals("us-east-1::Items", loaded.storageKey());
        assertEquals(7, loaded.nextSequence());
        assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 5L, 6L), sequences(store.changesFrom(0, loaded)));
        assertNotNull(loaded.newest());
    }

    @Test
    void deletedEntriesLeaveNothingBehind() {
        store.delete(history, history.entriesFrom(0));

        assertEquals(Set.of(), backend.keys());
    }

    private void record(int second, String itemKey, String oldValue) {
        history.record(START.plusSeconds(second), itemKey, oldValue == null ? null : item(oldValue));
        store.saveNewest(history, List.of());
        store.packFullBlock(history);
    }

    private static final class SnappyCompression implements BlockCompression {
        @Override
        public OutputStream compress(OutputStream block) {
            return new SnappyOutputStream(block);
        }

        @Override
        public InputStream decompress(InputStream block) throws IOException {
            return new SnappyInputStream(block);
        }
    }

    private static JsonNode item(String value) {
        return JacksonConfig.jsonMapper().readTree("{\"v\": {\"S\": \"" + value + "\"}}");
    }

    private static List<Long> sequences(Iterable<PointInTimeChange> changes) {
        List<Long> sequences = new ArrayList<>();
        changes.forEach(change -> sequences.add(change.getSequence()));
        return sequences;
    }
}

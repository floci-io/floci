package io.floci.aws.core.storage;

import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageJson;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalFormat;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins the bytes of the WAL records {@link WalStorage#apply} writes: a batch of puts is the {@code 0x03}
 * record and a batch of deletes the {@code 0x04} record that {@code putAllAtomically} and
 * {@code deleteAllAtomically} wrote before {@code apply} existed, byte for byte.
 */
class WalStorageApplyRecordTest {

    private static final TypeReference<Map<String, Integer>> TYPE = new TypeReference<>() {};
    private static final HexFormat HEX = HexFormat.of();

    // Written by putAllAtomically / deleteAllAtomically before apply existed, for the same input.
    private static final String PUT_ONE = "0300000007bf636b657901ff";
    private static final String DELETE_ONE = "040000000581636b6579";
    private static final String ACCOUNT_PUT_ONE = "0300000017bf713131313131313131313131312f6e616d6519012cff";
    private static final String ACCOUNT_DELETE_ONE = "040000001381713131313131313131313131312f6e616d65";

    @TempDir
    Path directory;

    private Path log;
    private WalStorage<String, Integer> store;

    @BeforeEach
    void open() {
        log = directory.resolve("data.wal");
        store = new WalStorage<>(directory.resolve("data.json"), log, TYPE, Long.MAX_VALUE, WalDialect.AWS_CBOR);
        store.load();
    }

    @AfterEach
    void close() {
        store.shutdown();
    }

    @Test
    void aSinglePutAndASingleDeleteKeepTheirRecords() throws Exception {
        assertEquals(PUT_ONE, HEX.formatHex(appended(() -> store.apply(StorageBatch.puts(Map.of("key", 1))))));
        assertEquals(DELETE_ONE, HEX.formatHex(appended(() -> store.apply(StorageBatch.deletes(Set.of("key"))))));
    }

    @Test
    void theAccountViewKeepsItsRecords() throws Exception {
        AccountAwareStorageBackend<Integer> accounts = new AccountAwareStorageBackend<>(store, null, "111111111111");
        assertEquals(ACCOUNT_PUT_ONE, HEX.formatHex(appended(() -> accounts.putAllAtomically(Map.of("name", 300)))));
        assertEquals(ACCOUNT_DELETE_ONE, HEX.formatHex(appended(() -> accounts.deleteAllAtomically(Set.of("name")))));
    }

    /**
     * A record of several entries holds them in {@code Map.copyOf} / {@code Set.copyOf} order, which the JVM
     * salts per run, so it cannot be pinned as constant bytes. It is decoded and compared with the batch, and
     * compared byte for byte with the frame the code before {@code apply} built in this run: the copy of the
     * caller's batch, encoded as CBOR, behind its op byte and length.
     */
    @Test
    void aBatchOfSeveralEntriesIsTheFrameTheLegacyCodeBuilt() throws Exception {
        Map<String, Integer> puts = new LinkedHashMap<>();
        Set<String> deletes = new LinkedHashSet<>();
        for (int i = 0; i < 40; i++) {
            puts.put("key-" + i, i * 1000);
            if (i % 3 == 0) {
                deletes.add("key-" + i);
            }
        }
        ObjectMapper cbor = StorageJson.cborMapper();

        byte[] putRecord = appended(() -> store.apply(StorageBatch.puts(puts)));
        assertEquals(WalFormat.OP_BATCH, putRecord[0]);
        assertEquals(puts, cbor.readValue(payload(putRecord), TYPE));
        assertArrayEquals(frame(WalFormat.OP_BATCH, cbor.writeValueAsBytes(Map.copyOf(puts))), putRecord);
        assertArrayEquals(putRecord, appended(() -> store.putAllAtomically(puts)));

        byte[] deleteRecord = appended(() -> store.apply(StorageBatch.deletes(deletes)));
        assertEquals(WalFormat.OP_DELETE_BATCH, deleteRecord[0]);
        assertEquals(deletes, Set.copyOf(cbor.readValue(payload(deleteRecord), new TypeReference<List<String>>() {})));
        assertArrayEquals(frame(WalFormat.OP_DELETE_BATCH, cbor.writeValueAsBytes(Set.copyOf(deletes))), deleteRecord);
        assertArrayEquals(deleteRecord, appended(() -> store.deleteAllAtomically(deletes)));
    }

    /** Through the account view, the frame is the copy of the prefixed batch in the caller's order. */
    @Test
    void theAccountViewWritesTheFrameTheLegacyCodeBuiltForSeveralEntries() throws Exception {
        AccountAwareStorageBackend<Integer> accounts = new AccountAwareStorageBackend<>(store, null, "111111111111");
        Map<String, Integer> puts = new LinkedHashMap<>();
        Map<String, Integer> prefixedPuts = new LinkedHashMap<>();
        Set<String> deletes = new LinkedHashSet<>();
        Set<String> prefixedDeletes = new LinkedHashSet<>();
        for (int i = 0; i < 40; i++) {
            puts.put("name-" + i, i);
            prefixedPuts.put("111111111111/name-" + i, i);
            if (i % 2 == 0) {
                deletes.add("name-" + i);
                prefixedDeletes.add("111111111111/name-" + i);
            }
        }
        ObjectMapper cbor = StorageJson.cborMapper();

        byte[] putRecord = appended(() -> accounts.putAllAtomically(puts));
        assertEquals(prefixedPuts, cbor.readValue(payload(putRecord), TYPE));
        assertArrayEquals(frame(WalFormat.OP_BATCH, cbor.writeValueAsBytes(Map.copyOf(prefixedPuts))), putRecord);

        byte[] deleteRecord = appended(() -> accounts.deleteAllAtomically(deletes));
        assertArrayEquals(frame(WalFormat.OP_DELETE_BATCH, cbor.writeValueAsBytes(Set.copyOf(prefixedDeletes))),
                deleteRecord);
    }

    private static byte[] payload(byte[] record) {
        int length = ByteBuffer.wrap(record, 1, Integer.BYTES).getInt();
        assertEquals(record.length - 1 - Integer.BYTES, length);
        return Arrays.copyOfRange(record, 1 + Integer.BYTES, record.length);
    }

    private byte[] appended(Runnable write) throws Exception {
        int before = Files.exists(log) ? Files.readAllBytes(log).length : 0;
        write.run();
        byte[] after = Files.readAllBytes(log);
        return Arrays.copyOfRange(after, before, after.length);
    }

    private static byte[] frame(byte op, byte[] payload) {
        return ByteBuffer.allocate(1 + Integer.BYTES + payload.length).put(op).putInt(payload.length).put(payload).array();
    }
}

package io.floci.aws.core.storage;

import io.floci.core.storage.StorageException;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalFormat;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WalStorageWriteFailureTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    @TempDir
    Path directory;

    /** The writes that fail loudly; a delete is best effort (see the delete tests below). */
    enum Mutation { PUT, PUT_ALL }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aMissingWriterRejectsMutations(Mutation mutation) {
        WalStorage<String, String> store = store();
        try {
            assertThrows(StorageException.class, () -> mutate(store, mutation));
            assertTrue(store.keys().isEmpty());
        } finally {
            store.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aWriterFlushFailureDoesNotPublishTheMutation(Mutation mutation) throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        try {
            store.put("keep", "old");
            replaceWriter(store, new DataOutputStream(OutputStream.nullOutputStream()) {
                @Override
                public void flush() throws IOException {
                    throw new IOException("synthetic flush failure");
                }
            });
            assertThrows(UncheckedIOException.class, () -> mutate(store, mutation));
            assertOldValue(store);
        } finally {
            store.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void anUnwritableLogDoesNotPublishAndCanBeRetried(Mutation mutation) throws IOException {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        Path savedLog = directory.resolve("retained.wal");
        try {
            store.put("keep", "old");
            Files.move(log, savedLog);
            Files.createDirectory(log);
            try {
                assertThrows(UncheckedIOException.class, () -> mutate(store, mutation));
                assertOldValue(store);
            } finally {
                Files.delete(log);
                Files.move(savedLog, log);
            }
            mutate(store, mutation);
            Map<String, String> replayed = WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR);
            assertEquals("new", replayed.get("keep"));
        } finally {
            store.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aClosedWriterDoesNotPublishAndCanBeRetried(Mutation mutation) throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("keep", "old");
            currentWriter(store).close();
            assertThrows(UncheckedIOException.class, () -> mutate(store, mutation));
            assertOldValue(store);
            mutate(store, mutation);
            Map<String, String> replayed = WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR);
            assertEquals("new", replayed.get("keep"));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void aFailedBufferedRollbackRejectsLaterWritesAndPreservesTheRecoveryLog() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        Path retained = directory.resolve("retained.wal");
        try {
            store.put("keep", "old");
            byte[] committedLog = Files.readAllBytes(log);
            replaceWriter(store, new DataOutputStream(OutputStream.nullOutputStream()) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    Files.move(log, retained);
                    Files.createDirectory(log);
                    throw new IOException("synthetic write failure with unavailable rollback path");
                }
            });
            UncheckedIOException failure = assertThrows(UncheckedIOException.class, () -> store.put("keep", "new"));
            assertEquals(1, failure.getCause().getSuppressed().length);
            assertOldValue(store);
            assertThrows(StorageException.class, () -> store.put("later", "unsafe"));
            store.flush();
            assertTrue(Files.notExists(directory.resolve("snapshot.json")));
            assertArrayEquals(committedLog, Files.readAllBytes(retained));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void aRepeatedWriterExceptionStillPropagatesTheOriginalFailure() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        IOException original = new IOException("synthetic repeated writer failure");
        try {
            store.put("keep", "old");
            replaceWriter(store, new DataOutputStream(OutputStream.nullOutputStream()) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    throw original;
                }

                @Override
                public void close() throws IOException {
                    throw original;
                }
            });
            UncheckedIOException failure = assertThrows(UncheckedIOException.class, () -> store.put("keep", "new"));
            assertSame(original, failure.getCause());
            assertOldValue(store);
            assertThrows(StorageException.class, () -> store.put("later", "unsafe"));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void anUnserializableValueIsNotPublished() {
        WalStorage<String, Object> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), new TypeReference<>() {}, Long.MAX_VALUE, WalDialect.AWS_CBOR);
        store.load();
        try {
            assertThrows(UncheckedIOException.class, () -> store.put("bad", new BrokenValue()));
            assertTrue(store.keys().isEmpty());
        } finally {
            store.shutdown();
        }
    }

    @Test
    void anUnserializableBatchPublishesNoneOfItsValues() {
        WalStorage<String, Object> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), new TypeReference<>() {}, Long.MAX_VALUE, WalDialect.AWS_CBOR);
        store.load();
        try {
            store.put("keep", "old");
            assertThrows(UncheckedIOException.class,
                    () -> store.putAll(Map.of("keep", "new", "bad", new BrokenValue())));
            assertEquals("old", store.get("keep").orElseThrow());
            assertTrue(store.get("bad").isEmpty());
        } finally {
            store.shutdown();
        }
    }

    @Test
    void ordinaryWritesKeepTheLegacyRecordLayout() throws IOException {
        WalStorage<String, String> store = store();
        store.load();
        try {
            store.put("a", "1");
            store.putAll(Map.of("b", "2", "c", "3"));
            store.delete("a");
            List<Integer> operations = new ArrayList<>();
            try (DataInputStream input = new DataInputStream(Files.newInputStream(directory.resolve("data.wal")))) {
                // floci-core's version 1 header comes first; the records after it keep their layout.
                assertArrayEquals(WalFormat.header(), input.readNBytes(WalFormat.HEADER_LENGTH));
                while (input.available() > 0) {
                    int operation = input.readUnsignedByte();
                    operations.add(operation);
                    input.skipNBytes(input.readInt());
                    if (operation == 1) {
                        input.skipNBytes(input.readInt());
                    }
                }
            }
            assertEquals(List.of(1, 1, 1, 2), operations);
            assertEquals(Map.of("b", "2", "c", "3"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), directory.resolve("data.wal"), STRINGS, WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aPartialBufferedWriteRollsBackAndAllowsARetry(Mutation mutation) throws Exception {
        assertBufferedFailureRollsBack(mutation, false);
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aFlushFailureRollsBackAndAllowsARetry(Mutation mutation) throws Exception {
        assertBufferedFailureRollsBack(mutation, true);
    }

    private void assertBufferedFailureRollsBack(Mutation mutation, boolean failFlush) throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("keep", "old");
            byte[] committedLog = Files.readAllBytes(log);
            AtomicBoolean failNext = new AtomicBoolean(true);
            OutputStream output = Files.newOutputStream(log, StandardOpenOption.APPEND);
            replaceWriter(store, new DataOutputStream(new BufferedOutputStream(new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    output.write(value);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (!failFlush && failNext.getAndSet(false)) {
                        output.write(bytes, offset, Math.min(3, length));
                        throw new IOException("synthetic partial buffered write failure");
                    }
                    output.write(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    assertOldValue(store);
                    output.flush();
                    if (failFlush && failNext.getAndSet(false)) {
                        throw new IOException("synthetic flush failure after writing the record");
                    }
                }

                @Override
                public void close() throws IOException {
                    output.close();
                }
            })));
            UncheckedIOException failure = assertThrows(UncheckedIOException.class, () -> mutate(store, mutation));
            assertTrue(failure.getCause().getMessage().contains("synthetic"));
            assertOldValue(store);
            assertArrayEquals(committedLog, Files.readAllBytes(log));
            assertEquals(Map.of("keep", "old"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));
            mutate(store, mutation);
            Map<String, String> replayed = WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR);
            assertEquals("new", replayed.get("keep"));
        } finally {
            store.shutdown();
        }
    }

    /** A revoked credential must stay revoked when its removal cannot be logged. */
    @Test
    void aDeleteThatCannotBeLoggedIsKeptAndLoggedAheadOfTheNextWrite() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("revoked", "credential");
            currentWriter(store).close();
            assertDoesNotThrow(() -> store.delete("revoked"));
            assertTrue(store.get("revoked").isEmpty());
            assertEquals(Map.of("revoked", "credential"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));

            store.put("other", "value");
            assertEquals(Map.of("other", "value"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    /** A delete torn by a partial write, or written but not flushed, leaves no record behind and stays removed. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDeleteWhoseRecordFailsMidWriteIsRolledBackAndLoggedAheadOfTheNextWrite(boolean failFlush) throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("revoked", "credential");
            byte[] committedLog = Files.readAllBytes(log);
            AtomicBoolean failNext = new AtomicBoolean(true);
            OutputStream output = Files.newOutputStream(log, StandardOpenOption.APPEND);
            replaceWriter(store, new DataOutputStream(new BufferedOutputStream(new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    output.write(value);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (!failFlush && failNext.getAndSet(false)) {
                        output.write(bytes, offset, Math.min(3, length));
                        throw new IOException("synthetic partial buffered write failure");
                    }
                    output.write(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    output.flush();
                    if (failFlush && failNext.getAndSet(false)) {
                        throw new IOException("synthetic flush failure after writing the record");
                    }
                }

                @Override
                public void close() throws IOException {
                    output.close();
                }
            })));
            assertDoesNotThrow(() -> store.delete("revoked"));
            assertTrue(store.get("revoked").isEmpty());
            assertArrayEquals(committedLog, Files.readAllBytes(log));
            assertEquals(Map.of("revoked", "credential"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));

            store.put("other", "value");
            assertEquals(Map.of("other", "value"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void aDeleteThatCannotBeLoggedIsSavedByTheNextCompaction() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("revoked", "credential");
            currentWriter(store).close();
            store.delete("revoked");
            store.flush();
            assertTrue(WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS,
                    WalDialect.AWS_CBOR).isEmpty());
        } finally {
            store.shutdown();
        }
    }

    private WalStorage<String, String> store() {
        return new WalStorage<>(directory.resolve("snapshot.json"), directory.resolve("data.wal"),
                STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR);
    }

    private void mutate(WalStorage<String, String> store, Mutation mutation) {
        switch (mutation) {
            case PUT -> store.put("keep", "new");
            case PUT_ALL -> store.putAll(Map.of("keep", "new", "added", "value"));
        }
    }

    private void assertOldValue(WalStorage<String, String> store) {
        assertEquals("old", store.get("keep").orElseThrow());
        assertTrue(store.get("added").isEmpty());
    }

    private DataOutputStream currentWriter(WalStorage<?, ?> store) throws Exception {
        Field field = WalStorage.class.getDeclaredField("walWriter");
        field.setAccessible(true);
        return (DataOutputStream) field.get(store);
    }

    private void replaceWriter(WalStorage<?, ?> store, DataOutputStream replacement) throws Exception {
        Field field = WalStorage.class.getDeclaredField("walWriter");
        field.setAccessible(true);
        ((DataOutputStream) field.get(store)).close();
        field.set(store, replacement);
    }

    public static class BrokenValue {
        public String getValue() {
            throw new IllegalStateException("synthetic serialization failure");
        }
    }
}

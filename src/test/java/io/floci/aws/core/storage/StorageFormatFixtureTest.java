package io.floci.aws.core.storage;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.ExportDescription;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalFormat;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

import static io.floci.aws.core.storage.StorageFormatScenarios.ACCOUNT;
import static io.floci.aws.core.storage.StorageFormatScenarios.INTERVAL_MS;
import static io.floci.aws.core.storage.StorageFormatScenarios.OTHER_ACCOUNT;
import static io.floci.aws.core.storage.StorageFormatScenarios.SCOPED_RECORDS;
import static io.floci.aws.core.storage.StorageFormatScenarios.STRINGS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins what the file storages keep on disk with files written by the Jackson 2 code.
 *
 * <p>The files under {@code src/test/resources/storage/} were produced by
 * {@link StorageFormatScenarios#writeAll} with the Jackson 2 mappers: write-ahead logs (PUT, DELETE,
 * BATCH and DELETE_BATCH records, Jackson CBOR) with their JSON snapshot, persistent and hybrid JSON
 * files, and the shard files and CBOR journal of partitioned stores. The records are real stored
 * models (Secrets Manager secrets, SQS messages, S3 object metadata, DynamoDB items and export
 * descriptions) with instants, nulls, BigDecimals and byte arrays, in two accounts and under an
 * unprefixed pre-multi-account key. {@code persistent/scoped-records.json} came later, written by the
 * Jackson 3 code through the storage factory, and pins the keys an account store keeps: account-prefixed,
 * Region-scoped and unprefixed.
 *
 * <p>Each file is read back with today's code, and the same operations are run again with today's
 * code and must write the same bytes (for JSON, the same lines: see {@link #jsonLines}). The fixtures
 * must stay byte for byte: if a change makes these tests fail, it changes the format existing users
 * have on disk; never regenerate them to make it pass.
 */
class StorageFormatFixtureTest {

    /** Reads fixture JSON for comparison only; it never writes. */
    private static final ObjectMapper TREE_READER = JacksonConfig.jsonMapper();

    private static final Map<String, String> FIXTURES = new TreeMap<>(Map.ofEntries(
            Map.entry("hybrid/sqs-messages.json",
                    "f985b56a94fbba50ca319d23be0d5aa562034a05320f29ecc131dd11c5754341"),
            Map.entry("partitioned/dynamodb-items/000000000000_us-east-1_Orders-ccccdf128b7c333b.0-of-4.json",
                    "945c454a5d0c095bf4b462bcfa35b5118bf142976de2cb889e73f92a91c6da48"),
            Map.entry("partitioned/dynamodb-items/000000000000_us-east-1_Orders-ccccdf128b7c333b.3-of-4.json",
                    "dd44fd165662ec142780d94f113bc57e0f7884f3aaac9fffd9c5a1d8644fdd34"),
            Map.entry("partitioned/dynamodb-items/000000000000_us-east-1_Users-85f316853b726783.1-of-4.json",
                    "bf0b8b205fecc3f2428ad639ce9424fcda33679aa5e9da4922cb9bf79315fcf7"),
            Map.entry("partitioned/dynamodb-items/000000000000_us-east-1_Users-85f316853b726783.2-of-4.json",
                    "4707c7d032111fda9d03d09ead26e26b596af3efaea2e026a82ea1d738bdac0b"),
            Map.entry("partitioned/dynamodb-items/journal.wal",
                    "0f45a6a0a8818e1c9c8fe78fdb2c2c142cc3681990cc87db14c957499816a870"),
            Map.entry("partitioned/sqs-messages/000000000000_us-east-1_orders.fifo-980c8bff267d4b54.json",
                    "e65ce1d8cf312dcc509f24c5dcc1026d6d573bb5218c371218d2dc8b48ea507f"),
            Map.entry("partitioned/sqs-messages/journal.wal",
                    "bac46b4d6d323a29cd968ed79643726084e27e97ab2723fc97728fa1e83f8801"),
            Map.entry("persistent/dynamodb-exports.json",
                    "dca2f5da5404e6c4200e66872a93f80731841031d4c3ee1b068848e42231c9ff"),
            Map.entry("persistent/s3-objects.json",
                    "ab0dc5cf83e5674d204c65a3ad087baf41f5e99c24b459ed8505ffbb926fe960"),
            Map.entry("persistent/scoped-records.json",
                    "cded434b9b9ce3e2fb2a7a5a2750cdf85456e06f6373ec832575973862f6ad65"),
            Map.entry("wal/dynamodb-exports.wal",
                    "154966f7b1ac2fee37712a8ce76526e276d501ccc32cc3a2012c3c729ea7db0c"),
            Map.entry("wal/secrets-snapshot.json",
                    "297dcd5ab28c8bb2938c378e44ce24d7c15737dfec3f5f5bc60edeed88252a40"),
            Map.entry("wal/secrets.wal",
                    "9bb152f95e9814b6e77e5ffa4b72b1373bfb7d96b47ba2cb89e9c563342d8931"),
            Map.entry("wal/sqs-messages.wal",
                    "82467c7bbd2dbfdadd48c310169c8ec7e67096662bdeee089ad791ed3d04f9ee")
    ));

    @TempDir
    Path temp;

    @Test
    void fixturesAreUnchanged() throws Exception {
        Path root = resourceRoot();
        List<String> present;
        try (Stream<Path> files = Files.walk(root)) {
            present = files.filter(Files::isRegularFile).map(file -> root.relativize(file).toString().replace('\\', '/'))
                    .sorted().toList();
        }
        assertEquals(List.copyOf(FIXTURES.keySet()), present);
        for (Map.Entry<String, String> fixture : FIXTURES.entrySet()) {
            assertEquals(fixture.getValue(), sha256(fixtureBytes(fixture.getKey())), fixture.getKey());
        }
    }

    @Test
    void secretsLogReplaysOverItsSnapshot() {
        WalStorage<String, Secret> store = new WalStorage<>(install("wal/secrets-snapshot.json"),
                install("wal/secrets.wal"), StorageFormatScenarios.SECRETS, INTERVAL_MS, WalDialect.AWS_CBOR);
        try {
            store.load();
            assertThat(contents(store)).usingRecursiveComparison()
                    .isEqualTo(new TreeMap<>(StorageFormatScenarios.secretsWalContents()));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void secretsSnapshotAloneHoldsTheCompactedSecrets() {
        WalStorage<String, Secret> store = new WalStorage<>(install("wal/secrets-snapshot.json"),
                temp.resolve("absent.wal"), StorageFormatScenarios.SECRETS, INTERVAL_MS, WalDialect.AWS_CBOR);
        try {
            store.load();
            Map<String, Secret> expected = new TreeMap<>();
            expected.put(ACCOUNT + "/alpha", StorageFormatScenarios.secret("alpha"));
            expected.put(ACCOUNT + "/zeta", StorageFormatScenarios.minimalSecret("zeta"));
            assertThat(contents(store)).usingRecursiveComparison().isEqualTo(expected);
        } finally {
            store.shutdown();
        }
    }

    @Test
    void accountScopedLogReadsAnUnprefixedKeyInTheDefaultAccount() {
        WalStorage<String, Secret> wal = new WalStorage<>(install("wal/secrets-snapshot.json"),
                install("wal/secrets.wal"), StorageFormatScenarios.SECRETS, INTERVAL_MS, WalDialect.AWS_CBOR);
        AccountAwareStorageBackend<Secret> store = new AccountAwareStorageBackend<>(wal, null, ACCOUNT);
        try {
            store.load();
            assertThat(store.keys()).containsExactlyInAnyOrder("alpha");
            assertThat(store.get("legacy-gamma")).get().usingRecursiveComparison()
                    .isEqualTo(StorageFormatScenarios.minimalSecret("legacy-gamma"));
            assertThat(wal.keys()).contains(ACCOUNT + "/legacy-gamma").doesNotContain("legacy-gamma");
            assertThat(store.getForAccount(OTHER_ACCOUNT, "delta")).get().usingRecursiveComparison()
                    .isEqualTo(StorageFormatScenarios.secret("delta"));
        } finally {
            wal.shutdown();
        }
    }

    @Test
    void messagesLogReplays() {
        WalStorage<String, List<Message>> store = new WalStorage<>(temp.resolve("snapshot.json"),
                install("wal/sqs-messages.wal"), StorageFormatScenarios.MESSAGES, INTERVAL_MS, WalDialect.AWS_CBOR);
        try {
            store.load();
            assertThat(contents(store)).usingRecursiveComparison()
                    .isEqualTo(new TreeMap<>(StorageFormatScenarios.messagesContents()));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void exportsLogReplaysBigDecimalsExactly() {
        WalStorage<String, ExportDescription> store = new WalStorage<>(temp.resolve("snapshot.json"),
                install("wal/dynamodb-exports.wal"), StorageFormatScenarios.EXPORTS, INTERVAL_MS, WalDialect.AWS_CBOR);
        try {
            store.load();
            assertExports(contents(store));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void persistentObjectsLoadInEveryAccount() {
        PersistentStorage<String, S3Object> file = new PersistentStorage<>(install("persistent/s3-objects.json"),
                StorageFormatScenarios.OBJECTS);
        file.load();
        assertThat(contents(file)).usingRecursiveComparison()
                .isEqualTo(new TreeMap<>(StorageFormatScenarios.objectsContents()));

        AccountAwareStorageBackend<S3Object> store = new AccountAwareStorageBackend<>(file, null, ACCOUNT);
        assertThat(store.get("bucket-a/legacy.txt")).get().usingRecursiveComparison()
                .isEqualTo(StorageFormatScenarios.objectsContents().get("bucket-a/legacy.txt"));
        assertThat(file.keys()).contains(ACCOUNT + "/bucket-a/legacy.txt").doesNotContain("bucket-a/legacy.txt");
        assertTrue(store.getForAccount(OTHER_ACCOUNT, "bucket-b/docs/report.pdf").isPresent());
    }

    @Test
    void persistentExportsLoadBigDecimalsExactly() {
        PersistentStorage<String, ExportDescription> file = new PersistentStorage<>(
                install("persistent/dynamodb-exports.json"), StorageFormatScenarios.EXPORTS);
        file.load();
        assertExports(contents(file));
    }

    @Test
    void hybridMessagesLoad() {
        HybridStorage<String, List<Message>> store = new HybridStorage<>(install("hybrid/sqs-messages.json"),
                StorageFormatScenarios.MESSAGES, INTERVAL_MS);
        try {
            store.load();
            assertThat(contents(store)).usingRecursiveComparison()
                    .isEqualTo(new TreeMap<>(StorageFormatScenarios.messagesContents()));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void partitionedItemsReplayTheJournalOverTheShards() {
        Path directory = installTree("partitioned/dynamodb-items");
        PartitionedFileStorage<JsonNode> store = new PartitionedFileStorage<>(directory, (Path) null,
                JsonNode.class, 4, PartitionedFileStorage.Mode.JOURNAL, INTERVAL_MS);
        try {
            store.load();
            assertEquals(new TreeMap<>(StorageFormatScenarios.itemsContents()), contents(store));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void partitionedMessagesReadEpochSecondInstants() {
        Path directory = installTree("partitioned/sqs-messages");
        PartitionedFileStorage<Message> store = new PartitionedFileStorage<>(directory, (Path) null,
                Message.class, 1, PartitionedFileStorage.Mode.JOURNAL, INTERVAL_MS);
        try {
            store.load();
            Map<String, Message> expected = new TreeMap<>();
            for (Message message : StorageFormatScenarios.messagesContents().get(StorageFormatScenarios.SQS_QUEUE)) {
                expected.put(message.getMessageId(), message);
            }
            assertThat(new TreeMap<>(store.get(StorageFormatScenarios.SQS_QUEUE).orElseThrow()))
                    .usingRecursiveComparison().isEqualTo(expected);
        } finally {
            store.shutdown();
        }
    }

    /**
     * A service's account store, opened through the storage factory over a data directory as the
     * current release writes it, reads every key where it was written: account-prefixed keys in their account,
     * Region-scoped keys in their Region, and unprefixed keys from before multi-account support in the
     * default account (and the default Region). Reads of scoped keys leave the file as it was; reading
     * an unprefixed key moves it under the default account's prefix, and nothing else.
     */
    @Test
    void factoryStoreReadsAccountRegionAndLegacyKeysWhereTheyWereWritten() throws IOException {
        byte[] written = fixtureBytes("persistent/" + SCOPED_RECORDS);
        Path data = temp.resolve("data");
        Path file = data.resolve(SCOPED_RECORDS);
        Files.createDirectories(data);
        Files.write(file, written);

        StorageFactory factory = StorageFactories.open(data, "persistent", ACCOUNT);
        try {
            AccountAwareStorageBackend<String> store = factory.create("appconfig", SCOPED_RECORDS, STRINGS);
            assertEquals(new TreeMap<>(StorageFormatScenarios.scopedRecordsContents()),
                    new TreeMap<>(store.scanAllAccountsWithRawKeys()));
            assertEquals(Optional.of("default account"), store.get("account-record"));
            assertEquals(Optional.of("other account"), store.getForAccount(OTHER_ACCOUNT, "account-record"));
            assertEquals(Optional.of("default Region"),
                    StorageFormatScenarios.regionView(factory, "us-east-1").get("regional"));
            assertEquals(Optional.of("other Region"),
                    StorageFormatScenarios.regionView(factory, "eu-west-1").get("regional"));
            assertEquals(Optional.empty(), StorageFormatScenarios.regionView(factory, "us-west-2").get("regional"));
            assertEquals(Optional.empty(),
                    StorageFormatScenarios.regionView(factory, "eu-west-1").get("legacy-regional"));
            factory.flushAll();
            byte[] flushed = Files.readAllBytes(file);
            assertEquals(jsonTree(written), jsonTree(flushed), "reading scoped keys must not change the file");
            assertEquals(jsonLines(written), jsonLines(flushed), "reading scoped keys must not change the file");

            assertEquals(Optional.of("written before accounts"), store.get("legacy-record"));
            assertEquals(Optional.of("written before Regions"),
                    StorageFormatScenarios.regionView(factory, "us-east-1").get("legacy-regional"));
        } finally {
            factory.shutdownAll();
        }

        PersistentStorage<String, String> reread = new PersistentStorage<>(file, STRINGS);
        reread.load();
        Map<String, String> migrated = new TreeMap<>(StorageFormatScenarios.scopedRecordsContents());
        migrated.put(ACCOUNT + "/legacy-record", migrated.remove("legacy-record"));
        // Regional migration reads the old key in place and retains it as upgrade input.
        assertEquals(migrated, contents(reread));
    }

    /**
     * The DynamoDB item store, opened through the storage factory over the partitioned files, reads
     * each table in its account and still writes single entries; a store the factory keeps in memory
     * reports itself as such, so DynamoDB can hand it its live item maps.
     */
    @Test
    void factoryPartitionedStoreReadsTablesInTheirAccounts() {
        TypeReference<Map<String, Map<String, JsonNode>>> type = new TypeReference<>() {};
        Path directory = installTree("partitioned/dynamodb-items");
        StorageFactory factory = StorageFactories.open(directory.getParent(), "wal", ACCOUNT);
        try {
            AccountAwareStorageBackend<Map<String, JsonNode>> items =
                    factory.createPartitioned("dynamodb", "dynamodb-items.json", type, JsonNode.class, 4);
            assertTrue(items.writesEntries());
            assertFalse(items.isInMemory());
            Map<String, Map<String, JsonNode>> expected = StorageFormatScenarios.itemsContents();
            assertEquals(Optional.of(expected.get(StorageFormatScenarios.DYNAMODB_ORDERS)),
                    items.get("us-east-1/Orders"));
            assertEquals(Optional.of(expected.get(StorageFormatScenarios.DYNAMODB_LOGS)),
                    items.getForAccount(OTHER_ACCOUNT, "eu-west-1/Logs"));
            assertEquals(Optional.empty(), items.get("eu-west-1/Logs"));
            assertEquals(Optional.empty(), items.get("us-east-1/Users"));
        } finally {
            factory.shutdownAll();
        }

        StorageFactory memory = StorageFactories.open(temp.resolve("memory"), "memory", ACCOUNT);
        AccountAwareStorageBackend<Map<String, JsonNode>> inMemory =
                memory.createPartitioned("dynamodb", "dynamodb-items.json", type, JsonNode.class, 4);
        assertTrue(inMemory.isInMemory());
        assertFalse(inMemory.writesEntries());
        memory.shutdownAll();
    }

    @Test
    void todaysCodeWritesTheSameBytes() throws IOException {
        Path fresh = temp.resolve("fresh");
        StorageFormatScenarios.writeAll(temp.resolve("work"), fresh);
        List<String> written;
        try (Stream<Path> files = Files.walk(fresh)) {
            written = files.filter(Files::isRegularFile).map(file -> fresh.relativize(file).toString().replace('\\', '/'))
                    .sorted().toList();
        }
        assertEquals(List.copyOf(FIXTURES.keySet()), written);
        for (String name : written) {
            byte[] expected = fixtureBytes(name);
            byte[] actual = Files.readAllBytes(fresh.resolve(name));
            if (name.startsWith("wal/") && name.endsWith(".wal")) {
                // A log written today starts with floci-core's version 1 header; the records after it are the
                // ones the fixture holds without one.
                assertArrayEquals(WalFormat.header(), Arrays.copyOf(actual, WalFormat.HEADER_LENGTH), name);
                assertEquals(walRecords(expected),
                        walRecords(Arrays.copyOfRange(actual, WalFormat.HEADER_LENGTH, actual.length)), name);
            } else if (name.endsWith(".json")) {
                assertEquals(jsonTree(expected), jsonTree(actual), name + ": values or structure differ");
                assertEquals(jsonLines(expected), jsonLines(actual), name + ": formatting differs");
            } else {
                assertArrayEquals(expected, actual, name);
            }
        }
    }

    // --- helpers ---

    private static void assertExports(Map<String, ExportDescription> actual) {
        assertThat(actual).usingRecursiveComparison().isEqualTo(new TreeMap<>(StorageFormatScenarios.exportsContents()));
        // Recursive comparison compares BigDecimals with equals(), so this also pins their scale.
        ExportDescription completed = actual.get(ACCOUNT + "/us-east-1/completed");
        assertEquals("1767225600.000", completed.getExportTime().toString());
        assertEquals("1767225661.5", completed.getEndTime().toString());
        assertEquals("1.7672256E+9", actual.get(ACCOUNT + "/us-east-1/failed").getStartTime().toString());
    }

    /**
     * A JSON file as a tree: each value stays inside its object and arrays keep their order, while the order of an
     * object's properties is ignored (see {@link #jsonLines}).
     */
    private static JsonNode jsonTree(byte[] json) {
        return TREE_READER.readTree(json);
    }

    /**
     * A JSON file's lines without trailing commas, sorted. This pins the formatting (indentation, how each value is
     * written), which {@link #jsonTree} does not; the tree check pins which object each line belongs to.
     * Jackson writes the properties a class has no field for (S3Object's {@code etag}, from {@code getETag()}) in
     * the order the JVM lists the class's methods, which changes from one JVM to the next.
     */
    private static List<String> jsonLines(byte[] json) {
        return new String(json, StandardCharsets.UTF_8).lines()
                .map(line -> line.endsWith(",") ? line.substring(0, line.length() - 1) : line)
                .sorted()
                .toList();
    }

    private static <V> Map<String, V> contents(StorageBackend<String, V> store) {
        Map<String, V> contents = new TreeMap<>();
        for (String key : store.keys()) {
            contents.put(key, store.get(key).orElseThrow());
        }
        return contents;
    }

    private Path install(String name) {
        Path target = temp.resolve(name);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, fixtureBytes(name));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return target;
    }

    private Path installTree(String directory) {
        FIXTURES.keySet().stream().filter(name -> name.startsWith(directory + "/")).forEach(this::install);
        return temp.resolve(directory);
    }

    /**
     * A WalStorage log as one string per record, each record's bytes in hex. A batch's CBOR map or
     * array is written from a {@code Map.copyOf}/{@code Set.copyOf}, whose order changes from one
     * JVM to the next, so the entries of a batch are sorted; everything else is compared as written.
     */
    private static List<String> walRecords(byte[] log) throws IOException {
        HexFormat hex = HexFormat.of();
        List<String> records = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(log))) {
            while (in.available() > 0) {
                byte op = in.readByte();
                byte[] first = readFrame(in);
                String record = switch (op) {
                    case WalFormat.OP_PUT -> "PUT " + hex.formatHex(first) + " " + hex.formatHex(readFrame(in));
                    case WalFormat.OP_DELETE -> "DELETE " + hex.formatHex(first);
                    case WalFormat.OP_BATCH -> "BATCH " + Cbor.sortedContainer(first, 2);
                    case WalFormat.OP_DELETE_BATCH -> "DELETE_BATCH " + Cbor.sortedContainer(first, 1);
                    default -> throw new IOException("Unknown WAL op byte " + op);
                };
                records.add(record);
            }
        }
        return records;
    }

    private static byte[] readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] bytes = in.readNBytes(length);
        if (bytes.length < length) {
            throw new EOFException("Truncated WAL record");
        }
        return bytes;
    }

    /** Just enough CBOR (RFC 8949) to split a top-level map or array into its entries' bytes. */
    private static final class Cbor {

        /**
         * The container's header in hex, then its entries' bytes in hex, sorted; {@code itemsPerEntry}
         * is 2 for a map (key and value) and 1 for an array.
         */
        static String sortedContainer(byte[] bytes, int itemsPerEntry) {
            HexFormat hex = HexFormat.of();
            int major = (bytes[0] & 0xff) >>> 5;
            assertTrue(major == (itemsPerEntry == 2 ? 5 : 4), "not a CBOR " + (itemsPerEntry == 2 ? "map" : "array"));
            boolean indefinite = (bytes[0] & 0x1f) == 31;
            long[] header = argument(bytes, 0);
            int position = (int) header[1];
            List<String> entries = new ArrayList<>();
            long count = indefinite ? Long.MAX_VALUE : header[0];
            for (long i = 0; i < count; i++) {
                if (indefinite && (bytes[position] & 0xff) == 0xff) {
                    break;
                }
                int start = position;
                for (int item = 0; item < itemsPerEntry; item++) {
                    position = skip(bytes, position);
                }
                entries.add(hex.formatHex(bytes, start, position));
            }
            if (indefinite) {
                assertEquals(0xff, bytes[position] & 0xff, "missing CBOR break");
                position++;
            }
            assertEquals(bytes.length, position, "trailing bytes after the CBOR container");
            entries.sort(null);
            return hex.formatHex(bytes, 0, (int) header[1]) + " " + entries + (indefinite ? " ff" : "");
        }

        /** The position just past the data item at {@code position}. */
        static int skip(byte[] bytes, int position) {
            int major = (bytes[position] & 0xff) >>> 5;
            boolean indefinite = (bytes[position] & 0x1f) == 31;
            long[] argument = argument(bytes, position);
            int next = (int) argument[1];
            if (indefinite) {
                if (major == 7) {
                    return next;
                }
                int perItem = major == 5 ? 2 : 1;
                while ((bytes[next] & 0xff) != 0xff) {
                    for (int i = 0; i < perItem; i++) {
                        next = skip(bytes, next);
                    }
                }
                return next + 1;
            }
            return switch (major) {
                case 0, 1, 7 -> next;
                case 2, 3 -> next + (int) argument[0];
                case 4 -> skipItems(bytes, next, argument[0]);
                case 5 -> skipItems(bytes, next, argument[0] * 2);
                case 6 -> skip(bytes, next);
                default -> throw new IllegalStateException("bad CBOR major type " + major);
            };
        }

        private static int skipItems(byte[] bytes, int position, long items) {
            for (long i = 0; i < items; i++) {
                position = skip(bytes, position);
            }
            return position;
        }

        /** The initial byte's argument and the position after it, as {@code [argument, next]}. */
        private static long[] argument(byte[] bytes, int position) {
            int info = bytes[position] & 0x1f;
            int next = position + 1;
            if (info < 24 || info == 31) {
                return new long[] {info == 31 ? 0 : info, next};
            }
            int length = switch (info) {
                case 24 -> 1;
                case 25 -> 2;
                case 26 -> 4;
                case 27 -> 8;
                default -> throw new IllegalStateException("bad CBOR additional info " + info);
            };
            long value = 0;
            for (int i = 0; i < length; i++) {
                value = (value << 8) | (bytes[next + i] & 0xff);
            }
            return new long[] {value, next + length};
        }
    }

    private static Path resourceRoot() {
        try {
            return Path.of(StorageFormatFixtureTest.class.getResource("/storage/wal/secrets.wal").toURI())
                    .getParent().getParent();
        } catch (Exception e) {
            throw new IllegalStateException("missing storage fixtures", e);
        }
    }

    private static byte[] fixtureBytes(String name) {
        try (InputStream in = StorageFormatFixtureTest.class.getResourceAsStream("/storage/" + name)) {
            assertNotNull(in, "missing test resource /storage/" + name);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}

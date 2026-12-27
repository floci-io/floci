package io.floci.aws.core.storage;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.ExportDescription;
import io.floci.aws.services.s3.model.ChecksumType;
import io.floci.aws.services.s3.model.Part;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The stores behind the files in {@code src/test/resources/storage/}, and the records in them.
 *
 * <p>Each {@code write*} method runs one fixed sequence of operations against a real backend in
 * {@code work} and copies the files the backend left on disk into {@code out} before shutting it
 * down (shutdown compacts a log away). The fixtures were produced by these methods with the Jackson 2
 * mappers; {@link StorageFormatFixtureTest} runs them again with today's code and compares the bytes.
 */
final class StorageFormatScenarios {

    static final String ACCOUNT = "000000000000";
    static final String OTHER_ACCOUNT = "111111111111";
    static final long INTERVAL_MS = 3_600_000;

    static final TypeReference<Map<String, Secret>> SECRETS = new TypeReference<>() {};
    static final TypeReference<Map<String, List<Message>>> MESSAGES = new TypeReference<>() {};
    static final TypeReference<Map<String, ExportDescription>> EXPORTS = new TypeReference<>() {};
    static final TypeReference<Map<String, S3Object>> OBJECTS = new TypeReference<>() {};
    static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    // Sub-second and whole-second instants: Jackson writes the two differently in both of its forms.
    static final Instant T1 = Instant.parse("2026-03-14T15:09:26.535897932Z");
    static final Instant T2 = Instant.parse("2026-01-01T00:00:00Z");
    static final Instant T3 = Instant.parse("2026-06-30T23:59:59.120Z");

    static final String DYNAMODB_ORDERS = ACCOUNT + "/us-east-1/Orders";
    static final String DYNAMODB_USERS = ACCOUNT + "/us-east-1/Users";
    static final String DYNAMODB_LOGS = OTHER_ACCOUNT + "/eu-west-1/Logs";
    static final String SQS_QUEUE = ACCOUNT + "/us-east-1/orders.fifo";
    static final String SCOPED_RECORDS = "scoped-records.json";

    private StorageFormatScenarios() {
    }

    // --- write-ahead log (WalStorage): puts, deletes, both batch kinds, a snapshot ---

    /**
     * {@code wal/secrets-snapshot.json} and {@code wal/secrets.wal}: two secrets compacted into the
     * snapshot, then a log of PUT, DELETE, BATCH (two entries and one) and DELETE_BATCH (two keys and
     * one) records, including an unprefixed pre-multi-account key.
     */
    static void writeSecretsWal(Path work, Path out) {
        Path snapshot = work.resolve("secrets-snapshot.json");
        Path log = work.resolve("secrets.wal");
        WalStorage<String, Secret> store = new WalStorage<>(snapshot, log, SECRETS, INTERVAL_MS, WalDialect.AWS_CBOR);
        store.load();
        try {
            store.put(ACCOUNT + "/alpha", secret("alpha"));
            store.put(ACCOUNT + "/zeta", minimalSecret("zeta"));
            store.flush();

            store.put(ACCOUNT + "/beta", minimalSecret("beta"));
            store.put("legacy-gamma", minimalSecret("legacy-gamma"));
            store.delete(ACCOUNT + "/beta");
            Map<String, Secret> batch = new LinkedHashMap<>();
            batch.put(OTHER_ACCOUNT + "/delta", secret("delta"));
            batch.put(ACCOUNT + "/epsilon", minimalSecret("epsilon"));
            store.putAllAtomically(batch);
            store.deleteAllAtomically(new LinkedHashSet<>(List.of(ACCOUNT + "/epsilon", ACCOUNT + "/never-written")));
            store.putAllAtomically(Map.of(ACCOUNT + "/alpha", rotatedSecret("alpha")));
            store.deleteAllAtomically(Set.of(ACCOUNT + "/zeta"));
            store.delete(OTHER_ACCOUNT + "/never-written");

            copy(snapshot, out.resolve("wal/secrets-snapshot.json"));
            copy(log, out.resolve("wal/secrets.wal"));
        } finally {
            store.shutdown();
        }
    }

    /** The store {@code wal/secrets-*} holds once the log is replayed over the snapshot. */
    static Map<String, Secret> secretsWalContents() {
        Map<String, Secret> expected = new LinkedHashMap<>();
        expected.put(ACCOUNT + "/alpha", rotatedSecret("alpha"));
        expected.put("legacy-gamma", minimalSecret("legacy-gamma"));
        expected.put(OTHER_ACCOUNT + "/delta", secret("delta"));
        return expected;
    }

    /** {@code wal/sqs-messages.wal}: PUT records of message lists (binary attributes, instants). */
    static void writeMessagesWal(Path work, Path out) {
        Path log = work.resolve("sqs-messages.wal");
        WalStorage<String, List<Message>> store =
                new WalStorage<>(work.resolve("sqs-messages-snapshot.json"), log, MESSAGES, INTERVAL_MS, WalDialect.AWS_CBOR);
        store.load();
        try {
            messagesContents().forEach(store::put);
            copy(log, out.resolve("wal/sqs-messages.wal"));
        } finally {
            store.shutdown();
        }
    }

    /** {@code wal/dynamodb-exports.wal}: a PUT and a one-entry BATCH of BigDecimal-bearing records. */
    static void writeExportsWal(Path work, Path out) {
        Path log = work.resolve("dynamodb-exports.wal");
        WalStorage<String, ExportDescription> store =
                new WalStorage<>(work.resolve("dynamodb-exports-snapshot.json"), log, EXPORTS, INTERVAL_MS, WalDialect.AWS_CBOR);
        store.load();
        try {
            Map<String, ExportDescription> contents = exportsContents();
            List<String> keys = new ArrayList<>(contents.keySet());
            store.put(keys.get(0), contents.get(keys.get(0)));
            store.putAllAtomically(Map.of(keys.get(1), contents.get(keys.get(1))));
            copy(log, out.resolve("wal/dynamodb-exports.wal"));
        } finally {
            store.shutdown();
        }
    }

    // --- persistent and hybrid JSON files ---

    /**
     * {@code persistent/s3-objects.json}: S3 object metadata in two accounts, one entry under its
     * unprefixed pre-multi-account key, and one written through a one-entry atomic batch.
     */
    static void writeObjectsPersistent(Path work, Path out) {
        Path file = work.resolve("s3-objects.json");
        PersistentStorage<String, S3Object> store = new PersistentStorage<>(file, OBJECTS);
        store.load();
        Map<String, S3Object> contents = objectsContents();
        List<String> keys = new ArrayList<>(contents.keySet());
        for (int i = 0; i < keys.size() - 1; i++) {
            store.put(keys.get(i), contents.get(keys.get(i)));
        }
        String last = keys.get(keys.size() - 1);
        store.putAllAtomically(Map.of(last, contents.get(last)));
        copy(file, out.resolve("persistent/s3-objects.json"));
    }

    /** {@code persistent/dynamodb-exports.json}: DynamoDB export descriptions with BigDecimal times. */
    static void writeExportsPersistent(Path work, Path out) {
        Path file = work.resolve("dynamodb-exports.json");
        PersistentStorage<String, ExportDescription> store = new PersistentStorage<>(file, EXPORTS);
        store.load();
        exportsContents().forEach(store::put);
        copy(file, out.resolve("persistent/dynamodb-exports.json"));
    }

    /** {@code hybrid/sqs-messages.json}: SQS message lists written by a hybrid store's flush. */
    static void writeMessagesHybrid(Path work, Path out) {
        Path file = work.resolve("sqs-messages.json");
        HybridStorage<String, List<Message>> store = new HybridStorage<>(file, MESSAGES, INTERVAL_MS);
        store.load();
        try {
            messagesContents().forEach(store::put);
            store.flush();
            copy(file, out.resolve("hybrid/sqs-messages.json"));
        } finally {
            store.shutdown();
        }
    }

    /**
     * {@code persistent/scoped-records.json}: the keys a service's account store keeps, written through
     * the storage factory: unprefixed keys left by a release before multi-account support (written to
     * the file directly, as that release did), account-prefixed keys in two accounts, and Region-scoped
     * keys ({@code <account>/<region>/<key>}) from the legacy regional format. These inputs remain
     * frozen for upgrade compatibility; new regional writes use the separately versioned dataset. Nothing reads the unprefixed keys here, so they are not migrated.
     */
    static void writeScopedRecordsPersistent(Path work, Path out) {
        Path file = work.resolve(SCOPED_RECORDS);
        PersistentStorage<String, String> older = new PersistentStorage<>(file, STRINGS);
        older.load();
        older.put("legacy-record", "written before accounts");
        older.put("legacy-regional", "written before Regions");

        StorageFactory factory = StorageFactories.open(work, "persistent", ACCOUNT);
        try {
            AccountAwareStorageBackend<String> store = factory.create("appconfig", SCOPED_RECORDS, STRINGS);
            store.put("account-record", "default account");
            store.putForAccount(OTHER_ACCOUNT, "account-record", "other account");
            store.put("us-east-1/regional", "default Region");
            store.put("eu-west-1/regional", "other Region");
            factory.flushAll();
            copy(file, out.resolve("persistent/" + SCOPED_RECORDS));
        } finally {
            factory.shutdownAll();
        }
    }

    /** The raw keys and values {@code persistent/scoped-records.json} holds. */
    static Map<String, String> scopedRecordsContents() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("legacy-record", "written before accounts");
        expected.put("legacy-regional", "written before Regions");
        expected.put(ACCOUNT + "/account-record", "default account");
        expected.put(OTHER_ACCOUNT + "/account-record", "other account");
        expected.put(ACCOUNT + "/us-east-1/regional", "default Region");
        expected.put(ACCOUNT + "/eu-west-1/regional", "other Region");
        return expected;
    }

    /** The {@code appconfig} records store as a request in {@code region} sees it, us-east-1 being the default. */
    static RegionScopedStorage<String> regionView(StorageFactory factory, String region) {
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getDefaultRegion()).thenReturn("us-east-1");
        when(regions.getRegion()).thenReturn(region);
        return new RegionScopedStorage<>(factory, regions, "appconfig", SCOPED_RECORDS, STRINGS);
    }

    // --- partitioned stores: shard files and their journal ---

    /**
     * {@code partitioned/dynamodb-items/}: DynamoDB items in a per-table store. Its shard files hold
     * the state compacted from PUT_ENTRY and PUT records; its journal adds PUT_ENTRY, REMOVE_ENTRY,
     * PUT and DELETE records.
     */
    static void writeItemsPartitioned(Path work, Path out) {
        Path directory = work.resolve("dynamodb-items");
        PartitionedFileStorage<JsonNode> store = new PartitionedFileStorage<>(directory, (Path) null,
                JsonNode.class, 4, PartitionedFileStorage.Mode.JOURNAL, INTERVAL_MS);
        store.load();
        try {
            store.putEntry(DYNAMODB_ORDERS, "pk-1", order("pk-1", "12.50", false));
            store.putEntry(DYNAMODB_ORDERS, "pk-2", order("pk-2", "0.10", true));
            Map<String, JsonNode> users = new LinkedHashMap<>();
            users.put("u-1", user("u-1", "Ada"));
            users.put("u-2", user("u-2", "Grace"));
            store.put(DYNAMODB_USERS, users);
            store.flush();

            store.putEntry(DYNAMODB_ORDERS, "pk-3", order("pk-3", "-7E+2", false));
            store.removeEntry(DYNAMODB_ORDERS, "pk-1");
            store.put(DYNAMODB_LOGS, Map.of("l-1", user("l-1", "log")));
            store.delete(DYNAMODB_USERS);

            copyTree(directory, out.resolve("partitioned/dynamodb-items"));
        } finally {
            store.shutdown();
        }
    }

    static Map<String, Map<String, JsonNode>> itemsContents() {
        Map<String, Map<String, JsonNode>> expected = new LinkedHashMap<>();
        expected.put(DYNAMODB_ORDERS, Map.of(
                "pk-2", order("pk-2", "0.10", true),
                "pk-3", order("pk-3", "-7E+2", false)));
        expected.put(DYNAMODB_LOGS, Map.of("l-1", user("l-1", "log")));
        return expected;
    }

    /**
     * {@code partitioned/sqs-messages/}: a partitioned store of SQS messages, whose mapper writes
     * instants as decimal epoch seconds, in a shard file and in a journal PUT_ENTRY record.
     */
    static void writeMessagesPartitioned(Path work, Path out) {
        Path directory = work.resolve("sqs-messages");
        PartitionedFileStorage<Message> store = new PartitionedFileStorage<>(directory, (Path) null,
                Message.class, 1, PartitionedFileStorage.Mode.JOURNAL, INTERVAL_MS);
        store.load();
        try {
            List<Message> messages = messagesContents().get(SQS_QUEUE);
            store.putEntry(SQS_QUEUE, messages.get(0).getMessageId(), messages.get(0));
            store.flush();
            store.putEntry(SQS_QUEUE, messages.get(1).getMessageId(), messages.get(1));
            copyTree(directory, out.resolve("partitioned/sqs-messages"));
        } finally {
            store.shutdown();
        }
    }

    /** Every scenario, in the order the fixtures were written. */
    static void writeAll(Path work, Path out) {
        writeSecretsWal(work.resolve("1"), out);
        writeMessagesWal(work.resolve("2"), out);
        writeExportsWal(work.resolve("3"), out);
        writeObjectsPersistent(work.resolve("4"), out);
        writeExportsPersistent(work.resolve("5"), out);
        writeMessagesHybrid(work.resolve("6"), out);
        writeItemsPartitioned(work.resolve("7"), out);
        writeMessagesPartitioned(work.resolve("8"), out);
        writeScopedRecordsPersistent(work.resolve("9"), out);
    }

    // --- records ---

    static Secret secret(String name) {
        Secret secret = new Secret();
        secret.setName(name);
        secret.setArn("arn:aws:secretsmanager:us-east-1:" + ACCOUNT + ":secret:" + name + "-AbCdEf");
        secret.setDescription("Fixture secret \"" + name + "\" with unicode é and a newline\n");
        secret.setKmsKeyId("alias/aws/secretsmanager");
        secret.setRotationEnabled(true);
        secret.setRotationConfigured(true);
        secret.setCreatedDate(T1);
        secret.setLastChangedDate(T2);
        secret.setLastAccessedDate(T2);
        secret.setTags(List.of(new Secret.Tag("env", "test"), new Secret.Tag("empty", "")));
        Map<String, SecretVersion> versions = new LinkedHashMap<>();
        versions.put("v-1", version("v-1", "{\"password\":\"p@ss\"}", null, List.of("AWSPREVIOUS"), T1));
        versions.put("v-2", version("v-2", null, "AAECAwQF/w==", List.of("AWSCURRENT"), T3));
        secret.setVersions(versions);
        secret.setCurrentVersionId("v-2");
        secret.setRotationLambdaArn("arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:rotate");
        secret.setRotationRules(new Secret.RotationRules(30, null, null));
        secret.setLastRotatedDate(T3);
        secret.setNextRotationDate(T3.plusSeconds(30L * 24 * 3600));
        secret.setResourcePolicy("{\"Version\":\"2012-10-17\"}");
        secret.setReplicationStatus(List.of(new Secret.ReplicaStatus("eu-west-1", null, "InSync", null, T1)));
        return secret;
    }

    static Secret rotatedSecret(String name) {
        Secret secret = secret(name);
        secret.getVersions().put("v-3", version("v-3", "rotated", null, List.of("AWSPENDING"), T2));
        secret.setLastChangedDate(T3);
        secret.setRotationRules(new Secret.RotationRules(null, "2h", "rate(4 hours)"));
        return secret;
    }

    /** A secret with every optional field left null. */
    static Secret minimalSecret(String name) {
        Secret secret = new Secret();
        secret.setName(name);
        secret.setCreatedDate(T2);
        return secret;
    }

    private static SecretVersion version(String id, String string, String binary, List<String> stages,
                                         Instant created) {
        SecretVersion version = new SecretVersion();
        version.setVersionId(id);
        version.setSecretString(string);
        version.setSecretBinary(binary);
        version.setVersionStages(stages);
        version.setCreatedDate(created);
        return version;
    }

    static Map<String, List<Message>> messagesContents() {
        Message first = new Message();
        first.setMessageId("6a1b2c3d-0000-4000-8000-000000000001");
        first.setBody("{\"order\":42,\"total\":12.50}");
        first.setMd5OfBody("0f343b0931126a20f133d67c2b018a3b");
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put("blob", new MessageAttributeValue(new byte[] {0, 1, 2, (byte) 0xfe, (byte) 0xff}, "Binary"));
        attributes.put("count", new MessageAttributeValue("3", "Number"));
        first.setMessageAttributes(attributes);
        first.setSentTimestamp(T1);
        first.setFirstReceiveTimestamp(T3);
        first.setReceiveCount(2);
        first.setMessageGroupId("group-1");
        first.setMessageDeduplicationId("dedup-1");
        first.setSequenceNumber(18_000_000_000_000_000L);
        first.setReceiptHandle("handle-1");
        first.setVisibleAt(T3.plusSeconds(30));
        first.setSenderId("AIDAEXAMPLE");
        first.setRetentionStartTimestamp(T1);

        Message second = new Message();
        second.setMessageId("6a1b2c3d-0000-4000-8000-000000000002");
        second.setBody("plain body with emoji 😀");
        second.setSentTimestamp(T2);

        Message third = new Message();
        third.setMessageId("6a1b2c3d-0000-4000-8000-000000000003");
        third.setBody("");
        third.setSentTimestamp(T3);
        third.setAwsTraceHeader("Root=1-5759e988-bd862e3fe1be46a994272793");

        Map<String, List<Message>> contents = new LinkedHashMap<>();
        contents.put(SQS_QUEUE, List.of(first, second));
        contents.put(ACCOUNT + "/us-east-1/empty", List.of());
        contents.put(OTHER_ACCOUNT + "/eu-west-1/standard", List.of(third));
        return contents;
    }

    static Map<String, ExportDescription> exportsContents() {
        ExportDescription completed = new ExportDescription();
        completed.setExportArn("arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/Orders/export/01767225600000-abc");
        completed.setExportStatus("COMPLETED");
        completed.setTableArn("arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/Orders");
        completed.setTableId("0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0");
        completed.setExportFormat("DYNAMODB_JSON");
        completed.setExportType("FULL_EXPORT");
        completed.setExportTime(BigDecimal.valueOf(1_767_225_600_000L, 3));
        completed.setStartTime(BigDecimal.valueOf(1_767_225_600_123L, 3));
        completed.setEndTime(new BigDecimal("1767225661.5"));
        completed.setItemCount(1_234_567_890_123L);
        completed.setBilledSizeBytes(0L);

        ExportDescription failed = new ExportDescription();
        failed.setExportArn("arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/Orders/export/01767225600999-def");
        failed.setExportStatus("FAILED");
        failed.setStartTime(new BigDecimal("1.7672256E+9"));
        failed.setFailureCode("S3NoSuchBucket");
        failed.setFailureMessage(null);

        Map<String, ExportDescription> contents = new LinkedHashMap<>();
        contents.put(ACCOUNT + "/us-east-1/completed", completed);
        contents.put(ACCOUNT + "/us-east-1/failed", failed);
        return contents;
    }

    static Map<String, S3Object> objectsContents() {
        S3Object photo = new S3Object("bucket-a", "photos/cat.jpg", 5L, "image/jpeg",
                "\"5d41402abc4b2a76b9719d911017c592\"");
        photo.setLastModified(T3);
        photo.getMetadata().put("x-amz-meta-owner", "ada");
        photo.getChecksum().setChecksumCRC32("NSRBwg==");
        photo.setTags(new LinkedHashMap<>(Map.of("env", "test")));
        photo.setVersionId("3HL4kqtJlcpXroDTDmJ+rmSpXd3dIbrHY");
        photo.setObjectLockMode("GOVERNANCE");
        photo.setRetainUntilDate(T1);
        photo.setLegalHoldStatus("OFF");
        photo.setOwnerAccountId(ACCOUNT);
        photo.setEventSequencer("0055AED6DCD90281E5");

        S3Object multipart = new S3Object("bucket-b", "docs/report.pdf", 10_485_760L, "application/pdf",
                "\"d41d8cd98f00b204e9800998ecf8427e-2\"");
        multipart.setLastModified(T2);
        multipart.getChecksum().setChecksumType(ChecksumType.COMPOSITE);
        multipart.getChecksum().setChecksumSHA256("47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU=-2");
        multipart.setParts(List.of(part(1, "\"a\""), part(2, "\"b\"")));
        multipart.setStorageClass("GLACIER");
        multipart.setRestoreCompletionAt(T1);
        multipart.setRestoreExpiryAt(T3);

        S3Object legacy = new S3Object("bucket-a", "legacy.txt", 0L, null, "\"d41d8cd98f00b204e9800998ecf8427e\"");
        legacy.setLastModified(T2);
        legacy.setChecksum(null);

        S3Object marker = new S3Object();
        marker.setBucketName("bucket-a");
        marker.setKey("deleted.txt");
        marker.setDeleteMarker(true);
        marker.setLatest(false);
        marker.setLastModified(T1);

        Map<String, S3Object> contents = new LinkedHashMap<>();
        contents.put(ACCOUNT + "/bucket-a/photos/cat.jpg", photo);
        contents.put(OTHER_ACCOUNT + "/bucket-b/docs/report.pdf", multipart);
        contents.put("bucket-a/legacy.txt", legacy);
        contents.put(ACCOUNT + "/bucket-a/deleted.txt", marker);
        return contents;
    }

    private static Part part(int number, String eTag) {
        Part part = new Part(number, eTag, 5_242_880L);
        part.setLastModified(T2);
        return part;
    }

    static ObjectNode order(String pk, String total, boolean shipped) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("pk").put("S", pk);
        item.putObject("total").put("N", total);
        item.putObject("shipped").put("BOOL", shipped);
        item.putObject("note").put("NULL", true);
        item.putObject("blob").put("B", "AAECAwQF/w==");
        item.putObject("tags").putArray("SS").add("a").add("b");
        ObjectNode address = item.putObject("address").putObject("M");
        address.putObject("city").put("S", "Zürich");
        address.putObject("zip").put("N", "8001");
        return item;
    }

    static ObjectNode user(String pk, String name) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("pk").put("S", pk);
        item.putObject("name").put("S", name);
        return item;
    }

    // --- files ---

    static void copy(Path from, Path to) {
        try {
            Files.createDirectories(to.getParent());
            Files.copy(from, to);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void copyTree(Path from, Path to) {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                copy(file, to.resolve(from.relativize(file).toString()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String utf8(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

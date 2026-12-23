package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3tables.model.Namespace;
import io.floci.aws.services.s3tables.model.S3Table;
import io.floci.aws.services.s3tables.model.TableBucket;
import io.floci.aws.testing.StorageTestBackends;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3TablesServiceTest {
    private static final String ACCOUNT_ID = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String BUCKET = "unit-test-table-bucket";
    private static final String BUCKET_NOT_FOUND = "The specified bucket does not exist.";
    private static final String TABLE_NOT_FOUND = "The specified table does not exist.";
    private static final String TOO_MANY_TAGS = "The provided tags are invalid. Number of user tags must not exceed 50";
    private static final String KEY_LENGTH = "Value at 'tags' failed to satisfy constraint: Map keys must satisfy "
            + "constraint: [Member must have length less than or equal to 128, Member must have length greater than "
            + "or equal to 1]";
    private static final String VALUE_LENGTH = "Value at 'tags' failed to satisfy constraint: Map value must satisfy "
            + "constraint: [Member must have length less than or equal to 256]";
    private static final Pattern UUID_FORM = Pattern.compile(UUID_PATTERN);

    private S3TablesService service;
    private S3Service s3Service;
    private IcebergTableMetadataWriter icebergMetadata;
    private AccountAwareStorageBackend<TableBucket> store;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                store = Mockito.spy(AccountAwareStorageBackend.<TableBucket>inMemory(ACCOUNT_ID));
                return (AccountAwareStorageBackend<V>) store;
            }
        };
        s3Service = Mockito.mock(S3Service.class);
        Mockito.when(s3Service.listObjectsWithPrefixes(Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.anyInt(),
                Mockito.any(), Mockito.any())).thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        Mockito.when(s3Service.listObjectVersions(Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.anyInt(),
                Mockito.any(), Mockito.any())).thenReturn(new S3Service.ListVersionsResult(List.of(), List.of(), false, null, null));
        icebergMetadata = Mockito.mock(IcebergTableMetadataWriter.class);
        service = new S3TablesService(storageFactory, new RegionResolver(REGION, ACCOUNT_ID), s3Service,
                icebergMetadata);
    }

    /**
     * The tags IAM gives a resource-tag condition: the table bucket's or a table's, read on the whole ARN in the
     * account and Region it names, and none for anything else.
     */
    @Test
    void storedTagsReadsTheBucketOrTheTableItsArnNames() {
        TableBucket bucket = service.createTableBucket(BUCKET, null, null, Map.of("team", "data"), REGION);
        service.createNamespace(bucket.getArn(), List.of("analytics"), REGION);
        S3Table table = service.createTable(bucket.getArn(), "analytics", "events", "ICEBERG", null, null, null,
                Map.of("owner", "alice"), REGION);

        assertEquals(Map.of("team", "data"), service.storedTags(bucket.getArn()));
        assertEquals(Map.of("owner", "alice"), service.storedTags(table.getArn()));
        assertEquals(Map.of(), service.storedTags(bucket.getArn() + "/table/other"));
        assertEquals(Map.of(), service.storedTags(bucket.getArn().replace(":" + ACCOUNT_ID + ":", ":111122223333:")));
        assertEquals(Map.of(), service.storedTags(bucket.getArn().replace(REGION, "eu-west-1")));
        assertEquals(Map.of(), service.storedTags("arn:aws:s3:::" + BUCKET));
    }

    /**
     * The policies IAM evaluates a resource under: the bucket's on the bucket, the bucket's and the table's on a table
     * of it, and the bucket's alone on a table of it not stored yet, as a create's table is; none outside a bucket.
     */
    @Test
    void storedPoliciesReadsTheBucketsOnEveryTableOfIt() {
        TableBucket bucket = service.createTableBucket(BUCKET, null, null, Map.of(), REGION);
        service.createNamespace(bucket.getArn(), List.of("analytics"), REGION);
        S3Table table = service.createTable(bucket.getArn(), "analytics", "events", "ICEBERG", null, null, null,
                Map.of(), REGION);
        service.putTableBucketPolicy(bucket.getArn(), "bucket-policy", REGION);
        service.putTablePolicy(bucket.getArn(), "analytics", "events", "table-policy", REGION);

        assertEquals(List.of("bucket-policy"), service.storedPolicies(bucket.getArn()));
        assertEquals(List.of("bucket-policy", "table-policy"), service.storedPolicies(table.getArn()));
        assertEquals(List.of("bucket-policy"), service.storedPolicies(bucket.getArn() + "/table/*"));
        assertEquals(List.of(), service.storedPolicies(bucket.getArn().replace(REGION, "eu-west-1") + "/table/*"));
    }

    /** A bucket stored before storage was account-aware is read in place for the default account, never migrated. */
    @Test
    void storedTagsReadsAPreMultiAccountBucketOfTheDefaultAccountInPlace() {
        InMemoryStorage<String, TableBucket> raw = new InMemoryStorage<>();
        StorageFactory legacyFactory = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return (AccountAwareStorageBackend<V>) new AccountAwareStorageBackend<>(raw, null, ACCOUNT_ID);
            }
        };
        S3TablesService legacy = new S3TablesService(legacyFactory, new RegionResolver(REGION, ACCOUNT_ID), s3Service,
                icebergMetadata);
        String arn = "arn:aws:s3tables:" + REGION + ":" + ACCOUNT_ID + ":bucket/" + BUCKET;
        raw.put(REGION + "::" + BUCKET, new TableBucket(BUCKET, arn, "2026-01-01T00:00:00Z", ACCOUNT_ID, null, null,
                Map.of("team", "data")));

        assertEquals(Map.of("team", "data"), legacy.storedTags(arn));
        assertEquals(Map.of(), legacy.storedTags(arn.replace(":" + ACCOUNT_ID + ":", ":111122223333:")));
        assertTrue(raw.get(REGION + "::" + BUCKET).isPresent());
    }

    @Test
    void listingAndUpdatingATableFromBeforeWarehousesGiveItOne() {
        String arn = service.createTableBucket(BUCKET, null, null, Map.of(), REGION).getArn();
        service.createNamespace(arn, List.of("analytics"), REGION);
        S3Table legacy = createTable(arn, "analytics", "events");
        legacy.setWarehouseLocation(null);

        S3Table listed = service.listTables(arn, "analytics", null, REGION).getFirst();
        listed.setWarehouseLocation(null);
        S3Table updated = service.updateTableMetadataLocation(arn, "analytics", "events", "s3://w/m.json",
                listed.getVersionToken(), REGION);

        assertTrue(updated.getWarehouseLocation().matches("s3://[0-9a-f-]{36}--table-s3"), updated.getWarehouseLocation());
        Mockito.verify(s3Service, Mockito.times(3)).createBucket(Mockito.endsWith("--table-s3"), Mockito.eq(REGION));
    }

    @Test
    void listTablesPagesByMaxTablesAndResumesWithTheTokenItIssued() {
        String arn = createBucketWithNamespace("analytics");
        for (String name : List.of("tab1", "tab2", "tab3", "tab4")) {
            createTable(arn, "analytics", name);
        }

        PaginatedResult<S3Table> first = service.listTables(arn, "analytics", null, 2, null, REGION);
        assertEquals(List.of("tab1", "tab2"), tableNames(first.items()));
        assertNotNull(first.nextToken());

        PaginatedResult<S3Table> second = service.listTables(arn, "analytics", null, 2, first.nextToken(), REGION);
        assertEquals(List.of("tab3", "tab4"), tableNames(second.items()));
        assertNull(second.nextToken());
    }

    @Test
    void listTablesWithoutAPageSizeReturnsEveryTable() {
        String arn = createBucketWithNamespace("analytics");
        for (String name : List.of("tab1", "tab2", "tab3")) {
            createTable(arn, "analytics", name);
        }

        PaginatedResult<S3Table> page = service.listTables(arn, "analytics", null, null, null, REGION);

        assertEquals(List.of("tab1", "tab2", "tab3"), tableNames(page.items()));
        assertNull(page.nextToken());
    }

    @Test
    void listTablesRefusesAPageSizeOutsideTheModelledRange() {
        String arn = createBucketWithNamespace("analytics");
        createTable(arn, "analytics", "tab1");

        for (Integer maxTables : List.of(0, 1001)) {
            assertError("BadRequestException",
                    () -> service.listTables(arn, "analytics", null, maxTables, null, REGION));
        }
    }

    @Test
    void listTablesRefusesATokenItDidNotIssue() {
        String arn = createBucketWithNamespace("analytics");
        createTable(arn, "analytics", "tab1");

        assertError("BadRequestException",
                () -> service.listTables(arn, "analytics", null, 1, "not-a-token", REGION));
        assertEquals(List.of("tab1"), tableNames(service.listTables(arn, "analytics", null, null, null, REGION).items()));
    }

    @Test
    void aListTablesTokenCarriesThePrefixThePageWasCutFrom() {
        String arn = createBucketWithNamespace("analytics");
        for (String name : List.of("tab1", "tab2", "other")) {
            createTable(arn, "analytics", name);
        }

        PaginatedResult<S3Table> first = service.listTables(arn, "analytics", "tab", 1, null, REGION);
        assertEquals(List.of("tab1"), tableNames(first.items()));
        assertNotNull(first.nextToken());

        assertError("BadRequestException",
                () -> service.listTables(arn, "analytics", null, 1, first.nextToken(), REGION));
        assertEquals(List.of("tab2"),
                tableNames(service.listTables(arn, "analytics", "tab", 1, first.nextToken(), REGION).items()));
    }

    @Test
    void aBucketWidePageResumesBothTablesOfANameTwoNamespacesShare() {
        String arn = createBucketWithNamespace("analytics");
        service.createNamespace(arn, List.of("sales"), REGION);
        createTable(arn, "analytics", "events");
        createTable(arn, "analytics", "logs");
        createTable(arn, "sales", "logs");

        PaginatedResult<S3Table> first = service.listTables(arn, null, null, 2, null, REGION);
        assertEquals(List.of("analytics/events", "analytics/logs"), qualifiedNames(first.items()));
        assertNotNull(first.nextToken());

        PaginatedResult<S3Table> second = service.listTables(arn, null, null, 2, first.nextToken(), REGION);
        assertEquals(List.of("sales/logs"), qualifiedNames(second.items()));
        assertNull(second.nextToken());
    }

    @Test
    void aCursorNamedByNamespaceStillPagesInTableNameOrder() {
        String arn = createBucketWithNamespace("first");
        service.createNamespace(arn, List.of("second"), REGION);
        createTable(arn, "second", "tab-x");
        createTable(arn, "first", "tab");
        createTable(arn, "first", "tab0");

        PaginatedResult<S3Table> page = service.listTables(arn, null, null, null, null, REGION);

        assertEquals(List.of("first/tab", "second/tab-x", "first/tab0"), qualifiedNames(page.items()));
    }

    @Test
    void aFailedSaveTakesTheNewTableAndItsWarehouseBackOut() {
        String arn = service.createTableBucket(BUCKET, null, null, Map.of(), REGION).getArn();
        service.createNamespace(arn, List.of("analytics"), REGION);
        Mockito.doThrow(new IllegalStateException("disk full")).when(store).put(Mockito.anyString(), Mockito.any());

        assertThrows(IllegalStateException.class, () -> createTable(arn, "analytics", "events"));

        Mockito.verify(s3Service).deleteBucket(Mockito.endsWith("--table-s3"));
        Mockito.doCallRealMethod().when(store).put(Mockito.anyString(), Mockito.any());
        assertEquals(List.of(), service.listTables(arn, "analytics", null, REGION));
    }

    @Test
    void isolatesSameBucketNameByRegion() {
        TableBucket east = service.createTableBucket(BUCKET, null, null, Map.of(), REGION);
        TableBucket west = service.createTableBucket(BUCKET, null, null, Map.of(), "eu-west-1");

        assertEquals("arn:aws:s3tables:us-east-1:000000000000:bucket/" + BUCKET, east.getArn());
        assertEquals("arn:aws:s3tables:eu-west-1:000000000000:bucket/" + BUCKET, west.getArn());
        assertEquals(List.of(east), service.listTableBuckets(null, REGION));
        assertEquals(List.of(west), service.listTableBuckets(null, "eu-west-1"));
    }

    @Test
    void rejectsDuplicateBucketsAndNonEmptyParents() {
        TableBucket bucket = createBucket();
        String arn = bucket.getArn();

        assertError("ConflictException", () -> service.createTableBucket(BUCKET, null, null, Map.of(), REGION));

        service.createNamespace(arn, List.of("analytics"), REGION);
        assertError("ConflictException", () -> service.deleteTableBucket(arn, REGION));

        createTable(arn, "analytics", "events");
        assertError("ConflictException", () -> service.deleteNamespace(arn, "analytics", REGION));

        service.deleteTable(arn, "analytics", "events", REGION);
        service.deleteNamespace(arn, "analytics", REGION);
        service.deleteTableBucket(arn, REGION);
        assertError("NotFoundException", () -> service.getTableBucket(arn, REGION));
    }

    @Test
    void updatesMetadataOnlyWithTheCurrentVersionToken() {
        String arn = createBucketWithNamespace("analytics");
        S3Table created = createTable(arn, "analytics", "events");
        String originalToken = created.getVersionToken();

        S3Table updated = service.updateTableMetadataLocation(arn, "analytics", "events",
                "s3://warehouse/events/metadata/v2.json", originalToken, REGION);

        assertEquals("s3://warehouse/events/metadata/v2.json", updated.getMetadataLocation());
        assertNotEquals(originalToken, updated.getVersionToken());
        assertError("ConflictException", () -> service.updateTableMetadataLocation(arn, "analytics", "events",
                "s3://warehouse/events/metadata/v3.json", originalToken, REGION));
        assertEquals("s3://warehouse/events/metadata/v2.json",
                service.getTable(arn, "analytics", "events", REGION).getMetadataLocation());
    }

    @Test
    void tablesOfOneNameInTwoNamespacesHaveTheirOwnArnsEndingInAMintedId() {
        String arn = createBucketWithNamespace("analytics");
        service.createNamespace(arn, List.of("staging"), REGION);

        S3Table analytics = createTable(arn, "analytics", "events");
        S3Table staging = createTable(arn, "staging", "events");

        assertTrue(analytics.getArn().matches(Pattern.quote(arn) + "/table/[0-9a-f-]{36}"), analytics.getArn());
        assertNotEquals(analytics.getArn(), staging.getArn());
        assertEquals("staging", service.getTableByArn(staging.getArn(), REGION).getNamespace());
        assertEquals(Optional.of(analytics.getArn()), service.tableArn(arn, "analytics", "events", REGION));
        assertEquals(Optional.empty(), service.tableArn(arn, "analytics", "missing", REGION));
        assertError("NotFoundException", () -> service.getTableByArn(arn + "/table/unknown", REGION));
    }

    @Test
    void renameMovesTableAndRotatesItsVersionToken() {
        String arn = createBucketWithNamespace("analytics");
        service.createNamespace(arn, List.of("reporting"), REGION);
        S3Table created = createTable(arn, "analytics", "events");
        String originalToken = created.getVersionToken();
        String tableArn = created.getArn();

        S3Table renamed = service.renameTable(arn, "analytics", "events", "reporting", "daily_events",
                originalToken, REGION);

        assertEquals("reporting", renamed.getNamespace());
        assertEquals("daily_events", renamed.getName());
        assertEquals(tableArn, renamed.getArn(), "a rename keeps the table's id, so its ARN");
        assertNotEquals(originalToken, renamed.getVersionToken());
        assertError("NotFoundException", () -> service.getTable(arn, "analytics", "events", REGION));
        assertEquals(renamed, service.getTable(arn, "reporting", "daily_events", REGION));
    }

    @Test
    void bucketsNamespacesAndTablesCarryMintedIdsThatTheirChildrenRepeat() {
        TableBucket bucket = createBucket();
        String arn = bucket.getArn();
        Namespace analytics = service.createNamespace(arn, List.of("analytics"), REGION);
        Namespace staging = service.createNamespace(arn, List.of("staging"), REGION);
        S3Table table = createTable(arn, "analytics", "events");

        assertTrue(UUID_FORM.matcher(bucket.getTableBucketId()).matches(), bucket.getTableBucketId());
        assertTrue(UUID_FORM.matcher(analytics.getNamespaceId()).matches(), analytics.getNamespaceId());
        assertNotEquals(analytics.getNamespaceId(), staging.getNamespaceId());
        assertEquals(bucket.getTableBucketId(), analytics.getTableBucketId());
        assertEquals(ACCOUNT_ID, analytics.getOwnerAccountId());
        assertEquals(analytics.getNamespaceId(), table.getNamespaceId());
        assertEquals(bucket.getTableBucketId(), table.getTableBucketId());
        assertEquals(bucket.getTableBucketId(), service.listTableBuckets(null, REGION).getFirst().getTableBucketId());
        assertEquals(List.of(analytics.getNamespaceId(), staging.getNamespaceId()),
                service.listNamespaces(arn, null, REGION).stream().map(Namespace::getNamespaceId).toList());

        S3Table moved = service.renameTable(arn, "analytics", "events", "staging", null, table.getVersionToken(), REGION);

        assertEquals(staging.getNamespaceId(), moved.getNamespaceId());
        assertEquals(staging.getNamespaceId(), service.listTables(arn, null, null, REGION).getFirst().getNamespaceId());
        service.deleteTable(arn, "staging", "events", REGION);
        service.deleteNamespace(arn, "staging", REGION);
        assertNotEquals(staging.getNamespaceId(),
                service.createNamespace(arn, List.of("staging"), REGION).getNamespaceId());
    }

    /**
     * A bucket, namespace and table stored before they had ids read the same ids on every read and after a restart,
     * whether or not anything saved them in between, and a namespace created in that bucket repeats its id. The
     * namespace, stored without an owner too, reads its bucket's.
     */
    @Test
    void resourcesStoredBeforeIdsReadTheSameIdsEveryTimeAndAfterARestart(@TempDir Path directory) throws Exception {
        Path snapshot = directory.resolve("s3tables.json");
        Path unsaved = directory.resolve("unsaved.json");
        String arn = "arn:aws:s3tables:" + REGION + ":" + ACCOUNT_ID + ":bucket/" + BUCKET;
        seed(snapshot, legacyBucket(arn), false);
        Files.copy(snapshot, unsaved);

        StorageBackend<String, TableBucket> first = openSnapshot(snapshot);
        List<String> ids;
        try {
            S3TablesService reader = persistentService(first);
            ids = ids(reader, arn);
            assertEquals(ids, ids(reader, arn));
            assertTrue(ids.stream().allMatch(id -> UUID_FORM.matcher(id).matches()), ids.toString());
            assertNotEquals(ids.get(0), ids.get(1));
            assertEquals(ids.get(0), reader.createNamespace(arn, List.of("staging"), REGION).getTableBucketId());
            assertEquals(ACCOUNT_ID, reader.getNamespace(arn, "analytics", REGION).getOwnerAccountId());
        } finally {
            StorageTestBackends.close(first);
        }

        for (Path restarted : List.of(snapshot, unsaved)) {
            StorageBackend<String, TableBucket> backend = openSnapshot(restarted);
            try {
                S3TablesService reader = persistentService(backend);
                assertEquals(ids, ids(reader, arn), restarted.toString());
                assertEquals(ACCOUNT_ID, reader.getNamespace(arn, "analytics", REGION).getOwnerAccountId());
            } finally {
                StorageTestBackends.close(backend);
            }
        }
    }

    /**
     * A background flush can save a bucket that has its derived id before its namespace and table have theirs. That
     * bucket reads the ids and the owner that the same bucket saved with no ids reads.
     */
    @Test
    void bucketSavedWithItsIdButNotItsNamespacesAndTablesReadsTheIdsOfOneSavedWithNone(@TempDir Path directory)
            throws Exception {
        String arn = "arn:aws:s3tables:" + REGION + ":" + ACCOUNT_ID + ":bucket/" + BUCKET;
        Path none = directory.resolve("none.json");
        Path partial = directory.resolve("partial.json");
        seed(none, legacyBucket(arn), false);
        List<String> expected;
        StorageBackend<String, TableBucket> unmigrated = openSnapshot(none);
        try {
            expected = ids(persistentService(unmigrated), arn);
        } finally {
            StorageTestBackends.close(unmigrated);
        }
        TableBucket bucket = legacyBucket(arn);
        bucket.setTableBucketId(expected.getFirst());
        seed(partial, bucket, true);

        StorageBackend<String, TableBucket> backend = openSnapshot(partial);
        try {
            S3TablesService reader = persistentService(backend);
            assertEquals(expected, ids(reader, arn));
            assertEquals(ACCOUNT_ID, reader.getNamespace(arn, "analytics", REGION).getOwnerAccountId());
        } finally {
            StorageTestBackends.close(backend);
        }
    }

    @Test
    void roundTripsPoliciesAndTypedMaintenanceConfigurations() {
        String arn = createBucketWithNamespace("analytics");
        createTable(arn, "analytics", "events");
        Map<String, Object> bucketMaintenance = Map.of("unreferencedFileRemoval", Map.of("status", "enabled"));
        Map<String, Object> tableMaintenance = Map.of("status", "enabled");

        service.putTableBucketPolicy(arn, "{\"Version\":\"2012-10-17\"}", REGION);
        service.putTableBucketMaintenance(arn, "UNREFERENCED_FILE_REMOVAL", bucketMaintenance, REGION);
        service.putTablePolicy(arn, "analytics", "events", "{\"Statement\":[]}", REGION);
        service.putTableMaintenance(arn, "analytics", "events", "ICEBERG_COMPACTION", tableMaintenance, REGION);

        assertEquals("{\"Version\":\"2012-10-17\"}", service.getTableBucketPolicy(arn, REGION));
        assertEquals(bucketMaintenance, service.getTableBucketMaintenance(arn, "UNREFERENCED_FILE_REMOVAL", REGION));
        assertEquals(Map.of("UNREFERENCED_FILE_REMOVAL", bucketMaintenance),
                service.getTableBucketMaintenanceConfigurations(arn, REGION));
        assertEquals("{\"Statement\":[]}", service.getTablePolicy(arn, "analytics", "events", REGION));
        assertEquals(tableMaintenance,
                service.getTableMaintenance(arn, "analytics", "events", "ICEBERG_COMPACTION", REGION));
        assertEquals(Map.of("ICEBERG_COMPACTION", tableMaintenance),
                service.getTableMaintenanceConfigurations(arn, "analytics", "events", REGION));

        service.deleteTableBucketPolicy(arn, REGION);
        service.deleteTablePolicy(arn, "analytics", "events", REGION);
        assertError("NotFoundException", () -> service.getTableBucketPolicy(arn, REGION));
        assertError("NotFoundException", () -> service.getTablePolicy(arn, "analytics", "events", REGION));
    }

    @Test
    void tagResourceMergesIntoTheBucketsOrTheTablesTagsAndUntagResourceRemovesThem() {
        TableBucket bucket = service.createTableBucket(BUCKET, null, null, Map.of("team", "data"), REGION);
        service.createNamespace(bucket.getArn(), List.of("analytics"), REGION);
        S3Table table = createTable(bucket.getArn(), "analytics", "events");
        String token = table.getVersionToken();

        service.tagResource(bucket.getArn(), Map.of("team", "platform", "env", "dev"), REGION);
        service.tagResource(table.getArn(), Map.of("owner", "alice"), REGION);

        assertEquals(Map.of("team", "platform", "env", "dev"), service.listTagsForResource(bucket.getArn(), REGION));
        assertEquals(Map.of("owner", "alice"), service.listTagsForResource(table.getArn(), REGION));
        assertEquals(Map.of("team", "platform", "env", "dev"), service.storedTags(bucket.getArn()));
        assertEquals(token, service.getTable(bucket.getArn(), "analytics", "events", REGION).getVersionToken(),
                "tagging a table leaves its version token");

        service.untagResource(bucket.getArn(), List.of("env", "absent"), REGION);
        service.untagResource(table.getArn(), List.of("owner"), REGION);

        assertEquals(Map.of("team", "platform"), service.listTagsForResource(bucket.getArn(), REGION));
        assertEquals(Map.of(), service.listTagsForResource(table.getArn(), REGION));
        assertEquals(Map.of(), service.storedTags(table.getArn()));
    }

    @Test
    void aFailedSaveLeavesTheTagsTagResourceAndUntagResourceWouldHaveChanged() {
        TableBucket bucket = service.createTableBucket(BUCKET, null, null, Map.of("team", "data"), REGION);
        service.createNamespace(bucket.getArn(), List.of("analytics"), REGION);
        S3Table table = service.createTable(bucket.getArn(), "analytics", "events", "ICEBERG", null, null, null,
                Map.of("owner", "alice"), REGION);
        Mockito.doThrow(new IllegalStateException("disk full")).when(store).put(Mockito.anyString(), Mockito.any());

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(bucket.getArn(), Map.of("team", "platform", "env", "dev"), REGION));
        assertThrows(IllegalStateException.class,
                () -> service.untagResource(table.getArn(), List.of("owner"), REGION));

        Mockito.doCallRealMethod().when(store).put(Mockito.anyString(), Mockito.any());
        assertEquals(Map.of("team", "data"), service.listTagsForResource(bucket.getArn(), REGION));
        assertEquals(Map.of("owner", "alice"), service.listTagsForResource(table.getArn(), REGION));
        assertEquals(Map.of("owner", "alice"), service.storedTags(table.getArn()));
    }

    @Test
    void aFailedSaveLeavesTheBucketEncryptionAndItsTablesAsTheyWere() {
        String arn = createBucketWithNamespace("analytics");
        createTable(arn, "analytics", "events");
        Map<String, String> kms = Map.of("sseAlgorithm", "aws:kms",
                "kmsKeyArn", "arn:aws:kms:us-east-1:000000000000:key/9f135f7d-d012-4be8-951a-e8517782f780");
        Mockito.doThrow(new IllegalStateException("disk full")).when(store).put(Mockito.anyString(), Mockito.any());

        assertThrows(IllegalStateException.class, () -> service.putTableBucketEncryption(arn, kms, REGION));

        Mockito.doCallRealMethod().when(store).put(Mockito.anyString(), Mockito.any());
        assertEquals(Map.of("sseAlgorithm", "AES256"), service.getTableBucketEncryption(arn, REGION));
        assertNull(service.getTable(arn, "analytics", "events", REGION).getEncryptionConfiguration());
        service.putTableBucketEncryption(arn, kms, REGION);
        Mockito.doThrow(new IllegalStateException("disk full")).when(store).put(Mockito.anyString(), Mockito.any());

        assertThrows(IllegalStateException.class, () -> service.deleteTableBucketEncryption(arn, REGION));

        Mockito.doCallRealMethod().when(store).put(Mockito.anyString(), Mockito.any());
        assertEquals(kms, service.getTableBucketEncryption(arn, REGION));
    }

    @Test
    void putTableBucketEncryptionRefusesAnUnknownAlgorithmOrAKmsConfigurationWithoutAKey() {
        String arn = createBucket().getArn();

        assertBadRequest("encryptionConfiguration is required.",
                () -> service.putTableBucketEncryption(arn, null, REGION));
        assertBadRequest("sseAlgorithm must be AES256 or aws:kms.",
                () -> service.putTableBucketEncryption(arn, Map.of("sseAlgorithm", "bogus"), REGION));
        assertBadRequest("kmsKeyArn is required when sseAlgorithm is aws:kms.",
                () -> service.putTableBucketEncryption(arn, Map.of("sseAlgorithm", "aws:kms"), REGION));
        assertEquals(Map.of("sseAlgorithm", "AES256"), service.getTableBucketEncryption(arn, REGION));
    }

    @Test
    void aRenamedTableKeepsItsTagsUnderItsArn() {
        String arn = createBucketWithNamespace("analytics");
        S3Table table = createTable(arn, "analytics", "events");
        service.tagResource(table.getArn(), Map.of("owner", "alice"), REGION);

        service.renameTable(arn, "analytics", "events", null, "daily_events", null, REGION);

        assertEquals(Map.of("owner", "alice"), service.listTagsForResource(table.getArn(), REGION));
    }

    @Test
    void tagOperationsOnAResourceThatDoesNotExistAreNotFound() {
        String arn = createBucketWithNamespace("analytics");
        S3Table table = createTable(arn, "analytics", "events");
        service.deleteTable(arn, "analytics", "events", REGION);
        String otherBucket = arn.replace(BUCKET, "other-bucket");

        assertNotFound(TABLE_NOT_FOUND, () -> service.listTagsForResource(table.getArn(), REGION));
        assertNotFound(TABLE_NOT_FOUND, () -> service.tagResource(table.getArn(), Map.of("k", "v"), REGION));
        assertNotFound(TABLE_NOT_FOUND, () -> service.untagResource(table.getArn(), List.of("k"), REGION));
        assertNotFound(TABLE_NOT_FOUND, () -> service.listTagsForResource(otherBucket + "/table/" + UUID.randomUUID(),
                REGION));
        assertNotFound(BUCKET_NOT_FOUND, () -> service.listTagsForResource(otherBucket, REGION));
        assertNotFound(BUCKET_NOT_FOUND, () -> service.listTagsForResource(arn.replace(REGION, "eu-west-1"), REGION));
        assertNotFound(BUCKET_NOT_FOUND, () -> service.listTagsForResource(arn + "/namespace/analytics", REGION));
        assertNotFound(BUCKET_NOT_FOUND, () -> service.listTagsForResource("not-an-arn", REGION));
    }

    @Test
    void tagResourceRefusesTagsAwsWouldNotStore() {
        TableBucket bucket = createBucket();
        String arn = bucket.getArn();

        assertBadRequest("Tags beginning with 'aws:' are reserved for system use.",
                () -> service.tagResource(arn, Map.of("aws:team", "data"), REGION));
        assertBadRequest("The provided tags are invalid. Tag key can only contain alphanumeric characters, "
                + "spaces, and _.:/=+@-", () -> service.tagResource(arn, Map.of("team#1", "data"), REGION));
        assertBadRequest(oneViolation("Value at 'tags' failed to satisfy constraint: Member must not be null"),
                () -> service.tagResource(arn, null, REGION));
        assertBadRequest(oneViolation(KEY_LENGTH), () -> service.tagResource(arn, Map.of("", "data"), REGION));
        assertBadRequest(oneViolation(KEY_LENGTH), () -> service.tagResource(arn, Map.of("k".repeat(129), "v"), REGION));
        assertBadRequest(oneViolation(VALUE_LENGTH),
                () -> service.tagResource(arn, Map.of("k", "v".repeat(257)), REGION));
        assertBadRequest("2 validation errors detected: " + KEY_LENGTH + "; " + VALUE_LENGTH,
                () -> service.tagResource(arn, Map.of("k".repeat(129), "v".repeat(257)), REGION));
        Map<String, String> nullValue = new HashMap<>();
        nullValue.put("k", null);
        assertBadRequest(oneViolation(VALUE_LENGTH), () -> service.tagResource(arn, nullValue, REGION));
        assertBadRequest(oneViolation("Value at 'tagKeys' failed to satisfy constraint: Member must not be null"),
                () -> service.untagResource(arn, List.of(), REGION));
        assertBadRequest(oneViolation("Value at 'tagKeys' failed to satisfy constraint: Member must satisfy "
                + "constraint: [Member must have length less than or equal to 128, Member must have length greater "
                + "than or equal to 1]"), () -> service.untagResource(arn, List.of("k".repeat(129)), REGION));
        assertEquals(Map.of(), service.listTagsForResource(arn, REGION));

        service.tagResource(arn, Map.of("k".repeat(128), "v".repeat(256), "empty", ""), REGION);
        assertEquals(2, service.listTagsForResource(arn, REGION).size());
    }

    @Test
    void tagResourceCountsTheTagsTheResourceAlreadyHasAgainstTheLimitOfFifty() {
        String arn = createBucket().getArn();
        service.tagResource(arn, numberedTags(0, 49), REGION);
        service.tagResource(arn, Map.of("key-0", "replaced"), REGION);

        assertBadRequest(TOO_MANY_TAGS,
                () -> service.tagResource(arn, numberedTags(49, 51), REGION));
        assertEquals(49, service.listTagsForResource(arn, REGION).size());
        service.tagResource(arn, numberedTags(49, 50), REGION);
        assertEquals(50, service.listTagsForResource(arn, REGION).size());
    }

    @Test
    void createRefusesTheTagsTagResourceRefuses() {
        assertBadRequest("Tags beginning with 'aws:' are reserved for system use.",
                () -> service.createTableBucket(BUCKET, null, null, Map.of("aws:team", "data"), REGION));
        assertBadRequest(TOO_MANY_TAGS,
                () -> service.createTableBucket(BUCKET, null, null, numberedTags(0, 51), REGION));
        assertEquals(List.of(), service.listTableBuckets(null, REGION));
        String arn = createBucketWithNamespace("analytics");
        assertBadRequest("Tags beginning with 'aws:' are reserved for system use.",
                () -> service.createTable(arn, "analytics", "events", "ICEBERG", null, null, null,
                        Map.of("aws:team", "data"), REGION));
        assertError("NotFoundException", () -> service.getTable(arn, "analytics", "events", REGION));
    }

    private static Map<String, String> numberedTags(int from, int to) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = from; i < to; i++) {
            tags.put("key-" + i, "value");
        }
        return tags;
    }

    private static String oneViolation(String violation) {
        return "1 validation error detected: " + violation;
    }

    private void assertNotFound(String expectedMessage, Executable action) {
        AwsException exception = assertThrows(AwsException.class, action);
        assertEquals("NotFoundException", exception.getErrorCode());
        assertEquals(expectedMessage, exception.getMessage());
    }

    private void assertBadRequest(String expectedMessage, Executable action) {
        AwsException exception = assertThrows(AwsException.class, action);
        assertEquals("BadRequestException", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
        assertEquals(expectedMessage, exception.getMessage());
    }

    /** The bucket's id, the namespace's, and the ids its table repeats, as GetTableBucket, GetNamespace and GetTable read them. */
    private static List<String> ids(S3TablesService reader, String arn) {
        Namespace namespace = reader.getNamespace(arn, "analytics", REGION);
        S3Table table = reader.getTable(arn, "analytics", "events", REGION);
        return List.of(reader.getTableBucket(arn, REGION).getTableBucketId(), namespace.getNamespaceId(),
                namespace.getTableBucketId(), table.getNamespaceId(), table.getTableBucketId());
    }

    /** Saves {@code bucket} to {@code snapshot}, then rewrites it as {@link #withoutIdKeys} does. */
    private static void seed(Path snapshot, TableBucket bucket, boolean keepBucketId) throws IOException {
        StorageBackend<String, TableBucket> backend = openSnapshot(snapshot);
        persisted(backend).put(REGION + "::" + BUCKET, bucket);
        StorageTestBackends.close(backend);
        withoutIdKeys(snapshot, keepBucketId);
    }

    /**
     * Rewrites {@code snapshot} as a Floci from before ids wrote it: without the id keys, not with null ones, and
     * without a namespace's owner. A bucket is the object holding {@code namespaces}, a namespace the one holding
     * {@code tables}, and a table the one holding {@code versionToken}. With {@code keepBucketId} the bucket keeps
     * its id, as a flush in the middle of filling them would save it.
     */
    private static void withoutIdKeys(Path snapshot, boolean keepBucketId) throws IOException {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        JsonNode root = mapper.readTree(snapshot.toFile());
        List<JsonNode> pending = new ArrayList<>(List.of(root));
        while (!pending.isEmpty()) {
            JsonNode node = pending.removeLast();
            if (node instanceof ObjectNode object && !(keepBucketId && object.has("namespaces"))) {
                object.remove(List.of("tableBucketId", "namespaceId"));
                if (object.has("tables")) {
                    object.remove("ownerAccountId");
                }
            }
            node.forEach(pending::add);
        }
        mapper.writeValue(snapshot.toFile(), root);
        String written = Files.readString(snapshot);
        List<JsonNode> buckets = root.findParents("namespaces");
        List<JsonNode> namespaces = root.findParents("tables");
        List<JsonNode> tables = root.findParents("versionToken");
        assertFalse(buckets.isEmpty() || namespaces.isEmpty() || tables.isEmpty(), written);
        for (JsonNode bucket : buckets) {
            assertEquals(keepBucketId, bucket.has("tableBucketId"), written);
        }
        for (JsonNode namespace : namespaces) {
            assertFalse(namespace.has("namespaceId") || namespace.has("tableBucketId")
                    || namespace.has("ownerAccountId"), written);
        }
        for (JsonNode table : tables) {
            assertFalse(table.has("namespaceId") || table.has("tableBucketId"), written);
        }
    }

    private static TableBucket legacyBucket(String arn) {
        TableBucket bucket = new TableBucket(BUCKET, arn, "2026-01-01T00:00:00Z", ACCOUNT_ID, null, null, Map.of());
        Namespace namespace = new Namespace("analytics", "2026-01-01T00:00:00Z");
        S3Table table = new S3Table("events", arn + "/table/" + UUID.randomUUID(), "analytics", "ICEBERG",
                UUID.randomUUID().toString(), null, "2026-01-01T00:00:00Z", ACCOUNT_ID, null, null, null, Map.of());
        table.setWarehouseLocation("s3://legacy--table-s3");
        namespace.getTables().put("events", table);
        bucket.getNamespaces().put("analytics", namespace);
        return bucket;
    }

    private static StorageBackend<String, TableBucket> openSnapshot(Path snapshot) {
        StorageBackend<String, TableBucket> backend = StorageTestBackends.create("persistent", snapshot, null,
                new TypeReference<Map<String, TableBucket>>() {}, 60_000);
        backend.load();
        return backend;
    }

    private static AccountAwareStorageBackend<TableBucket> persisted(StorageBackend<String, TableBucket> backend) {
        return new AccountAwareStorageBackend<>(backend, null, ACCOUNT_ID);
    }

    private S3TablesService persistentService(StorageBackend<String, TableBucket> backend) {
        StorageFactory factory = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return (AccountAwareStorageBackend<V>) persisted(backend);
            }
        };
        return new S3TablesService(factory, new RegionResolver(REGION, ACCOUNT_ID), s3Service, icebergMetadata);
    }

    private TableBucket createBucket() {
        return service.createTableBucket(BUCKET, null, null, Map.of(), REGION);
    }

    private String createBucketWithNamespace(String namespace) {
        TableBucket bucket = createBucket();
        service.createNamespace(bucket.getArn(), List.of(namespace), REGION);
        return bucket.getArn();
    }

    private List<String> tableNames(List<S3Table> tables) {
        return tables.stream().map(S3Table::getName).toList();
    }

    /** A bucket-wide listing holds one name in several namespaces, so a page is told apart by both. */
    private List<String> qualifiedNames(List<S3Table> tables) {
        return tables.stream().map(table -> table.getNamespace() + "/" + table.getName()).toList();
    }

    private S3Table createTable(String arn, String namespace, String name) {
        return service.createTable(arn, namespace, name, "ICEBERG",
                Map.of("iceberg", Map.of("metadataLocation", "s3://warehouse/" + name + "/metadata/v1.json")),
                null, null, Map.of(), REGION);
    }

    private void assertError(String expectedCode, Executable action) {
        AwsException exception = assertThrows(AwsException.class, action);
        assertEquals(expectedCode, exception.getErrorCode());
    }

    @Test
    void allowsOnlyOneConcurrentMetadataUpdatePerVersionToken() throws Exception {
        String arn = createBucketWithNamespace("analytics");
        S3Table created = createTable(arn, "analytics", "events");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<String> first = executor.submit(() -> updateMetadataWithToken(arn, created.getVersionToken(),
                    "s3://warehouse/events/metadata/v2.json", ready, start));
            Future<String> second = executor.submit(() -> updateMetadataWithToken(arn, created.getVersionToken(),
                    "s3://warehouse/events/metadata/v3.json", ready, start));

            assertEquals(true, ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<String> outcomes = List.of(first.get(5, TimeUnit.SECONDS),
                    second.get(5, TimeUnit.SECONDS));

            assertEquals(1L, outcomes.stream().filter("updated"::equals).count());
            assertEquals(1L, outcomes.stream().filter("ConflictException"::equals).count());
        } finally {
            executor.shutdownNow();
        }
    }

    private String updateMetadataWithToken(String arn, String token, String metadataLocation,
                                           CountDownLatch ready,
                                           CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            return "timed out";
        }
        try {
            service.updateTableMetadataLocation(arn, "analytics", "events", metadataLocation, token, REGION);
            return "updated";
        } catch (AwsException exception) {
            return exception.getErrorCode();
        }
    }

}

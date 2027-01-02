package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.glue.model.AuthenticationConfiguration;
import io.floci.aws.services.glue.model.Classifier;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Connection;
import io.floci.aws.services.glue.model.ConnectionInput;
import io.floci.aws.services.glue.model.ConnectionPasswordEncryption;
import io.floci.aws.services.glue.model.Crawler;
import io.floci.aws.services.glue.model.CrawlerTargets;
import io.floci.aws.services.glue.model.DataCatalogEncryptionSettings;
import io.floci.aws.services.glue.model.DataQualityRuleset;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.EncryptionAtRest;
import io.floci.aws.services.glue.model.GluePolicy;
import io.floci.aws.services.glue.model.Job;
import io.floci.aws.services.glue.model.JobCommand;
import io.floci.aws.services.glue.model.JobUpdate;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.PartitionIndex;
import io.floci.aws.services.glue.model.PartitionIndexDescriptor;
import io.floci.aws.services.glue.model.PhysicalConnectionRequirements;
import io.floci.aws.services.glue.model.S3Target;
import io.floci.aws.services.glue.model.SchemaReference;
import io.floci.aws.services.glue.model.SecurityConfiguration;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.glue.model.Trigger;
import io.floci.aws.services.glue.model.UserDefinedFunction;
import io.floci.aws.services.glue.model.Workflow;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.glue.schemaregistry.model.RegistryId;
import io.floci.aws.services.glue.schemaregistry.model.SchemaId;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.aws.testing.ParkingStore;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class GlueServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";

    private static final String AVRO_V1 =
            "{\"type\":\"record\",\"name\":\"User\",\"namespace\":\"x\","
                    + "\"fields\":[{\"name\":\"id\",\"type\":\"long\"}]}";

    private static final String AVRO_V2 =
            "{\"type\":\"record\",\"name\":\"User\",\"namespace\":\"x\","
                    + "\"fields\":[{\"name\":\"id\",\"type\":\"long\"},"
                    + "{\"name\":\"email\",\"type\":[\"null\",\"string\"],\"default\":null}]}";

    @TempDir
    Path tempDir;

    private GlueService glueService;
    private GlueSchemaRegistryService schemaRegistryService;
    private KmsService kmsService;
    private StorageBackend<String, Database> databaseStore;
    private StorageBackend<String, Table> tableStore;
    private StorageBackend<String, Table> tableVersionStore;
    private StorageBackend<String, Map<String, Object>> columnStatisticsStore;
    private StorageBackend<String, Partition> partitionStore;

    @BeforeEach
    void setUp() {
        setUp(new InMemoryStorage<>());
    }

    private void setUp(StorageBackend<String, Partition> partitions) {
        setUp(partitions, new InMemoryStorage<>());
    }

    private void setUp(StorageBackend<String, Partition> partitions,
                       StorageBackend<String, UserDefinedFunction> functions) {
        setUp(partitions, functions, new InMemoryStorage<>());
    }

    private void setUp(StorageBackend<String, Partition> partitions,
                       StorageBackend<String, UserDefinedFunction> functions,
                       StorageBackend<String, Table> tables) {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT_ID);
        StorageFactory storageFactory = new InMemoryStorageFactory(ACCOUNT_ID);
        schemaRegistryService = spy(new GlueSchemaRegistryService(storageFactory, regionResolver));
        kmsService = new KmsService(storageFactory, regionResolver);
        databaseStore = new InMemoryStorage<>();
        tableStore = tables;
        tableVersionStore = new InMemoryStorage<>();
        columnStatisticsStore = new InMemoryStorage<>();
        partitionStore = partitions;
        ResourceGroupsTaggingService tagging = new ResourceGroupsTaggingService(null, regionResolver);
        GlueCustomEntityService customEntities = new GlueCustomEntityService(storageFactory, regionResolver, JacksonConfig.jsonMapper(), tagging);
        glueService = new GlueService(
                databaseStore,
                tableStore,
                tableVersionStore,
                columnStatisticsStore,
                partitionStore,
                new InMemoryStorage<String, PartitionIndexDescriptor>(),
                new InMemoryStorage<String, Map<String, Object>>(),
                functions,
                new InMemoryStorage<String, Job>(),
                new InMemoryStorage<String, Crawler>(),
                new InMemoryStorage<String, Classifier>(),
                new InMemoryStorage<String, Connection>(),
                new InMemoryStorage<String, GluePolicy>(),
                new InMemoryStorage<String, DataCatalogEncryptionSettings>(),
                new InMemoryStorage<String, SecurityConfiguration>(),
                new InMemoryStorage<String, DataQualityRuleset>(),
                new InMemoryStorage<String, Trigger>(),
                new InMemoryStorage<String, Workflow>(),
                schemaRegistryService, customEntities, regionResolver, tagging, kmsService);
        glueService.createDatabase(new Database("db1"));
    }

    @Test
    void createDatabasePersistsCatalogIdSoReadsDoNotWriteIt() {
        assertEquals(ACCOUNT_ID, databaseStore.get("db1").orElseThrow().getCatalogId());
        assertEquals(ACCOUNT_ID, glueService.getDatabase("db1").getCatalogId());
    }

    @Test
    void securityConfigurationCrudPreservesEncryptionAndIsRegionScoped() throws Exception {
        JsonNode encryption = JacksonConfig.jsonMapper().readTree("""
                {"S3Encryption":[{"S3EncryptionMode":"SSE-KMS","KmsKeyArn":"arn:aws:kms:us-east-1:000000000000:key/a"}],
                 "CloudWatchEncryption":{"CloudWatchEncryptionMode":"SSE-KMS"}}
                """);

        SecurityConfiguration created = glueService.createSecurityConfiguration("secure", encryption, REGION);

        assertEquals(encryption, created.getEncryptionConfiguration());
        assertEquals(encryption, glueService.getSecurityConfiguration("secure", REGION).getEncryptionConfiguration());
        assertEquals(1, glueService.getSecurityConfigurations(REGION).size());
        assertTrue(glueService.getSecurityConfigurations("us-west-2").isEmpty());

        AwsException duplicate = assertThrows(AwsException.class,
                () -> glueService.createSecurityConfiguration("secure", encryption, REGION));
        assertEquals("AlreadyExistsException", duplicate.getErrorCode());
        glueService.deleteSecurityConfiguration("secure", REGION);
        AwsException missingGet = assertThrows(AwsException.class,
                () -> glueService.getSecurityConfiguration("secure", REGION));
        assertEquals("EntityNotFoundException", missingGet.getErrorCode());
        AwsException missingDelete = assertThrows(AwsException.class,
                () -> glueService.deleteSecurityConfiguration("secure", REGION));
        assertEquals("EntityNotFoundException", missingDelete.getErrorCode());
    }

        @Test
        void rejectsSecurityConfigurationNamesLongerThan255Characters() throws Exception {
                JsonNode encryption = JacksonConfig.jsonMapper().readTree("{\"EncryptionConfiguration\":{}}");
                String name = "a".repeat(256);

                AwsException exception = assertThrows(AwsException.class,
                                () -> glueService.createSecurityConfiguration(name, encryption, REGION));

                assertEquals("InvalidInputException", exception.getErrorCode());
        }

    @Test
    void databasePersistedBeforeCatalogIdWasModelledIsBackfilledOnRead() {
        Database legacy = new Database("legacy-db");
        legacy.setCatalogId(null);
        databaseStore.put("legacy-db", legacy);

        assertEquals(ACCOUNT_ID, glueService.getDatabase("legacy-db").getCatalogId());
        assertNull(glueService.getDatabase("legacy-db").getCreateTime());
        assertEquals(ACCOUNT_ID, glueService.getDatabases().stream()
                .filter(database -> "legacy-db".equals(database.getName()))
                .findFirst().orElseThrow().getCatalogId());
    }

    @Test
    void getTableWithoutSchemaReferenceReturnsColumnsUnchanged() {
        Table table = new Table();
        table.setName("plain");
        StorageDescriptor sd = new StorageDescriptor();
        Column column = new Column("a", "string");
        column.setParameters(Map.of("trino_type_id", "varchar"));
        sd.setColumns(List.of(column));
        table.setStorageDescriptor(sd);
        glueService.createTable("db1", table);

        Table fetched = glueService.getTable("db1", "plain");

        assertEquals(1, fetched.getStorageDescriptor().getColumns().size());
        assertEquals("a", fetched.getStorageDescriptor().getColumns().get(0).getName());
        assertEquals("0", fetched.getVersionId());
        assertEquals("varchar", fetched.getStorageDescriptor().getColumns().get(0).getParameters().get("trino_type_id"));
        assertNull(fetched.getStorageDescriptor().getSchemaReference());
    }

    @Test
    void updateDatabaseUpdatesMetadata() {
        assertNotNull(glueService.getDatabase("db1"));

        Database database = new Database("db1");
        database.setDescription("updated");
        database.setLocationUri("s3://bucket/database/");
        database.setParameters(Map.of("owner", "test"));

        glueService.updateDatabase("db1", database);

        Database updated = glueService.getDatabase("db1");
        assertEquals("db1", updated.getName());
        assertEquals("updated", updated.getDescription());
        assertEquals("s3://bucket/database/", updated.getLocationUri());
        assertEquals("test", updated.getParameters().get("owner"));
    }

    @Test
    void updateDatabaseRejectsRename() {
        assertNotNull(glueService.getDatabase("db1"));

        Database database = new Database("renamed");

        AwsException exception = assertThrows(AwsException.class, () -> glueService.updateDatabase("db1", database));

        assertEquals("InvalidInputException", exception.getErrorCode());
        assertEquals("Database cannot be renamed", exception.getMessage());
    }

    private static Table paginationTable(String name) {
        Table table = new Table();
        table.setName(name);
        return table;
    }

    @Test
    void catalogDatabaseCursorSurvivesDeletionAndShrinking() {
        glueService.createDatabase(new Database("db2"));
        glueService.createDatabase(new Database("db3"));
        GlueService.Page<Database> first = glueService.getDatabases(2, null);
        glueService.deleteDatabase("db1");
        glueService.deleteDatabase("db2");
        GlueService.Page<Database> last = glueService.getDatabases(2, first.nextToken());
        assertEquals(List.of("db3"), last.items().stream().map(Database::getName).toList());
        assertNull(last.nextToken());
        glueService.deleteDatabase("db3");
        assertTrue(glueService.getDatabases(2, first.nextToken()).items().isEmpty());
    }

    @Test
    void tableCursorIgnoresInsertionsBeforeAndDeletionOfItsItem() {
        createTables("alpha", "charlie", "echo");
        GlueService.Page<Table> first = glueService.getTables("db1", 2, null);
        assertEquals(List.of("alpha", "charlie"), first.items().stream().map(Table::getName).toList());
        glueService.deleteTable("db1", "charlie");
        glueService.createTable("db1", paginationTable("bravo"));
        glueService.createTable("db1", paginationTable("delta"));
        GlueService.Page<Table> last = glueService.getTables("db1", 2, first.nextToken());
        assertEquals(List.of("delta", "echo"), last.items().stream().map(Table::getName).toList());
        assertNull(last.nextToken());
    }

    @Test
    void tableVersionCursorPreservesDescendingOrderAfterAnUpdate() {
        glueService.createTable("db1", paginationTable("versioned"));
        glueService.updateTable("db1", paginationTable("versioned"), null, false);
        glueService.updateTable("db1", paginationTable("versioned"), null, false);
        GlueService.Page<Map<String, Object>> first = glueService.getTableVersions("db1", "versioned", 1, null);
        assertEquals("2", first.items().getFirst().get("VersionId"));
        glueService.updateTable("db1", paginationTable("versioned"), null, false);
        GlueService.Page<Map<String, Object>> second = glueService.getTableVersions("db1", "versioned", 1,
                first.nextToken());
        assertEquals("1", second.items().getFirst().get("VersionId"));
    }

    @Test
    void partitionCursorPreservesTupleOrderAfterItsPrefixShrinks() {
        Table table = paginationTable("partitioned");
        table.setPartitionKeys(List.of(new Column("group", "string"), new Column("value", "string")));
        glueService.createTable("db1", table);
        for (List<String> values : List.of(List.of("a", "first"), List.of("a", "second"),
                List.of("a0", "x"), List.of("aa", "y"), List.of("é", "z"))) {
            Partition partition = new Partition();
            partition.setValues(values);
            glueService.createPartition("db1", "partitioned", partition);
        }
        GlueService.Page<Partition> first = glueService.getPartitions("db1", "partitioned", null, null, 2, null);
        assertEquals(List.of(List.of("a", "first"), List.of("a", "second")),
                first.items().stream().map(Partition::getValues).toList());
        glueService.deletePartition("db1", "partitioned", List.of("a", "first"));
        glueService.deletePartition("db1", "partitioned", List.of("a", "second"));
        for (String value : List.of("middle", "third")) {
            Partition partition = new Partition();
            partition.setValues(List.of("a", value));
            glueService.createPartition("db1", "partitioned", partition);
        }
        GlueService.Page<Partition> last = glueService.getPartitions("db1", "partitioned", null, null, 100,
                first.nextToken());
        assertEquals(List.of(List.of("a", "third"), List.of("a0", "x"), List.of("aa", "y"), List.of("é", "z")),
                last.items().stream().map(Partition::getValues).toList());
        assertNull(last.nextToken());
    }

    @Test
    void tablePagingResolvesOnlyTheReturnedSchemas() {
        schemaRegistryService.createRegistry("r1", null, null, REGION);
        schemaRegistryService.createSchema(new RegistryId("r1", null),
                "users", "AVRO", "BACKWARD", null, AVRO_V1, null, REGION);
        for (String name : List.of("alpha", "bravo", "charlie")) {
            Table table = tableReferencing("r1", "users", null, null);
            table.setName(name);
            glueService.createTable("db1", table);
        }
        clearInvocations(schemaRegistryService);
        GlueService.Page<Table> first = glueService.getTables("db1", 1, null);
        assertEquals("alpha", first.items().getFirst().getName());
        assertEquals("id", first.items().getFirst().getStorageDescriptor().getColumns().getFirst().getName());
        verify(schemaRegistryService, times(1)).getSchemaVersion(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void getTablesWithExpressionFiltersBeforePaginating() {
        createTables("alpha", "beta", "bravo");

        GlueService.Page<Table> first = glueService.getTables("db1", "b.*", 1, null);
        assertEquals(List.of("beta"), first.items().stream().map(Table::getName).toList());
        assertNotNull(first.nextToken());

        GlueService.Page<Table> second = glueService.getTables("db1", "b.*", 1, first.nextToken());
        assertEquals(List.of("bravo"), second.items().stream().map(Table::getName).toList());
        assertNull(second.nextToken());

        GlueService.Page<Table> none = glueService.getTables("db1", "z.*", 10, null);
        assertTrue(none.items().isEmpty());
        assertNull(none.nextToken());

        GlueService.Page<Table> exact = glueService.getTables("db1", "beta", 10, null);
        assertEquals(List.of("beta"), exact.items().stream().map(Table::getName).toList());

        assertEquals(List.of("alpha", "beta", "bravo"),
                glueService.getTables("db1", "", 10, null).items().stream().map(Table::getName).toList());
        assertEquals(List.of("alpha", "beta", "bravo"),
                glueService.getTables("db1", null, 10, null).items().stream().map(Table::getName).toList());
    }

    @Test
    void getTablesWithExpressionResolvesOnlyReturnedSchemas() {
        schemaRegistryService.createRegistry("r1", null, null, REGION);
        schemaRegistryService.createSchema(new RegistryId("r1", null),
                "users", "AVRO", "BACKWARD", null, AVRO_V1, null, REGION);
        for (String name : List.of("alpha", "beta", "bravo")) {
            Table table = tableReferencing("r1", "users", null, null);
            table.setName(name);
            glueService.createTable("db1", table);
        }
        clearInvocations(schemaRegistryService);

        GlueService.Page<Table> first = glueService.getTables("db1", "b.*", 1, null);
        assertEquals(List.of("beta"), first.items().stream().map(Table::getName).toList());
        verify(schemaRegistryService, times(1)).getSchemaVersion(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void getTablesWithInvalidExpressionThrowsInvalidInput() {
        for (String invalid : List.of("[unclosed", "a".repeat(2049), "((a{100}){100}){100}")) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> glueService.getTables("db1", invalid, 10, null));
            assertEquals("InvalidInputException", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }
    }

    @Test
    void getTablesReadsAStarInTheExpressionAsAnyCharacters() {
        createTables("ev", "ev_", "ev_one", "ev_two", "evx");

        assertEquals(List.of("ev", "ev_", "ev_one", "ev_two", "evx"), tableNames("*"));
        assertEquals(List.of("ev_", "ev_one", "ev_two"), tableNames("ev_*"));
        assertEquals(List.of("ev_one"), tableNames("*one"));
        assertEquals(List.of("ev_one", "ev_two"), tableNames("*_*o*"));
        assertEquals(List.of("ev_one", "ev_two"), tableNames("ev_.*"));
        assertEquals(List.of("ev", "ev_", "ev_one", "ev_two", "evx"), tableNames(".*"));
    }

    @Test
    void getTablesKeepsTheRestOfTheExpressionARegularExpressionForTheWholeName() {
        createTables("ev", "ev_", "ev_one", "ev_two", "evx");

        assertEquals(List.of("ev"), tableNames("ev?"));
        assertEquals(List.of("ev_", "evx"), tableNames("ev[_x]"));
        assertEquals(List.of("ev_", "evx"), tableNames("ev."));
        assertEquals(List.of("ev_one"), tableNames("^ev_one$"));
        assertEquals(List.of("ev_one", "ev_two"), tableNames("ev_\\w{3}"));
        assertEquals(List.of(), tableNames("one"));
        assertEquals(List.of(), tableNames("EV_ONE"));
        assertEquals(List.of(), tableNames("EV*"));
        assertEquals(List.of("ev_one"), tableNames("(?i)EV_ONE"));
    }

    @Test
    void getTablesDividesTheExpressionIntoPatternsAtEachBar() {
        createTables("ev", "ev_", "ev_one", "ev_two", "evx");

        assertEquals(List.of("ev_one", "evx"), tableNames("ev_one|evx"));
        assertEquals(List.of("ev_one", "ev_two", "evx"), tableNames("*one|*two|evx"));
        assertEquals(List.of("ev"), tableNames("|ev|"));

        assertExpressionRefused("ev_(one|two)", "Unclosed group near index 7\nev_(one");
    }

    @Test
    void getTablesKeepsAnEscapedOrBracketedStarAndBarLiteral() {
        createTables("a*b", "a.b", "a|b", "axb");

        assertEquals(List.of("a*b"), tableNames("a\\*b"));
        assertEquals(List.of("a*b"), tableNames("a[*]b"));
        assertEquals(List.of("a|b"), tableNames("a\\|b"));
        assertEquals(List.of("a*b", "a|b"), tableNames("a[*|]b"));
        assertEquals(List.of("a*b"), tableNames("\\Qa*b\\E"));
    }

    @Test
    void getTablesPagesThroughAStarPattern() {
        createTables("other", "sales", "sales_2020");

        GlueService.Page<Table> first = glueService.getTables("db1", "sales*", 1, null);
        assertEquals(List.of("sales"), first.items().stream().map(Table::getName).toList());
        GlueService.Page<Table> second = glueService.getTables("db1", "sales*", 1, first.nextToken());
        assertEquals(List.of("sales_2020"), second.items().stream().map(Table::getName).toList());
        assertNull(second.nextToken());
    }

    @Test
    void getTablesRefusesAMalformedExpressionWithTheMessageAwsGives() {
        assertExpressionRefused("andes_[", "Unclosed character class near index 6\nandes_[\n      ^");
        assertExpressionRefused("andes_3_0_(data|events)", "Unclosed group near index 15\nandes_3_0_(data");
        assertExpressionRefused("t[b-a]", "Illegal character range near index 4\nt[b-a]\n    ^");
    }

    @Test
    void getTablesBoundsTheSizeOfAllPatternsTogether() {
        String pattern = "a{1000}";
        createTables("a".repeat(100));

        assertEquals(List.of(), tableNames(String.join("|", Collections.nCopies(9, pattern))));
        assertExpressionRefused(String.join("|", Collections.nCopies(11, pattern)),
                "Invalid table expression: expression too large");
    }

    @Test
    void getTablesMatchesNestedRepeatsWithoutBacktracking() {
        createTables("a".repeat(200));

        assertEquals(List.of(), tableNames("(a+)+b"));
        assertEquals(List.of(), tableNames("*a".repeat(200) + "b"));
    }

    private void createTables(String... names) {
        for (String name : names) {
            glueService.createTable("db1", paginationTable(name));
        }
    }

    private List<String> tableNames(String expression) {
        return glueService.getTables("db1", expression, 100, null).items().stream().map(Table::getName).toList();
    }

    private void assertExpressionRefused(String expression, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> tableNames(expression));
        assertEquals("InvalidInputException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    @Test
    void getTablesWithHexEscapeRepeatMatchesTable() {
        String longName = "a".repeat(200);
        glueService.createTable("db1", paginationTable(longName));

        assertEquals(List.of(longName),
                glueService.getTables("db1", "\\x{61}{200}", 10, null)
                        .items().stream().map(Table::getName).toList());
        assertEquals(List.of(longName),
                glueService.getTables("db1", "\\x61{200}", 10, null)
                        .items().stream().map(Table::getName).toList());
    }

    @Test
    void getTablesRejectsNextTokenWhenExpressionChanges() {
        createTables("alpha", "beta", "bravo");
        GlueService.Page<Table> filteredFirst = glueService.getTables("db1", "b.*", 1, null);
        assertNotNull(filteredFirst.nextToken());

        AwsException changedFilter = assertThrows(AwsException.class,
                () -> glueService.getTables("db1", "a.*", 1, filteredFirst.nextToken()));
        assertEquals("InvalidInputException", changedFilter.getErrorCode());
        assertEquals(400, changedFilter.getHttpStatus());

        AwsException clearedFilter = assertThrows(AwsException.class,
                () -> glueService.getTables("db1", null, 1, filteredFirst.nextToken()));
        assertEquals("InvalidInputException", clearedFilter.getErrorCode());
        assertEquals(400, clearedFilter.getHttpStatus());

        GlueService.Page<Table> unfilteredFirst = glueService.getTables("db1", null, 1, null);
        assertNotNull(unfilteredFirst.nextToken());

        AwsException addedFilter = assertThrows(AwsException.class,
                () -> glueService.getTables("db1", "b.*", 1, unfilteredFirst.nextToken()));
        assertEquals("InvalidInputException", addedFilter.getErrorCode());
        assertEquals(400, addedFilter.getHttpStatus());
    }

    @Test
    void getTableWithValidSchemaReferenceReturnsDerivedColumns() {
        schemaRegistryService.createRegistry("r1", null, null, REGION);
        schemaRegistryService.createSchema(new RegistryId("r1", null),
                "users", "AVRO", "BACKWARD", null, AVRO_V1, null, REGION);

        Table table = tableReferencing("r1", "users", null, null);
        glueService.createTable("db1", table);

        Table fetched = glueService.getTable("db1", "withref");

        assertEquals(1, fetched.getStorageDescriptor().getColumns().size());
        assertEquals("id", fetched.getStorageDescriptor().getColumns().get(0).getName());
        assertEquals("bigint", fetched.getStorageDescriptor().getColumns().get(0).getType());
        assertNotNull(fetched.getStorageDescriptor().getSchemaReference());
    }

    @Test
    void getTablePicksUpNewVersionWhenPinnedToLatest() {
        schemaRegistryService.createRegistry("r1", null, null, REGION);
        schemaRegistryService.createSchema(new RegistryId("r1", null),
                "users", "AVRO", "BACKWARD", null, AVRO_V1, null, REGION);
        Table storedTable = tableReferencing("r1", "users", null, null);
        glueService.createTable("db1", storedTable);

        Table firstFetch = glueService.getTable("db1", "withref");

        assertEquals(1, firstFetch.getStorageDescriptor().getColumns().size());
        assertTrue(storedTable.getStorageDescriptor().getColumns() == null
                || storedTable.getStorageDescriptor().getColumns().isEmpty());

        // Register v2 — adds optional email field.
        schemaRegistryService.registerSchemaVersion(
                new SchemaId("r1", "users", null), AVRO_V2, REGION);

        Table fetched = glueService.getTable("db1", "withref");

        assertEquals(2, fetched.getStorageDescriptor().getColumns().size());
        assertEquals("email", fetched.getStorageDescriptor().getColumns().get(1).getName());
    }

    @Test
    void getTablePinnedToVersionNumberStaysOnThatVersion() {
        schemaRegistryService.createRegistry("r1", null, null, REGION);
        schemaRegistryService.createSchema(new RegistryId("r1", null),
                "users", "AVRO", "BACKWARD", null, AVRO_V1, null, REGION);
        glueService.createTable("db1", tableReferencing("r1", "users", 1L, null));
        schemaRegistryService.registerSchemaVersion(
                new SchemaId("r1", "users", null), AVRO_V2, REGION);

        Table fetched = glueService.getTable("db1", "withref");

        assertEquals(1, fetched.getStorageDescriptor().getColumns().size(), "should still see v1");
    }

    @Test
    void createTableWithBrokenSchemaReferenceThrows() {
        Table table = tableReferencing("does-not-exist", "users", null, null);

        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.createTable("db1", table));
        assertEquals("EntityNotFoundException", ex.getErrorCode());
    }

    @Test
    void getTableWithStaleSchemaReferenceReturnsTableTolerantly() {
        schemaRegistryService.createRegistry("r1", null, null, REGION);
        schemaRegistryService.createSchema(new RegistryId("r1", null),
                "users", "AVRO", "BACKWARD", null, AVRO_V1, null, REGION);
        glueService.createTable("db1", tableReferencing("r1", "users", null, null));

        // Delete the underlying schema after the table was created.
        schemaRegistryService.deleteSchema(new SchemaId("r1", "users", null), REGION);

        Table fetched = glueService.getTable("db1", "withref");

        // Tolerant path: table is returned, columns are whatever was stored at create
        // time (in our case nothing — we never wrote columns explicitly).
        assertNotNull(fetched);
        assertNotNull(fetched.getStorageDescriptor().getSchemaReference());
        assertTrue(fetched.getStorageDescriptor().getColumns() == null
                || fetched.getStorageDescriptor().getColumns().isEmpty());
    }

    @Test
    void getTablesAppliesResolutionToEachTable() {
        schemaRegistryService.createRegistry("r1", null, null, REGION);
        schemaRegistryService.createSchema(new RegistryId("r1", null),
                "users", "AVRO", "BACKWARD", null, AVRO_V1, null, REGION);
        glueService.createTable("db1", tableReferencing("r1", "users", null, null));
        Table plain = new Table();
        plain.setName("plain");
        StorageDescriptor sd = new StorageDescriptor();
        plain.setStorageDescriptor(sd);
        glueService.createTable("db1", plain);

        List<Table> tables = glueService.getTables("db1");

        assertEquals(2, tables.size());
        for (Table t : tables) {
            if ("withref".equals(t.getName())) {
                assertEquals(1, t.getStorageDescriptor().getColumns().size());
            }
        }
    }

    @Test
    void updateTableReplacesExistingDefinitionAndPreservesCreateTime() {
        Table table = new Table();
        table.setName("plain");
        StorageDescriptor sd = new StorageDescriptor();
        sd.setColumns(List.of(new Column("a", "string")));
        table.setStorageDescriptor(sd);
        glueService.createTable("db1", table);

        Table created = glueService.getTable("db1", "plain");
        Table replacement = new Table();
        replacement.setName("plain");
        StorageDescriptor replacementSd = new StorageDescriptor();
        replacementSd.setColumns(List.of(new Column("b", "bigint")));
        replacement.setStorageDescriptor(replacementSd);

        glueService.updateTable("db1", replacement, null, false);

        Table fetched = glueService.getTable("db1", "plain");
        assertEquals(created.getCreateTime(), fetched.getCreateTime());
        assertNotNull(fetched.getUpdateTime());
        assertEquals("1", fetched.getVersionId());
        assertEquals(1, fetched.getStorageDescriptor().getColumns().size());
        assertEquals("b", fetched.getStorageDescriptor().getColumns().get(0).getName());
    }

    @Test
    void updateTableChecksVersionId() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        assertEquals("0", glueService.getTable("db1", "plain").getVersionId());

        Table nonCanonicalVersionReplacement = new Table();
        nonCanonicalVersionReplacement.setName("plain");
        AwsException nonCanonicalVersionEx = assertThrows(AwsException.class,
                () -> glueService.updateTable("db1", nonCanonicalVersionReplacement, "00", false));
        assertEquals("ConcurrentModificationException", nonCanonicalVersionEx.getErrorCode());
        assertEquals("0", glueService.getTable("db1", "plain").getVersionId());

        Table nonNumericVersionReplacement = new Table();
        nonNumericVersionReplacement.setName("plain");
        AwsException nonNumericVersionEx = assertThrows(AwsException.class,
                () -> glueService.updateTable("db1", nonNumericVersionReplacement, "invalid", false));
        assertEquals("ConcurrentModificationException", nonNumericVersionEx.getErrorCode());
        assertEquals("0", glueService.getTable("db1", "plain").getVersionId());

        Table firstReplacement = new Table();
        firstReplacement.setName("plain");
        firstReplacement.setDescription("first");
        glueService.updateTable("db1", firstReplacement, "0", false);
        assertEquals("1", glueService.getTable("db1", "plain").getVersionId());

        Table staleReplacement = new Table();
        staleReplacement.setName("plain");
        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.updateTable("db1", staleReplacement, "0", false));

        assertEquals("ConcurrentModificationException", ex.getErrorCode());
        assertEquals("Update table failed due to concurrent modifications.", ex.getMessage());
    }

    @Test
    void updateTableIncrementsMissingVersionId() {
        Table existing = new Table();
        existing.setName("plain");
        existing.setDatabaseName("db1");
        tableStore.put("db1:plain", existing);

        Table replacement = new Table();
        replacement.setName("plain");
        glueService.updateTable("db1", replacement, null, false);

        assertEquals("1", glueService.getTable("db1", "plain").getVersionId());
    }

    @Test
    void getTableReturnsViewFieldsUnchanged() {
        Table table = new Table();
        table.setName("view");
        table.setOwner("test-owner");
        table.setTableType("VIRTUAL_VIEW");
        table.setViewOriginalText("SELECT 1 AS x");
        table.setViewExpandedText("SELECT 1 AS x");
        table.setParameters(Map.of("presto_view", "true"));
        StorageDescriptor storageDescriptor = new StorageDescriptor();
        storageDescriptor.setColumns(List.of(new Column("x", "int")));
        table.setStorageDescriptor(storageDescriptor);

        glueService.createTable("db1", table);

        Table fetched = glueService.getTable("db1", "view");

        assertEquals("test-owner", fetched.getOwner());
        assertEquals("VIRTUAL_VIEW", fetched.getTableType());
        assertEquals("SELECT 1 AS x", fetched.getViewOriginalText());
        assertEquals("SELECT 1 AS x", fetched.getViewExpandedText());
        assertEquals("true", fetched.getParameters().get("presto_view"));
    }

    @Test
    void deleteDatabaseDeletesDatabaseTablesAndPartitions() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);

        Partition partition = new Partition();
        partition.setValues(List.of("2026"));
        glueService.createPartition("db1", "plain", partition);

        glueService.deleteDatabase("db1");

        assertThrows(AwsException.class, () -> glueService.getDatabase("db1"));
        assertThrows(AwsException.class, () -> glueService.getTable("db1", "plain"));
        assertTrue(tableStore.scan(k -> true).isEmpty());
        assertTrue(partitionStore.scan(k -> true).isEmpty());
    }

    @Test
    void createPartitionRefusesValuesThatAlreadyExist() {
        Table table = new Table();
        table.setName("plain");
        table.setPartitionKeys(List.of(new Column("year", "string")));
        glueService.createTable("db1", table);
        Partition first = new Partition();
        first.setValues(List.of("2026"));
        first.setParameters(Map.of("kept", "yes"));
        glueService.createPartition("db1", "plain", first);

        Partition second = new Partition();
        second.setValues(List.of("2026"));
        second.setParameters(Map.of("kept", "no"));
        AwsException refused = assertThrows(AwsException.class,
                () -> glueService.createPartition("db1", "plain", second));

        assertEquals("AlreadyExistsException", refused.getErrorCode());
        assertEquals(Map.of("kept", "yes"),
                glueService.getPartition("db1", "plain", List.of("2026")).getParameters());
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void concurrentPartitionCreatesPreserveTheFirstWrite(boolean firstInBatch, boolean duplicateInBatch)
            throws Exception {
        PausingPartitionStore store = new PausingPartitionStore();
        setUp(store);
        Table table = new Table();
        table.setName("plain");
        table.setPartitionKeys(List.of(new Column("year", "string")));
        glueService.createTable("db1", table);
        Partition first = new Partition();
        first.setValues(List.of("2026"));
        first.setParameters(Map.of("revision", "first"));
        Partition duplicate = new Partition();
        duplicate.setValues(first.getValues());
        duplicate.setParameters(Map.of("revision", "duplicate"));
        Partition other = new Partition();
        other.setValues(List.of("2027"));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<GlueService.BatchCreatePartitionError>> original = pool.submit(() -> {
                if (firstInBatch) {
                    return glueService.batchCreatePartitions("db1", "plain", List.of(first));
                }
                glueService.createPartition("db1", "plain", first);
                return List.of();
            });
            assertTrue(store.firstRead.await(5, TimeUnit.SECONDS), "first create did not read the partition");
            CountDownLatch duplicateStarted = new CountDownLatch(1);
            Future<List<GlueService.BatchCreatePartitionError>> competing = pool.submit(() -> {
                duplicateStarted.countDown();
                if (duplicateInBatch) {
                    return glueService.batchCreatePartitions("db1", "plain", List.of(duplicate, other));
                }
                glueService.createPartition("db1", "plain", duplicate);
                return List.of();
            });
            assertTrue(duplicateStarted.await(5, TimeUnit.SECONDS), "duplicate create did not start");
            try {
                competing.get(500, TimeUnit.MILLISECONDS);
            } catch (TimeoutException expected) {
                // The duplicate waits while the first create holds its read open.
            } catch (ExecutionException expected) {
                // Check the request's result below after releasing the first create.
            }
            store.release.countDown();

            assertEquals(List.of(), assertDoesNotThrow(() -> original.get(5, TimeUnit.SECONDS)));
            if (duplicateInBatch) {
                assertEquals(List.of(new GlueService.BatchCreatePartitionError(first.getValues(),
                                new GlueService.ErrorDetail("AlreadyExistsException", "Partition already exists."))),
                        assertDoesNotThrow(() -> competing.get(5, TimeUnit.SECONDS)));
                assertEquals(other.getValues(),
                        glueService.getPartition("db1", "plain", other.getValues()).getValues());
            } else {
                ExecutionException rejected = assertThrows(ExecutionException.class,
                        () -> competing.get(5, TimeUnit.SECONDS));
                AwsException failure = assertInstanceOf(AwsException.class, rejected.getCause());
                assertEquals("AlreadyExistsException", failure.getErrorCode());
                assertEquals(400, failure.getHttpStatus());
            }
            assertEquals(first.getParameters(),
                    glueService.getPartition("db1", "plain", first.getValues()).getParameters());
            assertEquals(duplicateInBatch ? 2 : 1, glueService.getPartitions("db1", "plain").size());
        } finally {
            store.release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "partition creates did not stop");
        }
    }

    private static final class PausingPartitionStore extends InMemoryStorage<String, Partition> {
        private final AtomicBoolean pause = new AtomicBoolean(true);
        private final CountDownLatch firstRead = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public Optional<Partition> get(String key) {
            Optional<Partition> found = super.get(key);
            if (pause.compareAndSet(true, false)) {
                firstRead.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS), "first partition read was not released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while holding the first partition read", interrupted);
                }
            }
            return found;
        }
    }

    @Test
    void partitionsCanBeFetchedFilteredAndDeleted() {
        Table table = new Table();
        table.setName("plain");
        table.setPartitionKeys(List.of(new Column("part", "int")));
        glueService.createTable("db1", table);
        Partition first = new Partition();
        first.setValues(List.of("1"));
        glueService.createPartition("db1", "plain", first);
        Partition second = new Partition();
        second.setValues(List.of("2"));
        glueService.createPartition("db1", "plain", second);

        assertEquals(List.of("1"), glueService.getPartition("db1", "plain", List.of("1")).getValues());
        assertEquals(List.of(List.of("1")), glueService.batchGetPartitions(
                        "db1", "plain", List.of(List.of("1"), List.of("missing"))).stream()
                .map(Partition::getValues)
                .toList());
        assertEquals(List.of(List.of("1")), glueService.getPartitions("db1", "plain", "part = 1").stream()
                .map(Partition::getValues)
                .toList());
        assertEquals(List.of(List.of("1"), List.of("2")), glueService.getPartitions("db1", "plain", "part >= 1 AND part <= 2").stream()
                .map(Partition::getValues)
                .sorted((left, right) -> left.get(0).compareTo(right.get(0)))
                .toList());
        assertEquals(List.of(List.of("1")), glueService.getPartitions("db1", "plain", "part in (1, 3)").stream()
                .map(Partition::getValues)
                .toList());
        AwsException invalidExpression = assertThrows(AwsException.class,
                () -> glueService.getPartitions("db1", "plain", "part between 1 and 2"));
        assertEquals("InvalidInputException", invalidExpression.getErrorCode());

        glueService.deletePartition("db1", "plain", List.of("2"));

        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.getPartition("db1", "plain", List.of("2")));
        assertEquals("EntityNotFoundException", ex.getErrorCode());
    }

    @Test
    void getPartitionsReturnsPartitionsSortedByValuesRegardlessOfCreationOrder() {
        Table table = new Table();
        table.setName("plain");
        table.setPartitionKeys(List.of(new Column("year", "string")));
        glueService.createTable("db1", table);
        for (String value : List.of("2028", "2026", "2027")) {
            Partition partition = new Partition();
            partition.setValues(List.of(value));
            glueService.createPartition("db1", "plain", partition);
        }

        // Deterministic ordering: returned in sorted order, not storage-scan order. No re-sort here.
        assertEquals(List.of(List.of("2026"), List.of("2027"), List.of("2028")),
                glueService.getPartitions("db1", "plain").stream()
                        .map(Partition::getValues)
                        .toList());
    }

    @Test
    void readDefaultsFillACopyAndLeaveTheStoredTableAndPartitionAsWritten() {
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setLocation("s3://warehouse/plain/");
        Table table = new Table();
        table.setName("plain");
        table.setStorageDescriptor(descriptor);
        glueService.createTable("db1", table);
        Partition partition = new Partition();
        partition.setValues(List.of("one"));
        partition.setStorageDescriptor(new StorageDescriptor());
        glueService.createPartition("db1", "plain", partition);

        Table read = GlueService.withReadDefaults(glueService.getTable("db1", "plain"));
        Partition readPartition =
                GlueService.withReadDefaults(glueService.getPartition("db1", "plain", List.of("one")));

        assertEquals(0, read.getRetention());
        assertEquals(false, read.getRegisteredWithLakeFormation());
        assertEquals(List.of("one"), readPartition.getValues());
        for (StorageDescriptor filled : List.of(read.getStorageDescriptor(), readPartition.getStorageDescriptor())) {
            assertEquals(false, filled.getCompressed());
            assertEquals(0, filled.getNumberOfBuckets());
            assertEquals(List.of(), filled.getSortColumns());
            assertEquals(false, filled.getStoredAsSubDirectories());
        }
        // Spectrum reads a partition's missing Compressed as its table's, so the stored records keep their nulls.
        Table stored = glueService.getTable("db1", "plain");
        assertNull(stored.getRetention());
        assertNull(stored.getRegisteredWithLakeFormation());
        StorageDescriptor storedPartition = glueService.getPartitions("db1", "plain").get(0).getStorageDescriptor();
        for (StorageDescriptor kept : List.of(stored.getStorageDescriptor(), storedPartition)) {
            assertNull(kept.getCompressed());
            assertNull(kept.getNumberOfBuckets());
            assertNull(kept.getSortColumns());
            assertNull(kept.getStoredAsSubDirectories());
        }
    }

    @Test
    void partitionKeysDoNotCollideForCommaSeparatedValues() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        Partition first = new Partition();
        first.setValues(List.of("a,b"));
        Partition second = new Partition();
        second.setValues(List.of("a", "b"));

        glueService.createPartition("db1", "plain", first);
        glueService.createPartition("db1", "plain", second);

        assertEquals(List.of("a,b"), glueService.getPartition("db1", "plain", List.of("a,b")).getValues());
        assertEquals(List.of("a", "b"), glueService.getPartition("db1", "plain", List.of("a", "b")).getValues());
    }

    @Test
    void batchCreatePartitionCreatesNewPartitionsAndReportsDuplicates() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        Partition first = new Partition();
        first.setValues(List.of("2026"));
        Partition duplicate = new Partition();
        duplicate.setValues(List.of("2026"));
        Partition second = new Partition();
        second.setValues(List.of("2027"));

        List<GlueService.BatchCreatePartitionError> firstResult =
                glueService.batchCreatePartitions("db1", "plain", List.of(first, second));
        List<GlueService.BatchCreatePartitionError> secondResult =
                glueService.batchCreatePartitions("db1", "plain", List.of(duplicate));

        assertTrue(firstResult.isEmpty());
        assertEquals(1, secondResult.size());
        assertEquals(List.of("2026"), secondResult.getFirst().partitionValues());
        assertEquals("AlreadyExistsException", secondResult.getFirst().errorDetail().errorCode());
        assertEquals(2, glueService.getPartitions("db1", "plain").size());
    }

    @Test
    void batchUpdatePartitionUpdatesPartitionsAndReportsMissingPartitions() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        Partition existing = new Partition();
        existing.setValues(List.of("2026"));
        existing.setParameters(Map.of("before", "yes"));
        glueService.createPartition("db1", "plain", existing);
        Partition updated = new Partition();
        updated.setValues(List.of("2026"));
        updated.setParameters(Map.of("after", "yes"));
        Partition missing = new Partition();
        missing.setValues(List.of("missing"));

        List<GlueService.BatchUpdatePartitionError> result = glueService.batchUpdatePartitions("db1", "plain", List.of(
                new GlueService.BatchUpdatePartitionEntry(List.of("2026"), updated),
                new GlueService.BatchUpdatePartitionEntry(List.of("missing"), missing)));

        assertEquals(Map.of("after", "yes"), glueService.getPartition("db1", "plain", List.of("2026")).getParameters());
        assertEquals(1, result.size());
        assertEquals(List.of("missing"), result.getFirst().partitionValueList());
        assertEquals("EntityNotFoundException", result.getFirst().errorDetail().errorCode());
        assertEquals("Partition [missing] not found", result.getFirst().errorDetail().errorMessage());
    }

    @Test
    void updatePartitionUpdatesPartitionAndThrowsForMissingPartition() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        Partition existing = new Partition();
        existing.setValues(List.of("2026"));
        existing.setParameters(Map.of("before", "yes"));
        glueService.createPartition("db1", "plain", existing);
        Partition updated = new Partition();
        updated.setValues(List.of("2026"));
        updated.setParameters(Map.of("after", "yes"));

        glueService.updatePartition("db1", "plain", List.of("2026"), updated);

        assertEquals(Map.of("after", "yes"), glueService.getPartition("db1", "plain", List.of("2026")).getParameters());
        Partition missing = new Partition();
        missing.setValues(List.of("missing"));
        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.updatePartition("db1", "plain", List.of("missing"), missing));
        assertEquals("EntityNotFoundException", ex.getErrorCode());
        assertEquals("Partition [missing] not found", ex.getMessage());
    }

    @Test
    void deletePartitionForMissingPartitionThrows() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);

        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.deletePartition("db1", "plain", List.of("missing")));

        assertEquals("EntityNotFoundException", ex.getErrorCode());
        assertEquals("Cannot find partition.", ex.getMessage());
    }

    @Test
    void stringStatisticsWithoutAverageLengthReadBackWithZero() {
        Table table = new Table();
        table.setName("nulls");
        glueService.createTable("db1", table);
        Map<String, Object> statistics = Map.of(
                "ColumnName", "a",
                "ColumnType", "string",
                "AnalyzedTime", Instant.EPOCH,
                "StatisticsData", Map.of(
                        "Type", "STRING",
                        "StringColumnStatisticsData", Map.of("NumberOfNulls", 1, "NumberOfDistinctValues", 0)));

        glueService.updateColumnStatisticsForTable("db1", "nulls", List.of(statistics));
        Map<String, Object> stored = glueService.getColumnStatisticsForTable("db1", "nulls", List.of("a"))
                .columnStatisticsList().get(0);

        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ((Map<String, Object>) stored.get("StatisticsData"))
                .get("StringColumnStatisticsData");
        assertEquals(0, data.get("AverageLength"));
        assertEquals(0, data.get("MaximumLength"));
        assertEquals(1, data.get("NumberOfNulls"));
        Map<String, Object> raw = columnStatisticsStore.scan(key -> true).get(0);
        assertFalse(((Map<?, ?>) ((Map<?, ?>) raw.get("StatisticsData")).get("StringColumnStatisticsData"))
                .containsKey("AverageLength"));
    }

    @Test
    void partitionBinaryStatisticsWithoutLengthsReadBackWithZero() {
        Table table = new Table();
        table.setName("blobs");
        glueService.createTable("db1", table);
        Partition partition = new Partition();
        partition.setValues(List.of("1"));
        glueService.createPartition("db1", "blobs", partition);
        Map<String, Object> statistics = Map.of(
                "ColumnName", "payload",
                "ColumnType", "binary",
                "AnalyzedTime", Instant.EPOCH,
                "StatisticsData", Map.of(
                        "Type", "BINARY",
                        "BinaryColumnStatisticsData", Map.of("NumberOfNulls", 2)));

        glueService.updateColumnStatisticsForPartition("db1", "blobs", List.of("1"), List.of(statistics));
        Map<String, Object> stored = glueService.getColumnStatisticsForPartition(
                "db1", "blobs", List.of("1"), List.of("payload")).columnStatisticsList().get(0);

        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ((Map<String, Object>) stored.get("StatisticsData"))
                .get("BinaryColumnStatisticsData");
        assertEquals(0, data.get("MaximumLength"));
        assertEquals(0, data.get("AverageLength"));
        assertEquals(2, data.get("NumberOfNulls"));
    }

    @Test
    void partitionColumnStatisticsCanBeUpdatedFetchedAndDeleted() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        Partition partition = new Partition();
        partition.setValues(List.of("1"));
        glueService.createPartition("db1", "plain", partition);
        Map<String, Object> statistics = Map.of(
                "ColumnName", "id",
                "ColumnType", "int",
                "AnalyzedTime", Instant.EPOCH,
                "StatisticsData", Map.of(
                        "Type", "LONG",
                        "LongColumnStatisticsData", Map.of(
                                "MinimumValue", 1,
                                "MaximumValue", 10,
                                "NumberOfNulls", 0,
                                "NumberOfDistinctValues", 10)));

        glueService.updateColumnStatisticsForPartition("db1", "plain", List.of("1"), List.of(statistics));
        GlueService.ColumnStatisticsResult result = glueService.getColumnStatisticsForPartition(
                "db1", "plain", List.of("1"), List.of("id", "missing"));

        assertEquals(List.of(statistics), result.columnStatisticsList());
        assertEquals(1, result.errors().size());
        assertEquals("missing", result.errors().get(0).columnName());
        assertEquals(
                new GlueService.ErrorDetail("EntityNotFoundException", "Statistics do not exist for this column"),
                result.errors().get(0).error());

        glueService.deleteColumnStatisticsForPartition("db1", "plain", List.of("1"), "id");
        GlueService.ColumnStatisticsResult afterDelete = glueService.getColumnStatisticsForPartition(
                "db1", "plain", List.of("1"), List.of("id"));

        assertTrue(afterDelete.columnStatisticsList().isEmpty());
        assertEquals(1, afterDelete.errors().size());
    }

    @Test
    void updatePartitionColumnStatisticsRejectsMissingRequiredFields() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        Partition partition = new Partition();
        partition.setValues(List.of("1"));
        glueService.createPartition("db1", "plain", partition);

        for (String field : List.of(
                GlueService.COLUMN_NAME,
                GlueService.COLUMN_TYPE,
                GlueService.ANALYZED_TIME,
                GlueService.STATISTICS_DATA)) {
            Map<String, Object> statistics = new LinkedHashMap<>(columnStatistics("id"));
            statistics.remove(field);

            AwsException exception = assertThrows(AwsException.class,
                    () -> glueService.updateColumnStatisticsForPartition("db1", "plain", List.of("1"), List.of(statistics)));

            assertEquals("InvalidInputException", exception.getErrorCode());
            assertEquals(field + " is required", exception.getMessage());
        }
    }

    @Test
    void deleteDatabaseDoesNotDeleteSimilarDatabaseNames() {
        glueService.createDatabase(new Database("a"));
        glueService.createDatabase(new Database("a:b"));
        Table similarDatabaseTable = new Table();
        similarDatabaseTable.setName("t");
        glueService.createTable("a:b", similarDatabaseTable);

        glueService.deleteDatabase("a");

        assertEquals("t", glueService.getTable("a:b", "t").getName());
    }

    @Test
    void deleteDatabaseForMissingDatabaseThrows() {
        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.deleteDatabase("missing"));

        assertEquals("EntityNotFoundException", ex.getErrorCode());
    }

    @Test
    void internalTableLookupNamesTheMissingTableButTheApiAndVersionReadsKeepTheConstant() {
        AwsException internal = assertThrows(AwsException.class, () -> glueService.getTable("db1", "ghost"));
        assertEquals("EntityNotFoundException", internal.getErrorCode());
        assertEquals("Table ghost not found.", internal.getMessage());

        assertEquals("Entity Not Found", assertThrows(AwsException.class,
                () -> glueService.getTableEntity("db1", "ghost")).getMessage());
        assertEquals("Entity Not Found", assertThrows(AwsException.class,
                () -> glueService.getTableVersions("db1", "ghost")).getMessage());
    }

    @Test
    void deleteCreatedTableLeavesATableOfTheSameNameCreatedSince() {
        Table created = new Table();
        created.setName("taken_back");
        glueService.createTable("db1", created);
        glueService.deleteTable("db1", "taken_back");
        glueService.deleteCreatedTable("db1", created);

        Table replacement = new Table();
        replacement.setName("taken_back");
        replacement.setCreateTime(created.getCreateTime().plusMillis(1));
        glueService.createTable("db1", replacement);
        glueService.deleteCreatedTable("db1", created);
        assertEquals(replacement.getCreateTime(), glueService.getTable("db1", "taken_back").getCreateTime());

        glueService.deleteCreatedTable("db1", replacement);
        assertThrows(AwsException.class, () -> glueService.getTable("db1", "taken_back"));
    }

    @Test
    void deleteTableForMissingTableThrows() {
        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.deleteTable("db1", "missing_table"));

        assertEquals("EntityNotFoundException", ex.getErrorCode());
        assertEquals("Table missing_table not found.", ex.getMessage());
    }

    @Test
    void updateTableWithCurrentVersionIdSucceedsAndIncrementsVersionId() {
        Table table = new Table();
        table.setName("plain");
        table.setParameters(Map.of("metadata_location", "s3://bucket/v1.metadata.json"));
        glueService.createTable("db1", table);

        Table created = glueService.getTable("db1", "plain");
        Table replacement = new Table();
        replacement.setName("plain");
        replacement.setParameters(Map.of("metadata_location", "s3://bucket/v2.metadata.json"));

        glueService.updateTable("db1", replacement, created.getVersionId(), false);

        Table fetched = glueService.getTable("db1", "plain");
        assertEquals("1", fetched.getVersionId());
        assertEquals("s3://bucket/v2.metadata.json", fetched.getParameters().get("metadata_location"));
    }

    @Test
    void updateTableWithStaleVersionIdThrowsAndDoesNotOverwrite() {
        Table table = new Table();
        table.setName("plain");
        table.setParameters(Map.of("metadata_location", "s3://bucket/v1.metadata.json"));
        glueService.createTable("db1", table);

        Table replacement = new Table();
        replacement.setName("plain");
        replacement.setParameters(Map.of("metadata_location", "s3://bucket/v2.metadata.json"));

        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.updateTable("db1", replacement, "stale-version", false));

        assertEquals("ConcurrentModificationException", ex.getErrorCode());
        Table fetched = glueService.getTable("db1", "plain");
        assertEquals("0", fetched.getVersionId());
        assertEquals("s3://bucket/v1.metadata.json", fetched.getParameters().get("metadata_location"));
    }

    @Test
    void createTableIgnoresProvidedVersionId() {
        Table table = new Table();
        table.setName("plain");
        table.setVersionId("7");

        glueService.createTable("db1", table);

        assertEquals("0", glueService.getTable("db1", "plain").getVersionId());
    }

    @Test
    void updateTableWithSameVersionIdRejectsSecondUpdate() {
        Table table = new Table();
        table.setName("plain");
        table.setParameters(Map.of("metadata_location", "s3://bucket/v1.metadata.json"));
        glueService.createTable("db1", table);
        String versionId = glueService.getTable("db1", "plain").getVersionId();

        Table firstReplacement = new Table();
        firstReplacement.setName("plain");
        firstReplacement.setParameters(Map.of("metadata_location", "s3://bucket/v2a.metadata.json"));
        glueService.updateTable("db1", firstReplacement, versionId, false);

        Table secondReplacement = new Table();
        secondReplacement.setName("plain");
        secondReplacement.setParameters(Map.of("metadata_location", "s3://bucket/v2b.metadata.json"));
        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.updateTable("db1", secondReplacement, versionId, false));

        assertEquals("ConcurrentModificationException", ex.getErrorCode());
        Table fetched = glueService.getTable("db1", "plain");
        assertEquals("1", fetched.getVersionId());
        assertEquals("s3://bucket/v2a.metadata.json", fetched.getParameters().get("metadata_location"));
    }

    @Test
    void catalogNamesAreCaseInsensitiveAcrossApis() {
        glueService.createDatabase(new Database("MixedCaseDatabase"));

        assertEquals("mixedcasedatabase", glueService.getDatabase("MixedCaseDatabase").getName());
        assertEquals("mixedcasedatabase", glueService.getDatabase("mixedcasedatabase").getName());
        assertTrue(glueService.getDatabases().stream()
                .map(Database::getName)
                .toList()
                .contains("mixedcasedatabase"));
        AwsException databaseExists = assertThrows(AwsException.class,
                () -> glueService.createDatabase(new Database("MIXEDCASEDATABASE")));
        assertEquals("AlreadyExistsException", databaseExists.getErrorCode());

        Table table = new Table();
        table.setName("MixedCaseTable");
        glueService.createTable("MixedCaseDatabase", table);
        Table duplicateTable = new Table();
        duplicateTable.setName("MIXEDCASETABLE");
        AwsException tableExists = assertThrows(AwsException.class,
                () -> glueService.createTable("MIXEDCASEDATABASE", duplicateTable));
        assertEquals("AlreadyExistsException", tableExists.getErrorCode());
        Table fetchedTable = glueService.getTable("mixedcasedatabase", "MIXEDCASETABLE");
        assertEquals("mixedcasedatabase", fetchedTable.getDatabaseName());
        assertEquals("mixedcasetable", fetchedTable.getName());
        assertEquals(List.of("mixedcasetable"), glueService.getTables("MIXEDCASEDATABASE").stream()
                .map(Table::getName)
                .toList());

        Table replacement = new Table();
        replacement.setName("MIXEDCASETABLE");
        replacement.setDescription("updated");
        glueService.updateTable("MIXEDCASEDATABASE", replacement, fetchedTable.getVersionId(), false);
        assertEquals("updated", glueService.getTable("mixedcasedatabase", "mixedcasetable").getDescription());

        Partition partition = new Partition();
        partition.setValues(List.of("2026"));
        glueService.createPartition("MIXEDCASEDATABASE", "MIXEDCASETABLE", partition);
        Partition fetchedPartition = glueService.getPartitions("mixedcasedatabase", "mixedcasetable").get(0);
        assertEquals("mixedcasedatabase", fetchedPartition.getDatabaseName());
        assertEquals("mixedcasetable", fetchedPartition.getTableName());

        UserDefinedFunction function = new UserDefinedFunction();
        function.setFunctionName("MixedCaseFunction");
        glueService.createUserDefinedFunction("mixedcasedatabase", function);
        UserDefinedFunction duplicateFunction = new UserDefinedFunction();
        duplicateFunction.setFunctionName("MIXEDCASEFUNCTION");
        AwsException functionExists = assertThrows(AwsException.class,
                () -> glueService.createUserDefinedFunction("MIXEDCASEDATABASE", duplicateFunction));
        assertEquals("AlreadyExistsException", functionExists.getErrorCode());
        UserDefinedFunction fetchedFunction = glueService.getUserDefinedFunction("MixedCaseDatabase", "MIXEDCASEFUNCTION");
        assertEquals("mixedcasedatabase", fetchedFunction.getDatabaseName());
        assertEquals("mixedcasefunction", fetchedFunction.getFunctionName());
        GlueService.UserDefinedFunctionPage functions = glueService.getUserDefinedFunctions(
                "MIXEDCASEDATABASE", "mixedcase.*", null, 1, null);
        assertEquals(1, functions.functions().size());
        assertNull(functions.nextToken());

        UserDefinedFunction replacementFunction = new UserDefinedFunction();
        replacementFunction.setFunctionName("ignored-name");
        replacementFunction.setOwnerName("new-owner");
        glueService.updateUserDefinedFunction("MIXEDCASEDATABASE", "MIXEDCASEFUNCTION", replacementFunction);
        assertEquals("new-owner", glueService.getUserDefinedFunction("mixedcasedatabase", "mixedcasefunction").getOwnerName());

        glueService.deleteUserDefinedFunction("MIXEDCASEDATABASE", "MIXEDCASEFUNCTION");
        assertThrows(AwsException.class,
                () -> glueService.getUserDefinedFunction("mixedcasedatabase", "mixedcasefunction"));

        glueService.deleteTable("MIXEDCASEDATABASE", "MIXEDCASETABLE");
        assertThrows(AwsException.class,
                () -> glueService.getTable("mixedcasedatabase", "mixedcasetable"));

        Table tableDeletedWithDatabase = new Table();
        tableDeletedWithDatabase.setName("MixedCaseTableDeletedWithDatabase");
        glueService.createTable("mixedcasedatabase", tableDeletedWithDatabase);
        glueService.deleteDatabase("MIXEDCASEDATABASE");
        assertThrows(AwsException.class, () -> glueService.getDatabase("mixedcasedatabase"));
        assertThrows(AwsException.class,
                () -> glueService.getTable("mixedcasedatabase", "mixedcasetabledeletedwithdatabase"));
    }

    @Test
    void batchDeleteTablesDeletesExistingTablesAndReportsMissingTables() {
        Table table = new Table();
        table.setName("existing");
        glueService.createTable("db1", table);

        List<GlueService.BatchDeleteTableError> errors =
                glueService.batchDeleteTables("db1", List.of("existing", "missing"));

        assertEquals(1, errors.size());
        assertEquals("missing", errors.get(0).tableName());
        GlueService.ErrorDetail errorDetail = errors.get(0).errorDetail();
        assertEquals("EntityNotFoundException", errorDetail.errorCode());
        assertEquals("Table missing not found", errorDetail.errorMessage());
        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.getTable("db1", "existing"));
        assertEquals("EntityNotFoundException", ex.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(ints = {101, 1000})
    void batchDeleteTablesRejectsOversizedRequestsBeforeDeletingTables(int size) {
        createVersions("table_0", 1);
        List<String> names = IntStream.range(0, size).mapToObj(index -> "table_" + index).toList();

        AwsException invalid = assertThrows(AwsException.class,
                () -> glueService.batchDeleteTables("db1", names));

        assertEquals("InvalidInputException", invalid.getErrorCode());
        assertEquals(400, invalid.getHttpStatus());
        assertTrue(invalid.getMessage().contains("TablesToDelete"));
        assertEquals("table_0", glueService.getTable("db1", "table_0").getName());
        assertFalse(tableVersionStore.keys().isEmpty());
    }

    @Test
    void batchDeleteTablesRequiresNames() {
        AwsException invalid = assertThrows(AwsException.class,
                () -> glueService.batchDeleteTables("db1", null));

        assertEquals("InvalidInputException", invalid.getErrorCode());
        assertEquals(400, invalid.getHttpStatus());
        assertTrue(invalid.getMessage().contains("TablesToDelete"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 100})
    void batchDeleteTablesAcceptsApiBoundarySizes(int size) {
        List<String> names = IntStream.range(0, size).mapToObj(index -> "missing_" + index).toList();

        List<GlueService.BatchDeleteTableError> errors = glueService.batchDeleteTables("db1", names);

        assertEquals(names, errors.stream().map(GlueService.BatchDeleteTableError::tableName).toList());
        assertTrue(errors.stream().allMatch(error -> "EntityNotFoundException".equals(error.errorDetail().errorCode())));
    }

    @Test
    void oversizedTableDeletionDoesNotWaitForTheCatalogMonitor() throws Exception {
        List<String> names = IntStream.range(0, 101).mapToObj(index -> "table_" + index).toList();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            synchronized (glueService) {
                Future<AwsException> rejected = executor.submit(() -> assertThrows(AwsException.class,
                        () -> glueService.batchDeleteTables("db1", names)));
                assertEquals("InvalidInputException", rejected.get(5, TimeUnit.SECONDS).getErrorCode());
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void getTableVersionsReturnsCurrentAndArchivedVersions() {
        Table table = new Table();
        table.setName("plain");
        table.setDescription("created");
        glueService.createTable("db1", table);

        Table replacement = new Table();
        replacement.setName("plain");
        replacement.setDescription("updated");
        glueService.updateTable("db1", replacement, "0", false);

        List<Map<String, Object>> tableVersions = glueService.getTableVersions("db1", "plain");

        assertEquals(2, tableVersions.size());
        assertEquals("1", tableVersions.get(0).get("VersionId"));
        assertEquals("updated", ((Table) tableVersions.get(0).get("Table")).getDescription());
        assertEquals("0", tableVersions.get(1).get("VersionId"));
        assertEquals("created", ((Table) tableVersions.get(1).get("Table")).getDescription());
    }

    @Test
    void updateTableSkipsArchiveWhenSkipArchiveIsTrue() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);

        Table replacement = new Table();
        replacement.setName("plain");
        glueService.updateTable("db1", replacement, "0", true);

        List<Map<String, Object>> tableVersions = glueService.getTableVersions("db1", "plain");

        assertEquals(1, tableVersions.size());
        assertEquals("1", tableVersions.get(0).get("VersionId"));
    }

    @Test
    void columnStatisticsCanBeUpdatedAndRetrieved() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        Map<String, Object> statistics = columnStatistics("id");

        glueService.updateColumnStatisticsForTable("db1", "plain", List.of(statistics));

        GlueService.ColumnStatisticsResult fetched =
                glueService.getColumnStatisticsForTable("db1", "plain", List.of("id"));
        assertEquals(1, fetched.columnStatisticsList().size());
        assertTrue(fetched.errors().isEmpty());
        assertEquals("id", fetched.columnStatisticsList().get(0).get(GlueService.COLUMN_NAME));
        assertEquals("LONG", ((Map<?, ?>) fetched.columnStatisticsList().get(0).get("StatisticsData")).get("Type"));
    }

    @Test
    void columnStatisticsCanBeDeleted() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        glueService.updateColumnStatisticsForTable("db1", "plain", List.of(columnStatistics("id")));

        glueService.deleteColumnStatisticsForTable("db1", "plain", "id");
        glueService.deleteColumnStatisticsForTable("db1", "plain", "id");

        GlueService.ColumnStatisticsResult fetched =
                glueService.getColumnStatisticsForTable("db1", "plain", List.of("id"));
        assertTrue(fetched.columnStatisticsList().isEmpty());
        assertEquals(1, fetched.errors().size());
        assertEquals("EntityNotFoundException", fetched.errors().getFirst().error().errorCode());
    }

    @Test
    void getColumnStatisticsReportsMissingColumns() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);

        GlueService.ColumnStatisticsResult fetched =
                glueService.getColumnStatisticsForTable("db1", "plain", List.of("missing"));

        assertTrue(fetched.columnStatisticsList().isEmpty());
        assertEquals(1, fetched.errors().size());
        assertEquals("missing", fetched.errors().getFirst().columnName());
        assertEquals("EntityNotFoundException", fetched.errors().getFirst().error().errorCode());
        assertEquals("Statistics do not exist for this column", fetched.errors().getFirst().error().errorMessage());
    }

    @Test
    void updateColumnStatisticsRejectsMissingRequiredFields() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);

        for (String field : List.of(
                GlueService.COLUMN_NAME,
                GlueService.COLUMN_TYPE,
                GlueService.ANALYZED_TIME,
                GlueService.STATISTICS_DATA)) {
            Map<String, Object> statistics = new LinkedHashMap<>(columnStatistics("id"));
            statistics.remove(field);

            AwsException exception = assertThrows(AwsException.class,
                    () -> glueService.updateColumnStatisticsForTable("db1", "plain", List.of(statistics)));

            assertEquals("InvalidInputException", exception.getErrorCode());
            assertEquals(field + " is required", exception.getMessage());
        }
    }

    @Test
    void deleteTableDeletesColumnStatistics() {
        Table table = new Table();
        table.setName("plain");
        glueService.createTable("db1", table);
        glueService.updateColumnStatisticsForTable("db1", "plain", List.of(columnStatistics("id")));

        glueService.deleteTable("db1", "plain");

        assertTrue(columnStatisticsStore.scan(k -> true).isEmpty());
    }

    @Test
    void userDefinedFunctionsCanBeCreatedListedUpdatedAndDeleted() {
        UserDefinedFunction function = new UserDefinedFunction();
        function.setFunctionName("udf__test__integer");
        function.setClassName("ExampleFunction");
        function.setFunctionType("REGULAR_FUNCTION");
        function.setOwnerType("USER");
        function.setOwnerName("owner");
        function.setCreateTime(Instant.EPOCH);

        glueService.createUserDefinedFunction("db1", function);

        UserDefinedFunction fetched = glueService.getUserDefinedFunction("db1", "udf__test__integer");
        assertEquals("db1", fetched.getDatabaseName());
        assertEquals("ExampleFunction", fetched.getClassName());
        assertEquals("REGULAR_FUNCTION", fetched.getFunctionType());
        assertEquals("owner", fetched.getOwnerName());
        assertNotNull(fetched.getCreateTime());
        assertTrue(fetched.getCreateTime().isAfter(Instant.EPOCH));
        assertEquals(1, glueService.getUserDefinedFunctions("db1", "udf__test__.*").size());
        assertEquals(1, glueService.getUserDefinedFunctions("db1", "udf__\\Qtest\\E__.*").size());
        assertEquals(0, glueService.getUserDefinedFunctions("db1", "other__.*").size());

        UserDefinedFunction replacement = new UserDefinedFunction();
        replacement.setFunctionName("ignored-name");
        replacement.setClassName("ExampleFunction");
        replacement.setFunctionType("REGULAR_FUNCTION");
        replacement.setOwnerType("USER");
        replacement.setOwnerName("new-owner");
        glueService.updateUserDefinedFunction("db1", "udf__test__integer", replacement);

        UserDefinedFunction updated = glueService.getUserDefinedFunction("db1", "udf__test__integer");
        assertEquals("udf__test__integer", updated.getFunctionName());
        assertEquals(fetched.getCreateTime(), updated.getCreateTime());
        assertEquals("new-owner", updated.getOwnerName());

        glueService.deleteUserDefinedFunction("db1", "udf__test__integer");

        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.getUserDefinedFunction("db1", "udf__test__integer"));
        assertEquals("EntityNotFoundException", ex.getErrorCode());
    }

    @Test
    void getUserDefinedFunctionsPaginatesFiltersAndScansAllDatabases() {
        UserDefinedFunction db1Function = new UserDefinedFunction();
        db1Function.setFunctionName("udf__test__integer");
        db1Function.setFunctionType("REGULAR_FUNCTION");
        glueService.createUserDefinedFunction("db1", db1Function);

        UserDefinedFunction storedProcedure = new UserDefinedFunction();
        storedProcedure.setFunctionName("udf__test__procedure");
        storedProcedure.setFunctionType("STORED_PROCEDURE");
        glueService.createUserDefinedFunction("db1", storedProcedure);

        glueService.createDatabase(new Database("db2"));
        UserDefinedFunction db2Function = new UserDefinedFunction();
        db2Function.setFunctionName("udf__test__varchar");
        db2Function.setFunctionType("REGULAR_FUNCTION");
        glueService.createUserDefinedFunction("db2", db2Function);

        GlueService.UserDefinedFunctionPage firstPage =
                glueService.getUserDefinedFunctions(null, "udf__test__.*", "REGULAR_FUNCTION", 1, null);

        assertEquals(1, firstPage.functions().size());
        assertEquals("db1", firstPage.functions().getFirst().getDatabaseName());
        assertEquals("udf__test__integer", firstPage.functions().getFirst().getFunctionName());
        assertNotNull(firstPage.nextToken());

        GlueService.UserDefinedFunctionPage secondPage =
                glueService.getUserDefinedFunctions(
                        null, "udf__test__.*", "REGULAR_FUNCTION", 1, firstPage.nextToken());

        assertEquals(1, secondPage.functions().size());
        assertEquals("db2", secondPage.functions().getFirst().getDatabaseName());
        assertEquals("udf__test__varchar", secondPage.functions().getFirst().getFunctionName());
        assertNull(secondPage.nextToken());
    }

    @Test
    void getUserDefinedFunctionsWithoutMaxResultsReturnsAllFunctions() {
        for (int i = 0; i < 101; i++) {
            UserDefinedFunction function = new UserDefinedFunction();
            function.setFunctionName("function_%03d".formatted(i));
            glueService.createUserDefinedFunction("db1", function);
        }

        GlueService.UserDefinedFunctionPage unbounded =
                glueService.getUserDefinedFunctions("db1", ".*", null, null, null);
        assertEquals(101, unbounded.functions().size());
        assertNull(unbounded.nextToken());

        GlueService.UserDefinedFunctionPage bounded =
                glueService.getUserDefinedFunctions("db1", ".*", null, 100, null);
        assertEquals(100, bounded.functions().size());
        assertNotNull(bounded.nextToken());
    }

    @Test
    void getUserDefinedFunctionsRejectsInvalidPagingInput() {
        AwsException maxResultsEx = assertThrows(AwsException.class,
                () -> glueService.getUserDefinedFunctions("db1", ".*", null, 101, null));
        assertEquals("InvalidInputException", maxResultsEx.getErrorCode());
        assertEquals("MaxResults must be between 1 and 100", maxResultsEx.getMessage());

        AwsException nextTokenEx = assertThrows(AwsException.class,
                () -> glueService.getUserDefinedFunctions("db1", ".*", null, 1, "invalid"));
        assertEquals("InvalidInputException", nextTokenEx.getErrorCode());
    }

    @Test
    void getUserDefinedFunctionsWithInvalidPatternThrows() {
        AwsException ex = assertThrows(AwsException.class,
                () -> glueService.getUserDefinedFunctions("db1", "udf__("));

        assertEquals("InvalidInputException", ex.getErrorCode());
    }

    private Table tableReferencing(String registryName, String schemaName, Long versionNumber, String versionId) {
        Table table = new Table();
        table.setName("withref");
        StorageDescriptor sd = new StorageDescriptor();
        SchemaReference ref = new SchemaReference();
        SchemaId schemaId = new SchemaId(registryName, schemaName, null);
        ref.setSchemaId(schemaId);
        ref.setSchemaVersionNumber(versionNumber);
        ref.setSchemaVersionId(versionId);
        sd.setSchemaReference(ref);
        table.setStorageDescriptor(sd);
        return table;
    }

    private static Map<String, Object> columnStatistics(String columnName) {
        Map<String, Object> statistics = new LinkedHashMap<>();
        statistics.put(GlueService.COLUMN_NAME, columnName);
        statistics.put(GlueService.COLUMN_TYPE, "int");
        statistics.put(GlueService.ANALYZED_TIME, Instant.parse("2026-06-08T00:00:00Z"));
        statistics.put(GlueService.STATISTICS_DATA, Map.of(
                "Type", "LONG",
                "LongColumnStatisticsData", Map.of(
                        "MinimumValue", 1,
                        "MaximumValue", 10,
                        "NumberOfNulls", 0,
                        "NumberOfDistinctValues", 10)));
        return statistics;
    }


    private Job createValidJob(String name) {
        Job job = new Job();
        job.setName(name);
        job.setRole("arn:aws:iam::000000000000:role/my-role");
        job.setCommand(new JobCommand());
        return job;
    }

    private Crawler createValidCrawler(String name) {
        Crawler crawler = new Crawler();
        crawler.setName(name);
        crawler.setRole("arn:aws:iam::000000000000:role/my-role");
        CrawlerTargets targets = new CrawlerTargets();
        targets.setS3Targets(List.of(new S3Target()));
        crawler.setTargets(targets);
        return crawler;
    }

    @Test
    void jobCanBeCreatedFetchedUpdatedAndDeleted() {
        Job job = createValidJob("my-job");
        job.setDescription("Original description");

        glueService.createJob(job);

        Job fetched = glueService.getJob("my-job");
        assertEquals("my-job", fetched.getName());
        assertEquals("Original description", fetched.getDescription());
        assertNotNull(fetched.getCreatedOn());
        assertEquals(fetched.getCreatedOn(), fetched.getLastModifiedOn());

        assertEquals(1, glueService.getJobs().size());
        assertEquals(1, glueService.getJobs(10, null).items().size());

        JobUpdate update = new JobUpdate();
        update.setDescription("Updated description");
        update.setRole("arn:aws:iam::000000000000:role/new-role");

        glueService.updateJob("my-job", update);

        Job updated = glueService.getJob("my-job");
        assertEquals("Updated description", updated.getDescription());
        assertEquals("arn:aws:iam::000000000000:role/new-role", updated.getRole());
        assertTrue(updated.getLastModifiedOn().isAfter(fetched.getCreatedOn()) || updated.getLastModifiedOn().equals(fetched.getCreatedOn()));

        glueService.deleteJob("my-job", REGION);

        AwsException ex = assertThrows(AwsException.class, () -> glueService.getJob("my-job"));
        assertEquals("EntityNotFoundException", ex.getErrorCode());
        assertTrue(glueService.getJobs().isEmpty());

        glueService.deleteJob("my-job", REGION);
        assertTrue(glueService.getJobs().isEmpty());
    }

    @Test
    void crawlerCanBeCreatedFetchedUpdatedAndDeleted() {
        Crawler crawler = createValidCrawler("my-crawler");
        crawler.setDescription("Original crawler");
        crawler.setDatabaseName("db1");

        glueService.createCrawler(crawler);

        Crawler fetched = glueService.getCrawler("my-crawler");
        assertEquals("my-crawler", fetched.getName());
        assertEquals("Original crawler", fetched.getDescription());
        assertEquals("db1", fetched.getDatabaseName());
        assertNotNull(fetched.getCreationTime());
        assertEquals(fetched.getCreationTime(), fetched.getLastUpdated());

        assertEquals(1, glueService.getCrawlers().size());
        assertEquals(1, glueService.getCrawlers(10, null).items().size());

        Crawler update = new Crawler();
        update.setName("my-crawler");
        update.setDescription("Updated crawler");
        update.setDatabaseName("db2");

        glueService.updateCrawler(update);

        Crawler updated = glueService.getCrawler("my-crawler");
        assertEquals("Updated crawler", updated.getDescription());
        assertEquals("db2", updated.getDatabaseName());
        assertTrue(updated.getLastUpdated().isAfter(fetched.getCreationTime()) || updated.getLastUpdated().equals(fetched.getCreationTime()));

        glueService.deleteCrawler("my-crawler", REGION);

        AwsException ex = assertThrows(AwsException.class, () -> glueService.getCrawler("my-crawler"));
        assertEquals("EntityNotFoundException", ex.getErrorCode());
        assertTrue(glueService.getCrawlers().isEmpty());
    }

    @Test
    void resourceTaggingWorksForJobsAndCrawlers() {
        Job job = createValidJob("tagged-job");
        glueService.createJob(job, Map.of("key1", "value1"), REGION);

        String jobArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":job/tagged-job";
        Map<String, String> tags = glueService.getTags(jobArn, REGION);
        assertEquals("value1", tags.get("key1"));

        glueService.tagResource(jobArn, Map.of("key2", "value2"), REGION);
        Map<String, String> updatedTags = glueService.getTags(jobArn, REGION);
        assertEquals("value1", updatedTags.get("key1"));
        assertEquals("value2", updatedTags.get("key2"));

        glueService.untagResource(jobArn, List.of("key1"), REGION);
        Map<String, String> finalTags = glueService.getTags(jobArn, REGION);
        assertNull(finalTags.get("key1"));
        assertEquals("value2", finalTags.get("key2"));

        Crawler crawler = createValidCrawler("tagged-crawler");
        glueService.createCrawler(crawler, Map.of("env", "prod"), REGION);

        String crawlerArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":crawler/tagged-crawler";
        Map<String, String> crawlerTags = glueService.getTags(crawlerArn, REGION);
        assertEquals("prod", crawlerTags.get("env"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void storedTagsAreTheStringTagsOfTheJobOrTheRegistryTheArnNames() {
        glueService.createJob(createValidJob("stored-tags-job"), Map.of("team", "data"), REGION);
        String jobArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":job/stored-tags-job";
        String registryArn = schemaRegistryService.createRegistry("stored-tags-registry", null,
                Map.of("team", "stream"), REGION).getRegistryArn();
        Map<String, String> mixed = (Map<String, String>) (Map<?, ?>) Map.of("owner", "ingest", "count", 5);
        glueService.tagResource(jobArn, mixed, REGION);

        assertEquals(Map.of("team", "data", "owner", "ingest"), glueService.storedTags(jobArn));
        assertEquals(Map.of("team", "stream"), glueService.storedTags(registryArn));
        assertEquals(Map.of(), glueService.storedTags(jobArn.replace(ACCOUNT_ID, "111111111111")));
        assertEquals(Map.of(), glueService.storedTags(jobArn.replace(REGION, "us-west-2")));
        assertEquals(Map.of(), glueService.storedTags(registryArn.replace(REGION, "us-west-2")));
        assertEquals(Map.of(), glueService.storedTags(registryArn + "-missing"));

        glueService.deleteJob("stored-tags-job", REGION);

        assertEquals(Map.of(), glueService.storedTags(jobArn));
    }

    @Test
    void aTablesAndAFunctionsTagsGoWhenTheyOrTheirDatabaseAreDeleted() {
        String tableArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":table/db1/tagged";
        String functionArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":userDefinedFunction/db1/tagged_fn";
        createTaggedTableAndFunction(tableArn, functionArn);
        assertEquals(Map.of("team", "data"), glueService.storedTags(tableArn));
        assertEquals(Map.of("team", "data"), glueService.storedTags(functionArn));

        glueService.deleteTable("db1", "tagged");
        glueService.deleteUserDefinedFunction("db1", "tagged_fn");
        Table recreated = new Table();
        recreated.setName("tagged");
        glueService.createTable("db1", recreated);
        UserDefinedFunction function = new UserDefinedFunction();
        function.setFunctionName("tagged_fn");
        glueService.createUserDefinedFunction("db1", function);

        assertEquals(Map.of(), glueService.storedTags(tableArn));
        assertEquals(Map.of(), glueService.storedTags(functionArn));

        glueService.deleteTable("db1", "tagged");
        glueService.deleteUserDefinedFunction("db1", "tagged_fn");
        createTaggedTableAndFunction(tableArn, functionArn);
        glueService.deleteDatabase("db1", REGION);

        assertEquals(Map.of(), glueService.storedTags(tableArn));
        assertEquals(Map.of(), glueService.storedTags(functionArn));
    }

    private void createTaggedTableAndFunction(String tableArn, String functionArn) {
        Table table = new Table();
        table.setName("tagged");
        glueService.createTable("db1", table);
        UserDefinedFunction function = new UserDefinedFunction();
        function.setFunctionName("tagged_fn");
        glueService.createUserDefinedFunction("db1", function);
        glueService.tagResource(tableArn, Map.of("team", "data"), REGION);
        glueService.tagResource(functionArn, Map.of("team", "data"), REGION);
    }

    @Test
    void jobAndCrawlerRejectsDuplicateCreation() {
        Job job = createValidJob("dup-job");
        glueService.createJob(job);

        AwsException jobEx = assertThrows(AwsException.class, () -> glueService.createJob(job));
        assertEquals("AlreadyExistsException", jobEx.getErrorCode());

        Crawler crawler = createValidCrawler("dup-crawler");
        glueService.createCrawler(crawler);

        AwsException crawlerEx = assertThrows(AwsException.class, () -> glueService.createCrawler(crawler));
        assertEquals("AlreadyExistsException", crawlerEx.getErrorCode());
    }

    @Test
    void getJobsAndCrawlersPagination() {
        for (int i = 0; i < 5; i++) {
            Job job = createValidJob("job-" + i);
            glueService.createJob(job);

            Crawler crawler = createValidCrawler("crawler-" + i);
            glueService.createCrawler(crawler);
        }

        GlueService.Page<Job> jobsPage = glueService.getJobs(2, null);
        assertEquals(2, jobsPage.items().size());
        assertNotNull(jobsPage.nextToken());

        GlueService.Page<Job> jobsNextPage = glueService.getJobs(10, jobsPage.nextToken());
        assertEquals(3, jobsNextPage.items().size());
        assertNull(jobsNextPage.nextToken());

        GlueService.Page<Crawler> crawlersPage = glueService.getCrawlers(3, null);
        assertEquals(3, crawlersPage.items().size());
        assertNotNull(crawlersPage.nextToken());

        GlueService.Page<Crawler> crawlersNextPage = glueService.getCrawlers(10, crawlersPage.nextToken());
        assertEquals(2, crawlersNextPage.items().size());
        assertNull(crawlersNextPage.nextToken());

        AwsException negativeMaxResultsJobs = assertThrows(AwsException.class, () -> glueService.getJobs(-1, null));
        assertEquals("InvalidInputException", negativeMaxResultsJobs.getErrorCode());

        AwsException zeroMaxResultsCrawlers = assertThrows(AwsException.class, () -> glueService.getCrawlers(0, null));
        assertEquals("InvalidInputException", zeroMaxResultsCrawlers.getErrorCode());

        AwsException hugeMaxResultsJobs = assertThrows(AwsException.class, () -> glueService.getJobs(1001, null));
        assertEquals("InvalidInputException", hugeMaxResultsJobs.getErrorCode());
    }

    @Test
    void workflowAndTriggerListsKeepTheirOwnPageSizeLimits() {
        assertTrue(glueService.listWorkflows(25, null).items().isEmpty());
        assertTrue(glueService.getTriggers(null, 200, null).items().isEmpty());
        for (int maxResults : List.of(-1, 0, 26)) {
            AwsException failure = assertThrows(AwsException.class,
                    () -> glueService.listWorkflows(maxResults, null));
            assertEquals("InvalidInputException", failure.getErrorCode());
            assertEquals("MaxResults must be between 1 and 25", failure.getMessage());
        }
        for (int maxResults : List.of(-1, 0, 201)) {
            AwsException failure = assertThrows(AwsException.class,
                    () -> glueService.getTriggers(null, maxResults, null));
            assertEquals("InvalidInputException", failure.getErrorCode());
            assertEquals("MaxResults must be between 1 and 200", failure.getMessage());
        }
    }

    @Test
    void triggerPageSizeIsValidatedBeforeTheDependentJobLookup() {
        AwsException failure = assertThrows(AwsException.class,
                () -> glueService.getTriggers("missing", 201, null));
        assertEquals("InvalidInputException", failure.getErrorCode());
        assertEquals("MaxResults must be between 1 and 200", failure.getMessage());
        assertEquals("EntityNotFoundException", assertThrows(AwsException.class,
                () -> glueService.getTriggers("missing", 200, null)).getErrorCode());
    }

    @Test
    void taggingNonExistentResourceThrows() {
        String fakeJobArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":job/fake-job";
        String fakeCrawlerArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":crawler/fake-crawler";
        String fakeDbArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":database/fake-db";
        String fakeTableArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":table/fake-db/fake-table";
        String fakeUdfArn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":userDefinedFunction/fake-db/fake-udf";

        AwsException jobTagEx = assertThrows(AwsException.class, () -> glueService.tagResource(fakeJobArn, Map.of("k", "v"), REGION));
        assertEquals("EntityNotFoundException", jobTagEx.getErrorCode());

        AwsException crawlerGetTagsEx = assertThrows(AwsException.class, () -> glueService.getTags(fakeCrawlerArn, REGION));
        assertEquals("EntityNotFoundException", crawlerGetTagsEx.getErrorCode());

        AwsException dbTagEx = assertThrows(AwsException.class, () -> glueService.tagResource(fakeDbArn, Map.of("k", "v"), REGION));
        assertEquals("EntityNotFoundException", dbTagEx.getErrorCode());

        AwsException tableTagEx = assertThrows(AwsException.class, () -> glueService.tagResource(fakeTableArn, Map.of("k", "v"), REGION));
        assertEquals("EntityNotFoundException", tableTagEx.getErrorCode());

        AwsException udfTagEx = assertThrows(AwsException.class, () -> glueService.tagResource(fakeUdfArn, Map.of("k", "v"), REGION));
        assertEquals("EntityNotFoundException", udfTagEx.getErrorCode());
    }

    @Test
    void concurrentPartitionIndexCreatesStopAtTheCap() throws Exception {
        Table table = new Table();
        table.setName("indexed");
        StorageDescriptor sd = new StorageDescriptor();
        sd.setColumns(List.of(new Column("a", "string")));
        table.setStorageDescriptor(sd);
        table.setPartitionKeys(List.of(new Column("a", "string"), new Column("b", "string")));
        glueService.createTable("db1", table);

        // Two settled indexes leave exactly one slot under the cap of three.
        createSettledIndex("idx0", "a");
        createSettledIndex("idx1", "b");

        int attempts = 4;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(attempts);
        for (int i = 0; i < attempts; i++) {
            String indexName = "race" + i;
            Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    PartitionIndex index = new PartitionIndex();
                    index.setIndexName(indexName);
                    index.setKeys(List.of("a", "b"));
                    glueService.createPartitionIndex("db1", "indexed", index);
                } catch (AwsException | InterruptedException expected) {
                    // Only the create that takes the last slot succeeds; the rest are rejected.
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS), "partition index creates did not finish");

        assertEquals(3, glueService.getPartitionIndexes("db1", "indexed").size());
    }

    private void createSettledIndex(String indexName, String key) {
        PartitionIndex index = new PartitionIndex();
        index.setIndexName(indexName);
        index.setKeys(List.of(key));
        glueService.createPartitionIndex("db1", "indexed", index);
        glueService.getPartitionIndexes("db1", "indexed");
    }

    // ── Table versions, batch partition delete and SearchTables ──────────────

    private Table namedTable(String name) {
        Table table = new Table();
        table.setName(name);
        return table;
    }

    private void createVersions(String name, int updates) {
        Table table = namedTable(name);
        table.setDescription("v0");
        glueService.createTable("db1", table);
        for (int i = 1; i <= updates; i++) {
            Table replacement = namedTable(name);
            replacement.setDescription("v" + i);
            glueService.updateTable("db1", replacement, String.valueOf(i - 1), false);
        }
    }

    @Test
    void getTableVersionReturnsTheRequestedOrTheCurrentVersion() {
        createVersions("plain", 2);

        Map<String, Object> archived = glueService.getTableVersion("db1", "plain", "0");
        assertEquals("0", archived.get("VersionId"));
        assertEquals("v0", ((Table) archived.get("Table")).getDescription());

        Map<String, Object> current = glueService.getTableVersion("db1", "plain", null);
        assertEquals("2", current.get("VersionId"));
        assertEquals("v2", ((Table) current.get("Table")).getDescription());
        assertEquals("2", glueService.getTableVersion("db1", "plain", "2").get("VersionId"));

        AwsException missing = assertThrows(AwsException.class,
                () -> glueService.getTableVersion("db1", "plain", "7"));
        assertEquals("EntityNotFoundException", missing.getErrorCode());
        assertEquals("Version not found.", missing.getMessage());
        AwsException notAnInteger = assertThrows(AwsException.class,
                () -> glueService.getTableVersion("db1", "plain", "latest"));
        assertEquals("InvalidInputException", notAnInteger.getErrorCode());
        AwsException noTable = assertThrows(AwsException.class,
                () -> glueService.getTableVersion("db1", "nope", "0"));
        assertEquals("EntityNotFoundException", noTable.getErrorCode());
    }

    @Test
    void deleteTableVersionDropsArchivedVersionsButNeverTheCurrentOne() {
        createVersions("plain", 3);

        glueService.deleteTableVersion("db1", "plain", "1");
        List<String> remaining = glueService.getTableVersions("db1", "plain").stream()
                .map(version -> (String) version.get("VersionId")).toList();
        assertEquals(List.of("3", "2", "0"), remaining);

        AwsException current = assertThrows(AwsException.class,
                () -> glueService.deleteTableVersion("db1", "plain", "3"));
        assertEquals("InvalidInputException", current.getErrorCode());
        AwsException gone = assertThrows(AwsException.class,
                () -> glueService.deleteTableVersion("db1", "plain", "1"));
        assertEquals("EntityNotFoundException", gone.getErrorCode());
        AwsException blank = assertThrows(AwsException.class,
                () -> glueService.deleteTableVersion("db1", "plain", null));
        assertEquals("InvalidInputException", blank.getErrorCode());

        List<GlueService.TableVersionError> errors =
                glueService.batchDeleteTableVersions("db1", "plain", List.of("0", "9", "3", "2"));
        assertEquals(List.of("9", "3"), errors.stream().map(GlueService.TableVersionError::versionId).toList());
        assertEquals("EntityNotFoundException", errors.get(0).errorDetail().errorCode());
        assertEquals("InvalidInputException", errors.get(1).errorDetail().errorCode());
        assertEquals("plain", errors.get(0).tableName());
        assertEquals(1, glueService.getTableVersions("db1", "plain").size(), "only the current version is left");

        List<String> tooMany = IntStream.rangeClosed(1, 101)
                .mapToObj(String::valueOf).toList();
        AwsException overCap = assertThrows(AwsException.class,
                () -> glueService.batchDeleteTableVersions("db1", "plain", tooMany));
        assertEquals("InvalidInputException", overCap.getErrorCode());
    }

    @Test
    void aTableWithNoVersionIdYetReportsAMissInsteadOfCrashingOnAVersionLookup() {
        // VersionId is set on create/update (see updateTableIncrementsMissingVersionId); a table
        // restored from an older on-disk format with no such field would still have none.
        Table noVersionYet = namedTable("plain");
        noVersionYet.setDatabaseName("db1");
        tableStore.put("db1:plain", noVersionYet);

        AwsException missing = assertThrows(AwsException.class,
                () -> glueService.getTableVersion("db1", "plain", "9"));
        assertEquals("EntityNotFoundException", missing.getErrorCode());
        assertEquals("Version not found.", missing.getMessage());

        List<GlueService.TableVersionError> errors =
                glueService.batchDeleteTableVersions("db1", "plain", List.of("9"));
        assertEquals("EntityNotFoundException", errors.get(0).errorDetail().errorCode());
    }

    @Test
    void batchDeletePartitionDeletesWhatExistsAndReportsTheRest() {
        Table table = namedTable("events");
        table.setPartitionKeys(List.of(new Column("dt", "string")));
        glueService.createTable("db1", table);
        for (String dt : List.of("2026-01-01", "2026-01-02", "2026-01-03")) {
            Partition partition = new Partition();
            partition.setValues(List.of(dt));
            glueService.createPartition("db1", "events", partition);
        }

        List<GlueService.BatchCreatePartitionError> errors = glueService.batchDeletePartitions(
                "db1", "events", List.of(List.of("2026-01-01"), List.of("2026-01-09"), List.of("2026-01-03")));

        assertEquals(1, errors.size());
        assertEquals(List.of("2026-01-09"), errors.get(0).partitionValues());
        assertEquals("EntityNotFoundException", errors.get(0).errorDetail().errorCode());
        assertEquals(List.of(List.of("2026-01-02")),
                glueService.getPartitions("db1", "events").stream().map(Partition::getValues).toList());
        AwsException noTable = assertThrows(AwsException.class,
                () -> glueService.batchDeletePartitions("db1", "nope", List.of(List.of("x"))));
        assertEquals("EntityNotFoundException", noTable.getErrorCode());
    }

    @Test
    void searchTablesMatchesTextTokensAndTimesAcrossDatabases() {
        glueService.createDatabase(new Database("db2"));
        Table orders = namedTable("customer-orders");
        orders.setDescription("Orders placed by customers");
        orders.setOwner("sales");
        orders.setTableType("EXTERNAL_TABLE");
        StorageDescriptor sd = new StorageDescriptor();
        sd.setColumns(List.of(new Column("order_id", "string"), new Column("total", "double")));
        orders.setStorageDescriptor(sd);
        orders.setParameters(Map.of("classification", "parquet"));
        glueService.createTable("db1", orders);
        Table link = namedTable("xx-link-yy");
        link.setOwner("data");
        glueService.createTable("db2", link);
        Table nolink = namedTable("xxlinkyy");
        nolink.setOwner("data");
        glueService.createTable("db2", nolink);

        List<String> all = names(glueService.searchTables(null, null, null, null, null));
        assertEquals(List.of("customer-orders", "xx-link-yy", "xxlinkyy"), all, "database then name");

        assertEquals(List.of("customer-orders"), names(glueService.searchTables("ORDER_ID", null, null, null, null)),
                "column names take part in the text search");
        assertEquals(List.of("xx-link-yy", "xxlinkyy"), names(glueService.searchTables("link", null, null, null, null)));
        assertEquals(List.of("xx-link-yy"),
                names(glueService.searchTables("\"xx-link-yy\"", null, null, null, null)), "quotes mean exact");
        assertEquals(List.of(), names(glueService.searchTables("\"link\"", null, null, null, null)));

        // The reference's example: Key=Name, Value=link finds xx-link-yy but not xxlinkyy.
        assertEquals(List.of("xx-link-yy"), names(glueService.searchTables(null,
                List.of(new GlueService.SearchFilter("Name", "link", null)), null, null, null)));
        assertEquals(List.of("customer-orders"), names(glueService.searchTables(null,
                List.of(new GlueService.SearchFilter("DatabaseName", "db1", null),
                        new GlueService.SearchFilter("classification", "parquet", null)), null, null, null)));
        assertEquals(List.of(), names(glueService.searchTables(null,
                List.of(new GlueService.SearchFilter("Owner", "sales", null),
                        new GlueService.SearchFilter("TableType", "VIRTUAL_VIEW", null)), null, null, null)));

        long future = Instant.now().getEpochSecond() + 3600;
        assertEquals(3, glueService.searchTables(null,
                List.of(new GlueService.SearchFilter("CreateTime", String.valueOf(future), "LESS_THAN")),
                null, null, null).items().size());
        assertEquals(List.of(), names(glueService.searchTables(null,
                List.of(new GlueService.SearchFilter("CreateTime", String.valueOf(future), "GREATER_THAN")),
                null, null, null)));
        AwsException badComparator = assertThrows(AwsException.class, () -> glueService.searchTables(null,
                List.of(new GlueService.SearchFilter("CreateTime", "0", "BETWEEN")), null, null, null));
        assertEquals("InvalidInputException", badComparator.getErrorCode());

        assertEquals(List.of("xxlinkyy", "xx-link-yy", "customer-orders"), names(glueService.searchTables(null, null,
                List.of(new GlueService.SearchSort("Name", "DESC")), null, null)));
        AwsException badField = assertThrows(AwsException.class, () -> glueService.searchTables(null, null,
                List.of(new GlueService.SearchSort("Columns", "ASC")), null, null));
        assertEquals("InvalidInputException", badField.getErrorCode());

        GlueService.Page<Table> first = glueService.searchTables(null, null, null, 2, null);
        assertEquals(2, first.items().size());
        assertNotNull(first.nextToken());
        GlueService.Page<Table> second = glueService.searchTables(null, null, null, 2, first.nextToken());
        assertEquals(List.of("xxlinkyy"), names(second));
        assertNull(second.nextToken());
    }

    // ---- Connections -----------------------------------------------------------------------

    private static ConnectionInput jdbcConnection(String name) {
        ConnectionInput input = new ConnectionInput();
        input.setName(name);
        input.setConnectionType("JDBC");
        input.setDescription("orders db");
        input.setMatchCriteria(List.of("orders", "reporting"));
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("JDBC_CONNECTION_URL", "jdbc:postgresql://db.internal:5432/orders");
        properties.put("USERNAME", "app");
        properties.put("PASSWORD", "s3cret");
        input.setConnectionProperties(properties);
        PhysicalConnectionRequirements placement = new PhysicalConnectionRequirements();
        placement.setSubnetId("subnet-0123456789abcdef0");
        placement.setSecurityGroupIdList(List.of("sg-0123456789abcdef0"));
        placement.setAvailabilityZone("us-east-1a");
        input.setPhysicalConnectionRequirements(placement);
        return input;
    }

    @Test
    void connectionCanBeCreatedFetchedUpdatedAndDeleted() {
        assertEquals("READY", glueService.createConnection(jdbcConnection("orders"), null, REGION));

        Connection fetched = glueService.getConnection("orders", false);
        assertEquals("orders", fetched.getName());
        assertEquals("JDBC", fetched.getConnectionType());
        assertEquals("orders db", fetched.getDescription());
        assertEquals("s3cret", fetched.getConnectionProperties().get("PASSWORD"));
        assertEquals("subnet-0123456789abcdef0", fetched.getPhysicalConnectionRequirements().getSubnetId());
        assertEquals("READY", fetched.getStatus());
        assertEquals(1, fetched.getConnectionSchemaVersion());
        assertNotNull(fetched.getCreationTime());
        assertEquals(fetched.getCreationTime(), fetched.getLastUpdatedTime());

        // UpdateConnection redefines the connection: the description left out of the input is
        // gone afterwards, the name and creation time survive, and the update time moves.
        ConnectionInput redefinition = new ConnectionInput();
        redefinition.setName("orders");
        redefinition.setConnectionType("JDBC");
        redefinition.setConnectionProperties(Map.of("JDBC_CONNECTION_URL", "jdbc:postgresql://db2.internal:5432/orders"));
        glueService.updateConnection("orders", redefinition, REGION);

        Connection updated = glueService.getConnection("orders", false);
        assertEquals("jdbc:postgresql://db2.internal:5432/orders", updated.getConnectionProperties().get("JDBC_CONNECTION_URL"));
        assertNull(updated.getConnectionProperties().get("PASSWORD"));
        assertNull(updated.getDescription());
        assertNull(updated.getPhysicalConnectionRequirements());
        assertEquals(fetched.getCreationTime(), updated.getCreationTime());
        assertFalse(updated.getLastUpdatedTime().isBefore(fetched.getLastUpdatedTime()));

        glueService.deleteConnection("orders", REGION);

        AwsException ex = assertThrows(AwsException.class, () -> glueService.getConnection("orders", false));
        assertEquals("EntityNotFoundException", ex.getErrorCode());
    }

    @Test
    void connectionRejectsDuplicateCreationAndUpdateOfAMissingOne() {
        glueService.createConnection(jdbcConnection("dup"), null, REGION);

        AwsException duplicate = assertThrows(AwsException.class,
                () -> glueService.createConnection(jdbcConnection("dup"), null, REGION));
        assertEquals("AlreadyExistsException", duplicate.getErrorCode());

        AwsException missing = assertThrows(AwsException.class,
                () -> glueService.updateConnection("absent", jdbcConnection("absent"), REGION));
        assertEquals("EntityNotFoundException", missing.getErrorCode());

        AwsException missingDelete = assertThrows(AwsException.class,
                () -> glueService.deleteConnection("absent", REGION));
        assertEquals("EntityNotFoundException", missingDelete.getErrorCode());
    }

    @Test
    void connectionInputIsValidatedAgainstTheApiReference() {
        ConnectionInput noName = jdbcConnection("x");
        noName.setName(" ");
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.createConnection(noName, null, REGION)).getErrorCode());

        ConnectionInput longName = jdbcConnection("n".repeat(256));
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.createConnection(longName, null, REGION)).getErrorCode());

        ConnectionInput unknownType = jdbcConnection("t");
        unknownType.setConnectionType("FTP");
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.createConnection(unknownType, null, REGION)).getErrorCode());

        ConnectionInput noProperties = jdbcConnection("p");
        noProperties.setConnectionProperties(null);
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.createConnection(noProperties, null, REGION)).getErrorCode());

        ConnectionInput unknownKey = jdbcConnection("k");
        unknownKey.setConnectionProperties(Map.of("HOSTNAME", "db"));
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.createConnection(unknownKey, null, REGION)).getErrorCode());

        ConnectionInput tooManyCriteria = jdbcConnection("m");
        tooManyCriteria.setMatchCriteria(List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k"));
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.createConnection(tooManyCriteria, null, REGION)).getErrorCode());

        // A NETWORK connection carries no properties at all, only VPC placement.
        ConnectionInput network = jdbcConnection("vpc-only");
        network.setConnectionType("NETWORK");
        network.setConnectionProperties(Map.of());
        assertEquals("READY", glueService.createConnection(network, null, REGION));
    }

    @Test
    void hidePasswordDropsThePasswordPropertiesAndNothingElse() {
        ConnectionInput input = jdbcConnection("hidden");
        Map<String, String> properties = new LinkedHashMap<>(input.getConnectionProperties());
        properties.put("ENCRYPTED_PASSWORD", "AQICAHg...");
        properties.put("SECRET_ID", "prod/orders");
        input.setConnectionProperties(properties);
        glueService.createConnection(input, null, REGION);

        Connection hidden = glueService.getConnection("hidden", true);
        assertNull(hidden.getConnectionProperties().get("PASSWORD"));
        assertNull(hidden.getConnectionProperties().get("ENCRYPTED_PASSWORD"));
        assertEquals("app", hidden.getConnectionProperties().get("USERNAME"));
        assertEquals("prod/orders", hidden.getConnectionProperties().get("SECRET_ID"));

        // The stored connection is untouched: a later read without the flag has the password.
        assertEquals("s3cret", glueService.getConnection("hidden", false).getConnectionProperties().get("PASSWORD"));
        assertEquals("s3cret",
                glueService.getConnections(null, null, null, false, null, null).items().get(0)
                        .getConnectionProperties().get("PASSWORD"));
        assertNull(glueService.getConnections(null, null, null, true, null, null).items().get(0)
                        .getConnectionProperties().get("PASSWORD"));
    }

    @Test
    void getConnectionsFiltersByCriteriaTypeAndSchemaVersionAndPages() {
        glueService.createConnection(jdbcConnection("b-orders"), null, REGION);
        ConnectionInput kafka = jdbcConnection("a-events");
        kafka.setConnectionType("KAFKA");
        kafka.setMatchCriteria(List.of("events"));
        kafka.setConnectionProperties(Map.of("KAFKA_BOOTSTRAP_SERVERS", "broker:9092"));
        glueService.createConnection(kafka, null, REGION);
        ConnectionInput saas = jdbcConnection("c-crm");
        saas.setConnectionType("SALESFORCE");
        saas.setMatchCriteria(null);
        saas.setConnectionProperties(Map.of("ROLE_ARN", "arn:aws:iam::000000000000:role/crm"));
        AuthenticationConfiguration auth = new AuthenticationConfiguration();
        auth.setAuthenticationType("OAUTH2");
        auth.setSecretArn("arn:aws:secretsmanager:us-east-1:000000000000:secret:crm");
        auth.setBasicAuthenticationCredentials(Map.of("Username", "u", "Password", "p"));
        saas.setAuthenticationConfiguration(auth);
        glueService.createConnection(saas, null, REGION);

        List<Connection> all = glueService.getConnections(null, null, null, false, null, null).items();
        assertEquals(List.of("a-events", "b-orders", "c-crm"), all.stream().map(Connection::getName).toList());

        assertEquals(List.of("b-orders"),
                glueService.getConnections(List.of("orders", "reporting"), null, null, false, null, null)
                        .items().stream().map(Connection::getName).toList());
        assertTrue(glueService.getConnections(List.of("orders", "missing"), null, null, false, null, null)
                .items().isEmpty());
        assertEquals(List.of("a-events"),
                glueService.getConnections(null, "KAFKA", null, false, null, null)
                        .items().stream().map(Connection::getName).toList());
        assertEquals(List.of("c-crm"),
                glueService.getConnections(null, null, 2, false, null, null)
                        .items().stream().map(Connection::getName).toList());

        // A credential given on create never comes back on a read.
        Connection crm = glueService.getConnection("c-crm", false);
        assertEquals("OAUTH2", crm.getAuthenticationConfiguration().getAuthenticationType());
        assertNull(crm.getAuthenticationConfiguration().getBasicAuthenticationCredentials());

        GlueService.Page<Connection> first = glueService.getConnections(null, null, null, false, 2, null);
        assertEquals(2, first.items().size());
        assertNotNull(first.nextToken());
        GlueService.Page<Connection> second = glueService.getConnections(null, null, null, false, 2, first.nextToken());
        assertEquals(List.of("c-crm"), second.items().stream().map(Connection::getName).toList());
        assertNull(second.nextToken());
    }

    /** Creates one connection per name, then runs BatchDeleteConnection with namesToDelete. */
    private GlueService.BatchDeleteConnectionResult batchDeleteAfterCreating(
            List<String> toCreate, List<String> namesToDelete) {
        toCreate.forEach(name -> glueService.createConnection(jdbcConnection(name), null, REGION));
        return glueService.batchDeleteConnections(namesToDelete, REGION);
    }

    @Test
    void batchDeleteConnectionReportsTheMissingNamesAndDeletesTheRest() {
        GlueService.BatchDeleteConnectionResult result = batchDeleteAfterCreating(
                List.of("keep-a", "keep-b"), List.of("keep-a", "absent", "keep-b"));

        assertEquals(List.of("keep-a", "keep-b"), result.succeeded());
        assertEquals(1, result.errors().size());
        assertEquals("InternalException", result.errors().get("absent").errorCode());
        assertTrue(glueService.getConnections(null, null, null, false, null, null).items().isEmpty());

        // The reference caps ConnectionNameList at 25 entries.
        List<String> twentySix = IntStream.rangeClosed(1, 26).mapToObj(i -> "c" + i).toList();
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.batchDeleteConnections(twentySix, REGION)).getErrorCode());
    }

    @Test
    void batchDeleteConnectionTreatsABlankNameAsAnOrdinaryMissRatherThanAbortingTheBatch() {
        GlueService.BatchDeleteConnectionResult result = batchDeleteAfterCreating(
                List.of("keep-a", "keep-b"), List.of("keep-a", "", "keep-b"));

        assertEquals(List.of("keep-a", "keep-b"), result.succeeded());
        assertEquals(1, result.errors().size());
        assertEquals("InternalException", result.errors().get("").errorCode());
        assertTrue(glueService.getConnections(null, null, null, false, null, null).items().isEmpty());
    }

    @Test
    void batchDeleteConnectionRejectsANullMemberBeforeDeletingAnything() {
        glueService.createConnection(jdbcConnection("keep-a"), null, REGION);
        glueService.createConnection(jdbcConnection("null"), null, REGION);

        AwsException rejected = assertThrows(AwsException.class, () -> glueService.batchDeleteConnections(
                Arrays.asList("keep-a", null, "absent"), REGION));

        assertEquals("SerializationException", rejected.getErrorCode());
        assertNotNull(glueService.getConnection("keep-a", false), "nothing is deleted once any member is null");
        assertNotNull(glueService.getConnection("null", false), "the connection named 'null' must survive");
    }

    @Test
    void testConnectionAcceptsAnExistingNameOrAWellFormedInlineDefinition() {
        glueService.createConnection(jdbcConnection("probe"), null, REGION);
        glueService.testConnection("probe", null, null);
        glueService.testConnection(null, "JDBC", Map.of("JDBC_CONNECTION_URL", "jdbc:mysql://h:3306/d"));

        assertEquals("EntityNotFoundException",
                assertThrows(AwsException.class, () -> glueService.testConnection("absent", null, null)).getErrorCode());
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.testConnection(null, "JDBC", null)).getErrorCode());
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.testConnection(null, null, Map.of())).getErrorCode());
    }

    @Test
    void connectionTagsAreKeptUnderTheConnectionArnAndRemovedOnDelete() {
        glueService.createConnection(jdbcConnection("tagged"), Map.of("env", "dev"), REGION);

        String arn = "arn:aws:glue:" + REGION + ":" + ACCOUNT_ID + ":connection/tagged";
        assertEquals("dev", glueService.getTags(arn, REGION).get("env"));

        glueService.tagResource(arn, Map.of("team", "data"), REGION);
        assertEquals("data", glueService.getTags(arn, REGION).get("team"));
        glueService.untagResource(arn, List.of("env"), REGION);
        assertNull(glueService.getTags(arn, REGION).get("env"));

        glueService.deleteConnection("tagged", REGION);
        assertEquals("EntityNotFoundException",
                assertThrows(AwsException.class, () -> glueService.getTags(arn, REGION)).getErrorCode());
    }

    // ---- Catalog resource policy and encryption settings -----------------------------------

    private static final String POLICY_V1 = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::111122223333:root\"},\"Action\":\"glue:GetTable\",\"Resource\":\"*\"}]}";
    private static final String POLICY_V2 = POLICY_V1.replace("glue:GetTable", "glue:GetTables");

    /** The catalog policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
    @Test
    void theCatalogPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(tempDir.resolve("iam"));
        glueService.useIamService(fixture.iam());
        String policy = KeptPrincipalFixture.policy("glue:GetTable", "*");
        glueService.putResourcePolicy(policy, null, null, null);
        assertEquals(policy, glueService.getResourcePolicy().getPolicyInJson());

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, glueService.getResourcePolicy().getPolicyInJson());
        assertEquals(kept, glueService.getResourcePolicies(null, null).items().getFirst().getPolicyInJson());
        assertEquals(Optional.of(kept), glueService.storedCatalogPolicy("arn:aws:glue:" + REGION + ":" + ACCOUNT_ID
                + ":catalog"));
    }

    @Test
    void resourcePolicyFollowsTheTerraformSequenceOfConditions() {
        assertEquals("EntityNotFoundException",
                assertThrows(AwsException.class, () -> glueService.getResourcePolicy()).getErrorCode());
        assertTrue(glueService.getResourcePolicies(null, null).items().isEmpty());

        // Create: NOT_EXIST must pass on an empty catalog.
        String hash = glueService.putResourcePolicy(POLICY_V1, null, "NOT_EXIST", null);
        GluePolicy stored = glueService.getResourcePolicy();
        assertEquals(POLICY_V1, stored.getPolicyInJson());
        assertEquals(hash, stored.getPolicyHash());
        assertNotNull(stored.getCreateTime());
        assertEquals(stored.getCreateTime(), stored.getUpdateTime());
        assertEquals(1, glueService.getResourcePolicies(null, null).items().size());

        // A second create must fail, an update must pass and keep CreateTime.
        assertEquals("ConditionCheckFailureException",
                assertThrows(AwsException.class,
                        () -> glueService.putResourcePolicy(POLICY_V2, null, "NOT_EXIST", null)).getErrorCode());
        String hash2 = glueService.putResourcePolicy(POLICY_V2, hash, "MUST_EXIST", "TRUE");
        GluePolicy updated = glueService.getResourcePolicy();
        assertEquals(POLICY_V2, updated.getPolicyInJson());
        assertNotEquals(hash, hash2);
        assertEquals(stored.getCreateTime(), updated.getCreateTime());
        assertFalse(updated.getUpdateTime().isBefore(stored.getUpdateTime()));

        // A stale hash is refused on put and on delete; the right one is accepted.
        assertEquals("ConditionCheckFailureException",
                assertThrows(AwsException.class,
                        () -> glueService.putResourcePolicy(POLICY_V1, hash, "NONE", null)).getErrorCode());
        assertEquals("ConditionCheckFailureException",
                assertThrows(AwsException.class, () -> glueService.deleteResourcePolicy(hash)).getErrorCode());
        glueService.deleteResourcePolicy(hash2);
        assertEquals("EntityNotFoundException",
                assertThrows(AwsException.class, () -> glueService.deleteResourcePolicy(null)).getErrorCode());
        assertEquals("ConditionCheckFailureException",
                assertThrows(AwsException.class,
                        () -> glueService.putResourcePolicy(POLICY_V1, null, "MUST_EXIST", null)).getErrorCode());
    }

    @Test
    void resourcePolicyInputIsValidated() {
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.putResourcePolicy(null, null, null, null)).getErrorCode());
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.putResourcePolicy("{", null, null, null)).getErrorCode());
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.putResourcePolicy("[]", null, null, null)).getErrorCode());
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.putResourcePolicy(POLICY_V1, null, "MAYBE", null)).getErrorCode());
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.putResourcePolicy(POLICY_V1, null, null, "yes")).getErrorCode());
        // The same document always hashes the same, so a client can compare hashes across reads.
        assertEquals(glueService.putResourcePolicy(POLICY_V1, null, null, null),
                glueService.putResourcePolicy(POLICY_V1, null, null, null));
    }

    @Test
    void encryptionSettingsDefaultToOffAndAreReplacedByPut() {
        DataCatalogEncryptionSettings defaults = glueService.getDataCatalogEncryptionSettings();
        assertEquals("DISABLED", defaults.getEncryptionAtRest().getCatalogEncryptionMode());
        assertEquals(false, defaults.getConnectionPasswordEncryption().getReturnConnectionPasswordEncrypted());
        assertNull(defaults.getConnectionPasswordEncryption().getAwsKmsKeyId());

        DataCatalogEncryptionSettings put = new DataCatalogEncryptionSettings();
        EncryptionAtRest atRest = new EncryptionAtRest();
        atRest.setCatalogEncryptionMode("SSE-KMS");
        atRest.setSseAwsKmsKeyId("alias/catalog");
        put.setEncryptionAtRest(atRest);
        glueService.putDataCatalogEncryptionSettings(put);

        DataCatalogEncryptionSettings read = glueService.getDataCatalogEncryptionSettings();
        assertEquals("SSE-KMS", read.getEncryptionAtRest().getCatalogEncryptionMode());
        assertEquals("alias/catalog", read.getEncryptionAtRest().getSseAwsKmsKeyId());
        // The block left out of the put is reported with its default, not dropped.
        assertEquals(false, read.getConnectionPasswordEncryption().getReturnConnectionPasswordEncrypted());

        EncryptionAtRest badMode = new EncryptionAtRest();
        badMode.setCatalogEncryptionMode("AES");
        DataCatalogEncryptionSettings invalid = new DataCatalogEncryptionSettings();
        invalid.setEncryptionAtRest(badMode);
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.putDataCatalogEncryptionSettings(invalid)).getErrorCode());
        DataCatalogEncryptionSettings missingFlag = new DataCatalogEncryptionSettings();
        missingFlag.setConnectionPasswordEncryption(new ConnectionPasswordEncryption());
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.putDataCatalogEncryptionSettings(missingFlag)).getErrorCode());
        assertEquals("InvalidInputException",
                assertThrows(AwsException.class, () -> glueService.putDataCatalogEncryptionSettings(null)).getErrorCode());
    }

    private void enableConnectionPasswordEncryption(String keyId) {
        ConnectionPasswordEncryption passwords = new ConnectionPasswordEncryption();
        passwords.setReturnConnectionPasswordEncrypted(true);
        passwords.setAwsKmsKeyId(keyId);
        DataCatalogEncryptionSettings settings = new DataCatalogEncryptionSettings();
        settings.setConnectionPasswordEncryption(passwords);
        glueService.putDataCatalogEncryptionSettings(settings);
    }

    @Test
    void connectionPasswordsAreStoredEncryptedOnceTheCatalogSettingIsOn() {
        String keyId = kmsService.createKey("glue connection passwords", REGION).getKeyId();
        enableConnectionPasswordEncryption(keyId);

        ConnectionInput jdbc = jdbcConnection("enc-jdbc");
        glueService.createConnection(jdbc, null, REGION);
        Connection stored = glueService.getConnection("enc-jdbc", false);
        assertNull(stored.getConnectionProperties().get("PASSWORD"));
        String encrypted = stored.getConnectionProperties().get("ENCRYPTED_PASSWORD");
        assertNotNull(encrypted);
        assertEquals("s3cret", new String(
                kmsService.decrypt(Base64.getDecoder().decode(encrypted), REGION), StandardCharsets.UTF_8));
        assertEquals("app", stored.getConnectionProperties().get("USERNAME"));
        // HidePassword removes the encrypted form as it removes the plaintext one.
        assertNull(glueService.getConnection("enc-jdbc", true).getConnectionProperties().get("ENCRYPTED_PASSWORD"));

        ConnectionInput kafka = jdbcConnection("enc-kafka");
        kafka.setConnectionType("KAFKA");
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("KAFKA_BOOTSTRAP_SERVERS", "broker:9092");
        properties.put("KAFKA_SASL_MECHANISM", "SCRAM-SHA-512");
        properties.put("KAFKA_SASL_SCRAM_USERNAME", "svc");
        properties.put("KAFKA_SASL_SCRAM_PASSWORD", "scram-pw");
        properties.put("KAFKA_CLIENT_KEYSTORE_PASSWORD", "ks-pw");
        kafka.setConnectionProperties(properties);
        glueService.createConnection(kafka, null, REGION);
        Map<String, String> kafkaStored = glueService.getConnection("enc-kafka", false).getConnectionProperties();
        assertNull(kafkaStored.get("KAFKA_SASL_SCRAM_PASSWORD"));
        assertNull(kafkaStored.get("KAFKA_CLIENT_KEYSTORE_PASSWORD"));
        assertNotNull(kafkaStored.get("ENCRYPTED_KAFKA_SASL_SCRAM_PASSWORD"));
        assertNotNull(kafkaStored.get("ENCRYPTED_KAFKA_CLIENT_KEYSTORE_PASSWORD"));
        assertEquals("svc", kafkaStored.get("KAFKA_SASL_SCRAM_USERNAME"));

        // An update goes through the same path.
        ConnectionInput redefinition = jdbcConnection("enc-jdbc");
        redefinition.setConnectionProperties(Map.of("JDBC_CONNECTION_URL", "jdbc:x://h/d", "PASSWORD", "changed"));
        glueService.updateConnection("enc-jdbc", redefinition, REGION);
        Map<String, String> afterUpdate = glueService.getConnection("enc-jdbc", false).getConnectionProperties();
        assertNull(afterUpdate.get("PASSWORD"));
        assertEquals("changed", new String(kmsService.decrypt(
                Base64.getDecoder().decode(afterUpdate.get("ENCRYPTED_PASSWORD")), REGION), StandardCharsets.UTF_8));
    }

    @Test
    void connectionPasswordEncryptionFailuresAreGlueEncryptionExceptions() {
        enableConnectionPasswordEncryption("arn:aws:kms:us-east-1:000000000000:key/00000000-0000-0000-0000-000000000000");
        AwsException unknownKey = assertThrows(AwsException.class,
                () -> glueService.createConnection(jdbcConnection("enc-bad-key"), null, REGION));
        assertEquals("GlueEncryptionException", unknownKey.getErrorCode());
        assertEquals("EntityNotFoundException",
                assertThrows(AwsException.class, () -> glueService.getConnection("enc-bad-key", false)).getErrorCode());

        enableConnectionPasswordEncryption(null);
        assertEquals("GlueEncryptionException",
                assertThrows(AwsException.class,
                        () -> glueService.createConnection(jdbcConnection("enc-no-key"), null, REGION)).getErrorCode());

        // A connection without any password property is unaffected by the setting.
        ConnectionInput network = jdbcConnection("enc-network");
        network.setConnectionType("NETWORK");
        network.setConnectionProperties(Map.of());
        assertEquals("READY", glueService.createConnection(network, null, REGION));
    }

    private static List<String> names(GlueService.Page<Table> page) {
        return page.items().stream().map(Table::getName).toList();
    }

    @Test
    void deleteDatabaseDeletesItsUserDefinedFunctions() {
        UserDefinedFunction function = new UserDefinedFunction();
        function.setFunctionName("fn");
        glueService.createUserDefinedFunction("db1", function);
        glueService.deleteDatabase("db1");
        glueService.createDatabase(new Database("db1"));
        AwsException missing = assertThrows(AwsException.class,
                () -> glueService.getUserDefinedFunction("db1", "fn"));
        assertEquals("EntityNotFoundException", missing.getErrorCode());
    }

    @Test
    void deleteDatabaseRemovesLegacyFunctionsWithoutTouchingOtherAccounts() {
        Path file = tempDir.resolve("functions.json");
        PersistentStorage<String, UserDefinedFunction> persisted = new PersistentStorage<>(file, new TypeReference<>() {});
        persisted.putAll(Map.of(
                "db1:legacy", function("db1", "legacy"),
                ACCOUNT_ID + "/db1:current", function("db1", "current"),
                "111111111111/db1:legacy", function("db1", "legacy"),
                ACCOUNT_ID + "/db1:neighbor:legacy", function("db1:neighbor", "legacy")));
        PersistentStorage<String, UserDefinedFunction> reloaded = new PersistentStorage<>(file, new TypeReference<>() {});
        reloaded.load();
        // As GlueService's own constructor builds it: the Region view over the account store.
        StorageFactory regionalFactory = StorageFactories.open(tempDir, "persistent", ACCOUNT_ID);
        RegionScopedStorage<UserDefinedFunction> functions = new RegionScopedStorage<>(regionalFactory,
                new RegionResolver(REGION, ACCOUNT_ID), "glue", "functions.json", new TypeReference<>() {});
        setUp(new InMemoryStorage<>(), functions);
        try {
            glueService.deleteDatabase("db1");
            glueService.createDatabase(new Database("db1"));

            AwsException missing = assertThrows(AwsException.class,
                    () -> glueService.getUserDefinedFunction("db1", "legacy"));
            assertEquals("EntityNotFoundException", missing.getErrorCode());
            assertTrue(glueService.getUserDefinedFunctions("db1", ".*").isEmpty());
            reloaded.load();
            assertEquals(Set.of("db1:legacy", ACCOUNT_ID + "/db1:current", "111111111111/db1:legacy",
                    ACCOUNT_ID + "/db1:neighbor:legacy"), reloaded.keys(), "legacy backup remains intact");
            assertTrue(functions.readInAccount("111111111111", REGION, "db1:legacy").isPresent());
            assertTrue(functions.readInAccount(ACCOUNT_ID, REGION, "db1:neighbor:legacy").isPresent());
            glueService.createUserDefinedFunction("db1", function("db1", "legacy"));
            assertEquals("legacy", glueService.getUserDefinedFunction("db1", "legacy").getFunctionName());
        } finally {
            regionalFactory.shutdownAll();
        }
    }

    @Test
    void deleteDatabaseCommitsFunctionRemovalOnce() {
        InMemoryStorage<String, UserDefinedFunction> functions = spy(new InMemoryStorage<>());
        setUp(new InMemoryStorage<>(), functions);
        glueService.createUserDefinedFunction("db1", function("db1", "one"));
        glueService.createUserDefinedFunction("db1", function("db1", "two"));
        clearInvocations(functions);

        glueService.deleteDatabase("db1");

        assertTrue(functions.isEmpty());
        verify(functions).deleteAllAtomically(Set.of("db1:one", "db1:two"));
        verify(functions, never()).delete(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void databaseDeletionWaitsForFunctionPublication(boolean update) throws Exception {
        ParkingStore<UserDefinedFunction> functions = new ParkingStore<>();
        setUp(new InMemoryStorage<>(), functions);
        if (update) {
            glueService.createUserDefinedFunction("db1", function("db1", "fn"));
        }
        functions.parkNextWrite();
        assertOperationWaitsForParkedStore(functions, () -> {
            if (update) {
                glueService.updateUserDefinedFunction("db1", "fn", function("db1", "fn"));
            } else {
                glueService.createUserDefinedFunction("db1", function("db1", "fn"));
            }
        }, () -> glueService.deleteDatabase("db1"));

        glueService.createDatabase(new Database("db1"));
        assertEquals("EntityNotFoundException", assertThrows(AwsException.class,
                () -> glueService.getUserDefinedFunction("db1", "fn")).getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void databaseDeletionWaitsForTablePublication(boolean update) throws Exception {
        ParkingStore<Table> tables = new ParkingStore<>();
        setUp(new InMemoryStorage<>(), new InMemoryStorage<>(), tables);
        if (update) {
            glueService.createTable("db1", paginationTable("table"));
        }
        tables.parkNextWrite();
        assertOperationWaitsForParkedStore(tables, () -> {
            if (update) {
                glueService.updateTable("db1", paginationTable("table"), null, false);
            } else {
                glueService.createTable("db1", paginationTable("table"));
            }
        }, () -> glueService.deleteDatabase("db1"));

        glueService.createDatabase(new Database("db1"));
        assertTrue(glueService.getTables("db1").isEmpty());
        assertTrue(tableVersionStore.keys().isEmpty());
        glueService.createTable("db1", paginationTable("table"));
        assertEquals("0", glueService.getTable("db1", "table").getVersionId());
    }

    @Test
    void tableCreationWaitsForDatabaseDeletionAndThenRejectsTheMissingDatabase() throws Exception {
        ParkingStore<Table> tables = new ParkingStore<>();
        setUp(new InMemoryStorage<>(), new InMemoryStorage<>(), tables);
        glueService.createTable("db1", paginationTable("existing"));
        tables.parkNextRead();
        assertOperationWaitsForParkedStore(tables, () -> glueService.deleteDatabase("db1"), () -> {
            AwsException refused = assertThrows(AwsException.class,
                    () -> glueService.createTable("db1", paginationTable("new")));
            assertEquals("EntityNotFoundException", refused.getErrorCode());
        });

        glueService.createDatabase(new Database("db1"));
        assertTrue(glueService.getTables("db1").isEmpty());
        glueService.createTable("db1", paginationTable("new"));
        assertEquals("new", glueService.getTable("db1", "new").getName());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tableDeletionWaitsForAnUpdateAndRemovesItsPublishedVersion(boolean batch) throws Exception {
        ParkingStore<Table> tables = new ParkingStore<>();
        setUp(new InMemoryStorage<>(), new InMemoryStorage<>(), tables);
        createVersions("table", 1);
        glueService.createTable("db1", paginationTable("neighbor"));
        tables.parkNextWrite();
        assertOperationWaitsForParkedStore(tables,
                () -> glueService.updateTable("db1", paginationTable("table"), "1", false),
                () -> deleteExistingTable(batch));

        assertEquals("EntityNotFoundException", assertThrows(AwsException.class,
                () -> glueService.getTable("db1", "table")).getErrorCode());
        assertTrue(tableVersionStore.keys().isEmpty());
        assertEquals(List.of("neighbor"), glueService.getTables("db1").stream().map(Table::getName).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tableUpdateWaitsForDeletionAndRejectsTheMissingTable(boolean batch) throws Exception {
        ParkingStore<Table> tables = new ParkingStore<>();
        setUp(new InMemoryStorage<>(), new InMemoryStorage<>(), tables);
        createVersions("table", 1);
        tables.parkNextRead();
        assertOperationWaitsForParkedStore(tables, () -> deleteExistingTable(batch), () -> {
            AwsException missing = assertThrows(AwsException.class,
                    () -> glueService.updateTable("db1", paginationTable("table"), null, false));
            assertEquals("EntityNotFoundException", missing.getErrorCode());
        });

        assertTrue(glueService.getTables("db1").isEmpty());
        assertTrue(tableVersionStore.keys().isEmpty());
        glueService.createTable("db1", paginationTable("table"));
        assertEquals("0", glueService.getTable("db1", "table").getVersionId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tableDeletionWaitsForDatabaseDeletionWithoutInterruptingItsCascade(boolean batch) throws Exception {
        ParkingStore<Table> tables = new ParkingStore<>();
        setUp(new InMemoryStorage<>(), new InMemoryStorage<>(), tables);
        createVersions("table", 1);
        glueService.createTable("db1", paginationTable("neighbor"));
        tables.parkNextRead();
        assertOperationWaitsForParkedStore(tables, () -> glueService.deleteDatabase("db1"), () -> {
            AwsException missing = assertThrows(AwsException.class, () -> deleteExistingTable(batch));
            assertEquals("EntityNotFoundException", missing.getErrorCode());
        });

        assertEquals("EntityNotFoundException", assertThrows(AwsException.class,
                () -> glueService.getDatabase("db1")).getErrorCode());
        assertTrue(tableStore.keys().isEmpty());
        assertTrue(tableVersionStore.keys().isEmpty());
    }

    @Test
    void batchDeletionHoldsItsTableCheckUntilDeletionCompletes() throws Exception {
        ParkingStore<Table> tables = new ParkingStore<>();
        setUp(new InMemoryStorage<>(), new InMemoryStorage<>(), tables);
        glueService.createTable("db1", paginationTable("table"));
        tables.parkNextRead();
        assertOperationWaitsForParkedStore(tables, () -> {
            List<GlueService.BatchDeleteTableError> errors =
                    glueService.batchDeleteTables("db1", List.of("table", "missing"));
            assertEquals(List.of("missing"), errors.stream().map(GlueService.BatchDeleteTableError::tableName).toList());
            assertEquals("EntityNotFoundException", errors.getFirst().errorDetail().errorCode());
        }, () -> {
            AwsException missing = assertThrows(AwsException.class, () -> glueService.deleteTable("db1", "table"));
            assertEquals("EntityNotFoundException", missing.getErrorCode());
        });

        assertTrue(glueService.getTables("db1").isEmpty());
    }

    private void deleteExistingTable(boolean batch) {
        if (batch) {
            assertTrue(glueService.batchDeleteTables("db1", List.of("table")).isEmpty());
        } else {
            glueService.deleteTable("db1", "table");
        }
    }

    private static UserDefinedFunction function(String database, String name) {
        UserDefinedFunction function = new UserDefinedFunction();
        function.setDatabaseName(database);
        function.setFunctionName(name);
        function.setClassName("example.Function");
        return function;
    }
}

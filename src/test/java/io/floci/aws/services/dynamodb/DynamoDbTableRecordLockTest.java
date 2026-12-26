package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.CreateTableRequest;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.TableSettings;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.model.VectorIndex;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class DynamoDbTableRecordLockTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE = "Users";
    private static final String TABLE_ARN = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/" + TABLE;

    private ParkingStore<TableDefinition> tables;
    private DynamoDbService service;
    private NativeDynamoDbTableService tableService;

    @BeforeEach
    void setUp() {
        tables = new ParkingStore<>();
        DynamoDbStreamService streams = new DynamoDbStreamService(JacksonConfig.jsonMapper(), tables);
        service = new DynamoDbService(tables, null, new RegionResolver(REGION, ACCOUNT), streams, null);
        tableService = new NativeDynamoDbTableService(service, streams, mock(KinesisService.class), null);
        service.createTable(TABLE, List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION);
        service.tagResource(TABLE_ARN, Map.of("kept", "yes"), REGION);
        service.putResourcePolicy(TABLE, policy("dynamodb:GetItem"), REGION);
        service.enableStream(TABLE, "NEW_IMAGE", REGION);
    }

    private static String policy(String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"},"
                + "\"Action\":\"" + action + "\",\"Resource\":\"" + TABLE_ARN + "\"}]}";
    }

    static Stream<Named<Consumer<DynamoDbService>>> writers() {
        return Stream.of(
                Named.of("PutResourcePolicy", s -> s.putResourcePolicy(TABLE, policy("dynamodb:Query"), REGION)),
                Named.of("DeleteResourcePolicy", s -> s.deleteResourcePolicy(TABLE, null, REGION)),
                Named.of("TagResource", s -> s.tagResource(TABLE_ARN, Map.of("added", "yes"), REGION)),
                Named.of("UntagResource", s -> s.untagResource(TABLE_ARN, List.of("kept"), REGION)),
                Named.of("UpdateTimeToLive", s -> s.updateTimeToLive(TABLE, "expires", true, REGION)),
                Named.of("UpdateContributorInsights",
                        s -> s.updateContributorInsights(TABLE, null, true, null, REGION)),
                Named.of("UpdateContinuousBackups", s -> s.updateContinuousBackups(TABLE, true, null, REGION)),
                Named.of("EnableStream", s -> s.enableStream(TABLE, "KEYS_ONLY", REGION)),
                Named.of("RestoreStream", s -> s.restoreStream(TABLE,
                        s.describeTable(TABLE, REGION).getStreamArn(), "NEW_IMAGE", REGION)),
                Named.of("GlobalTable", s -> s.ensureGlobalTable(TABLE, REGION)));
    }

    private void updateTable() {
        tableService.enableServerSideEncryption(TABLE, "KMS", null, REGION);
    }

    @ParameterizedTest
    @MethodSource("writers")
    void waitsForUpdateTableStoringTheRecord(Consumer<DynamoDbService> writer) throws Exception {
        tables.parkNextWrite();
        assertOperationWaitsForParkedStore(tables, this::updateTable, () -> writer.accept(service));
        assertEquals("KMS", service.describeTable(TABLE, REGION).getSseType());
    }

    @ParameterizedTest
    @MethodSource("writers")
    void updateTableWaitsForTheWriterStoringTheRecord(Consumer<DynamoDbService> writer) throws Exception {
        tables.parkNextWrite();
        assertOperationWaitsForParkedStore(tables, () -> writer.accept(service), this::updateTable);
        assertEquals("KMS", service.describeTable(TABLE, REGION).getSseType());
    }

    @Test
    void aWriterWaitsUntilCreateTableStoredTheNewTableWithItsSettings() throws Exception {
        CreateTableRequest request = new CreateTableRequest("Created",
                new ArrayList<>(List.of(new KeySchemaElement("id", "HASH"))),
                new ArrayList<>(List.of(new AttributeDefinition("id", "S"))),
                null, List.of(), List.of(), List.of(), Map.of("team", "web"),
                new TableSettings("PAY_PER_REQUEST", null, null, null, null, null, null, null, null), null, null);
        tables.parkNextWrite();
        assertOperationWaitsForParkedStore(tables, () -> tableService.createTable(request, "ACTIVE", REGION),
                () -> service.updateTimeToLive("Created", "expires", true, REGION));
        TableDefinition created = service.describeTable("Created", REGION);
        assertTrue(created.isTtlEnabled());
        assertEquals(Map.of("team", "web"), created.getTags());
    }

    @Test
    void aMissingRecoveryStartIsStoredAfterAWriterStoredTheRecord() throws Exception {
        TableDefinition stored = tables.get(REGION + "::" + TABLE).orElseThrow();
        stored.setPointInTimeRecoveryEnabled(true);
        stored.setPointInTimeRecoveryStartDateTime(null);
        tables.parkNextWrite();
        assertOperationWaitsForParkedStore(tables, () -> service.updateTimeToLive(TABLE, "expires", true, REGION),
                () -> service.describeContinuousBackups(TABLE, REGION));
        TableDefinition described = service.describeTable(TABLE, REGION);
        assertNotNull(described.getPointInTimeRecoveryStartDateTime());
        assertTrue(described.isTtlEnabled());
    }

    @Test
    void aSettledVectorIndexIsStoredAfterAWriterStoredTheRecord() throws Exception {
        DynamoDbService vectors = new DynamoDbService(tables, null, null, null, new RegionResolver(REGION, ACCOUNT),
                null, null, null, null, 4, 10);
        vectors.createTable("Docs", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")),
                null, null, List.of(), List.of(), List.of(), "PAY_PER_REQUEST", REGION);
        vectors.updateTable("Docs", null, null, List.of(), List.of(), List.of(),
                List.of(new DynamoDbService.VectorIndexCreate(
                        new VectorIndex("vec", "embedding", List.of(), "ALL", List.of(), 3L, "COSINE"),
                        "vectorIndexUpdates.1.member.create")), List.of(), null, REGION);
        vectors.describeTable("Docs", REGION).findVectorIndex("vec").orElseThrow()
                .setCreationStartedAt(Instant.now().minusSeconds(60));
        tables.parkNextWrite();
        assertOperationWaitsForParkedStore(tables, () -> vectors.updateTimeToLive("Docs", "expires", true, REGION),
                () -> vectors.describeTable("Docs", REGION));
        TableDefinition described = vectors.describeTable("Docs", REGION);
        assertEquals("ACTIVE", described.findVectorIndex("vec").orElseThrow().getIndexStatus());
        assertTrue(described.isTtlEnabled());
    }
}

package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.countedUnits;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.json;
import static io.floci.aws.testing.DynamoDbRequests.handle;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The counters start and stop with the Contributor Insights setting and with what it belongs to. */
class DynamoDbKeyUsageLifecycleTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/Orders";
    private static final String INDEX_ARN = TABLE_ARN + "/index/byG";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
    private final InMemoryStorage<String, Map<String, JsonNode>> items = new InMemoryStorage<>();
    private DynamoDbService service;
    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void setUp() {
        start();
        createTable();
    }

    private void start() {
        service = new DynamoDbService(tables, items, new RegionResolver(REGION, ACCOUNT));
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
    }

    private void createTable() {
        call("CreateTable", """
                {"TableName":"Orders","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"},
                                         {"AttributeName":"g","AttributeType":"S"}],
                 "GlobalSecondaryIndexes":[{"IndexName":"byG",
                     "KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],
                     "Projection":{"ProjectionType":"KEYS_ONLY"}}]}
                """);
    }

    private void call(String action, String request) {
        handle(handler, action, json(request), "us-east-1");
    }

    private void insights(String action, String indexName, String mode) {
        call("UpdateContributorInsights", "{\"TableName\":\"Orders\",\"ContributorInsightsAction\":\"" + action + "\""
                + (indexName == null ? "" : ",\"IndexName\":\"" + indexName + "\"")
                + (mode == null ? "" : ",\"ContributorInsightsMode\":\"" + mode + "\"") + "}");
    }

    private void put() {
        call("PutItem", "{\"TableName\":\"Orders\",\"Item\":{\"pk\":{\"S\":\"p\"},\"g\":{\"S\":\"g\"}}}");
    }

    private double units(String arn) {
        return countedUnits(service, arn).values().stream()
                .mapToDouble(Double::doubleValue).sum();
    }

    @Test
    void aTableAndItsIndexAreCountedEachBySettingOfItsOwn() {
        put();
        assertFalse(service.keyUsage().isOn());

        insights("ENABLE", "byG", null);
        call("DeleteItem", "{\"TableName\":\"Orders\",\"Key\":{\"pk\":{\"S\":\"p\"}}}");
        assertEquals(0, units(TABLE_ARN));
        assertEquals(3, units(INDEX_ARN));

        insights("ENABLE", null, null);
        put();
        assertEquals(3, units(TABLE_ARN));
        assertEquals(6, units(INDEX_ARN));
    }

    @Test
    void aCancelledTransactionHasNoChargesUnlessItsTableIsCounted() {
        put();
        List<JsonNode> transaction = List.of(mapper.readTree("""
                {"Delete":{"TableName":"Orders","Key":{"pk":{"S":"p"}},"ConditionExpression":"attribute_not_exists(pk)"}}
                """));

        assertEquals(0, cancel(transaction).charges().size());
        insights("ENABLE", null, null);
        assertEquals(1, cancel(transaction).charges().size());
        insights("DISABLE", null, null);
        assertEquals(0, cancel(transaction).charges().size());
    }

    private TransactionCanceledException cancel(List<JsonNode> transaction) {
        return assertThrows(TransactionCanceledException.class, () -> service.transactWriteItems(transaction, REGION));
    }

    @Test
    void disablingDropsTheCountsAndEnablingAgainStartsFromZero() {
        insights("ENABLE", null, null);
        put();
        insights("ENABLE", null, null);
        assertEquals(3, units(TABLE_ARN), "an enable of an enabled table keeps its rules");

        insights("DISABLE", null, null);
        assertFalse(service.keyUsage().isOn());
        insights("ENABLE", null, null);
        assertEquals(0, units(TABLE_ARN));
    }

    @Test
    void throttledKeysModeCountsNoAccess() {
        insights("ENABLE", null, "THROTTLED_KEYS");
        assertFalse(service.keyUsage().isOn());

        insights("ENABLE", null, "ACCESSED_AND_THROTTLED_KEYS");
        put();
        assertEquals(3, units(TABLE_ARN));

        insights("ENABLE", null, "THROTTLED_KEYS");
        assertFalse(service.keyUsage().isOn());
    }

    @Test
    void aDeletedIndexTakesItsCountsWithIt() {
        insights("ENABLE", "byG", null);
        call("UpdateTable", "{\"TableName\":\"Orders\",\"GlobalSecondaryIndexUpdates\":[{\"Delete\":{\"IndexName\":\"byG\"}}]}");

        assertFalse(service.keyUsage().isOn());
    }

    @Test
    void aDeletedTableTakesItsCountsWithIt() {
        insights("ENABLE", null, null);
        insights("ENABLE", "byG", null);
        put();
        call("DeleteTable", "{\"TableName\":\"Orders\"}");
        assertFalse(service.keyUsage().isOn());

        createTable();
        put();
        assertEquals(0, units(TABLE_ARN));
    }

    @Test
    void aRestartCountsTheStoredTablesAgainFromZero() {
        insights("ENABLE", "byG", null);
        put();
        start();

        assertTrue(service.keyUsage().isOn());
        assertEquals(0, units(INDEX_ARN));
        call("DeleteItem", "{\"TableName\":\"Orders\",\"Key\":{\"pk\":{\"S\":\"p\"}}}");
        assertEquals(3, units(INDEX_ARN));
    }

    @Test
    void aRestartDoesNotCountATableItRemoves() {
        AccountAwareStorageBackend<TableDefinition> stored =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
        // The timer never fires, so the table is still DELETING at the restart.
        service = new DynamoDbService(stored, items, resolver, null, null,
                new DynamoDbService.TableStateWindows(0, 1000, 0, (delay, task) -> { }));
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
        createTable();
        insights("ENABLE", null, null);
        call("DeleteTable", "{'TableName':'Orders'}");
        assertTrue(service.keyUsage().isOn());

        service = new DynamoDbService(stored, items, resolver);
        assertTrue(service.findTable("Orders", REGION).isEmpty());
        assertFalse(service.keyUsage().isOn());
    }

    @Test
    void aBatchGetAnswersWhenItsTableIsReplacedAfterTheRead() {
        List<Runnable> afterRead = new ArrayList<>();
        service = new DynamoDbService(tables, items, new RegionResolver(REGION, ACCOUNT)) {
            @Override
            public JsonNode getItem(String tableName, JsonNode key, String region) {
                JsonNode item = super.getItem(tableName, key, region);
                afterRead.forEach(Runnable::run);
                return item;
            }
        };
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
        insights("ENABLE", null, null);
        put();
        afterRead.add(() -> {
            call("DeleteTable", "{'TableName':'Orders'}");
            call("CreateTable", """
                    {'TableName':'Orders','BillingMode':'PAY_PER_REQUEST',
                     'KeySchema':[{'AttributeName':'other','KeyType':'HASH'}],
                     'AttributeDefinitions':[{'AttributeName':'other','AttributeType':'S'}]}
                    """);
            insights("ENABLE", null, null);
        });

        JsonNode answer = handle(handler, "BatchGetItem",
                json("{'RequestItems':{'Orders':{'Keys':[{'pk':{'S':'p'}}]}}}"), "us-east-1");
        assertEquals("p", answer.at("/Responses/Orders/0/pk/S").asString());
    }

    @Test
    void aTransactionStaysCancelledWhenItsTableIsGoneBeforeTheCount() {
        LookupStorage stored = new LookupStorage();
        service = new DynamoDbService(stored, items, new RegionResolver(REGION, ACCOUNT));
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
        createTable();
        insights("ENABLE", null, null);
        List<JsonNode> transaction = List.of(json("{'Delete':{'TableName':'Orders','Key':{'pk':{'S':'p'}},"
                + "'ConditionExpression':'attribute_exists(pk)'}}"));

        stored.lookups = 0;
        assertEquals(1, cancel(transaction).charges().size());
        // The last lookup of a cancelled transaction is the one of the count.
        stored.goneAt = stored.lookups;
        stored.lookups = 0;
        assertEquals(0, cancel(transaction).charges().size());
    }

    /** Finds no table at the lookup with the number {@code goneAt}. */
    private static final class LookupStorage extends InMemoryStorage<String, TableDefinition> {

        private int lookups;
        private int goneAt;

        @Override
        public Optional<TableDefinition> get(String key) {
            lookups++;
            return lookups == goneAt ? Optional.empty() : super.get(key);
        }
    }

    @Test
    void aResetAndAnAccountPurgeForgetTheCounts() {
        insights("ENABLE", null, null);
        service.purgeAccount("111111111111");
        assertTrue(service.keyUsage().isOn());
        service.purgeAccount(ACCOUNT);
        assertFalse(service.keyUsage().isOn());

        insights("ENABLE", null, null);
        service.clearProcessState();
        assertFalse(service.keyUsage().isOn());
    }
}

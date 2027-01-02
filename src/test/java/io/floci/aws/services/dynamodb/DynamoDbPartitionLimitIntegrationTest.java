package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbTableFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.InsightRuleContributor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.BatchStatementErrorCodeEnum;
import software.amazon.awssdk.services.dynamodb.model.BatchStatementResponse;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ContributorInsightsAction;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;
import software.amazon.awssdk.services.dynamodb.model.ThrottlingException;
import software.amazon.awssdk.services.dynamodb.model.ThrottlingReason;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What an SDK client sees of a hot partition key. One write of 300 units at a limit of 1 keeps the key hot for five
 * minutes, so the speed of the test does not matter.
 */
@QuarkusTest
@TestProfile(DynamoDbPartitionLimitIntegrationTest.LimitedProfile.class)
class DynamoDbPartitionLimitIntegrationTest {

    public static class LimitedProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.dynamodb.partition-write-units-per-second", "1",
                    "floci.services.dynamodb.partition-read-units-per-second", "1");
        }
    }

    private final String table = "partition-limit-" + UUID.randomUUID();
    private DynamoDbClient ddb;

    @BeforeEach
    void createClient() {
        ddb = AwsTestClients.create(DynamoDbClient.builder()
                .overrideConfiguration(o -> o.retryStrategy(b -> b.maxAttempts(1))), "test", Region.US_EAST_1);
    }

    @AfterEach
    void deleteTableAndCloseClient() {
        try (DynamoDbClient client = ddb) {
            client.deleteTable(b -> b.tableName(table));
        }
    }

    private String createTableWithHotKey(BillingMode mode) {
        String arn = DynamoDbTableFixtures.createKeyedTable(ddb, table, mode);
        ddb.putItem(b -> b.tableName(table).item(Map.of("pk", AttributeValue.fromS("hot"),
                "big", AttributeValue.fromS("x".repeat(300 * 1024 - 100)))));
        return arn;
    }

    @Test
    void anOnDemandTableAnswersThrottlingException() {
        String arn = createTableWithHotKey(BillingMode.PAY_PER_REQUEST);

        ThrottlingException refused = assertThrows(ThrottlingException.class, () -> put("hot"));

        assertEquals(400, refused.statusCode());
        assertEquals(List.of(reason(arn)), refused.throttlingReasons());
        put("cold");
        assertPartiQlBatchAnswers(BatchStatementErrorCodeEnum.THROTTLING_ERROR);
    }

    @Test
    void aProvisionedTableAnswersProvisionedThroughputExceededException() {
        String arn = createTableWithHotKey(BillingMode.PROVISIONED);

        ProvisionedThroughputExceededException refused =
                assertThrows(ProvisionedThroughputExceededException.class, () -> put("hot"));

        assertEquals(400, refused.statusCode());
        assertEquals(List.of(reason(arn)), refused.throttlingReasons());
        assertThrows(ProvisionedThroughputExceededException.class, () -> ddb.executeStatement(b -> b.statement(
                "UPDATE \"" + table + "\" SET n = 1 WHERE pk = 'hot'")));
        assertPartiQlBatchAnswers(BatchStatementErrorCodeEnum.PROVISIONED_THROUGHPUT_EXCEEDED);
    }

    @Test
    void contributorInsightsNamesTheThrottledKey() {
        createTableWithHotKey(BillingMode.PAY_PER_REQUEST);
        ddb.updateContributorInsights(b -> b.tableName(table).contributorInsightsAction(ContributorInsightsAction.ENABLE));
        for (int i = 0; i < 3; i++) {
            assertThrows(ThrottlingException.class, () -> put("hot"));
        }
        put("cold");

        String rule = ddb.describeContributorInsights(b -> b.tableName(table)).contributorInsightsRuleList().stream()
                .filter(name -> name.startsWith("DynamoDBContributorInsights-PKT-")).findFirst().orElseThrow();
        try (CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            Instant now = Instant.now();
            List<InsightRuleContributor> contributors = cloudWatch.getInsightRuleReport(b -> b.ruleName(rule).period(60)
                    .startTime(now.minus(Duration.ofMinutes(10))).endTime(now.plus(Duration.ofMinutes(1)))
                    .orderBy("Sum")).contributors();
            assertEquals(List.of(List.of("hot")), contributors.stream().map(InsightRuleContributor::keys).toList());
            assertEquals(3, contributors.getFirst().approximateAggregateValue());
        }
    }

    @Test
    void batchesReturnWhatTheyCouldNotWriteOrRead() {
        createTableWithHotKey(BillingMode.PAY_PER_REQUEST);
        WriteRequest hot = write("hot");

        BatchWriteItemResponse written = ddb.batchWriteItem(b -> b.requestItems(Map.of(table, List.of(hot, write("cold")))));
        assertEquals(Map.of(table, List.of(hot)), written.unprocessedItems());
        assertThrows(ThrottlingException.class, () -> ddb.batchWriteItem(b -> b.requestItems(Map.of(table, List.of(hot)))));

        // 300 KB are 75 units consistent, so this read keeps the key hot for reads as well.
        ddb.getItem(b -> b.tableName(table).key(key("hot")).consistentRead(true));
        BatchGetItemResponse read = ddb.batchGetItem(b -> b.requestItems(Map.of(table,
                KeysAndAttributes.builder().keys(key("hot"), key("cold")).build())));
        assertEquals(List.of(key("cold")), read.responses().get(table));
        assertEquals(List.of(key("hot")), read.unprocessedKeys().get(table).keys());
        ThrottlingException refused = assertThrows(ThrottlingException.class, () -> ddb.batchGetItem(b -> b.requestItems(
                Map.of(table, KeysAndAttributes.builder().keys(key("hot")).build()))));
        assertEquals("TableReadKeyRangeThroughputExceeded", refused.throttlingReasons().getFirst().reason());
    }

    // The guide says TransactionCanceledException. AWS answered it only when another member had a reason of its own, and
    // the plain exception otherwise, measured on 2026-12-30.
    @Test
    void transactionsAnswerThePlainExceptionUnlessAnotherMemberCancelsThem() {
        String arn = createTableWithHotKey(BillingMode.PROVISIONED);

        ProvisionedThroughputExceededException refused = assertThrows(ProvisionedThroughputExceededException.class,
                () -> ddb.transactWriteItems(b -> b.transactItems(
                        i -> i.put(p -> p.tableName(table).item(key("cold"))),
                        i -> i.put(p -> p.tableName(table).item(key("hot"))))));
        assertEquals(List.of(reason(arn)), refused.throttlingReasons());

        TransactionCanceledException cancelled = assertThrows(TransactionCanceledException.class,
                () -> ddb.transactWriteItems(b -> b.transactItems(
                        i -> i.conditionCheck(c -> c.tableName(table).key(key("cold"))
                                .conditionExpression("attribute_exists(pk)")),
                        i -> i.put(p -> p.tableName(table).item(key("hot"))))));
        assertEquals(List.of("ConditionalCheckFailed", "ProvisionedThroughputExceeded"),
                cancelled.cancellationReasons().stream().map(CancellationReason::code).toList());

        ddb.getItem(b -> b.tableName(table).key(key("hot")).consistentRead(true));
        assertFalse(ddb.getItem(b -> b.tableName(table).key(key("cold"))).hasItem());
        assertThrows(ProvisionedThroughputExceededException.class, () -> ddb.transactGetItems(b -> b.transactItems(
                i -> i.get(g -> g.tableName(table).key(key("hot"))))));
    }

    // An SDK in adaptive mode must take each of the two exceptions for throttling, wait and get through.
    @ParameterizedTest
    @EnumSource(value = BillingMode.class, names = {"PAY_PER_REQUEST", "PROVISIONED"})
    void anAdaptiveClientRetriesUntilTheKeyHasUnitsAgain(BillingMode mode) {
        DynamoDbTableFixtures.createKeyedTable(ddb, table, mode);
        AtomicInteger attempts = new AtomicInteger();
        ExecutionInterceptor counter = new ExecutionInterceptor() {
            @Override
            public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes) {
                attempts.incrementAndGet();
            }
        };
        // Ten attempts, so that short random waits in a row cannot use them up before the key has recovered.
        try (DynamoDbClient adaptive = AwsTestClients.create(DynamoDbClient.builder().overrideConfiguration(o -> o
                .retryStrategy(AwsRetryStrategy.forRetryMode(RetryMode.ADAPTIVE_V2).toBuilder().maxAttempts(10).build())
                .addExecutionInterceptor(counter)), "test", Region.US_EAST_1)) {
            blockForTwoSeconds("put");
            adaptive.putItem(b -> b.tableName(table).item(key("put")));
            assertTrue(attempts.getAndSet(0) > 1, "the first PutItem is refused");

            blockForTwoSeconds("transaction");
            adaptive.transactWriteItems(b -> b.transactItems(
                    i -> i.put(p -> p.tableName(table).item(key("cold"))),
                    i -> i.put(p -> p.tableName(table).item(key("transaction")))));
            assertTrue(attempts.get() > 1, "the first TransactWriteItems is refused");
        }
    }

    /** 2 units at a limit of 1. */
    private void blockForTwoSeconds(String pk) {
        ddb.putItem(b -> b.tableName(table).item(Map.of("pk", AttributeValue.fromS(pk),
                "big", AttributeValue.fromS("x".repeat(1500)))));
    }

    private static Map<String, AttributeValue> key(String pk) {
        return Map.of("pk", AttributeValue.fromS(pk));
    }

    private static WriteRequest write(String pk) {
        return WriteRequest.builder().putRequest(p -> p.item(key(pk))).build();
    }

    private void put(String pk) {
        ddb.putItem(b -> b.tableName(table).item(Map.of("pk", AttributeValue.fromS(pk))));
    }

    private static ThrottlingReason reason(String arn) {
        return ThrottlingReason.builder().reason("TableWriteKeyRangeThroughputExceeded").resource(arn).build();
    }

    private void assertPartiQlBatchAnswers(BatchStatementErrorCodeEnum code) {
        List<BatchStatementResponse> members = ddb.batchExecuteStatement(b -> b.statements(
                s -> s.statement("UPDATE \"" + table + "\" SET n = 1 WHERE pk = 'hot'"),
                s -> s.statement("INSERT INTO \"" + table + "\" VALUE {'pk': 'another'}"))).responses();
        assertEquals(code, members.get(0).error().code());
        assertEquals(table, members.get(0).tableName());
        assertNull(members.get(1).error());
    }
}

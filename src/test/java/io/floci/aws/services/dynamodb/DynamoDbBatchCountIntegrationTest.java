package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static io.floci.aws.testing.DynamoDbTableFixtures.createKeyedTable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class DynamoDbBatchCountIntegrationTest {

    private static final String TOO_MANY_KEYS = "Too many items requested for the BatchGetItem call";
    private static final String TOO_MANY_WRITES = "Too many items requested for the BatchWriteItem call";
    private static final Map<String, AttributeValue> MISFIT = Map.of("other", AttributeValue.fromS("x"));

    private DynamoDbClient ddb;
    private String first;
    private String second;
    private String missing;

    @BeforeEach
    void createTables() {
        ddb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        first = "batch-count-a-" + UUID.randomUUID();
        second = "batch-count-b-" + UUID.randomUUID();
        missing = "batch-count-missing-" + UUID.randomUUID();
        createKeyedTable(ddb, first);
        createKeyedTable(ddb, second);
    }

    @AfterEach
    void deleteTablesAndCloseClient() {
        try (DynamoDbClient client = ddb) {
            client.deleteTable(b -> b.tableName(first));
            client.deleteTable(b -> b.tableName(second));
        }
    }

    @Test
    void readsOneHundredKeysAcrossTables() {
        assertEquals(Map.of(first, List.of(), second, List.of()),
                ddb.batchGetItem(b -> b.requestItems(Map.of(first, get(keys(50)), second, get(keys(50))))).responses());
    }

    @Test
    void refusesMoreThanOneHundredKeysAheadOfATableOrKeyFault() {
        assertRefused(TOO_MANY_KEYS, () -> read(Map.of(first, get(keys(51)), second, get(keys(50)))));
        assertRefused(TOO_MANY_KEYS, () -> read(Map.of(first, get(keys(51)), missing, get(keys(50)))));
        assertRefused(TOO_MANY_KEYS, () -> read(Map.of(first, get(plus(keys(50), MISFIT)), second, get(keys(50)))));
    }

    @Test
    void namesAKeyGivenTwiceAheadOfTheKeyCount() {
        assertRefused("Provided list of item keys contains duplicates",
                () -> read(Map.of(missing, get(plus(keys(50), keys(1).getFirst())), second, get(keys(50)))));
    }

    @Test
    void refusesMoreThanTwentyFiveWritesAheadOfATableOrKeyFault() {
        assertRefused(TOO_MANY_WRITES, () -> write(Map.of(first, puts(keys(13)), missing, puts(keys(13)))));
        assertRefused(TOO_MANY_WRITES,
                () -> write(Map.of(first, puts(plus(keys(12), MISFIT)), second, puts(keys(13)))));
        assertRefused(TOO_MANY_WRITES,
                () -> write(Map.of(first, puts(plus(keys(12), keys(1).getFirst())), second, puts(keys(13)))));
    }

    private void read(Map<String, KeysAndAttributes> request) {
        ddb.batchGetItem(b -> b.requestItems(request));
    }

    private void write(Map<String, List<WriteRequest>> request) {
        ddb.batchWriteItem(b -> b.requestItems(request));
    }

    private static void assertRefused(String message, Executable call) {
        DynamoDbException refusal = assertThrows(DynamoDbException.class, call);
        assertEquals("ValidationException", refusal.awsErrorDetails().errorCode());
        assertEquals(message, refusal.awsErrorDetails().errorMessage());
    }

    private static List<Map<String, AttributeValue>> keys(int count) {
        return IntStream.range(0, count).mapToObj(i -> Map.of("pk", AttributeValue.fromS("k" + i))).toList();
    }

    private static List<Map<String, AttributeValue>> plus(List<Map<String, AttributeValue>> keys,
                                                          Map<String, AttributeValue> last) {
        List<Map<String, AttributeValue>> all = new ArrayList<>(keys);
        all.add(last);
        return all;
    }

    private static KeysAndAttributes get(List<Map<String, AttributeValue>> keys) {
        return KeysAndAttributes.builder().keys(keys).build();
    }

    private static List<WriteRequest> puts(List<Map<String, AttributeValue>> items) {
        return items.stream().map(item -> WriteRequest.builder().putRequest(p -> p.item(item)).build()).toList();
    }
}

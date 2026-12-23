package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.DynamoDbTableFixtures.createKeyedTable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class DynamoDbQueryStartKeyIntegrationTest {

    private DynamoDbClient ddb;
    private String table;

    @BeforeEach
    void createTable() {
        ddb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        table = "query-start-key-" + UUID.randomUUID();
        ddb.createTable(b -> b.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attribute("pk"), attribute("sk"), attribute("l"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE))
                .localSecondaryIndexes(i -> i.indexName("lsi")
                        .keySchema(key("pk", KeyType.HASH), key("l", KeyType.RANGE))
                        .projection(p -> p.projectionType(ProjectionType.ALL))));
        for (String sort : List.of("b", "d", "f", "h")) {
            ddb.putItem(b -> b.tableName(table).item(startKey("p", sort, true)));
        }
    }

    @AfterEach
    void deleteTableAndCloseClient() {
        try (DynamoDbClient client = ddb) {
            client.deleteTable(b -> b.tableName(table));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            -                      | asc  | q | a | The provided starting key is outside query boundaries based on provided conditions
            {} > :d                | asc  | p | a | The provided starting key does not match the range key predicate
            {} > :d                | asc  | p | d | The provided starting key does not match the range key predicate
            {} < :f                | desc | p | z | The provided starting key does not match the range key predicate
            {} = :d                | asc  | p | a | The provided starting key does not match the range key predicate
            begins_with({}, :d)    | asc  | p | f | The provided starting key does not match the range key predicate
            {} > :d                | asc  | q | a | The provided starting key does not match the range key predicate
            {} > :d                | asc  | q | f | The query can return at most one row and cannot be restarted
            """)
    void aStartKeyOutsideTheKeyConditionIsRefusedOnATableAndAnIndex(String condition, String direction,
                                                                    String partition, String sort, String message) {
        assertRefused(message, condition, direction, partition, sort, false);
        assertRefused(message, condition, direction, partition, sort, true);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {} <= :f               | asc  | f | The provided starting key does not match the range key predicate
            {} >= :d               | desc | d | The provided starting key does not match the range key predicate
            {} BETWEEN :d AND :f   | asc  | f | The provided starting key does not match the range key predicate
            {} BETWEEN :d AND :f   | desc | d | The provided starting key does not match the range key predicate
            {} = :d                | asc  | d | The provided exclusive start key is invalid
            """)
    void aStartKeyOnTheLastKeyOfTheRangeIsRefusedOnATableOnly(String condition, String direction, String sort,
                                                             String message) {
        assertRefused(message, condition, direction, "p", sort, false);
        assertEquals("", sortKeys(query(condition, direction, "p", sort, true)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {} <= :f               | desc | f | db
            {} >= :d               | asc  | d | fh
            {} BETWEEN :d AND :f   | asc  | d | f
            {} > :d                | asc  | z | ''
            {} > :d                | desc | z | hf
            {} < :f                | asc  | a | bd
            """)
    void aStartKeyInsideTheRangeNeedsNoItem(String condition, String direction, String sort, String expected) {
        assertEquals(expected, sortKeys(query(condition, direction, "p", sort, false)));
        assertEquals(expected, sortKeys(query(condition, direction, "p", sort, true)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {} <= :f             | asc
            {} >= :d             | desc
            {} BETWEEN :d AND :f | asc
            {} BETWEEN :d AND :f | desc
            {} = :d              | asc
            """)
    void everyLastEvaluatedKeyIsAccepted(String condition, String direction) {
        for (boolean index : List.of(false, true)) {
            StringBuilder read = new StringBuilder();
            Map<String, AttributeValue> next = null;
            do {
                QueryResponse page = ddb.query(request(condition, direction, index).limit(1)
                        .exclusiveStartKey(next).build());
                read.append(sortKeys(page));
                next = page.hasLastEvaluatedKey() ? page.lastEvaluatedKey() : null;
            } while (next != null);
            assertEquals(sortKeys(ddb.query(request(condition, direction, index).build())), read.toString());
        }
    }

    @Test
    void aTableWithoutASortKeyTakesNoStartKey() {
        String hashOnly = table + "-hash";
        createKeyedTable(ddb, hashOnly);
        try {
            DynamoDbException refusal = assertThrows(DynamoDbException.class, () -> ddb.query(b -> b
                    .tableName(hashOnly).keyConditionExpression("pk = :p")
                    .expressionAttributeValues(Map.of(":p", AttributeValue.fromS("p")))
                    .exclusiveStartKey(Map.of("pk", AttributeValue.fromS("p")))));
            assertEquals("The provided exclusive start key is invalid", refusal.awsErrorDetails().errorMessage());
        } finally {
            ddb.deleteTable(b -> b.tableName(hashOnly));
        }
    }

    private void assertRefused(String message, String condition, String direction, String partition, String sort,
                               boolean index) {
        DynamoDbException refusal = assertThrows(DynamoDbException.class,
                () -> query(condition, direction, partition, sort, index));
        assertEquals("ValidationException", refusal.awsErrorDetails().errorCode());
        assertEquals(message, refusal.awsErrorDetails().errorMessage());
    }

    private QueryResponse query(String condition, String direction, String partition, String sort, boolean index) {
        return ddb.query(request(condition, direction, index)
                .exclusiveStartKey(startKey(partition, sort, index)).build());
    }

    private QueryRequest.Builder request(String condition, String direction, boolean index) {
        Map<String, AttributeValue> values = new HashMap<>(Map.of(":p", AttributeValue.fromS("p")));
        String expression = "pk = :p";
        if (condition != null) {
            expression += " AND " + condition.replace("{}", index ? "l" : "sk");
            for (String value : List.of("d", "f")) {
                if (condition.contains(":" + value)) {
                    values.put(":" + value, AttributeValue.fromS(value));
                }
            }
        }
        return QueryRequest.builder().tableName(table).indexName(index ? "lsi" : null)
                .keyConditionExpression(expression).expressionAttributeValues(values)
                .scanIndexForward("asc".equals(direction));
    }

    private static Map<String, AttributeValue> startKey(String partition, String sort, boolean index) {
        Map<String, AttributeValue> key = new HashMap<>(
                Map.of("pk", AttributeValue.fromS(partition), "sk", AttributeValue.fromS(sort)));
        if (index) {
            key.put("l", AttributeValue.fromS(sort));
        }
        return key;
    }

    private static String sortKeys(QueryResponse page) {
        return page.items().stream().map(item -> item.get("sk").s()).collect(Collectors.joining());
    }

    private static AttributeDefinition attribute(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }
}

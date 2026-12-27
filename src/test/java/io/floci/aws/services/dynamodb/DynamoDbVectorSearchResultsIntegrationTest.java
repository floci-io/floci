package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class DynamoDbVectorSearchResultsIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String TABLE = "VectorResults";
    private static final int VECTOR_BYTES = 12;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTable() {
        call("CreateTable", """
            {"TableName": "%s", "BillingMode": "PAY_PER_REQUEST",
             "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
             "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"},
               {"AttributeName": "price", "AttributeType": "N"}, {"AttributeName": "serial", "AttributeType": "N"}],
             "VectorIndexes": [%s, %s, %s]}
            """.formatted(TABLE, index("all", "ALL", ""), index("keys", "KEYS_ONLY", ""), index("filters", "KEYS_ONLY", """
                , "SearchSchema": [{"AttributeName": "serial", "SearchSchemaElementType": "HASH"},
                  {"AttributeName": "price", "SearchSchemaElementType": "INLINE_FILTER"}]""")));
    }

    @AfterEach
    void deleteTable() {
        call("DeleteTable", "{\"TableName\": \"" + TABLE + "\"}");
    }

    private static String index(String name, String projection, String schema) {
        return """
            {"IndexName": "%s", "VectorAttribute": {"AttributeName": "embedding"}, "Dimensions": 3,
             "DistanceFunction": "EUCLIDEAN", "Projection": {"ProjectionType": "%s"}%s}
            """.formatted(name, projection, schema);
    }

    private static JsonNode call(String action, String body) {
        return MAPPER.readTree(ddb(action, body).statusCode(200).extract().asString());
    }

    private static void put(String key, int distance, String attributes) {
        call("PutItem", """
            {"TableName": "%s", "Item": {"pk": {"S": "%s"},
             "embedding": {"L": [{"N": "1"}, {"N": "%d"}, {"N": "0"}]}%s}}
            """.formatted(TABLE, key, distance, attributes));
    }

    private static JsonNode search(String index, int topK, String members) {
        return call("SearchVectors", """
            {"TableName": "%s", "IndexName": "%s", "SearchVector": [{"N": "1"}, {"N": "0"}, {"N": "0"}], "TopK": %d,
             "ReturnConsumedCapacity": "TOTAL"%s}
            """.formatted(TABLE, index, topK, members));
    }

    private static int bytes(String index, int topK, String members) {
        return search(index, topK, members).path("ConsumedCapacity").path("VectorSearchRequestBytes").asInt();
    }

    @Test
    void searchVectors_reportsTheBytesOfTheIndexEntriesItReturns() {
        put("s1000", 0, ", \"f\": {\"S\": \"" + "x".repeat(1000) + "\"}");
        put("s2000", 1, ", \"f\": {\"S\": \"" + "x".repeat(2000) + "\"}");
        put("lng", 2, ", \"averyveryverylongattributename\": {\"S\": \"" + "x".repeat(1000) + "\"}");
        put("strs", 3, ", \"f\": {\"S\": \"" + "x".repeat(1000) + "\"}, \"a\": {\"S\": \"abc\"}, \"n\": {\"N\": \"0\"}");

        // 1076, 2076, 1074 and 1083 are what DynamoDB adds for each of these results.
        assertEquals(VECTOR_BYTES + 1076, bytes("all", 1, ""));
        assertEquals(VECTOR_BYTES + 1076 + 2076, bytes("all", 2, ""));
        assertEquals(VECTOR_BYTES + 1076 + 2076 + 1074, bytes("all", 3, ""));
        assertEquals(VECTOR_BYTES + 1076 + 2076 + 1074 + 1083, bytes("all", 4, ""));
        assertEquals(bytes("all", 4, ""), bytes("all", 100, ""));
        assertEquals(bytes("all", 4, ""), bytes("all", 4, ", \"ProjectionExpression\": \"pk\""));
        assertEquals(bytes("all", 4, "") + 4 * 13, bytes("all", 4, ", \"ProjectionExpression\": \"pk, embedding\""));
        assertEquals(1024, bytes("keys", 4, ""));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            price = :p                | 20                 | q2,q3
            price = :p                | 20.000000000000001 | q2,q3
            price = :p                | 20.00000000000001  | ''
            price <> :p               | 20                 | q1,q4
            price > :p                | 20                 | q4
            price >= :p               | 20                 | q2,q3,q4
            price < :p                | 20.000000000000001 | q1
            price IN (:p)             | 20                 | q2,q3
            price BETWEEN :p AND :p   | 20                 | q2,q3
            NOT price = :p            | 20                 | q1,q4
            """)
    void searchVectors_comparesNumberFiltersAsDoubles(String condition, String price, String expected) {
        String[] prices = {"10", "20", "20.000000000000001", "30"};
        for (int i = 0; i < prices.length; i++) {
            put("q" + (i + 1), i, ", \"price\": {\"N\": \"" + prices[i] + "\"}, \"serial\": {\"N\": \"1\"}");
        }

        assertEquals(expected, String.join(",", keys("serial = :s AND " + condition, "1", price)));
    }

    @Test
    void searchVectors_matchesANumberHashExactly() {
        put("q1", 0, ", \"price\": {\"N\": \"20\"}, \"serial\": {\"N\": \"20\"}");
        put("q2", 1, ", \"price\": {\"N\": \"20\"}, \"serial\": {\"N\": \"20.000000000000001\"}");

        assertEquals(List.of("q1"), keys("serial = :s AND price = :p", "20", "20.000000000000001"));
        assertEquals(List.of("q2"), keys("serial = :s AND price = :p", "20.000000000000001", "20.000000000000001"));
    }

    @ParameterizedTest
    @CsvSource({"abc", "not-a-number-here"})
    void searchVectors_refusesAValueThatIsNotANumber(String price) {
        ddb("SearchVectors", """
            {"TableName": "%s", "IndexName": "filters", "TopK": 1,
             "SearchVector": [{"N": "1"}, {"N": "0"}, {"N": "0"}],
             "SearchConditionExpression": "serial = :s AND price = :p",
             "ExpressionAttributeValues": {":s": {"N": "1"}, ":p": {"N": "%s"}}}
            """.formatted(TABLE, price))
                .statusCode(400)
                .body("message", is("The parameter cannot be converted to a numeric value: " + price));
    }

    private static List<String> keys(String condition, String serial, String price) {
        JsonNode results = search("filters", 10, """
            , "SearchConditionExpression": "%s", "ExpressionAttributeValues": {":s": {"N": "%s"}, ":p": {"N": "%s"}}
            """.formatted(condition, serial, price)).path("SearchResults");
        List<String> keys = new ArrayList<>();
        results.forEach(result -> keys.add(result.path("Item").path("pk").path("S").asString()));
        return keys;
    }
}

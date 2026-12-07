package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.DynamoDbRequests.CONTENT_TYPE;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DynamoDbPartiQLKeyReadsIntegrationTest {

    private static final String TABLE = "PartiQLKeyReads";
    private static final String BIG_TABLE = "PartiQLKeyReadsBig";
    private static final String NUMBER_TABLE = "PartiQLKeyReadsNumber";
    private static final String GSI_TABLE = "PartiQLKeyReadsGsi";
    private static final String VECTOR_TABLE = "PartiQLKeyReadsVector";
    private static final List<String> TABLES = List.of(TABLE, BIG_TABLE, NUMBER_TABLE, GSI_TABLE, VECTOR_TABLE);
    private static final String SCAN_ORDER_MESSAGE =
            "Must have at least one non-optional hash key condition in WHERE clause when using ORDER BY clause.";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static int testPort;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createTable() throws Exception {
        testPort = RestAssured.port;
        call("CreateTable", """
            {
                "TableName": "%s",
                "KeySchema": [
                    {"AttributeName": "pk", "KeyType": "HASH"},
                    {"AttributeName": "sk", "KeyType": "RANGE"}
                ],
                "AttributeDefinitions": [
                    {"AttributeName": "pk", "AttributeType": "S"},
                    {"AttributeName": "sk", "AttributeType": "S"},
                    {"AttributeName": "l", "AttributeType": "S"}
                ],
                "LocalSecondaryIndexes": [{
                    "IndexName": "lsi",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "l", "KeyType": "RANGE"}
                    ],
                    "Projection": {"ProjectionType": "ALL"}
                }],
                "GlobalSecondaryIndexes": [{
                    "IndexName": "inverted",
                    "KeySchema": [
                        {"AttributeName": "sk", "KeyType": "HASH"},
                        {"AttributeName": "pk", "KeyType": "RANGE"}
                    ],
                    "Projection": {"ProjectionType": "KEYS_ONLY"}
                }],
                "BillingMode": "PAY_PER_REQUEST"
            }
            """.formatted(TABLE));
        for (int i = 1; i <= 3; i++) {
            put("{\"pk\": {\"S\": \"p\"}, \"sk\": {\"S\": \"row-%1$d\"}, \"x\": {\"N\": \"%1$d\"}}".formatted(i));
        }
        put("{\"pk\": {\"S\": \"lk\"}, \"sk\": {\"S\": \"r1\"}, \"l\": {\"S\": \"a\"}}");
        put("{\"pk\": {\"S\": \"lk\"}, \"sk\": {\"S\": \"r2\"}, \"l\": {\"S\": \"b\"}}");
        put("{\"pk\": {\"S\": \"lk\"}, \"sk\": {\"S\": \"r3\"}, \"l\": {\"S\": \"b\"}}");
        put("{\"pk\": {\"S\": \"big\"}, \"sk\": {\"S\": \"big\"}, \"pad\": {\"S\": \"%s\"}}".formatted("x".repeat(5000)));
        put("{\"pk\": {\"S\": \"big\"}, \"sk\": {\"S\": \"row-1\"}}");
        for (String partition : List.of("0", "B", "a", "z")) {
            for (int i = 1; i <= 3; i++) {
                put("{\"pk\": {\"S\": \"%s\"}, \"sk\": {\"S\": \"r%2$d\"}, \"x\": {\"N\": \"%2$d\"}}"
                        .formatted(partition, i));
            }
        }
        createSimpleTable(BIG_TABLE, "pk", "S", "sk", "S");
        for (String partition : List.of("m1", "m2")) {
            for (int i = 1; i <= 5; i++) {
                put(BIG_TABLE, "{\"pk\": {\"S\": \"%s\"}, \"sk\": {\"S\": \"r%d\"}, \"pad\": {\"S\": \"%s\"}}"
                        .formatted(partition, i, "x".repeat(199989)));
            }
        }
        createSimpleTable(NUMBER_TABLE, "id", "N", null, null);
        for (int id : new int[] {10, 2, -1}) {
            put(NUMBER_TABLE, "{\"id\": {\"N\": \"%d\"}}".formatted(id));
        }
        call("CreateTable", """
            {
                "TableName": "%s",
                "KeySchema": [
                    {"AttributeName": "pk", "KeyType": "HASH"},
                    {"AttributeName": "sk", "KeyType": "RANGE"}
                ],
                "AttributeDefinitions": [
                    {"AttributeName": "pk", "AttributeType": "S"},
                    {"AttributeName": "sk", "AttributeType": "S"},
                    {"AttributeName": "g", "AttributeType": "S"},
                    {"AttributeName": "t", "AttributeType": "S"}
                ],
                "GlobalSecondaryIndexes": [{
                    "IndexName": "gsi",
                    "KeySchema": [
                        {"AttributeName": "g", "KeyType": "HASH"},
                        {"AttributeName": "t", "KeyType": "RANGE"}
                    ],
                    "Projection": {"ProjectionType": "ALL"}
                }],
                "BillingMode": "PAY_PER_REQUEST"
            }
            """.formatted(GSI_TABLE));
        for (String group : List.of("g1", "g2")) {
            for (int i = 1; i <= 4; i++) {
                put(GSI_TABLE, "{\"pk\": {\"S\": \"%1$s-%2$d\"}, \"sk\": {\"S\": \"s\"}, \"g\": {\"S\": \"%1$s\"}, \"t\": {\"S\": \"same\"}}"
                        .formatted(group, i));
            }
        }
    }

    @ParameterizedTest(name = "{0} under Limit {1}")
    @Order(2)
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
        pk='p' AND (sk='row-1' OR sk='row-2')                                 | 1 | [row-1] + 0.5;[row-2] 0.5
        pk='p' AND (sk='row-0' OR sk='row-2')                                 | 1 | [row-2] 1.0
        pk='p' AND (sk='row-1' OR sk='row-9')                                 | 1 | [row-1] + 0.5;[] 0.5
        pk='p' AND (sk='row-1' OR sk='row-2' OR sk='row-3')                   | 2 | [row-1,row-2] + 1.0;[row-3] 0.5
        pk='p' AND sk IN ['row-1','row-3'] ORDER BY sk DESC                   | 1 | [row-3] + 0.5;[row-1] 0.5
        pk='p' AND (sk='row-1' OR sk='row-3') ORDER BY pk DESC                | 1 | [row-1] + 0.5;[row-3] 0.5
        pk='p' AND (sk BETWEEN 'row-0' AND 'row-1' OR sk BETWEEN 'x' AND 'y') | 1 | [row-1] + 0.5;[] 0.5
        pk='p' AND (sk='row-1' OR sk BETWEEN 'row-3' AND 'row-5')             | 2 | [row-1,row-3] + 1.0;[] 0.5
        pk='p' AND (sk='row-1' OR sk='row-2' OR sk='row-3') AND x = 2         | 1 | [] + 0.5;[row-2] + 0.5;[] 0.5
        """)
    void readsEachSortKeyBranchInKeyOrder(String where, int limit, String pages) throws Exception {
        assertEquals(List.of(pages.split(";")), walk("SELECT * FROM \"" + TABLE + "\" WHERE " + where, limit));
    }

    @Test
    @Order(3)
    void chargesEachBranchOnItsOwn() throws Exception {
        String keys = "SELECT * FROM \"" + TABLE + "\" WHERE pk='p' AND (sk='row-1' OR sk='row-3')";
        assertEquals(2.0, read(keys, true).path("ConsumedCapacity").path("CapacityUnits").asDouble());
        assertEquals(1.0, read(keys, false).path("ConsumedCapacity").path("CapacityUnits").asDouble());
        String big = "SELECT * FROM \"" + TABLE + "\" WHERE pk='big' AND (sk='big' OR sk='row-1')";
        assertEquals(3.0, read(big, true).path("ConsumedCapacity").path("CapacityUnits").asDouble());
        assertEquals(1.5, read(big, false).path("ConsumedCapacity").path("CapacityUnits").asDouble());
    }

    @Test
    @Order(4)
    void readsEachLsiKeyOnItsOwn() throws Exception {
        String keys = "SELECT * FROM \"" + TABLE + "\".\"lsi\" WHERE pk='lk' AND ";
        assertEquals(List.of("[r1] + 0.5", "[] 0.5"), walk(keys + "(l='a' OR l='z')", 1));
        JsonNode capacity = read(keys + "(l='a' OR l='b')", true).path("ConsumedCapacity");
        assertEquals(2.0, capacity.path("CapacityUnits").asDouble());
        assertEquals(2.0, capacity.path("LocalSecondaryIndexes").path("lsi").path("CapacityUnits").asDouble());
    }

    @ParameterizedTest
    @Order(5)
    @ValueSource(strings = {"-1", "2", "\"0\"", "null"})
    void refusesATokenThatNamesNoRead(String read) throws Exception {
        String statement = "SELECT * FROM \"" + TABLE + "\" WHERE pk='p' AND (sk='row-1' OR sk='row-2')";
        String first = MAPPER.createObjectNode().put("Statement", statement).put("Limit", 1).toString();
        String token = call("ExecuteStatement", first).path("NextToken").asString();
        ObjectNode payload = (ObjectNode) MAPPER.readTree(Base64.getDecoder().decode(token));
        ((ObjectNode) payload.get("k")).set("r", MAPPER.readTree(read));
        String next = MAPPER.createObjectNode()
                .put("Statement", statement)
                .put("NextToken", Base64.getEncoder().encodeToString(MAPPER.writeValueAsBytes(payload)))
                .toString();
        ddb("ExecuteStatement", next)
                .statusCode(400)
                .body("message", equalTo("Invalid NextToken"));
    }

    @ParameterizedTest(name = "{0} under Limit {1}")
    @Order(6)
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
        pk IN ['z','a','B','0'] AND sk = 'r1'                                   | 0 | [0/r1,B/r1,a/r1,z/r1] 2.0
        pk IN ['z','0']                                                         | 0 | [0/r1,0/r2,0/r3,z/r1,z/r2,z/r3] 1.0
        pk IN ['z','nope','0']                                                  | 0 | [0/r1,0/r2,0/r3,z/r1,z/r2,z/r3] 1.5
        pk IN ['n1','n2','n3']                                                  | 1 | [] 1.5
        (pk='z' AND sk >= 'r2') OR (pk='0' AND sk <= 'r2')                      | 2 | [0/r1,0/r2] + 0.5;[z/r2,z/r3] + 0.5;[] 0.5
        pk IN ['z','0'] AND sk IN ['r3','r1']                                   | 3 | [0/r1,0/r3,z/r1] + 1.5;[z/r3] 0.5
        (pk='z' AND sk='r9') OR (pk='0' AND sk='r1')                            | 1 | [0/r1] + 0.5;[] 0.5
        pk IN ['z','0'] AND sk='r1' AND x=2                                     | 1 | [] + 0.5;[] 0.5
        (pk='z' AND x=1) OR (pk='0' AND x=2)                                    | 4 | [0/r2,z/r1] + 1.0;[] 0.5
        pk IN ['z','a','0'] ORDER BY pk                                         | 4 | [0/r3,0/r2,0/r1,a/r3] + 1.0;[a/r2,a/r1,z/r3,z/r2] + 1.0;[z/r1] 0.5
        pk IN ['z','a','0'] ORDER BY pk DESC, sk ASC                            | 0 | [z/r1,z/r2,z/r3,a/r1,a/r2,a/r3,0/r1,0/r2,0/r3] 1.5
        pk IN ['z','0'] AND sk IN ['r1','r3'] ORDER BY pk                       | 0 | [0/r3,0/r1,z/r3,z/r1] 2.0
        pk='a' AND (sk='r1' OR sk > 'r1') ORDER BY pk                           | 0 | [a/r1,a/r3,a/r2] 1.0
        (pk='a' AND sk='r1') OR (pk='a' AND sk='r2') ORDER BY sk DESC           | 1 | [a/r2] + 0.5;[a/r1] 0.5
        """)
    void readsEachPartitionBranchInKeyOrder(String where, int limit, String pages) throws Exception {
        assertEquals(List.of(pages.split(";")), walk("SELECT * FROM \"" + TABLE + "\" WHERE " + where, limit, "pk", "sk"));
    }

    @Test
    @Order(7)
    void keepsIndexOrderWhenAKeyIsTestedOutsideARange() throws Exception {
        put("{\"pk\": {\"S\": \"lr\"}, \"sk\": {\"S\": \"s1\"}, \"l\": {\"S\": \"c\"}}");
        put("{\"pk\": {\"S\": \"lr\"}, \"sk\": {\"S\": \"s2\"}, \"l\": {\"S\": \"b\"}}");
        put("{\"pk\": {\"S\": \"lr\"}, \"sk\": {\"S\": \"s3\"}, \"l\": {\"S\": \"a\"}}");
        assertEquals(List.of("[s3,s1] 0.5"),
                walk("SELECT * FROM \"" + TABLE + "\".\"lsi\" WHERE pk='lr' AND l <> 'b'", 0));
    }

    @ParameterizedTest
    @Order(8)
    @ValueSource(strings = {"pk", "sk", "sk DESC"})
    void refusesOrderByOnAScan(String orderBy) throws Exception {
        ddb("ExecuteStatement", MAPPER.createObjectNode()
                .put("Statement", "SELECT * FROM \"" + TABLE + "\" WHERE pk='a' AND sk <> 'r1' ORDER BY " + orderBy)
                .toString())
                .statusCode(400)
                .body("message", equalTo(SCAN_ORDER_MESSAGE));
    }

    @Test
    @Order(9)
    void refusesSeveralPartitionsOrderedByTheSortKeyAlone() throws Exception {
        ddb("ExecuteStatement", MAPPER.createObjectNode()
                .put("Statement", "SELECT * FROM \"" + TABLE + "\" WHERE pk IN ['z','0'] ORDER BY sk")
                .toString())
                .statusCode(400)
                .body("message", equalTo("Must have hash key in ORDER BY clause when more than one hash key "
                        + "condition specified in WHERE clause."));
    }

    @Test
    @Order(10)
    void endsAPageAtOneMegabyteOverSeveralPartitions() throws Exception {
        assertEquals(List.of("[m1/r1,m1/r2,m1/r3,m1/r4,m1/r5,m2/r1] + 147.0", "[m2/r2,m2/r3,m2/r4,m2/r5] 98.0"),
                walk("SELECT * FROM \"" + BIG_TABLE + "\" WHERE pk IN ['m2','m1']", 0, "pk", "sk"));
    }

    @Test
    @Order(15)
    void endsAPageInsideTheSecondPartitionOnARowThatIsNotItsFirst() throws Exception {
        assertEquals(List.of("[m1/r1,m1/r2,m1/r3,m2/r1,m2/r2,m2/r3] 147.0"),
                walk("SELECT * FROM \"" + BIG_TABLE + "\" WHERE pk IN ['m2','m1'] AND sk <= 'r3'", 0, "pk", "sk"));
        assertEquals(List.of("[m1/r1,m1/r2,m1/r3,m1/r4,m2/r1,m2/r2] + 147.0", "[m2/r3,m2/r4] 49.0"),
                walk("SELECT * FROM \"" + BIG_TABLE + "\" WHERE pk IN ['m2','m1'] AND sk <= 'r4'", 0, "pk", "sk"));
    }

    @Test
    @Order(14)
    void countsTheStoredSizeOfAVectorTowardsOneMegabyte() throws Exception {
        call("CreateTable", """
            {
                "TableName": "%s",
                "KeySchema": [
                    {"AttributeName": "pk", "KeyType": "HASH"},
                    {"AttributeName": "sk", "KeyType": "RANGE"}
                ],
                "AttributeDefinitions": [
                    {"AttributeName": "pk", "AttributeType": "S"},
                    {"AttributeName": "sk", "AttributeType": "S"}
                ],
                "VectorIndexes": [{
                    "IndexName": "vix",
                    "VectorAttribute": {"AttributeName": "embedding"},
                    "Dimensions": 4096,
                    "DistanceFunction": "COSINE",
                    "Projection": {"ProjectionType": "KEYS_ONLY"}
                }],
                "BillingMode": "PAY_PER_REQUEST"
            }
            """.formatted(VECTOR_TABLE));
        String embedding = "{\"L\": [" + String.join(",", Collections.nCopies(4096,
                "{\"N\": \"0.12345678901234567890123456789012345678\"}")) + "]}";
        for (String partition : List.of("m1", "m2", "m3", "m4")) {
            for (int i = 1; i <= 4; i++) {
                put(VECTOR_TABLE, "{\"pk\": {\"S\": \"%s\"}, \"sk\": {\"S\": \"r%d\"}, \"embedding\": %s}"
                        .formatted(partition, i, embedding));
            }
        }
        assertEquals(List.of("[m1/r1,m1/r2,m1/r3,m1/r4,m2/r1,m2/r2,m2/r3,m2/r4,m3/r1,m3/r2,m3/r3,m3/r4,m4/r1] + 28.0",
                "[m4/r2,m4/r3,m4/r4] 6.5"),
                walk("SELECT * FROM \"" + VECTOR_TABLE + "\" WHERE pk IN ['m1','m2','m3','m4']", 0, "pk", "sk"));
    }

    @Test
    @Order(11)
    void readsNumberKeysInNumericOrderOnAHashOnlyTable() throws Exception {
        String statement = "SELECT * FROM \"" + NUMBER_TABLE + "\" WHERE id IN [10, 2, 7, -1]";
        assertEquals(List.of("[-1] + 0.5", "[2] + 0.5", "[10] 1.0"), walk(statement, 1, "id"));
        ddb("Query", """
            {"TableName": "%s", "KeyConditionExpression": "id = :i", "ExpressionAttributeValues": {":i": {"N": "2"}},
             "Limit": 1}
            """.formatted(NUMBER_TABLE))
                .statusCode(200)
                .body("LastEvaluatedKey", nullValue());
    }

    @Test
    @Order(12)
    void reversesIndexTiesUnderOrderBy() throws Exception {
        String statement = "SELECT * FROM \"" + GSI_TABLE + "\".\"gsi\" WHERE g IN ['g1','g2']";
        List<String> plain = pks(statement);
        List<String> ordered = pks(statement + " ORDER BY g");
        assertEquals(8, plain.size());
        List<String> reversed = new ArrayList<>();
        for (int from = 0; from < plain.size(); from += 4) {
            List<String> group = new ArrayList<>(plain.subList(from, from + 4));
            Collections.reverse(group);
            reversed.addAll(group);
        }
        assertEquals(reversed, ordered);
    }

    @Test
    @Order(13)
    void refusesATokenThatIsNotAToken() throws Exception {
        for (String statement : List.of("SELECT * FROM \"" + TABLE + "\" WHERE pk='a' AND sk='r1'",
                "SELECT * FROM \"" + NUMBER_TABLE + "\" WHERE id = 2")) {
            ddb("ExecuteStatement", MAPPER.createObjectNode()
                    .put("Statement", statement)
                    .put("NextToken", "not-a-token")
                    .toString())
                    .statusCode(400)
                    .body("message", equalTo("Invalid NextToken"));
        }
    }

    @ParameterizedTest(name = "{0} under Limit {1}")
    @Order(16)
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
        (pk='a' AND NOT size(sk) = 1) OR pk='z'                                                       | 0 | [z/r1,z/r2,z/r3] + 0.5                | sk
        pk='0' OR (pk='a' AND NOT size(sk) = 1) OR pk='z'                                             | 0 | [0/r1,0/r2,0/r3,z/r1,z/r2,z/r3] + 1.0 | sk
        (pk='a' AND NOT size(sk) = 1) OR pk='nope'                                                    | 0 | [] + 0.5                              | sk
        (pk='a' AND sk='r1' AND NOT size(sk) = 1) OR (pk='z' AND sk='r1') OR (pk='0' AND sk='r2')     | 1 | [0/r2] + 0.5;[z/r1] + 0.5             | sk
        (pk='0' AND NOT size(sk) = 1) OR (pk='a' AND NOT size(pk) = 9) OR pk='z'                      | 0 | [z/r1,z/r2,z/r3] + 0.5                | pk
        (pk='0' AND NOT size(sk) = 1) OR (pk='a' AND NOT size(pk) = 9) OR pk='z' ORDER BY pk DESC, sk | 0 | [z/r1,z/r2,z/r3] + 0.5                | sk
        """)
    void runsTheReadsAKeyFilterRefusesLast(String where, int limit, String pages, String key) throws Exception {
        List<String> expected = new ArrayList<>(List.of(pages.split(";")));
        expected.add("Filter Expression can only contain non-primary key attributes: Primary key attribute: " + key);
        assertEquals(expected, walk("SELECT * FROM \"" + TABLE + "\" WHERE " + where, limit, "pk", "sk"));
    }

    @ParameterizedTest(name = "{0} under Limit {1}")
    @Order(17)
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
        (sk='row-1' AND x = 1) OR sk='row-2'                                            | 0 | [p/row-2] + 0.5                          | x
        sk='row-2' OR (sk='row-1' AND x = 1) OR sk='row-3'                              | 1 | [p/row-2] + 0.5;[p/row-3] + 1.0;[] + 0.5 | x
        (sk='row-1' AND x = 1) OR (sk='row-2' AND y = 1) OR sk='row-3'                  | 0 | [p/row-3] + 0.5                          | y
        (sk='row-1' AND x = 1) OR (sk='row-2' AND y = 1) OR sk='row-3' ORDER BY sk DESC | 0 | [p/row-3] + 0.5                          | x
        sk='r1' AND ((pk='0' AND x = 1) OR pk='z')                                      | 0 | [z/r1] + 0.5                             | x
        """)
    void runsTheReadsAnIndexFilterRefusesLast(String where, int limit, String pages, String attribute)
            throws Exception {
        List<String> expected = new ArrayList<>(List.of(pages.split(";")));
        expected.add("One or more parameter values were invalid: Secondary index inverted does not project "
                + "one or more filter attributes: [" + attribute + "]");
        assertEquals(expected,
                walk("SELECT * FROM \"" + TABLE + "\".\"inverted\" WHERE " + where, limit, "pk", "sk"));
    }

    @Test
    @Order(18)
    void checksTheReadsAfterTheOrderByAndTheToken() throws Exception {
        String from = " FROM \"" + TABLE + "\".\"inverted\" WHERE ";
        assertEquals(List.of("One or more parameter values were invalid: Secondary index inverted does not project "
                + "one or more filter attributes: [y]"),
                walk("SELECT x" + from + "sk='row-1' OR (sk='row-2' AND y = 1)", 0));
        assertEquals(List.of("One or more parameter values were invalid: Global secondary index inverted "
                + "does not project [x]"),
                walk("SELECT x" + from + "sk='row-1' OR (sk='row-2' AND y = 1) ORDER BY sk DESC", 0));
        String statement = "SELECT *" + from + "sk='row-1' AND x = 1";
        ddb("ExecuteStatement", MAPPER.createObjectNode()
                .put("Statement", statement).put("NextToken", "garbage").toString())
                .statusCode(400)
                .body("message", equalTo("Invalid NextToken"));
        ddb("ExecuteStatement", MAPPER.createObjectNode()
                .put("Statement", statement + " ORDER BY x").put("NextToken", "garbage").toString())
                .statusCode(400)
                .body("message", equalTo("Attribute x in ORDER BY clause must be part of the primary key"));
    }

    @Test
    @Order(19)
    void scansWithoutCheckingTheFilterAgainstTheIndex() throws Exception {
        String statement = "SELECT * FROM \"" + TABLE + "\".\"inverted\" WHERE sk='r1' AND pk <> 'z' AND ";
        assertEquals(List.of(), pks(statement + "x = 1"));
        assertEquals(List.of("0", "B", "a", "lk"), pks(statement + "NOT x = 1"));
    }

    @Test
    @Order(20)
    void namesTheSameRefusedKeyOnTheTableAndOnTheInvertedIndex() throws Exception {
        String message = "Filter Expression can only contain non-primary key attributes: Primary key attribute: sk";
        assertEquals(List.of(message), walk("SELECT * FROM \"" + TABLE
                + "\" WHERE pk='a' AND NOT size(pk) = 9 AND NOT size(sk) = 9", 0));
        assertEquals(List.of(message), walk("SELECT * FROM \"" + TABLE
                + "\".\"inverted\" WHERE sk='r1' AND NOT size(pk) = 9 AND NOT size(sk) = 9", 0));
    }

    private List<String> pks(String statement) throws Exception {
        List<String> pks = new ArrayList<>();
        call("ExecuteStatement", MAPPER.createObjectNode().put("Statement", statement).toString())
                .path("Items").forEach(item -> pks.add(item.path("pk").path("S").asString()));
        return pks;
    }

    private List<String> walk(String statement, int limit) throws Exception {
        return walk(statement, limit, "sk");
    }

    private List<String> walk(String statement, int limit, String... attributes) throws Exception {
        List<String> pages = new ArrayList<>();
        String token = null;
        do {
            ObjectNode request = MAPPER.createObjectNode()
                    .put("Statement", statement)
                    .put("ReturnConsumedCapacity", "TOTAL");
            if (limit > 0) {
                request.put("Limit", limit);
            }
            if (token != null) {
                request.put("NextToken", token);
            }
            ValidatableResponse response = ddb("ExecuteStatement", request.toString());
            if (response.extract().statusCode() == 400) {
                pages.add(MAPPER.readTree(response.extract().body().asString()).path("message").asString());
                break;
            }
            JsonNode page = MAPPER.readTree(response.statusCode(200).extract().body().asString());
            List<String> keys = new ArrayList<>();
            page.path("Items").forEach(item -> keys.add(Stream.of(attributes)
                    .map(attribute -> item.path(attribute).has("S")
                            ? item.path(attribute).path("S").asString()
                            : item.path(attribute).path("N").asString())
                    .collect(Collectors.joining("/"))));
            token = page.hasNonNull("NextToken") ? page.get("NextToken").asString() : null;
            pages.add("[" + String.join(",", keys) + "]" + (token == null ? "" : " +") + " "
                    + page.path("ConsumedCapacity").path("CapacityUnits").asDouble());
        } while (token != null && pages.size() < 8);
        return pages;
    }

    private JsonNode read(String statement, boolean consistentRead) throws Exception {
        return call("ExecuteStatement", MAPPER.createObjectNode()
                .put("Statement", statement)
                .put("ConsistentRead", consistentRead)
                .put("ReturnConsumedCapacity", "INDEXES")
                .toString());
    }

    private void put(String item) throws Exception {
        put(TABLE, item);
    }

    private void put(String table, String item) throws Exception {
        call("PutItem", "{\"TableName\": \"" + table + "\", \"Item\": " + item + "}");
    }

    private void createSimpleTable(String table, String hash, String hashType, String range, String rangeType)
            throws Exception {
        String keySchema = "{\"AttributeName\": \"%s\", \"KeyType\": \"HASH\"}".formatted(hash)
                + (range == null ? "" : ", {\"AttributeName\": \"%s\", \"KeyType\": \"RANGE\"}".formatted(range));
        String definitions = "{\"AttributeName\": \"%s\", \"AttributeType\": \"%s\"}".formatted(hash, hashType)
                + (range == null ? "" : ", {\"AttributeName\": \"%s\", \"AttributeType\": \"%s\"}"
                        .formatted(range, rangeType));
        call("CreateTable", "{\"TableName\": \"%s\", \"KeySchema\": [%s], \"AttributeDefinitions\": [%s], "
                .formatted(table, keySchema, definitions) + "\"BillingMode\": \"PAY_PER_REQUEST\"}");
    }

    private JsonNode call(String action, String body) throws Exception {
        return MAPPER.readTree(ddb(action, body).statusCode(200).extract().body().asString());
    }

    @AfterAll
    static void cleanup() {
        for (String table : TABLES) {
            given()
                    .port(testPort)
                    .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
                    .contentType(CONTENT_TYPE)
                    .body("{\"TableName\": \"" + table + "\"}")
                .when()
                    .post("/")
                .then()
                    .statusCode(200);
        }
    }
}

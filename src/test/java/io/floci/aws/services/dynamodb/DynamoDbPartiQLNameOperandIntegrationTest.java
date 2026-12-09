package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DynamoDbPartiQLNameOperandIntegrationTest {

    private static final String TABLE = "PartiQLNameOperand";
    private static final String FROM = "\"" + TABLE + "\"";
    private static final String FILTER_KEY = "Filter Expression can only contain non-primary key attributes: "
            + "Primary key attribute: ";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createTable() {
        ddb("CreateTable", """
            {"TableName": "%s", "BillingMode": "PAY_PER_REQUEST",
             "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}],
             "AttributeDefinitions": [
                 {"AttributeName": "pk", "AttributeType": "S"}, {"AttributeName": "sk", "AttributeType": "S"},
                 {"AttributeName": "g", "AttributeType": "S"}, {"AttributeName": "gs", "AttributeType": "S"},
                 {"AttributeName": "n", "AttributeType": "N"}],
             "GlobalSecondaryIndexes": [{"IndexName": "gkeys",
                 "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}, {"AttributeName": "gs", "KeyType": "RANGE"}],
                 "Projection": {"ProjectionType": "INCLUDE", "NonKeyAttributes": ["a", "c"]}}],
             "LocalSecondaryIndexes": [{"IndexName": "lkeys",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "n", "KeyType": "RANGE"}],
                 "Projection": {"ProjectionType": "KEYS_ONLY"}}]}
            """.formatted(TABLE)).statusCode(200);
        put("""
            {"pk": {"S": "p"}, "sk": {"S": "r1"}, "a": {"S": "x"}, "b": {"S": "x"}, "c": {"S": "y"},
             "n": {"N": "1"}, "n2": {"N": "1"}, "m": {"N": "2"}, "g": {"S": "g"}, "gs": {"S": "1"},
             "samepk": {"S": "p"}, "samesk": {"S": "r1"}, "size": {"S": "x"}, "b c": {"S": "x"},
             "map": {"M": {"x": {"S": "x"}}}, "l": {"L": [{"S": "x"}, {"N": "1"}]},
             "t": {"BOOL": true}, "t2": {"BOOL": true}, "ten": {"S": "10"}, "l[0]": {"S": "y"}}
            """);
        put("""
            {"pk": {"S": "p"}, "sk": {"S": "r2"}, "a": {"S": "x"}, "b": {"S": "y"}, "c": {"S": "w"},
             "n": {"N": "3"}, "n2": {"N": "3.0"}, "m": {"N": "2"}, "g": {"S": "g"}, "gs": {"S": "2"},
             "samepk": {"S": "q"}, "samesk": {"S": "r1"}, "map": {"M": {"x": {"S": "y"}}}, "l": {"L": [{"S": "y"}]}}
            """);
        put("{\"pk\": {\"S\": \"p\"}, \"sk\": {\"S\": \"r3\"}, \"a\": {\"S\": \"x\"}}");
        put("""
            {"pk": {"S": "q"}, "sk": {"S": "r1"}, "b": {"S": "x"}, "samepk": {"S": "q"}, "samesk": {"S": "r1"},
             "g": {"S": "g"}, "gs": {"S": "3"}, "n": {"N": "5"}}
            """);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        a = b | p/r1
        a = "b" | p/r1
        "a" = "b" | p/r1
        a <> b | p/r2 p/r3 q/r1
        a < c | p/r1
        a <= b | p/r1 p/r2
        a > b | -
        c < a | p/r2
        n < m | p/r1
        a = nope | -
        a <> nope | p/r1 p/r2 p/r3 q/r1
        nope = a | -
        a = n | -
        a = map.x | p/r1
        map.x = a | p/r1
        map.x = l[0] | p/r1 p/r2
        a = "size" | p/r1
        a = "b c" | p/r1
        a = "*" | -
        n BETWEEN n2 AND m | p/r1
        n BETWEEN n2 AND 9 | p/r1 p/r2
        a IN [b] | p/r1
        a IN ['q', b] | p/r1
        a IN [nope] | -
        begins_with(a, b) | p/r1
        contains(l, a) | p/r1
        size(a) = n | p/r1
        NOT a = b | p/r2 p/r3 q/r1
        """)
    void comparesTwoAttributes(String where, String rows) {
        assertEquals(page(rows, "2"), answer(select(where), 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        t <= t2 | -
        t BETWEEN t2 AND t2 | -
        begins_with(ten, n) | -
        a >= b.S | -
        a BETWEEN b.S AND c | -
        begins_with(a, b.S) | -
        a = l.L[0] | -
        a = "l[0]" | -
        c = "l[0]" | p/r1
        contains("l[0]", l[0]) | -
        """)
    void matchesOnlyTheTypesAndPathsOfTheItem(String where, String rows) {
        assertEquals(page(rows, "2"), answer(select(where), 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        pk = "p" | - | 2
        pk = "p" AND sk = "r1" | - | 2
        pk = 'p' AND a = b | p/r1 | 0.5
        pk = samepk | p/r1 q/r1 | 2
        pk = samepk AND sk = 'r1' | p/r1 q/r1 | 2
        pk IN ['p', samepk] | p/r1 p/r2 p/r3 | 0.5
        pk = 'p' AND sk IN ['r9', samesk] | - | 0.5
        pk = 'p' AND sk IN ['r1', samesk] | p/r1 | 0.5
        pk = 'p' AND sk IN [samesk] | p/r1 | 2
        pk = 'p' AND sk IN ['r9', samesk] AND sk <> 'z' | p/r1 | 2
        pk = 'p' AND sk IN [samesk, 'r2', 'r3'] | p/r2 p/r3 | 1
        """)
    void readsTheTableByTheLiteralsOfAKeyCondition(String where, String rows, String units) {
        assertEquals(page(rows, units), answer(select(where), 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        pk = 'p' AND NOT sk = samesk | p/r2 p/r3
        pk = 'p' AND sk <> samesk | p/r2 p/r3
        pk = 'p' AND contains(sk, samesk) | p/r1
        pk = 'p' AND NOT sk IN [samesk] | p/r2 p/r3
        pk = 'p' AND pk < samesk | p/r1 p/r2
        """)
    void scansForATestNoKeyConditionHolds(String where, String rows) {
        assertEquals(page(rows, "2"), answer(select(where), 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        pk = 'p' AND sk = samesk | sk
        pk = 'p' AND sk > samesk | sk
        pk = 'p' AND sk BETWEEN samesk AND 'z' | sk
        pk = 'p' AND begins_with(sk, samesk) | sk
        pk = 'p' AND samesk = sk | sk
        pk = 'p' AND pk = samepk | pk
        pk = 'p' AND NOT samesk = sk | sk
        pk = 'p' AND (a = b OR samesk = sk) | sk
        pk = 'p' AND sk = "r1" | sk
        pk = 'p' AND sk = samesk AND pk = samepk | sk
        """)
    void refusesAKeyInTheFilterOfAKeyRead(String where, String key) {
        assertEquals(FILTER_KEY + key, answer(select(where), 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        pk = 'p' AND (a = b OR sk = samesk)
        pk = 'p' AND (sk = 'r1' OR samesk = sk)
        pk = 'p' AND (a = b OR pk = samesk)
        """)
    void splitsAnOrThatTestsAKey(String where) {
        assertEquals("Overlapping conditions with range keys are not supported in where clause",
                answer(select(where), 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        (pk = 'p' AND a = b) OR (pk = 'q' AND samesk = sk) | 1 | [p/r1] 0.5 ; [] 0.5 ; [] 0.5 ; [] 0.5 ; Filter Expression can only contain non-primary key attributes: Primary key attribute: sk
        (pk = 'p' AND a = b) OR (pk = 'q' AND samesk = sk) | 2 | [p/r1] 0.5 ; [] 0.5 ; Filter Expression can only contain non-primary key attributes: Primary key attribute: sk
        """)
    void refusesABranchAfterTheGoodOnes(String where, int limit, String pages) {
        assertEquals(pages, answer(select(where), limit));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        a = a | = | [a]
        a <> a | <> | [a]
        a < a | < | [a]
        a >= a | >= | [a]
        map.x = map.x | = | [map, x]
        l[0] = l[0] | = | [l, [0]]
        n BETWEEN n AND m | BETWEEN | [n]
        a IN [a] | IN | [a]
        """)
    void refusesAPathComparedWithItself(String where, String operator, String path) {
        assertEquals("The first operand must be distinct from the remaining operands for this operator or "
                + "function; operator: " + operator + ", first operand: " + path, answer(select(where), 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        n BETWEEN n AND true | Incorrect operand type for operator or function; operator or function: BETWEEN, operand type: BOOL
        a = a AND n < true | The first operand must be distinct from the remaining operands for this operator or function; operator: =, first operand: [a]
        n < true AND a = a | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
        """)
    void reportsTheFirstErrorInWrittenOrder(String where, String message) {
        assertEquals(message, answer(select(where), 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        a = "" | Path component cannot be an empty string
        "" = 'x' | Path component cannot be an empty string
        a IN ['x', ""] | Path component cannot be an empty string
        begins_with(a, "") | Path component cannot be an empty string
        a = map.* | Unpivot path component like a.*.b are not supported at
        map.* = 'x' | Unpivot path component like a.*.b are not supported at
        a = "#z" | An expression attribute name used in the document path is not defined; attribute name: #z
        ":z" = 'x' | An expression attribute name used in the document path is not defined; attribute name: :z
        a IN ['x', map.":z"] | An expression attribute name used in the document path is not defined; attribute name: :z
        a BETWEEN "#z" AND 'z' | An expression attribute name used in the document path is not defined; attribute name: #z
        n = 1e200 AND a = "" | Number overflow. Attempting to store a number with magnitude larger than supported range under root
        b = b AND a = "" | Path component cannot be an empty string
        b = b AND a = map.* | Unpivot path component like a.*.b are not supported at
        b = b AND a = "#z" | The first operand must be distinct from the remaining operands for this operator or function; operator: =, first operand: [b]
        a IN [a, "#z"] | An expression attribute name used in the document path is not defined; attribute name: #z
        a BETWEEN "#z" AND true | An expression attribute name used in the document path is not defined; attribute name: #z
        """)
    void refusesNamesThatAreNoAttribute(String where, String message) {
        String statement = select(where);
        int star = statement.indexOf('*', statement.indexOf("WHERE"));
        String expected = message.endsWith(" at") ? message + " 1:" + (star + 1) + ":1" : message;
        assertEquals(expected, answer(statement, 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        gkeys | a = b | [] 2
        gkeys | g = 'g' AND a = b | One or more parameter values were invalid: Secondary index gkeys does not project one or more filter attributes: [b]
        gkeys | g = 'g' AND b = samepk | One or more parameter values were invalid: Secondary index gkeys does not project one or more filter attributes: [b, samepk]
        gkeys | g = 'g' AND gs = a | Filter Expression can only contain non-primary key attributes: Primary key attribute: gs
        gkeys | g = 'g' AND a = gs | Filter Expression can only contain non-primary key attributes: Primary key attribute: gs
        gkeys | g = 'g' AND a <> nope | One or more parameter values were invalid: Secondary index gkeys does not project one or more filter attributes: [nope]
        lkeys | pk = 'p' AND a = b | One or more parameter values were invalid: Secondary index lkeys does not project one or more filter attributes: [a, b]
        lkeys | pk = 'p' AND a IN [c, b] | One or more parameter values were invalid: Secondary index lkeys does not project one or more filter attributes: [a, b, c]
        lkeys | pk = 'p' AND n = a | Filter Expression can only contain non-primary key attributes: Primary key attribute: n
        lkeys | pk = 'p' AND m > n | Filter Expression can only contain non-primary key attributes: Primary key attribute: n
        """)
    void seesOnlyTheIndexAttributes(String index, String where, String expected) {
        assertEquals(expected, answer("SELECT * FROM " + FROM + ".\"" + index + "\" WHERE " + where, 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        pk = 'p' AND sk = "r3" | UPDATE | Where clause does not contain a mandatory equality on all key attributes
        pk = 'p' AND sk = "r3" | DELETE | Where clause does not contain a mandatory equality on all key attributes
        pk = 'p' AND sk = "r3" | BATCH_UPDATE | ["ValidationError: Where clause does not contain a mandatory equality on all key attributes"]
        pk = 'p' AND sk = "r3" | TX_UPDATE | TransactionCanceled: Transaction cancelled, please refer cancellation reasons for specific reasons [ValidationError] ["ValidationError: The provided key element does not match the schema"]
        pk = 'p' AND sk = "r3" | BATCH_SELECT | ["ValidationError: Select statements within BatchExecuteStatement must specify the primary key in the where clause."]
        pk = 'p' AND sk = "r3" | TX_SELECT | Validation failed in TransactStatements[0]: Select statements within ExecuteTransaction must specify the primary key in the where clause.
        pk = samepk AND sk = samesk | UPDATE | Where clause does not contain a mandatory equality on all key attributes
        pk = 'p' AND sk = 'r3' AND sk = samesk | BATCH_UPDATE | ["ConditionalCheckFailed: The conditional request failed"]
        pk = 'p' AND sk = 'r3' AND sk = samesk | TX_EXISTS | TransactionCanceled: Transaction cancelled, please refer cancellation reasons for specific reasons [ConditionalCheckFailed, None] ["ConditionalCheckFailed: The conditional request failed","None: "]
        pk = 'p' AND sk IN ['r3', samesk] | UPDATE | Where clause does not contain a mandatory equality on all key attributes
        pk = 'p' AND sk IN ['r3', samesk] | BATCH_SELECT | ["p/r3"]
        pk = 'p' AND sk IN ['r3', samesk] | TX_SELECT | ["p/r3"]
        pk = 'p' AND sk = 'r3' AND a IN [b, 'x'] | UPDATE | [] 1
        pk = 'p' AND sk = 'r3' AND a IN [b, 'x'] | TX_UPDATE | []
        pk = 'p' AND sk = 'r3' AND a IN [b, 'x'] | BATCH_SELECT | ["ValidationError: Select statements within BatchExecuteStatement must specify the primary key in the where clause."]
        pk = 'p' AND sk = 'r3' AND a IN [b, 'x'] | TX_EXISTS | []
        pk IN ['p', samepk] AND sk = 'r3' | BATCH_SELECT | ["p/r3"]
        pk IN ['p', samepk] AND sk = 'r3' | TX_SELECT | ["p/r3"]
        """)
    void needsALiteralForTheKeyOfAWrite(String where, String verb, String expected) {
        String update = "UPDATE " + FROM + " SET z = 1 WHERE " + where;
        String exists = "EXISTS(" + select(where) + ") ;; UPDATE " + FROM + " SET z = 1 WHERE pk = 'q' AND sk = 'r1'";
        String actual = switch (verb) {
            case "UPDATE" -> answer(update, 0);
            case "DELETE" -> answer("DELETE FROM " + FROM + " WHERE " + where, 0);
            case "BATCH_UPDATE" -> batch(update);
            case "BATCH_SELECT" -> batch(select(where));
            case "TX_UPDATE" -> transaction(update);
            case "TX_SELECT" -> transaction(select(where));
            default -> transaction(exists);
        };
        assertEquals(expected, actual);
    }

    private static String select(String where) {
        return "SELECT * FROM " + FROM + " WHERE " + where;
    }

    private static String page(String rows, String units) {
        return "[" + rows.replace("-", "") + "] " + units;
    }

    private static String answer(String statement, int limit) {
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
            JsonNode body = MAPPER.readTree(response.extract().body().asString());
            if (response.extract().statusCode() != 200) {
                pages.add(error(body));
                break;
            }
            List<String> labels = new ArrayList<>();
            body.path("Items").forEach(item -> labels.add(label(item)));
            Collections.sort(labels);
            token = body.hasNonNull("NextToken") ? body.get("NextToken").asString() : null;
            pages.add("[" + String.join(" ", labels) + "] "
                    + body.path("ConsumedCapacity").path("CapacityUnits").decimalValue().stripTrailingZeros().toPlainString());
        } while (token != null);
        return String.join(" ; ", pages);
    }

    private static String batch(String statement) {
        return statements("BatchExecuteStatement", "Statements", statement);
    }

    private static String transaction(String statements) {
        return statements("ExecuteTransaction", "TransactStatements", statements);
    }

    private static String statements(String action, String member, String statements) {
        ArrayNode members = MAPPER.createArrayNode();
        for (String statement : statements.split(" ;; ")) {
            members.add(MAPPER.createObjectNode().put("Statement", statement));
        }
        ValidatableResponse response = ddb(action, "{\"" + member + "\":" + members + "}");
        JsonNode body = MAPPER.readTree(response.extract().body().asString());
        List<String> answers = new ArrayList<>();
        if (response.extract().statusCode() != 200) {
            body.path("CancellationReasons").forEach(reason -> answers.add(
                    reason.path("Code").asString() + ": " + reason.path("Message").asString("")));
            return error(body) + (answers.isEmpty() ? "" : " " + MAPPER.writeValueAsString(answers));
        }
        body.path("Responses").forEach(each -> answers.add(each.has("Error")
                ? each.path("Error").path("Code").asString() + ": " + each.path("Error").path("Message").asString()
                : each.has("Item") ? label(each.path("Item")) : "ok"));
        return MAPPER.writeValueAsString(answers);
    }

    private static String error(JsonNode body) {
        String type = body.path("__type").asString();
        String name = type.substring(type.indexOf('#') + 1).replace("Exception", "");
        return ("Validation".equals(name) ? "" : name + ": ") + body.path("message").asString();
    }

    private static String label(JsonNode item) {
        return item.path("pk").path("S").asString("-") + "/" + item.path("sk").path("S").asString("-");
    }

    private static void put(String item) {
        ddb("PutItem", "{\"TableName\": \"" + TABLE + "\", \"Item\": " + item + "}").statusCode(200);
    }

    @AfterAll
    static void cleanup() {
        ddb("DeleteTable", "{\"TableName\": \"" + TABLE + "\"}").statusCode(200);
    }
}

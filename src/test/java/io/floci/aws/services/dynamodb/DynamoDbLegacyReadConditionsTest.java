package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Answers of DynamoDB in us-east-1. */
class DynamoDbLegacyReadConditionsTest {

    private static final String REGION = "us-east-1";
    private static final String OPERATORS = "[IN, NULL, BETWEEN, LT, NOT_CONTAINS, EQ, GT, NOT_NULL, NE, LE, "
            + "BEGINS_WITH, GE, CONTAINS]";
    private static final Map<String, String> OPERANDS = Map.of(
            "A", "{\"S\":\"a\"}", "B", "{\"S\":\"b\"}", "1", "{\"N\":\"1\"}", "abc", "{\"N\":\"abc\"}",
            "BOOL", "{\"BOOL\":true}", "L", "{\"L\":[]}", "M", "{\"M\":{}}", "SS", "{\"SS\":[\"a\"]}");
    private static final Pattern CONDITION = Pattern.compile("<([^>]*)>");
    // A member DynamoDB does not know sends the request to its older validator.
    private static final String UNKNOWN = "{\"S\":\"x\",\"Foo\":\"y\"}";

    private DynamoDbService service;
    private ObjectMapper mapper;
    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void setUp() {
        service = new DynamoDbService(new InMemoryStorage<>());
        mapper = JacksonConfig.jsonMapper();
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            EQ M           | Requested resource not found | same
            LT M           | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type | same
            IN A 1         | One or more parameter values were invalid: AttributeValues inside AttributeValueList must be of same type | same
            IN A M         | One or more parameter values were invalid: AttributeValues inside AttributeValueList must be of same type | One or more parameter values were invalid: ComparisonOperator IN is not valid for M AttributeValue type
            IN M A         | One or more parameter values were invalid: ComparisonOperator IN is not valid for M AttributeValue type | same
            BETWEEN A 1    | One or more parameter values were invalid: AttributeValues inside AttributeValueList must be of same type | same
            BETWEEN B A    | One or more parameter values were invalid: The BETWEEN condition was provided a range where the lower bound is greater than the upper bound | The BETWEEN condition was provided a range where the lower bound is greater than the upper bound
            CONTAINS SS    | One or more parameter values were invalid: ComparisonOperator CONTAINS is not valid for SS AttributeValue type | same
            NOT_CONTAINS L | One or more parameter values were invalid: ComparisonOperator NOT_CONTAINS is not valid for L AttributeValue type | same
            BEGINS_WITH 1  | One or more parameter values were invalid: ComparisonOperator BEGINS_WITH is not valid for N AttributeValue type | same
            GT BOOL        | One or more parameter values were invalid: ComparisonOperator GT is not valid for BOOL AttributeValue type | same
            EQ A B         | One or more parameter values were invalid: Invalid number of argument(s) for the EQ ComparisonOperator | same
            EQ             | One or more parameter values were invalid: Invalid number of argument(s) for the EQ ComparisonOperator | same
            BETWEEN A      | One or more parameter values were invalid: Invalid number of argument(s) for the BETWEEN ComparisonOperator | same
            IN             | One or more parameter values were invalid: Invalid number of argument(s) for the IN ComparisonOperator | same
            NULL A         | One or more parameter values were invalid: Invalid number of argument(s) for the NULL ComparisonOperator | same
            X A            | Value 'X' at 'MEMBER.member.comparisonOperator' failed to satisfy constraint: Member must satisfy enum value set: OPERATORS | 1 validation error detected: Value 'X' at 'MEMBER.member.comparisonOperator' failed to satisfy constraint: Member must satisfy enum value set: OPERATORS
            """)
    void aConditionIsCheckedBeforeTheTable(String condition, String message, String olderMessage) {
        String key = "\"KeyConditions\":{\"pk\":<%s>}";
        assertAnswer("Query", key.formatted(condition), "keyConditions.pk", message, olderMessage);
        assertAnswer("Query", key.formatted("EQ A") + ",\"QueryFilter\":{\"a\":<" + condition + ">}", "queryFilter.a",
                message, olderMessage);
        assertAnswer("Scan", "\"ScanFilter\":{\"a\":<" + condition + ">}", "scanFilter.a", message, olderMessage);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            Query | "KeyConditions":{"pk":null} | The filter condition for an attribute cannot be null: pk
            Query | "KeyConditions":{"pk":<A>} | 1 validation error detected: Value null at 'keyConditions.pk.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Query | "KeyConditions":{"pk":<A>,"z":<X A>} | 2 validation errors detected: Value 'X' at 'keyConditions.z.member.comparisonOperator' failed to satisfy constraint: Member must satisfy enum value set: OPERATORS; Value null at 'keyConditions.pk.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Query | "KeyConditions":{"pk":<A>},"Limit":0 | 2 validation errors detected: Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1; Value null at 'keyConditions.pk.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Query | "KeyConditions":{"pk":null},"Limit":0 | 1 validation error detected: Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            Query | "KeyConditions":{"pk":null,"z":<LT M>} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":<A>},"Limit":0 | 2 validation errors detected: Value null at 'queryFilter.a.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":<A>},"ReturnConsumedCapacity":"X" | 2 validation errors detected: Value 'X' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value null at 'queryFilter.a.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":<A>},"ConditionalOperator":"X" | 2 validation errors detected: Value null at 'queryFilter.a.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value 'X' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]
            Query | "KeyConditions":{"pk":<A>},"QueryFilter":{"a":<A>} | 2 validation errors detected: Value null at 'queryFilter.a.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'keyConditions.pk.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"k0":<A>,"k1":<A>,"k2":<A>,"k3":<A>,"k4":<A>,"k5":<A>,"k6":<A>,"k7":<A>,"k8":<A>,"k9":<A>,"k10":<A>,"k11":<A>} | 10 validation errors detected: Value null at 'queryFilter.k0.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'queryFilter.k1.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'queryFilter.k2.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'queryFilter.k3.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'queryFilter.k4.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'queryFilter.k5.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'queryFilter.k11.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'queryFilter.k6.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'queryFilter.k10.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'queryFilter.k7.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Scan  | "ScanFilter":{"a":<A>,"z":<A>} | 2 validation errors detected: Value null at 'scanFilter.a.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value null at 'scanFilter.z.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Scan  | "ScanFilter":{"a":<A>},"ConditionalOperator":"X" | 2 validation errors detected: Value 'X' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]; Value null at 'scanFilter.a.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Scan  | "ScanFilter":{"a":<A>},"Segment":-1,"TotalSegments":2 | 2 validation errors detected: Value null at 'scanFilter.a.member.comparisonOperator' failed to satisfy constraint: Member must not be null; Value '-1' at 'segment' failed to satisfy constraint: Member must have value greater than or equal to 0
            Scan  | "ScanFilter":{"a":<A>},"Segment":0,"TotalSegments":0 | 2 validation errors detected: Value '0' at 'totalSegments' failed to satisfy constraint: Member must have value greater than or equal to 1; Value null at 'scanFilter.a.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":<X A>},"ExclusiveStartKey":{"pk":UNKNOWN},"Limit":0 | 2 validation errors detected: Value 'X' at 'queryFilter.a.member.comparisonOperator' failed to satisfy constraint: Member must satisfy enum value set: OPERATORS; Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":<EQ A>,"z":<EQ A>},"ExclusiveStartKey":{"pk":UNKNOWN},"ConditionalOperator":"X" | 1 validation error detected: Value 'X' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]
            Query | "KeyConditions":{"pk":<A>},"ConditionalOperator":"X" | 2 validation errors detected: Value 'X' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]; Value null at 'keyConditions.pk.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Query | "KeyConditions":{"pk":<A>},"KeyConditionExpression":"pk = :p","ExpressionAttributeValues":{":p":{"S":"a"}} | 1 validation error detected: Value null at 'keyConditions.pk.member.comparisonOperator' failed to satisfy constraint: Member must not be null
            Query | "KeyConditions":{"pk":<LT M>},"ExpressionAttributeNames":{"#a":"b"} | ExpressionAttributeNames can only be specified when using expressions
            Query | "KeyConditions":{"pk":<LT M>},"ConditionalOperator":"AND" | ConditionalOperator cannot be used without Filter or Expected
            Query | "KeyConditions":{"pk":<LT M>},"Select":"SPECIFIC_ATTRIBUTES" | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<LT M>},"Select":"X" | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<LT M>},"ExclusiveStartKey":{"pk":{"N":"abc"}} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":<LT M>},"Select":"SPECIFIC_ATTRIBUTES" | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":<LT M>},"ExclusiveStartKey":{"pk":{"N":"abc"}} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Scan  | "ScanFilter":{"a":<LT M>},"Select":"X" | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Scan  | "ScanFilter":{"a":<LT M>},"ExclusiveStartKey":{"pk":{"N":"abc"}} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Scan  | "ScanFilter":{"a":<LT M>},"Segment":1 | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<EQ A B>},"QueryFilter":{"a":<LT M>} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "QueryFilter":{"a":<LT M>} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<LT M>},"FilterExpression":"a b" | Invalid FilterExpression: Syntax error; token: "b", near: "a b"
            Query | "KeyConditions":{"pk":<LT M>},"ProjectionExpression":"a b" | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<NE A>} | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation
            Query | "KeyConditions":{"pk":<NOT_NULL>} | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation
            Query | "KeyConditions":{"pk":<NE A>},"ProjectionExpression":"a b" | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation
            Query | "KeyConditions":{"pk":<NE A>},"FilterExpression":"a b" | Invalid FilterExpression: Syntax error; token: "b", near: "a b"
            Query | "KeyConditions":{"pk":<NE A>},"Select":"SPECIFIC_ATTRIBUTES" | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation
            Query | "KeyConditions":{"pk":<NE A>,"z":<LT M>} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<NE A>,"z":<EQ A B>} | One or more parameter values were invalid: Invalid number of argument(s) for the EQ ComparisonOperator
            Query | "KeyConditions":{} | Conditions must be at least length 1
            Query | "KeyConditions":{},"Select":"X" | Conditions must be at least length 1
            Query | "KeyConditions":{},"ExclusiveStartKey":{"pk":{"N":"abc"}} | Conditions must be at least length 1
            Query | "KeyConditions":{},"ProjectionExpression":"a b" | Invalid ProjectionExpression: Syntax error; token: "b", near: "a b"
            Query | "KeyConditions":{},"FilterExpression":"a b" | Invalid FilterExpression: Syntax error; token: "b", near: "a b"
            Query | "KeyConditions":{},"QueryFilter":{"a":<LT M>} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":<LT M>},"ExclusiveStartKey":{"pk":{"N":"abc"},"b":UNKNOWN} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<LT M>},"ExclusiveStartKey":{"pk":{"N":"abc"},"b":UNKNOWN} | The parameter cannot be converted to a numeric value: abc
            Query | "KeyConditions":{"pk":<LT M>},"ExclusiveStartKey":{"pk":UNKNOWN},"ProjectionExpression":"a b" | Invalid ProjectionExpression: Syntax error; token: "b", near: "a b"
            Query | "KeyConditions":{"pk":<LT M>},"ExclusiveStartKey":{"pk":UNKNOWN},"ProjectionExpression":"#a","ExpressionAttributeNames":{"a":"b"} | ExpressionAttributeNames contains invalid key: Syntax error; key: "a"
            Query | "KeyConditions":{"pk":<LT M>},"ExclusiveStartKey":{"pk":UNKNOWN},"ProjectionExpression":"a","ExpressionAttributeNames":{"#a":"b"} | Value provided in ExpressionAttributeNames unused in expressions: keys: {#a}
            Query | "KeyConditions":{"pk":<LT M>},"ExclusiveStartKey":{"pk":UNKNOWN},"Select":"SPECIFIC_ATTRIBUTES" | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{},"ExclusiveStartKey":{"pk":{"N":"abc"},"b":UNKNOWN} | The parameter cannot be converted to a numeric value: abc
            Query | "KeyConditions":{},"ExclusiveStartKey":{"pk":UNKNOWN},"ProjectionExpression":"a b" | Invalid ProjectionExpression: Syntax error; token: "b", near: "a b"
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":<LT M>},"ExclusiveStartKey":{"pk":UNKNOWN},"ConditionalOperator":"AND" | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Scan  | "ScanFilter":{"a":<EQ abc>},"ExclusiveStartKey":{"pk":UNKNOWN},"ConditionalOperator":"AND" | The parameter cannot be converted to a numeric value: abc
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":null,"z":<EQ abc>},"ExclusiveStartKey":{"pk":UNKNOWN} | The filter condition for an attribute cannot be null: a
            Scan  | "ScanFilter":{"a":<LT M>},"ExclusiveStartKey":{"pk":UNKNOWN},"ExpressionAttributeNames":{"#a":"b"} | ExpressionAttributeNames can only be specified when using expressions
            Query | "QueryFilter":{"a":<LT M>},"ExclusiveStartKey":{"pk":UNKNOWN} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Query | "KeyConditions":{"pk":<EQ A B>},"QueryFilter":{"a":<LT M>},"ExclusiveStartKey":{"pk":UNKNOWN} | One or more parameter values were invalid: ComparisonOperator LT is not valid for M AttributeValue type
            Scan  | "ScanFilter":{} | Requested resource not found
            Scan  | "ScanFilter":{"a":{"ComparisonOperator":"EQ"}} | One or more parameter values were invalid: Invalid number of argument(s) for the EQ ComparisonOperator
            Query | "KeyConditions":{"pk":<EQ A>},"QueryFilter":{"a":{"ComparisonOperator":"IN"}} | One or more parameter values were invalid: Invalid number of argument(s) for the IN ComparisonOperator
            Query | "KeyConditions":{"pk":{"ComparisonOperator":"BETWEEN"}} | One or more parameter values were invalid: Invalid number of argument(s) for the BETWEEN ComparisonOperator
            """)
    void conditionsAreCheckedInTheOrderOfDynamoDb(String action, String members, String message) {
        assertEquals(message.replace("OPERATORS", OPERATORS), refusal(action, "Missing", members));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            pk NE A                    | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation | Attempted conditional constraint is not an indexable operation
            pk LT A                    | Query key condition not supported | same
            pk IN A                    | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation | Attempted conditional constraint is not an indexable operation
            pk BEGINS_WITH A           | Query key condition not supported | same
            pk EQ 1                    | One or more parameter values were invalid: Condition parameter type does not match schema type | same
            pk NE 1                    | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation | Attempted conditional constraint is not an indexable operation
            pk EQ A B                  | One or more parameter values were invalid: Invalid number of argument(s) for the EQ ComparisonOperator | same
            pk EQ A, sk NE A           | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation | Attempted conditional constraint is not an indexable operation
            pk EQ A, sk NULL           | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation | Attempted conditional constraint is not an indexable operation
            pk EQ A, sk EQ 1           | One or more parameter values were invalid: Condition parameter type does not match schema type | same
            pk EQ A, sk BETWEEN B A    | One or more parameter values were invalid: The BETWEEN condition was provided a range where the lower bound is greater than the upper bound | The BETWEEN condition was provided a range where the lower bound is greater than the upper bound
            pk NE A, sk EQ 1           | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation | Attempted conditional constraint is not an indexable operation
            pk EQ A, z EQ A            | Query condition missed key schema element: sk | same
            pk EQ A, z NE A            | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation | Query condition missed key schema element: sk
            pk EQ A, z EQ 1            | Query condition missed key schema element: sk | same
            sk EQ A                    | Query condition missed key schema element: pk | same
            z NE A                     | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation | Query condition missed key schema element: pk
            pk EQ A, sk EQ A, z NE A   | One or more parameter values were invalid: Attempted conditional constraint is not an indexable operation | The number of query conditions (3) exceeds the number of key attributes defined in the schema (2)
            ``                         | Conditions must be at least length 1 | same
            """)
    void keyConditionsAreCheckedAgainstTheKeysOfTheTable(String conditions, String message, String olderMessage) {
        createTable();
        String members = "\"KeyConditions\":{" + Arrays.stream(conditions.split(", ")).filter(text -> !text.isEmpty())
                .map(text -> "\"" + text.substring(0, text.indexOf(' ')) + "\":<"
                        + text.substring(text.indexOf(' ') + 1) + ">")
                .collect(Collectors.joining(",")) + "}";

        assertEquals(message, refusal("Query", "Keys", members));
        assertEquals("same".equals(olderMessage) ? message : olderMessage, refusal("Query", "Keys",
                members + ",\"ExclusiveStartKey\":{\"pk\":" + UNKNOWN + ",\"sk\":{\"S\":\"x\"}}"));
    }

    private void createTable() {
        service.createTable("Keys", List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S")), 5L, 5L, REGION);
    }

    private void assertAnswer(String action, String members, String path, String message, String olderMessage) {
        assertEquals(message.replace("MEMBER", path).replace("OPERATORS", OPERATORS),
                refusal(action, "Missing", members));
        assertEquals(("same".equals(olderMessage) ? message : olderMessage).replace("MEMBER", path)
                        .replace("OPERATORS", OPERATORS),
                refusal(action, "Missing", members + ",\"ExclusiveStartKey\":{\"pk\":" + UNKNOWN + "}"));
    }

    private String refusal(String action, String table, String members) {
        return assertThrows(AwsException.class, () -> handler.handle(action, request(table, members), REGION))
                .getMessage();
    }

    private JsonNode request(String table, String members) {
        String spelled = CONDITION.matcher(members)
                .replaceAll(match -> Matcher.quoteReplacement(condition(match.group(1))));
        return mapper.readTree("{\"TableName\":\"" + table + "\"," + spelled.replace("UNKNOWN", UNKNOWN) + "}");
    }

    private static String condition(String text) {
        String[] words = text.split(" ");
        boolean named = !OPERANDS.containsKey(words[0]);
        String operands = Arrays.stream(words).skip(named ? 1 : 0).map(OPERANDS::get).collect(Collectors.joining(","));
        return "{" + (named ? "\"ComparisonOperator\":\"" + words[0] + "\"," : "")
                + "\"AttributeValueList\":[" + operands + "]}";
    }
}

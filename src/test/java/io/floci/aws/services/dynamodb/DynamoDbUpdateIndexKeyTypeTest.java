package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DynamoDbUpdateIndexKeyTypeTest {

    private static final String REGION = "us-east-1";
    private static final String MISMATCH = "One or more parameter values were invalid: Type mismatch for Index Key ";
    private static final String UNSUPPORTED =
            "The update expression attempted to update the secondary index key to unsupported type";
    private static final String EMPTY_UPDATE = "One or more parameter values are not valid. The update expression "
            + "attempted to update a secondary index key to a value that is not supported. "
            + "The AttributeValue for a key attribute cannot contain an empty string value.";
    private static final String SUM = "{N,HD,DOUBLE,FLOAT}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbService service;
    private NativeDynamoDbJsonHandler handler;
    private ManualWindowTimer timer;

    @BeforeEach
    void setUp() {
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>());
        service = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams, null,
                new DynamoDbService.TableStateWindows(0, 0, 0, 0, 2_000, timer = new ManualWindowTimer()));
        handler = new NativeDynamoDbJsonHandler(service, streams, null, mapper);
        call("CreateTable", """
                {"TableName": "Tbl",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"},
                   {"AttributeName": "sk", "AttributeType": "S"}, {"AttributeName": "gk", "AttributeType": "S"},
                   {"AttributeName": "lk", "AttributeType": "S"}],
                 "GlobalSecondaryIndexes": [{"IndexName": "by-g",
                   "KeySchema": [{"AttributeName": "gk", "KeyType": "HASH"}],
                   "Projection": {"ProjectionType": "ALL"},
                   "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}],
                 "LocalSecondaryIndexes": [{"IndexName": "by-l",
                   "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "lk", "KeyType": "RANGE"}],
                   "Projection": {"ProjectionType": "ALL"}}],
                 "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}
                """);
        call("PutItem", """
                {"TableName": "Tbl", "Item": {"pk": {"S": "a"}, "sk": {"S": "s"}, "gk": {"S": "g"},
                  "lk": {"S": "l"}, "num": {"N": "1"}}}
                """);
    }

    private JsonNode call(String action, String request) {
        try {
            Response response = handler.handle(action, mapper.readTree(request), REGION);
            return mapper.convertValue(response.getEntity(), JsonNode.class);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private AwsException refused(String action, String request) {
        return assertThrows(AwsException.class, () -> call(action, request));
    }

    private static String update(String table, String expression, String condition) {
        String key = "Left".equals(table) ? "{\"pk\": {\"S\": \"a\"}}" : "{\"pk\": {\"S\": \"a\"}, \"sk\": {\"S\": \"s\"}}";
        String[][] candidates = {{":n", "{\"N\": \"7\"}"}, {":s", "{\"S\": \"x\"}"}, {":e", "{\"S\": \"\"}"},
                {":l", "{\"L\": []}"}};
        List<String> values = new ArrayList<>();
        for (String[] candidate : candidates) {
            if (expression.contains(candidate[0])) {
                values.add("\"" + candidate[0] + "\": " + candidate[1]);
            }
        }
        return """
                {"TableName": "%s", "Key": %s, "UpdateExpression": "%s"%s%s}
                """.formatted(table, key, expression,
                condition == null ? "" : ", \"ConditionExpression\": \"" + condition + "\"",
                values.isEmpty() ? "" : ", \"ExpressionAttributeValues\": {" + String.join(", ", values) + "}");
    }

    private void assertUpdateRefused(String expression, String condition, String message) {
        AwsException e = refused("UpdateItem", update("Tbl", expression, condition));
        assertThat(e.getErrorCode(), is("ValidationException"));
        assertThat(e.getMessage(), is(message));
    }

    @Test
    void pathOperandIsOnlyKnownFromTheItem() {
        assertUpdateRefused("SET gk = num", null, UNSUPPORTED);
    }

    @Test
    void valueOperandIsKnownFromTheRequest() {
        assertUpdateRefused("SET gk = :n", null, MISMATCH + "gk Expected: S Actual: N IndexName: by-g");
        assertUpdateRefused("SET gk = (:n)", null, MISMATCH + "gk Expected: S Actual: N IndexName: by-g");
    }

    @Test
    void requestKnownTypeBeatsAFailingCondition() {
        assertUpdateRefused("SET gk = :n", "attribute_not_exists(pk)",
                MISMATCH + "gk Expected: S Actual: N IndexName: by-g");
    }

    @Test
    void itemKnownTypeLosesToAFailingCondition() {
        AwsException e = refused("UpdateItem", update("Tbl", "SET gk = num", "attribute_not_exists(pk)"));
        assertThat(e.getErrorCode(), is("ConditionalCheckFailedException"));
    }

    @Test
    void arithmeticReportsTheNumberFamily() {
        assertUpdateRefused("SET gk = :n + :n", null, MISMATCH + "gk Expected: S Actual: " + SUM + " IndexName: by-g");
        assertUpdateRefused("SET gk = num + :n", null, MISMATCH + "gk Expected: S Actual: " + SUM + " IndexName: by-g");
        assertUpdateRefused("SET gk = :n - num", null, MISMATCH + "gk Expected: S Actual: " + SUM + " IndexName: by-g");
    }

    @Test
    void listAppendReportsAList() {
        assertUpdateRefused("SET gk = list_append(:l, :l)", null, MISMATCH + "gk Expected: S Actual: L IndexName: by-g");
    }

    @Test
    void addTakesTheTypeOfItsValue() {
        call("PutItem", "{\"TableName\": \"Tbl\", \"Item\": {\"pk\": {\"S\": \"b\"}, \"sk\": {\"S\": \"s\"}}}");
        AwsException e = refused("UpdateItem", """
                {"TableName": "Tbl", "Key": {"pk": {"S": "b"}, "sk": {"S": "s"}}, "UpdateExpression": "ADD gk :n",
                 "ExpressionAttributeValues": {":n": {"N": "7"}}}
                """);
        assertThat(e.getMessage(), is(MISMATCH + "gk Expected: S Actual: N IndexName: by-g"));
    }

    @Test
    void ifNotExistsIsOnlyKnownFromTheItem() {
        assertUpdateRefused("SET gk = if_not_exists(nothere, :n)", null, UNSUPPORTED);
    }

    @Test
    void emptyValueIsRefusedBeforeAFailingCondition() {
        assertUpdateRefused("SET gk = :e", "attribute_not_exists(pk)", EMPTY_UPDATE);
    }

    @Test
    void localIndexKeyFollowsTheSameRules() {
        AwsException unsupported = refused("UpdateItem", update("Tbl", "SET lk = num", null));
        assertThat(unsupported.getMessage(), is(UNSUPPORTED));
        AwsException mismatch = refused("UpdateItem", update("Tbl", "SET lk = :n", null));
        assertThat(mismatch.getMessage(), is(MISMATCH + "lk Expected: S Actual: N IndexName: by-l"));
    }

    @Test
    void attributeUpdatesKeepTheTypeMismatchAnswer() {
        AwsException e = refused("UpdateItem", """
                {"TableName": "Tbl", "Key": {"pk": {"S": "a"}, "sk": {"S": "s"}},
                 "AttributeUpdates": {"gk": {"Action": "PUT", "Value": {"N": "7"}}}}
                """);
        assertThat(e.getMessage(), is(MISMATCH + "gk Expected: S Actual: N IndexName: by-g"));
    }

    private static String transact(String expression, String condition) {
        return """
                {"TransactItems": [{"Update": {"TableName": "Tbl",
                  "Key": {"pk": {"S": "a"}, "sk": {"S": "s"}}, "UpdateExpression": "%s"%s%s}}]}
                """.formatted(expression, condition == null ? ""
                : ", \"ConditionExpression\": \"" + condition + "\"",
                expression.contains(":n") ? ", \"ExpressionAttributeValues\": {\":n\": {\"N\": \"7\"}}" : "");
    }

    private void assertTransactReason(String expression, String condition, String message) {
        assertFirstReason(call("TransactWriteItems", transact(expression, condition)), message);
    }

    @Test
    void transactWriteItemsAnswersBothKindsAsValidationErrors() {
        assertTransactReason("SET gk = :n", "attribute_not_exists(pk)",
                MISMATCH + "gk Expected: S Actual: N IndexName: by-g");
        assertTransactReason("SET gk = num", null, UNSUPPORTED);
    }

    private void assertStatementRefused(String statement, String message) {
        assertFirstReason(call("ExecuteTransaction",
                "{\"TransactStatements\": [{\"Statement\": \"" + statement + "\"}]}"), message);
    }

    private static void assertFirstReason(JsonNode body, String message) {
        assertThat(body.path("__type").asText(), is("TransactionCanceledException"));
        assertThat(body.path("CancellationReasons").get(0).path("Code").asText(), is("ValidationError"));
        assertThat(body.path("CancellationReasons").get(0).path("Message").asText(), is(message));
    }

    @Test
    void executeTransactionAnswersBothKinds() {
        assertStatementRefused("UPDATE \\\"Tbl\\\" SET gk = 7 WHERE pk = 'a' AND sk = 's'",
                MISMATCH + "gk Expected: S Actual: N IndexName: by-g");
        assertStatementRefused("UPDATE \\\"Tbl\\\" SET gk = num WHERE pk = 'a' AND sk = 's'", UNSUPPORTED);
    }

    @Test
    void executeTransactionRefusesARequestValueBeforeAFailingCondition() {
        assertStatementRefused("UPDATE \\\"Tbl\\\" SET gk = 7 WHERE pk = 'a' AND sk = 's' AND num = 0",
                MISMATCH + "gk Expected: S Actual: N IndexName: by-g");
        JsonNode body = call("ExecuteTransaction", "{\"TransactStatements\": [{\"Statement\": "
                + "\"UPDATE \\\"Tbl\\\" SET gk = num WHERE pk = 'a' AND sk = 's' AND num = 0\"}]}");
        assertThat(body.path("CancellationReasons").get(0).path("Code").asText(), is("ConditionalCheckFailed"));
    }

    @Test
    void transactionsRefuseAnEmptyRequestValueBeforeAFailingCondition() {
        AwsException write = refused("TransactWriteItems", """
                {"TransactItems": [{"Update": {"TableName": "Tbl", "Key": {"pk": {"S": "a"}, "sk": {"S": "s"}},
                  "UpdateExpression": "SET gk = :e", "ConditionExpression": "attribute_not_exists(pk)",
                  "ExpressionAttributeValues": {":e": {"S": ""}}}}]}
                """);
        assertThat(write.getMessage(), is(EMPTY_UPDATE));
        AwsException statement = refused("ExecuteTransaction", "{\"TransactStatements\": [{\"Statement\": "
                + "\"UPDATE \\\"Tbl\\\" SET gk = '' WHERE pk = 'a' AND sk = 's' AND num = 0\"}]}");
        assertThat(statement.getMessage(), is(EMPTY_UPDATE));
    }

    @Test
    void aTableKeyThatIsAlsoAnIndexKeyIsRefusedAsPartOfTheKey() {
        assertUpdateRefused("SET pk = :n", null,
                "One or more parameter values were invalid: Cannot update attribute pk. This attribute is part of the key");
    }

    @Test
    void executeStatementAnswersBothKinds() {
        AwsException mismatch = refused("ExecuteStatement",
                "{\"Statement\": \"UPDATE \\\"Tbl\\\" SET gk = 7 WHERE pk = 'a' AND sk = 's'\"}");
        assertThat(mismatch.getMessage(), is(MISMATCH + "gk Expected: S Actual: N IndexName: by-g"));
        AwsException unsupported = refused("ExecuteStatement",
                "{\"Statement\": \"UPDATE \\\"Tbl\\\" SET gk = num WHERE pk = 'a' AND sk = 's'\"}");
        assertThat(unsupported.getMessage(), is(UNSUPPORTED));
    }

    @Test
    void batchExecuteStatementAnswersPerStatement() {
        JsonNode responses = call("BatchExecuteStatement", """
                {"Statements": [
                 {"Statement": "UPDATE \\"Tbl\\" SET gk = 7 WHERE pk = 'a' AND sk = 's'"},
                 {"Statement": "UPDATE \\"Tbl\\" SET gk = num WHERE pk = 'a' AND sk = 's'"}]}
                """).path("Responses");
        assertThat(responses.get(0).path("Error").path("Code").asText(), is("ValidationError"));
        assertThat(responses.get(0).path("Error").path("Message").asText(),
                is(MISMATCH + "gk Expected: S Actual: N IndexName: by-g"));
        assertThat(responses.get(1).path("Error").path("Code").asText(), is("ValidationError"));
        assertThat(responses.get(1).path("Error").path("Message").asText(), is(UNSUPPORTED));
    }

    private void leftOutItem() {
        call("CreateTable", """
                {"TableName": "Left",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                 "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}
                """);
        call("PutItem", """
                {"TableName": "Left", "Item": {"pk": {"S": "a"}, "gk": {"N": "5"}, "kept": {"S": "k"}}}
                """);
        call("PutItem", """
                {"TableName": "Left", "Item": {"pk": {"S": "b"}, "gk": {"N": "5"}}}
                """);
        call("UpdateTable", """
                {"TableName": "Left",
                 "AttributeDefinitions": [{"AttributeName": "gk", "AttributeType": "S"}],
                 "GlobalSecondaryIndexUpdates": [{"Create": {"IndexName": "by-g",
                   "KeySchema": [{"AttributeName": "gk", "KeyType": "HASH"}],
                   "Projection": {"ProjectionType": "ALL"},
                   "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}}]}
                """);
    }

    private void finishIndexBuild() {
        timer.endWindows();
        assertThat(call("DescribeTable", "{\"TableName\": \"Left\"}").path("Table")
                .path("GlobalSecondaryIndexes").get(0).path("IndexStatus").asText(), is("ACTIVE"));
    }

    private void assertLeftOutItemRefused() {
        for (String expression : new String[] {"SET kept = :s", "REMOVE kept", "SET gk = if_not_exists(gk, :s)"}) {
            AwsException e = refused("UpdateItem", update("Left", expression, null));
            assertThat(expression, e.getMessage(), is(UNSUPPORTED));
        }
        AwsException e = refused("UpdateItem", update("Left", "SET gk = :n", null));
        assertThat(e.getMessage(), is(MISMATCH + "gk Expected: S Actual: N IndexName: by-g"));
    }

    @Test
    void leftOutItemRefusesUpdatesThatKeepItsKey() {
        leftOutItem();
        assertLeftOutItemRefused();
        finishIndexBuild();
        assertLeftOutItemRefused();
    }

    @Test
    void leftOutItemAcceptsUpdatesThatFixItsKey() {
        leftOutItem();
        finishIndexBuild();
        call("UpdateItem", update("Left", "SET gk = :s", null));
        call("UpdateItem", """
                {"TableName": "Left", "Key": {"pk": {"S": "b"}}, "UpdateExpression": "REMOVE gk"}
                """);
    }
}

package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.createTable;
import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.escaped;
import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.executeStatement;
import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.getItem;
import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.insert;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class DynamoDbPartiQLTupleIntegrationTest {

    private static final String KEY_TYPE = "Tuple keys must be of type String. Actual type: ";
    private static final String UDT = "Unsupported data type: ";
    private static final String BAG = "Unsupported data type in Bag. DynamoDB only supports either numbers or "
            + "strings in bags";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void refusesAWordAsAKeyAndStoresNothing() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'word', foo: 1");

        executeStatement(statement)
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(KEY_TYPE + "Id under root at " + position(statement, "foo", 3)));
        getItem(table, "word").body("Item", nullValue());
    }

    @Test
    void refusesTheKeyAttributeWrittenAsAWord() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = "INSERT INTO \"" + table + "\" VALUE {pk: 'p', 'sk': 'first'}";

        executeStatement(statement)
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(KEY_TYPE + "Id under root at " + position(statement, "pk", 2)));
        getItem(table, "first").body("Item", nullValue());
    }

    @Test
    void countsTheQuotesOfADoubleQuotedKey() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'quoted', \"value\": 1");

        executeStatement(statement)
            .statusCode(400)
            .body("message", equalTo(KEY_TYPE + "Id under root at " + position(statement, "\"value\"", 7)));
        getItem(table, "quoted").body("Item", nullValue());
    }

    @Test
    void refusesAWordAsAKeyOfANestedMap() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'nested', 'm': {foo: 1}");

        executeStatement(statement)
            .statusCode(400)
            .body("message", equalTo(KEY_TYPE + "Id under root at " + position(statement, "foo", 3)));
        getItem(table, "nested").body("Item", nullValue());
    }

    @Test
    void refusesARepeatedKeyAndStoresNothing() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'twice', 'a': 1, 'a': 2");

        executeStatement(statement)
            .statusCode(400)
            .body("message", equalTo("Duplicate keys in tuple. Key: a under root at "
                    + position(statement, "'a': 2", 3)));
        getItem(table, "twice").body("Item", nullValue());
    }

    @Test
    void storesKeysInSingleQuotesWhateverTheyAreCalled() {
        String table = createTable(cleanup, "partiql-tuple-key-");

        executeStatement(insert(table, "'sk': 'quoted', 'value': 1, 'size': 2, 'select': 3")).statusCode(200);

        getItem(table, "quoted")
            .body("Item.value.N", equalTo("1"))
            .body("Item.size.N", equalTo("2"))
            .body("Item.select.N", equalTo("3"));
    }

    @Test
    void refusesAWordAsAKeyInABatch() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'batch', foo: 1");

        ddb("BatchExecuteStatement", "{\"Statements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(200)
            .body("Responses[0].Error.Code", equalTo("ValidationError"))
            .body("Responses[0].Error.Message",
                    equalTo(KEY_TYPE + "Id under root at " + position(statement, "foo", 3)));
        getItem(table, "batch").body("Item", nullValue());
    }

    @Test
    void refusesAWordAsAKeyInATransaction() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'transaction', foo: 1");

        ddb("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Validation failed in TransactStatements[0]: " + KEY_TYPE
                    + "Id under root at " + position(statement, "foo", 3)));
        getItem(table, "transaction").body("Item", nullValue());
    }

    @Test
    void refusesAWordAsAValueAndStoresNothing() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'word', 'v': yes");

        executeStatement(statement)
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(UDT + "yes under key root at " + position(statement, "yes", 3)));
        getItem(table, "word").body("Item", nullValue());
    }

    @Test
    void countsTheQuotesOfADoubleQuotedValue() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'quoted', 'v': \"foo\"");

        executeStatement(statement)
            .statusCode(400)
            .body("message", equalTo(UDT + "foo under key root at " + position(statement, "\"foo\"", 5)));
        getItem(table, "quoted").body("Item", nullValue());
    }

    @Test
    void refusesAWordAsAMemberOfAMapOrAList() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String map = insert(table, "'sk': 'map', 'm': {'a': foo}");
        String list = insert(table, "'sk': 'list', 'l': [1, foo]");

        executeStatement(map)
            .statusCode(400)
            .body("message", equalTo(UDT + "Id under key root.a at " + position(map, "foo", 3)));
        executeStatement(list)
            .statusCode(400)
            .body("message", equalTo(UDT + "Id under key root[1] at " + position(list, "foo", 3)));
        getItem(table, "map").body("Item", nullValue());
        getItem(table, "list").body("Item", nullValue());
    }

    @Test
    void refusesAPathAndMissingAsAMember() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String path = insert(table, "'sk': 'path', 'm': {'a': foo.bar}");
        String missing = insert(table, "'sk': 'absent', 'm': {'a': missing}");

        executeStatement(path)
            .statusCode(400)
            .body("message", equalTo(UDT + "Path under key root.a at " + position(path, "foo.bar", 3)));
        executeStatement(missing)
            .statusCode(400)
            .body("message", equalTo(UDT + "Missing under key root.a at " + position(missing, "missing", 7)));
        getItem(table, "path").body("Item", nullValue());
        getItem(table, "absent").body("Item", nullValue());
    }

    @Test
    void reportsWhereASetMemberIsNotALiteral() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String first = insert(table, "'sk': 'first', 's': <<foo>>");
        String later = insert(table, "'sk': 'later', 's': <<'a', foo>>");

        executeStatement(first)
            .statusCode(400)
            .body("message", equalTo(BAG + " at " + position(first, "foo", 3)));
        executeStatement(later)
            .statusCode(400)
            .body("message", equalTo(UDT + "Id under key root at " + position(later, "foo", 3)));
        getItem(table, "first").body("Item", nullValue());
        getItem(table, "later").body("Item", nullValue());
    }

    @Test
    void refusesAWordAsAMemberInABatch() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'batch-member', 'm': {'a': foo}");

        ddb("BatchExecuteStatement", "{\"Statements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(200)
            .body("Responses[0].Error.Code", equalTo("ValidationError"))
            .body("Responses[0].Error.Message",
                    equalTo(UDT + "Id under key root.a at " + position(statement, "foo", 3)));
        getItem(table, "batch-member").body("Item", nullValue());
    }

    @Test
    void refusesAWordAsAMemberInATransaction() {
        String table = createTable(cleanup, "partiql-tuple-key-");
        String statement = insert(table, "'sk': 'transaction-member', 'm': {'a': foo}");

        ddb("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Validation failed in TransactStatements[0]: " + UDT
                    + "Id under key root.a at " + position(statement, "foo", 3)));
        getItem(table, "transaction-member").body("Item", nullValue());
    }

    private static String position(String statement, String token, int length) {
        return "1:" + (statement.indexOf(token, statement.indexOf("VALUE")) + 1) + ":" + length;
    }
}

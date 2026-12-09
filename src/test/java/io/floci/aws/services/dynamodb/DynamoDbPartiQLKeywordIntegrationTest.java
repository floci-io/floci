package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Set;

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
class DynamoDbPartiQLKeywordIntegrationTest {

    private static final String NOT_WELL_FORMED = "Statement wasn't well formed, can't be processed: ";
    private static final String ROW_VALUE = NOT_WELL_FORMED + "Expected LEFT_PAREN for row value constructor";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            size   | Unexpected keyword
            values | Expected LEFT_PAREN for row value constructor
            delete | Expected FROM after DELETE
            date   | Expected date string followed by the keyword DATE, found SYMBOL
            time   | Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            cast   | Missing left parenthesis after cast
            """)
    void refusesAKeywordAsAKeyAndStoresNothing(String word, String message) {
        String table = createTable(cleanup, "partiql-keyword-");

        executeStatement(insert(table, "'sk': 'word', " + word + ": 1"))
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(NOT_WELL_FORMED + message));
        getItem(table, "word").body("Item", nullValue());
    }

    @Test
    void refusesAKeywordInAConditionAndInUpdateTargetsAndValues() {
        String table = createTable(cleanup, "partiql-keyword-");

        executeStatement("SELECT * FROM \"" + table + "\" WHERE pk = 'p' AND v = key")
            .statusCode(400)
            .body("message", equalTo(NOT_WELL_FORMED + "Unexpected keyword"));
        executeStatement("UPDATE \"" + table + "\" SET count = 1 WHERE pk = 'p' AND sk = 'u'")
            .statusCode(400)
            .body("message", equalTo(NOT_WELL_FORMED + "Expected identifier for simple path"));
        executeStatement("UPDATE \"" + table + "\" SET v = values WHERE pk = 'p' AND sk = 'u'")
            .statusCode(400)
            .body("message", equalTo(ROW_VALUE));
    }

    @Test
    void refusesInsertWithoutIntoAndDeleteWithoutFrom() {
        String table = createTable(cleanup, "partiql-keyword-");

        executeStatement("INSERT \"" + table + "\" VALUE {'pk': 'p', 'sk': 'u'}")
            .statusCode(400)
            .body("message", equalTo(NOT_WELL_FORMED + "Unexpected keyword"));
        executeStatement("DELETE \"" + table + "\" WHERE pk = 'p' AND sk = 'u'")
            .statusCode(400)
            .body("message", equalTo(NOT_WELL_FORMED + "Expected FROM after DELETE"));
    }

    @Test
    void refusesAKeywordAsAKeyInABatch() {
        String table = createTable(cleanup, "partiql-keyword-");
        String statement = insert(table, "'sk': 'batch', values: 1");

        ddb("BatchExecuteStatement", "{\"Statements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(200)
            .body("Responses[0].Error.Code", equalTo("ValidationError"))
            .body("Responses[0].Error.Message", equalTo(ROW_VALUE));
        getItem(table, "batch").body("Item", nullValue());
    }

    @Test
    void refusesAKeywordAsAKeyInATransaction() {
        String table = createTable(cleanup, "partiql-keyword-");
        String statement = insert(table, "'sk': 'transaction', values: 1");

        ddb("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Validation failed in TransactStatements[0]: " + ROW_VALUE));
        getItem(table, "transaction").body("Item", nullValue());
    }

    @Test
    void readsADoubleQuotedKeywordAsAName() {
        String table = createTable(cleanup, "partiql-keyword-");
        String where = "WHERE pk = 'p' AND sk = 'quoted' AND \"key\" = 1";

        executeStatement(insert(table, "'sk': 'quoted', 'key': 1")).statusCode(200);
        executeStatement("UPDATE \"" + table + "\" SET \"count\" = 1 WHERE pk = 'p' AND sk = 'quoted'")
            .statusCode(200);

        executeStatement("SELECT * FROM \"" + table + "\" " + where)
            .statusCode(200)
            .body("Items.size()", equalTo(1))
            .body("Items[0].count.N", equalTo("1"))
            .body("Items[0].key.N", equalTo("1"));
        executeStatement("SELECT \"count\" FROM \"" + table + "\" " + where)
            .statusCode(200)
            .body("Items.size()", equalTo(1))
            .body("Items[0].keySet()", equalTo(Set.of("count")))
            .body("Items[0].count.N", equalTo("1"));
    }
}

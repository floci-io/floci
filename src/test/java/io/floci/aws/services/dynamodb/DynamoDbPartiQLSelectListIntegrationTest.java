package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.createTable;
import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.escaped;
import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.executeStatement;
import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.getItem;
import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.insert;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class DynamoDbPartiQLSelectListIntegrationTest {

    private static final String REPEATED = "Duplicate identifiers in select clause: x";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            x, x        | Duplicate identifiers in select clause: x
            a, a.b      | Two document paths overlap with each other; must remove or rewrite one of these paths; path one: [a, b], path two: [a]
            l[0], l.x   | Two document paths conflict with each other; must remove or rewrite one of these paths; path one: [l, x], path two: [l, [0]]
            """)
    void refusesASelectListThatNamesTheSameThingTwice(String list, String message) {
        String table = createTable(cleanup, "partiql-select-list-");
        executeStatement(insert(table, "'sk': 's', 'x': 1")).statusCode(200);

        executeStatement("SELECT " + list + " FROM \"" + table + "\" WHERE pk = 'p' AND sk = 's'")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(message));
    }

    @Test
    void refusesARepeatedNameWithoutAWhereClause() {
        String table = createTable(cleanup, "partiql-select-list-");
        executeStatement(insert(table, "'sk': 's', 'x': 1")).statusCode(200);

        executeStatement("SELECT x, x FROM \"" + table + "\"")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(REPEATED));
    }

    @Test
    void refusesARepeatedNameForAMissingTable() {
        executeStatement("SELECT x, x FROM \"partiql-select-list-missing\" WHERE pk = 'p'")
            .statusCode(400)
            .body("message", equalTo(REPEATED));
    }

    @Test
    void refusesARepeatedNameInABatchAndAnswersTheOtherStatement() {
        String table = createTable(cleanup, "partiql-select-list-");
        executeStatement(insert(table, "'sk': 's', 'x': 1")).statusCode(200);
        executeStatement(insert(table, "'sk': 'other', 'x': 2")).statusCode(200);
        String repeated = "SELECT x, x FROM \"" + table + "\" WHERE pk = 'p' AND sk = 's'";
        String good = "SELECT x FROM \"" + table + "\" WHERE pk = 'p' AND sk = 'other'";

        ddb("BatchExecuteStatement", "{\"Statements\":[{\"Statement\":\"" + escaped(repeated)
                + "\"},{\"Statement\":\"" + escaped(good) + "\"}]}")
            .statusCode(200)
            .body("Responses[0].Error.Code", equalTo("ValidationError"))
            .body("Responses[0].Error.Message", equalTo(REPEATED))
            .body("Responses[1].Item.x.N", equalTo("2"));
    }

    @Test
    void refusesARepeatedNameInATransaction() {
        String table = createTable(cleanup, "partiql-select-list-");
        executeStatement(insert(table, "'sk': 's', 'x': 1")).statusCode(200);
        executeStatement(insert(table, "'sk': 'other', 'x': 2")).statusCode(200);
        String good = "SELECT x FROM \"" + table + "\" WHERE pk = 'p' AND sk = 'other'";
        String repeated = "SELECT x, x FROM \"" + table + "\" WHERE pk = 'p' AND sk = 's'";

        ddb("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":\"" + escaped(good)
                + "\"},{\"Statement\":\"" + escaped(repeated) + "\"}]}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Validation failed in TransactStatements[1]: " + REPEATED));
    }

    @Test
    void doesNotCheckTheSelectListOfExists() {
        String table = createTable(cleanup, "partiql-select-list-");
        executeStatement(insert(table, "'sk': 's', 'x': 1")).statusCode(200);
        executeStatement(insert(table, "'sk': 'u', 'v': 1")).statusCode(200);
        String exists = "EXISTS(SELECT x, x FROM \"" + table + "\" WHERE pk = 'p' AND sk = 's' AND x = 1)";
        String update = "UPDATE \"" + table + "\" SET v = 2 WHERE pk = 'p' AND sk = 'u'";

        ddb("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":\"" + escaped(exists)
                + "\"},{\"Statement\":\"" + escaped(update) + "\"}]}")
            .statusCode(200);

        getItem(table, "u").body("Item.v.N", equalTo("2"));
    }

    @Test
    void stillReturnsBothValuesOfDifferentPaths() {
        String table = createTable(cleanup, "partiql-select-list-");
        executeStatement(insert(table, "'sk': 's', 'a': {'b': 1, 'c': 2}, 'l': [3], 'm': [4]")).statusCode(200);
        String where = " FROM \"" + table + "\" WHERE pk = 'p' AND sk = 's'";

        executeStatement("SELECT a.b, a.c" + where)
            .statusCode(200)
            .body("Items[0].b.N", equalTo("1"))
            .body("Items[0].c.N", equalTo("2"));
        executeStatement("SELECT l[0], m[0]" + where)
            .statusCode(200)
            .body("Items[0].'l[0]'.N", equalTo("3"))
            .body("Items[0].'m[0]'.N", equalTo("4"));
    }
}

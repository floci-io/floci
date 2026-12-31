package io.floci.aws.services.redshiftdata;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

/** {@code ListStatements} returns only the statements run on the cluster and against the database a request names. */
@QuarkusTest
class RedshiftDataListStatementsIntegrationTest extends RedshiftDataUnreachableClusterTestSupport {

    RedshiftDataListStatementsIntegrationTest() {
        super("audit");
    }

    @Test
    void aStatementIsListedOnlyForItsClusterAndDatabase() {
        String id = call("ExecuteStatement",
                "{\"ClusterIdentifier\":\"audit\",\"Database\":\"dev\",\"DbUser\":\"admin\",\"Sql\":\"select 1\",\"WaitTimeSeconds\":10}")
                .statusCode(200).extract().path("Id");

        call("ListStatements", "{\"ClusterIdentifier\":\"audit\"}").statusCode(200).body("Statements.Id", hasItem(id));
        call("ListStatements", "{\"ClusterIdentifier\":\"non-existent-cluster\"}").statusCode(200).body("Statements", empty());
        call("ListStatements", "{\"WorkgroupName\":\"non-existent-workgroup\"}").statusCode(200).body("Statements", empty());
        call("ListStatements", "{\"ClusterIdentifier\":\"audit\",\"Database\":\"dev\"}").statusCode(200)
                .body("Statements.Id", hasItem(id));
        call("ListStatements", "{\"ClusterIdentifier\":\"audit\",\"Database\":\"sales\"}").statusCode(200)
                .body("Statements", empty());
        call("ListStatements", "{\"ClusterIdentifier\":\"audit\",\"WorkgroupName\":\"wg\"}").statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    private static ValidatableResponse call(String action, String body) {
        return awsAction("RedshiftData", action, body).then();
    }
}

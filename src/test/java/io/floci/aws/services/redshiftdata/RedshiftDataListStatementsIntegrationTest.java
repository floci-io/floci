package io.floci.aws.services.redshiftdata;

import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** {@code ListStatements} returns only the statements run on the cluster and against the database a request names. */
@QuarkusTest
class RedshiftDataListStatementsIntegrationTest {

    @Inject
    RedshiftDataService service;

    @InjectMock
    RedshiftDataResourceResolver resolver;

    @InjectMock
    RedshiftDataConnectionFactory connectionFactory;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() throws SQLException {
        when(resolver.resolve(any(), any(), any())).thenReturn(new RedshiftDataResourceResolver.DatabaseTarget(
                "arn:aws:redshift:us-east-1:000000000000:cluster:audit", "127.0.0.1", 5439, "dev", "admin", "x",
                new SpectrumSession("000000000000", "000000000000:audit", "dev", List.of(), false)));
        when(connectionFactory.open(any())).thenThrow(new SQLException("connection refused"));
    }

    @AfterEach
    void clearStatements() {
        service.clear();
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
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "RedshiftData." + action)
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/redshift-data/aws4_request")
                .body(body)
                .when().post("/").then();
    }
}

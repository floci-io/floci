package io.floci.aws.services.athena;

import io.floci.aws.testing.GlueRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AthenaIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    private static String queryExecutionId;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void startQueryExecution() {
        String response = given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                  "QueryString": "SELECT 1",
                  "WorkGroup": "primary"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecutionId", notNullValue())
            .extract().path("QueryExecutionId");

        queryExecutionId = response;
    }

    @Test
    @Order(2)
    void getQueryExecution() {
        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + queryExecutionId + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecution.QueryExecutionId", equalTo(queryExecutionId))
            .body("QueryExecution.Status.State", equalTo("SUCCEEDED"))
            .body("QueryExecution.StatementType", equalTo("DML"))
            .body("QueryExecution.EngineVersion.EffectiveEngineVersion", equalTo("Athena engine version 3"))
            .body("QueryExecution.Statistics.DataScannedInBytes", equalTo(0));
    }

    @Test
    @Order(3)
    void getQueryResults() {
        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryResults")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + queryExecutionId + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResultSet", notNullValue());
    }

    @Test
    @Order(4)
    void listQueryExecutions() {
        given()
            .header("X-Amz-Target", "AmazonAthena.ListQueryExecutions")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecutionIds", notNullValue())
            .body("QueryExecutionIds", hasItem(queryExecutionId));
    }

    @Test
    @Order(5)
    void getQueryExecutionNotFound() {
        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"nonexistent-id\" }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("QueryExecution nonexistent-id was not found"));
    }

    @Test
    @Order(6)
    void supportsWorkGroupAndCatalogMetadataActions() {
        given()
            .header("X-Amz-Target", "AmazonAthena.GetWorkGroup")
            .contentType(CONTENT_TYPE)
            .body("{ \"WorkGroup\": \"primary\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("WorkGroup.Name", equalTo("primary"))
            .body("WorkGroup.Configuration.EngineVersion.EffectiveEngineVersion", equalTo("Athena engine version 3"));

        given()
            .header("X-Amz-Target", "AmazonAthena.ListDataCatalogs")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DataCatalogsSummary[0].CatalogName", equalTo("AwsDataCatalog"))
            .body("DataCatalogsSummary[0].Type", equalTo("GLUE"));
    }

    @Test
    @Order(7)
    void listsGlueDatabasesAndTablesAsAthenaMetadata() {
        given()
            .header("X-Amz-Target", "AWSGlue.CreateDatabase")
            .contentType(CONTENT_TYPE)
            .body("{ \"DatabaseInput\": { \"Name\": \"analytics_test\" } }")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        cleanup.register(() -> GlueRequests.call("DeleteDatabase", "000000000000", "us-east-1",
                "{\"Name\":\"analytics_test\"}").statusCode(200));

        given()
            .header("X-Amz-Target", "AWSGlue.CreateTable")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                  "DatabaseName": "analytics_test",
                  "TableInput": {
                    "Name": "orders",
                    "TableType": "EXTERNAL_TABLE",
                    "StorageDescriptor": {
                      "Location": "s3://bucket/orders",
                      "Columns": [
                        { "Name": "id", "Type": "string" },
                        { "Name": "payload", "Type": "struct<id:string>" }
                      ]
                    }
                  }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        cleanup.register(() -> GlueRequests.call("DeleteTable", "000000000000", "us-east-1",
                "{\"DatabaseName\":\"analytics_test\",\"Name\":\"orders\"}").statusCode(200));

        given()
            .header("X-Amz-Target", "AmazonAthena.ListDatabases")
            .contentType(CONTENT_TYPE)
            .body("{ \"CatalogName\": \"AwsDataCatalog\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DatabaseList.Name", hasItem("analytics_test"));

        given()
            .header("X-Amz-Target", "AmazonAthena.GetTableMetadata")
            .contentType(CONTENT_TYPE)
            .body("{ \"CatalogName\": \"AwsDataCatalog\", \"DatabaseName\": \"analytics_test\", \"TableName\": \"orders\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableMetadata.Name", equalTo("orders"))
            .body("TableMetadata.Columns[0].Name", equalTo("id"))
            .body("TableMetadata.Columns[0].Type", equalTo("varchar"))
            .body("TableMetadata.Columns[1].Type", equalTo("varchar"))
            .body("TableMetadata.PartitionKeys", empty());
    }

    @Test
    @Order(8)
    void listsGlueDatabasesAndTablesAsAthenaMetadataHasPartitionKeys() {
        given()
                .header("X-Amz-Target", "AWSGlue.CreateDatabase")
                .contentType(CONTENT_TYPE)
                .body("{ \"DatabaseInput\": { \"Name\": \"analytics_test2\" } }")
                .when()
                .post("/")
                .then()
                .statusCode(200);

        cleanup.register(() -> GlueRequests.call("DeleteDatabase", "000000000000", "us-east-1",
                "{\"Name\":\"analytics_test2\"}").statusCode(200));

        given()
                .header("X-Amz-Target", "AWSGlue.CreateTable")
                .contentType(CONTENT_TYPE)
                .body("""
                {
                  "DatabaseName": "analytics_test2",
                  "TableInput": {
                    "Name": "orders",
                    "TableType": "EXTERNAL_TABLE",
                    "StorageDescriptor": {
                      "Location": "s3://bucket/orders",
                      "Columns": [
                        { "Name": "id", "Type": "string" },
                        { "Name": "payload", "Type": "struct<id:string>" }
                      ]
                    },
                    "PartitionKeys": [
                      { "Name": "pkey", "Type": "string" }
                    ]
                  }
                }
                """)
                .when()
                .post("/")
                .then()
                .statusCode(200);

        cleanup.register(() -> GlueRequests.call("DeleteTable", "000000000000", "us-east-1",
                "{\"DatabaseName\":\"analytics_test2\",\"Name\":\"orders\"}").statusCode(200));

        given()
                .header("X-Amz-Target", "AmazonAthena.ListDatabases")
                .contentType(CONTENT_TYPE)
                .body("{ \"CatalogName\": \"AwsDataCatalog\" }")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("DatabaseList.Name", hasItem("analytics_test2"));

        given()
                .header("X-Amz-Target", "AmazonAthena.GetTableMetadata")
                .contentType(CONTENT_TYPE)
                .body("{ \"CatalogName\": \"AwsDataCatalog\", \"DatabaseName\": \"analytics_test2\", \"TableName\": \"orders\" }")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("TableMetadata.Name", equalTo("orders"))
                .body("TableMetadata.Columns[0].Name", equalTo("id"))
                .body("TableMetadata.Columns[0].Type", equalTo("varchar"))
                .body("TableMetadata.Columns[1].Type", equalTo("varchar"))
                .body("TableMetadata.PartitionKeys[0].Name", equalTo("pkey"))
                .body("TableMetadata.PartitionKeys[0].Type", equalTo("varchar"));
    }

    @Test
    @Order(9)
    void deleteWorkGroup() {
        given()
            .header("X-Amz-Target", "AmazonAthena.DeleteWorkGroup")
            .contentType(CONTENT_TYPE)
            .body("{ \"WorkGroup\": \"athena-workgroup-sample\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(equalTo("{}"));
    }

    @Test
    @Order(10)
    void deleteWorkGroupMissingOrBlank() {
        given()
            .header("X-Amz-Target", "AmazonAthena.DeleteWorkGroup")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("1 validation error detected: Value at 'workGroup' failed to satisfy constraint: Member must "
                    + "not be null"));

        given()
            .header("X-Amz-Target", "AmazonAthena.DeleteWorkGroup")
            .contentType(CONTENT_TYPE)
            .body("{ \"WorkGroup\": \"  \" }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("1 validation error detected: Value at 'workGroup' failed to satisfy constraint: Member must "
                    + "satisfy regular expression pattern: [a-zA-Z0-9._-]{1,128}"));

        given()
            .header("X-Amz-Target", "AmazonAthena.DeleteWorkGroup")
            .contentType(CONTENT_TYPE)
            .body("{ \"WorkGroup\": \"bad name\" }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("1 validation error detected: Value at 'workGroup' failed to satisfy constraint: Member must "
                    + "satisfy regular expression pattern: [a-zA-Z0-9._-]{1,128}"));

        given()
            .header("X-Amz-Target", "AmazonAthena.DeleteWorkGroup")
            .contentType(CONTENT_TYPE)
            .body("{ \"WorkGroup\": \"" + "a".repeat(129) + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("1 validation error detected: Value at 'workGroup' failed to satisfy constraint: Member must "
                    + "satisfy regular expression pattern: [a-zA-Z0-9._-]{1,128}"));
    }

    @Test
    @Order(11)
    void deletePrimaryWorkGroup() {
        given()
            .header("X-Amz-Target", "AmazonAthena.DeleteWorkGroup")
            .contentType(CONTENT_TYPE)
            .body("{ \"WorkGroup\": \"primary\" }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("The primary workgroup cannot be deleted."));
    }

    @Test
    @Order(12)
    void getTableMetadataTimestampsAreSerializedAsEpochSecondsNumbers() {
        given()
                .header("X-Amz-Target", "AWSGlue.CreateDatabase")
                .contentType(CONTENT_TYPE)
                .body("{ \"DatabaseInput\": { \"Name\": \"ts-format-test\" } }")
                .when()
                .post("/")
                .then()
                .statusCode(200);

        cleanup.register(() -> GlueRequests.call("DeleteDatabase", "000000000000", "us-east-1",
                "{\"Name\":\"ts-format-test\"}").statusCode(200));

        given()
                .header("X-Amz-Target", "AWSGlue.CreateTable")
                .contentType(CONTENT_TYPE)
                .body("""
                        {
                          "DatabaseName": "ts-format-test",
                          "TableInput": {
                            "Name": "events",
                            "TableType": "EXTERNAL_TABLE",
                            "StorageDescriptor": {
                              "Location": "s3://bucket/events",
                              "Columns": [ { "Name": "id", "Type": "string" } ]
                            }
                          }
                        }
                        """)
                .when()
                .post("/")
                .then()
                .statusCode(200);

        cleanup.register(() -> GlueRequests.call("DeleteTable", "000000000000", "us-east-1",
                "{\"DatabaseName\":\"ts-format-test\",\"Name\":\"events\"}").statusCode(200));

        given()
                .header("X-Amz-Target", "AmazonAthena.GetTableMetadata")
                .contentType(CONTENT_TYPE)
                .body("{ \"CatalogName\": \"AwsDataCatalog\", \"DatabaseName\": \"ts-format-test\", \"TableName\": \"events\" }")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("TableMetadata.Name", equalTo("events"))
                .body("TableMetadata.CreateTime", instanceOf(Number.class))
                .body("TableMetadata.LastAccessTime", instanceOf(Number.class));
    }

    @Test
    @Order(13)
    void outputLocationIsTheResultCsvObjectKey() {
        String id = given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                  "QueryString": "SELECT 1",
                  "ResultConfiguration": { "OutputLocation": "s3://athena-location-test/out/" }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("QueryExecutionId");

        // AWS reports the result CSV object itself, not a directory prefix
        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecution.ResultConfiguration.OutputLocation",
                    equalTo("s3://athena-location-test/out/" + id + ".csv"));
    }

    @Test
    @Order(14)
    void createDatabaseDdlUpdatesGlueCatalogAndReportsATextResult() {
        String query = """
                CREATE DATABASE IF NOT EXISTS workspace_dev_test
                COMMENT 'Created through Athena'
                LOCATION 's3://bucket/path'
                WITH DBPROPERTIES ('owner'='integration-test')
                """;
        String id = given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body(Map.of("QueryString", query))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("QueryExecutionId");

        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecution.Status.State", equalTo("SUCCEEDED"))
            .body("QueryExecution.StatementType", equalTo("DDL"))
            .body("QueryExecution.ResultConfiguration.OutputLocation", endsWith("/" + id + ".txt"));

        cleanup.register(() -> GlueRequests.call("DeleteDatabase", "000000000000", "us-east-1",
                "{\"Name\":\"workspace_dev_test\"}").statusCode(200));

        given()
            .header("X-Amz-Target", "AWSGlue.GetDatabase")
            .contentType(CONTENT_TYPE)
            .body("{ \"Name\": \"workspace_dev_test\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Database.Name", equalTo("workspace_dev_test"))
            .body("Database.Description", equalTo("Created through Athena"))
            .body("Database.LocationUri", equalTo("s3://bucket/path"))
            .body("Database.Parameters.owner", equalTo("integration-test"));

        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryResults")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResultSet.Rows", empty())
            .body("ResultSet.ResultSetMetadata.ColumnInfo", empty());

        String repeatId = given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body(Map.of("QueryString", query))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("QueryExecutionId");

        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + repeatId + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecution.Status.State", equalTo("SUCCEEDED"));
    }

    @Test
    @Order(15)
    void malformedCreateDatabaseDdlIsRecordedAsFailedExecution() {
        String id = given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body(Map.of("QueryString", """
                    CREATE DATABASE invalid_properties_test
                    WITH DBPROPERTIES ('owner'='integration-test', )
                    """))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("QueryExecutionId");

        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecution.Status.State", equalTo("FAILED"))
            .body("QueryExecution.Status.StateChangeReason", equalTo("Invalid database properties"))
            .body("QueryExecution.StatementType", equalTo("DDL"))
            .body("QueryExecution.ResultConfiguration.OutputLocation", endsWith("/" + id + ".txt"));

        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryResults")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("Query did not finish successfully. Final query state: FAILED"));
    }

    @Test
    @Order(16)
    void stopQueryExecutionLeavesAFinishedQuerySucceeded() {
        String id = given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                  "QueryString": "SELECT 1",
                  "WorkGroup": "primary"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("QueryExecutionId");

        given()
            .header("X-Amz-Target", "AmazonAthena.StopQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecution.Status.State", equalTo("SUCCEEDED"));
    }

    @Test
    @Order(17)
    void startQueryExecutionNamingNullRunsInPrimary() {
        String id = given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryString\": \"SELECT 1\", \"WorkGroup\": null }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("QueryExecutionId");

        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecution.WorkGroup", equalTo("primary"));
    }

    @Test
    @Order(18)
    void startQueryExecutionRecordsTheQueryWithoutItsTrailingSemicolons() {
        String id = given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryString\": \"\\nSELECT 1 ;;\\n\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("QueryExecutionId");

        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecution.Query", equalTo("SELECT 1"));
    }

    @Test
    @Order(19)
    void startQueryExecutionRejectsASecondStatementAsMalformed() {
        given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryString\": \"SELECT 1; -- done\" }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("Only one sql statement is allowed. Got: SELECT 1; -- done"))
            .body("AthenaErrorCode", equalTo("MALFORMED_QUERY"));
    }

    @Test
    @Order(20)
    void aQueryExecutionIsAnsweredOnlyInTheRegionItWasStartedIn() {
        String id = given()
            .header("X-Amz-Target", "AmazonAthena.StartQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryString\": \"SELECT 1\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("QueryExecutionId");
        String elsewhere = auth("test", "eu-west-1", "athena");

        given()
            .header("Authorization", elsewhere)
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("QueryExecution " + id + " was not found"));

        given()
            .header("Authorization", elsewhere)
            .header("X-Amz-Target", "AmazonAthena.ListQueryExecutions")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecutionIds", not(hasItem(id)));

        given()
            .header("X-Amz-Target", "AmazonAthena.GetQueryExecution")
            .contentType(CONTENT_TYPE)
            .body("{ \"QueryExecutionId\": \"" + id + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueryExecution.QueryExecutionId", equalTo(id));
    }
}

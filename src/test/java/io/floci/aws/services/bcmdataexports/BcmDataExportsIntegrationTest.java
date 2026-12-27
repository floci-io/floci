package io.floci.aws.services.bcmdataexports;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * Integration tests for the BCM Data Exports management plane.
 *
 * Protocol: JSON 1.1 — Content-Type: application/x-amz-json-1.1,
 * X-Amz-Target: AWSBillingAndCostManagementDataExports.&lt;Action&gt;
 */
@QuarkusTest
class BcmDataExportsIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/bcm-data-exports/aws4_request";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static String validExportBody(String name) {
        return "{\"Export\":{" +
                "\"Name\":\"" + name + "\"," +
                "\"Description\":\"daily focus export\"," +
                "\"DataQuery\":{\"QueryStatement\":\"SELECT * FROM COST_AND_USAGE_REPORT\"}," +
                "\"DestinationConfigurations\":{\"S3Destination\":{" +
                  "\"S3Bucket\":\"my-bucket\",\"S3Prefix\":\"out/\",\"S3Region\":\"us-east-1\"," +
                  "\"S3OutputConfigurations\":{\"Format\":\"PARQUET\",\"Compression\":\"PARQUET\",\"OutputType\":\"CUSTOM\",\"Overwrite\":\"OVERWRITE_REPORT\"}}}," +
                "\"RefreshCadence\":{\"Frequency\":\"SYNCHRONOUS\"}}}";
    }

    private static String createExportAndReturnArn(String name) {
        return given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.CreateExport")
            .header("Authorization", AUTH).body(validExportBody(name))
        .when().post("/")
        .then()
            .statusCode(200)
            .body("ExportArn", notNullValue())
            .extract().path("ExportArn");
    }

    @Test
    void createExport_succeeds() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.CreateExport")
            .header("Authorization", AUTH).body(validExportBody("create-success"))
        .when().post("/")
        .then()
            .statusCode(200)
            .body("ExportArn", containsString("export/create-success"));
    }

    @Test
    void createExport_duplicate_returnsValidation() {
        createExportAndReturnArn("dup-export");

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.CreateExport")
            .header("Authorization", AUTH).body(validExportBody("dup-export"))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void createExport_invalidName_returnsValidation() {
        String body = validExportBody("bad name with spaces");
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.CreateExport")
            .header("Authorization", AUTH).body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void createExport_missingDataQuery_returnsValidation() {
        String body = "{\"Export\":{" +
                "\"Name\":\"no-query\"," +
                "\"DestinationConfigurations\":{\"S3Destination\":{" +
                  "\"S3Bucket\":\"b\",\"S3Region\":\"us-east-1\"}}," +
                "\"RefreshCadence\":{\"Frequency\":\"SYNCHRONOUS\"}}}";
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.CreateExport")
            .header("Authorization", AUTH).body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void createExport_invalidFrequency_returnsValidation() {
        String body = "{\"Export\":{" +
                "\"Name\":\"bad-cadence\"," +
                "\"DataQuery\":{\"QueryStatement\":\"SELECT 1\"}," +
                "\"DestinationConfigurations\":{\"S3Destination\":{" +
                  "\"S3Bucket\":\"b\",\"S3Region\":\"us-east-1\"}}," +
                "\"RefreshCadence\":{\"Frequency\":\"DAILY\"}}}";
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.CreateExport")
            .header("Authorization", AUTH).body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void getExport_returnsCreated() {
        String arn = createExportAndReturnArn("get-target");

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.GetExport")
            .header("Authorization", AUTH).body("{\"ExportArn\":\"" + arn + "\"}")
        .when().post("/")
        .then()
            .statusCode(200)
            .body("Export.Name", equalTo("get-target"))
            .body("Export.RefreshCadence.Frequency", equalTo("SYNCHRONOUS"));
    }

    @Test
    void getExport_notFound_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.GetExport")
            .header("Authorization", AUTH).body("{\"ExportArn\":\"arn:aws:bcm-data-exports:us-east-1:000000000000:export/missing\"}")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void listExports_includesCreated() {
        createExportAndReturnArn("listed-export");
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.ListExports")
            .header("Authorization", AUTH).body("{}")
        .when().post("/")
        .then()
            .statusCode(200)
            .body("Exports.ExportName", hasItem("listed-export"));
    }

    @Test
    void updateExport_replacesDescription() {
        String arn = createExportAndReturnArn("upd-target");
        String body = "{\"ExportArn\":\"" + arn + "\"," +
                "\"Export\":{" +
                "\"Name\":\"upd-target\"," +
                "\"Description\":\"updated description\"," +
                "\"DataQuery\":{\"QueryStatement\":\"SELECT 2\"}," +
                "\"DestinationConfigurations\":{\"S3Destination\":{\"S3Bucket\":\"new-bucket\",\"S3Region\":\"us-east-1\"}}," +
                "\"RefreshCadence\":{\"Frequency\":\"SYNCHRONOUS\"}}}";

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.UpdateExport")
            .header("Authorization", AUTH).body(body)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("ExportArn", equalTo(arn));

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.GetExport")
            .header("Authorization", AUTH).body("{\"ExportArn\":\"" + arn + "\"}")
        .when().post("/")
        .then()
            .statusCode(200)
            .body("Export.Description", equalTo("updated description"))
            .body("Export.DestinationConfigurations.S3Destination.S3Bucket", equalTo("new-bucket"));
    }

    @Test
    void updateExport_notFound_returns400() {
        String body = "{\"ExportArn\":\"arn:aws:bcm-data-exports:us-east-1:000000000000:export/missing\"," +
                "\"Export\":{\"Name\":\"missing\"," +
                "\"DataQuery\":{\"QueryStatement\":\"SELECT 1\"}," +
                "\"DestinationConfigurations\":{\"S3Destination\":{\"S3Bucket\":\"valid-bucket\",\"S3Region\":\"us-east-1\"}}," +
                "\"RefreshCadence\":{\"Frequency\":\"SYNCHRONOUS\"}}}";
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.UpdateExport")
            .header("Authorization", AUTH).body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void deleteExport_removes() {
        String arn = createExportAndReturnArn("del-target");

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.DeleteExport")
            .header("Authorization", AUTH).body("{\"ExportArn\":\"" + arn + "\"}")
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.GetExport")
            .header("Authorization", AUTH).body("{\"ExportArn\":\"" + arn + "\"}")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void deleteExport_unknownArn_returns200() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.DeleteExport")
            .header("Authorization", AUTH).body("{\"ExportArn\":\"arn:aws:bcm-data-exports:us-east-1:000000000000:export/never-was\"}")
        .when().post("/")
        .then().statusCode(200);
    }

    @Test
    void listExecutions_emptyForFreshExport() {
        String arn = createExportAndReturnArn("exec-list");
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.ListExecutions")
            .header("Authorization", AUTH).body("{\"ExportArn\":\"" + arn + "\"}")
        .when().post("/")
        .then()
            .statusCode(200)
            .body("Executions", hasSize(0));
    }

    @Test
    void listExecutions_unknownExport_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.ListExecutions")
            .header("Authorization", AUTH).body("{\"ExportArn\":\"arn:aws:bcm-data-exports:us-east-1:000000000000:export/missing\"}")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void getExecution_unknownIds_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.GetExecution")
            .header("Authorization", AUTH).body("{\"ExportArn\":\"arn:aws:bcm-data-exports:us-east-1:000000000000:export/missing\",\"ExecutionId\":\"x\"}")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void createExport_invalidBucketName_returnsValidation() {
        String body = "{\"Export\":{" +
                "\"Name\":\"bad-bucket\"," +
                "\"DataQuery\":{\"QueryStatement\":\"SELECT 1\"}," +
                "\"DestinationConfigurations\":{\"S3Destination\":{" +
                  "\"S3Bucket\":\"InvalidUpper\",\"S3Region\":\"us-east-1\"}}," +
                "\"RefreshCadence\":{\"Frequency\":\"SYNCHRONOUS\"}}}";
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.CreateExport")
            .header("Authorization", AUTH).body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void createExport_quoteInS3Prefix_returnsValidation() {
        String body = "{\"Export\":{" +
                "\"Name\":\"quote-prefix\"," +
                "\"DataQuery\":{\"QueryStatement\":\"SELECT 1\"}," +
                "\"DestinationConfigurations\":{\"S3Destination\":{" +
                  "\"S3Bucket\":\"valid-bucket\"," +
                  "\"S3Prefix\":\"out'); DROP DATABASE; --\"," +
                  "\"S3Region\":\"us-east-1\"}}," +
                "\"RefreshCadence\":{\"Frequency\":\"SYNCHRONOUS\"}}}";
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.CreateExport")
            .header("Authorization", AUTH).body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void createExport_textOrCsvFormat_returnsValidation() {
        String body = "{\"Export\":{" +
                "\"Name\":\"csv-attempt\"," +
                "\"DataQuery\":{\"QueryStatement\":\"SELECT 1\"}," +
                "\"DestinationConfigurations\":{\"S3Destination\":{" +
                  "\"S3Bucket\":\"valid-bucket\",\"S3Region\":\"us-east-1\"," +
                  "\"S3OutputConfigurations\":{\"Format\":\"TEXT_OR_CSV\",\"Compression\":\"GZIP\",\"OutputType\":\"CUSTOM\"}}}," +
                "\"RefreshCadence\":{\"Frequency\":\"SYNCHRONOUS\"}}}";
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.CreateExport")
            .header("Authorization", AUTH).body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void unknownAction_returnsUnknownOperation() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.GetBogusAction")
            .header("Authorization", AUTH).body("{}")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("UnknownOperationException"));
    }

    @Test
    void exportTagsAreAddedListedByPageAndRemoved() {
        String arn = createExportAndReturnArn("tagged-export");
        String resource = "{\"ResourceArn\":\"" + arn + "\"";

        call("TagResource", resource + ",\"ResourceTags\":[{\"Key\":\"team\",\"Value\":\"a\"},"
                + "{\"Key\":\"env\",\"Value\":\"\"}]}").statusCode(200);
        call("TagResource", resource + ",\"ResourceTags\":[{\"Key\":\"team\",\"Value\":\"b\"}]}").statusCode(200);
        String token = call("ListTagsForResource", resource + ",\"MaxResults\":1}").statusCode(200)
                .body("ResourceTags", hasSize(1))
                .body("ResourceTags[0].Key", equalTo("env"))
                .body("ResourceTags[0].Value", equalTo(""))
                .extract().path("NextToken");
        call("ListTagsForResource", resource + ",\"NextToken\":\"" + token + "\"}").statusCode(200)
                .body("ResourceTags", hasSize(1))
                .body("ResourceTags[0].Key", equalTo("team"))
                .body("ResourceTags[0].Value", equalTo("b"))
                .body("$", not(hasKey("NextToken")));

        call("UntagResource", resource + ",\"ResourceTagKeys\":[\"team\",\"absent\"]}").statusCode(200);
        call("ListTagsForResource", resource + "}").statusCode(200)
                .body("ResourceTags.Key", contains("env"));
    }

    @Test
    void aTagRequestThatIsNotValidChangesNothing() {
        String resource = "{\"ResourceArn\":\"" + createExportAndReturnArn("untagged-export") + "\"";

        for (String tags : new String[] {"", ",\"ResourceTags\":[{\"Key\":\"\",\"Value\":\"a\"}]",
                ",\"ResourceTags\":[{\"Key\":\"team\"}]",
                ",\"ResourceTags\":[{\"Key\":\"team\",\"Value\":\"a\"},{\"Key\":\"team\",\"Value\":\"b\"}]"}) {
            call("TagResource", resource + tags + "}").statusCode(400)
                    .body("__type", containsString("ValidationException"));
        }
        call("TagResource", resource + ",\"ResourceTags\":[{\"Key\":\"" + "k".repeat(129) + "\",\"Value\":\"a\"}]}")
                .statusCode(400).body("message", containsString("at 'resourceTags.1.member.key' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 128"));
        for (String malformed : new String[] {resource + ",\"ResourceTags\":[{\"Key\":5,\"Value\":\"a\"}]}",
                resource + ",\"ResourceTags\":[5]}", "{\"ResourceArn\":5,\"ResourceTags\":[]}"}) {
            call("TagResource", malformed).statusCode(400).body("__type", containsString("SerializationException"));
        }
        for (String arn : new String[] {"not-an-arn", "arn:aws:s3:::a-bucket-of-another-service"}) {
            call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}").statusCode(400)
                    .body("__type", containsString("ValidationException"));
        }
        call("ListTagsForResource", resource + "}").statusCode(200).body("ResourceTags", hasSize(0));
        call("ListTagsForResource", "{\"ResourceArn\":\"arn:aws:bcm-data-exports:us-east-1:000000000000:export/none\"}")
                .statusCode(400).body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    void anExportHasUpTo200Tags() {
        String resource = "{\"ResourceArn\":\"" + createExportAndReturnArn("full-export") + "\"";
        String full = IntStream.range(0, 200).mapToObj(i -> "{\"Key\":\"key-" + i + "\",\"Value\":\"a\"}")
                .collect(Collectors.joining(","));

        call("TagResource", resource + ",\"ResourceTags\":[" + full + "]}").statusCode(200);
        call("TagResource", resource + ",\"ResourceTags\":[{\"Key\":\"key-0\",\"Value\":\"b\"}]}").statusCode(200);
        call("TagResource", resource + ",\"ResourceTags\":[{\"Key\":\"one-more\",\"Value\":\"a\"}]}").statusCode(400)
                .body("__type", containsString("ValidationException"));
        call("ListTagsForResource", resource + "}").statusCode(200).body("ResourceTags", hasSize(200));
    }

    private static ValidatableResponse call(String action, String body) {
        return given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports." + action)
            .header("Authorization", AUTH).body(body)
        .when().post("/")
        .then();
    }

    @Test
    void tablesAreListedAndRead() {
        table("ListTables", "{\"MaxResults\":100,\"NextToken\":\"\"}").statusCode(200)
            .body("Tables.TableName", hasItems("COST_AND_USAGE_REPORT", "FOCUS_1_2_AWS", "CARBON_EMISSIONS"))
            .body("Tables.find { it.TableName == 'COST_AND_USAGE_REPORT' }.TableProperties"
                    + ".find { it.Name == 'TIME_GRANULARITY' }.DefaultValue", equalTo("HOURLY"))
            .body("Tables.find { it.TableName == 'COST_AND_USAGE_DASHBOARD' }.TableProperties",
                    equalTo(List.of(Map.of())))
            .body("NextToken", nullValue());
        table("GetTable", "{\"TableName\":\"COST_AND_USAGE_REPORT\","
                + "\"TableProperties\":{\"INCLUDE_RESOURCES\":\"TRUE\"}}").statusCode(200)
            .body("TableProperties.INCLUDE_RESOURCES", equalTo("TRUE"))
            .body("TableProperties.TIME_GRANULARITY", equalTo("HOURLY"))
            .body("Schema.find { it.Name == 'line_item_resource_id' }.Type", equalTo("string"));
        table("GetTable", "{\"TableName\":\"NO_SUCH_TABLE\"}").statusCode(400)
            .body("__type", containsString("ValidationException"));
        table("GetTable", "{}").statusCode(400).body("__type", containsString("ValidationException"));
    }

    private static ValidatableResponse table(String action, String body) {
        return given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports." + action)
            .header("Authorization", AUTH).body(body)
        .when().post("/").then();
    }
}

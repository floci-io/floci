package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SsmIntegrationTest {

    private static final String SSM_CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void putParameter() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "/app/db/host",
                    "Value": "localhost",
                    "Type": "String"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Version", equalTo(1));
    }

    @Test
    @Order(2)
    void getParameter() {
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "/app/db/host",
                    "WithDecryption": true
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Name", equalTo("/app/db/host"))
            .body("Parameter.Value", equalTo("localhost"))
            .body("Parameter.Type", equalTo("String"))
            .body("Parameter.Version", equalTo(1));
    }

    @Test
    @Order(3)
    void putParameterOverwrite() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "/app/db/host",
                    "Value": "db.example.com",
                    "Type": "String",
                    "Overwrite": true
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Version", equalTo(2));
    }

    @Test
    @Order(4)
    void putParameterWithoutOverwriteFails() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "/app/db/host",
                    "Value": "other",
                    "Type": "String"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ParameterAlreadyExists"));
    }

    @Test
    @Order(5)
    void getParameterNotFound() {
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/nonexistent" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ParameterNotFound"));
    }

    @Test
    @Order(6)
    void getParametersByPath() {
        // Add more parameters
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/app/db/port", "Value": "5432", "Type": "String" }
                """)
        .when()
            .post("/");

        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/app/cache/host", "Value": "redis", "Type": "String" }
                """)
        .when()
            .post("/");

        // Query by path
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParametersByPath")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Path": "/app/db", "Recursive": true }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters.size()", equalTo(2));
    }

    /**
     * Recursive is read as IAM reads {@code ssm:Recursive}: {@code "TRUE"} is true, and a number, which IAM gives no
     * key, is refused before the path is walked.
     */
    @Test
    void getParametersByPathReadsRecursiveAsIamReadsIt() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/recursive-read/nested/leaf", "Value": "v", "Type": "String" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        try {
            recursiveByPath("\"TRUE\"").statusCode(200).body("Parameters.size()", equalTo(1));
            recursiveByPath("\"false\"").statusCode(200).body("Parameters.size()", equalTo(0));
            recursiveByPath("1").statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo("NUMBER_VALUE can not be converted to a Boolean"));
        } finally {
            given()
                .header("X-Amz-Target", "AmazonSSM.DeleteParameter")
                .contentType(SSM_CONTENT_TYPE)
                .body("{ \"Name\": \"/recursive-read/nested/leaf\" }")
            .when()
                .post("/")
            .then()
                .statusCode(200);
        }
    }

    private static ValidatableResponse recursiveByPath(String recursive) {
        return given()
            .header("X-Amz-Target", "AmazonSSM.GetParametersByPath")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Path\": \"/recursive-read\", \"Recursive\": " + recursive + " }")
        .when()
            .post("/")
        .then();
    }

    @Test
    @Order(7)
    void getParameters() {
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Names": ["/app/db/host", "/app/db/port", "/missing"] }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters.size()", equalTo(2))
            .body("InvalidParameters", contains("/missing"));
    }

    @Test
    @Order(8)
    void getParameterHistory() {
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameterHistory")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/app/db/host" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters.size()", greaterThanOrEqualTo(2));
    }

    @Test
    @Order(9)
    void deleteParameter() {
        given()
            .header("X-Amz-Target", "AmazonSSM.DeleteParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/app/cache/host" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify it's gone
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/app/cache/host" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ParameterNotFound"));
    }

    @Test
    @Order(10)
    void deleteParameters() {
        given()
            .header("X-Amz-Target", "AmazonSSM.DeleteParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Names": ["/app/db/host", "/app/db/port", "/missing"] }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DeletedParameters.size()", equalTo(2))
            .body("InvalidParameters", contains("/missing"));
    }

    // ── Service settings (LZA ssm-block-public-document-sharing) ──

    @Test
    @Order(11)
    void getServiceSettingDefault() {
        given()
            .header("X-Amz-Target", "AmazonSSM.GetServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "SettingId": "/ssm/documents/console/public-sharing-permission" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServiceSetting.SettingId", equalTo("/ssm/documents/console/public-sharing-permission"))
            .body("ServiceSetting.SettingValue", equalTo("Enable"))
            .body("ServiceSetting.Status", equalTo("Default"))
            .body("ServiceSetting.ARN", endsWith(":servicesetting/ssm/documents/console/public-sharing-permission"))
            .body("ServiceSetting.LastModifiedDate", notNullValue());
    }

    @Test
    @Order(12)
    void updateServiceSetting() {
        given()
            .header("X-Amz-Target", "AmazonSSM.UpdateServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "SettingId": "/ssm/documents/console/public-sharing-permission",
                    "SettingValue": "Disable"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.GetServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "SettingId": "/ssm/documents/console/public-sharing-permission" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServiceSetting.SettingValue", equalTo("Disable"))
            .body("ServiceSetting.Status", equalTo("Customized"));
    }

    @Test
    @Order(23)
    void updateServiceSettingByArn() {
        String arn = given()
            .header("X-Amz-Target", "AmazonSSM.GetServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "SettingId": "/ssm/parameter-store/high-throughput-enabled" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("ServiceSetting.ARN");

        given()
            .header("X-Amz-Target", "AmazonSSM.UpdateServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"SettingId\": \"" + arn + "\", \"SettingValue\": \"true\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.GetServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"SettingId\": \"" + arn + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServiceSetting.SettingId", equalTo("/ssm/parameter-store/high-throughput-enabled"))
            .body("ServiceSetting.ARN", equalTo(arn))
            .body("ServiceSetting.SettingValue", equalTo("true"))
            .body("ServiceSetting.Status", equalTo("Customized"));

        given()
            .header("X-Amz-Target", "AmazonSSM.ResetServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"SettingId\": \"" + arn + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServiceSetting.SettingValue", equalTo("false"))
            .body("ServiceSetting.Status", equalTo("Default"));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"SettingId\": \"" + arn.replace("high-throughput-enabled", "does-not-exist") + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("$", equalTo(Map.of("__type", "ServiceSettingNotFound")));
    }

    @Test
    @Order(13)
    void resetServiceSetting() {
        given()
            .header("X-Amz-Target", "AmazonSSM.ResetServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "SettingId": "/ssm/documents/console/public-sharing-permission" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServiceSetting.SettingValue", equalTo("Enable"))
            .body("ServiceSetting.Status", equalTo("Default"));
    }

    @Test
    @Order(14)
    void getUnknownServiceSettingReturnsError() {
        given()
            .header("X-Amz-Target", "AmazonSSM.GetServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "SettingId": "/ssm/bogus/does-not-exist" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("$", equalTo(Map.of("__type", "ServiceSettingNotFound")));
    }

    // ── SettingValue (botocore: ServiceSettingValue, required, min 1 / max 4096) ──

    @Test
    void updateServiceSetting_missingSettingValueReturnsValidationException() {
        given()
            .header("X-Amz-Target", "AmazonSSM.UpdateServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "SettingId": "/ssm/documents/console/public-sharing-permission" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void updateServiceSetting_whitespaceOnlySettingValueIsStoredVerbatim() {
        given()
            .header("X-Amz-Target", "AmazonSSM.UpdateServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "SettingId": "/ssm/parameter-store/default-parameter-tier",
                    "SettingValue": " "
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.GetServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "SettingId": "/ssm/parameter-store/default-parameter-tier" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServiceSetting.SettingValue", equalTo(" "));
    }

    @Test
    void updateServiceSetting_settingValueOverMaxLengthReturnsValidationException() {
        String tooLong = "x".repeat(4097);
        given()
            .header("X-Amz-Target", "AmazonSSM.UpdateServiceSetting")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "SettingId": "/ssm/documents/console/public-sharing-permission",
                    "SettingValue": "%s"
                }
                """.formatted(tooLong))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void serviceSettingOperations_missingSettingIdReturnsValidationException() {
        for (String target : new String[]{"GetServiceSetting", "UpdateServiceSetting", "ResetServiceSetting"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM." + target)
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    { "SettingValue": "Enable" }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
        }
    }

    // ── Issue #956: DescribePatchBaselines / GetDefaultPatchBaseline (AWS-owned predefined) ──

    @Test
    void describePatchBaselines_filteredByOwnerAndOperatingSystem() {
        given()
            .header("X-Amz-Target", "AmazonSSM.DescribePatchBaselines")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Filters": [
                        {"Key": "OWNER", "Values": ["AWS"]},
                        {"Key": "OPERATING_SYSTEM", "Values": ["AMAZON_LINUX_2"]}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("BaselineIdentities.size()", equalTo(1))
            .body("BaselineIdentities[0].BaselineName", equalTo("AWS-AmazonLinux2DefaultPatchBaseline"))
            .body("BaselineIdentities[0].OperatingSystem", equalTo("AMAZON_LINUX_2"))
            .body("BaselineIdentities[0].DefaultBaseline", equalTo(true))
            .body("BaselineIdentities[0].BaselineId", startsWith("pb-"));
    }

    @Test
    void describePatchBaselines_byNamePrefixReturnsPredefined() {
        given()
            .header("X-Amz-Target", "AmazonSSM.DescribePatchBaselines")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Filters": [
                        {"Key": "NAME_PREFIX", "Values": ["AWS-"]}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("BaselineIdentities.size()", greaterThan(1))
            .body("BaselineIdentities.BaselineName", everyItem(startsWith("AWS-")));
    }

    @Test
    void describePatchBaselines_ownerSelfReturnsEmpty() {
        given()
            .header("X-Amz-Target", "AmazonSSM.DescribePatchBaselines")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Filters": [
                        {"Key": "OWNER", "Values": ["Self"]}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("BaselineIdentities.size()", equalTo(0));
    }

    @Test
    void getDefaultPatchBaseline_windows() {
        given()
            .header("X-Amz-Target", "AmazonSSM.GetDefaultPatchBaseline")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "OperatingSystem": "WINDOWS"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("OperatingSystem", equalTo("WINDOWS"))
            .body("BaselineId", startsWith("pb-"));
    }

    @Test
    void listDocuments_unmatchedNameFilterReturnsEmptyList() {
        given()
            .header("X-Amz-Target", "AmazonSSM.ListDocuments")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Filters": [
                        {"Key": "Name", "Values": ["non-existent-doc-xyz-123"]}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DocumentIdentifiers.size()", equalTo(0))
            .body("$", not(hasKey("NextToken")));
    }

    @Test
    void documentPermission_modifyAndDescribeRoundTrip() {
        given()
            .header("X-Amz-Target", "AmazonSSM.CreateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "AwsAccelerator-SessionManagerLogging",
                    "DocumentType": "Session",
                    "Content": "{\\"schemaVersion\\":\\"1.0\\"}"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.ModifyDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "AwsAccelerator-SessionManagerLogging",
                    "PermissionType": "Share",
                    "AccountIdsToAdd": ["444444444444"]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.DescribeDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "AwsAccelerator-SessionManagerLogging",
                    "PermissionType": "Share"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AccountIds", hasItem("444444444444"))
            .body("AccountSharingInfoList[0].AccountId", equalTo("444444444444"))
            .body("AccountSharingInfoList[0].SharedDocumentVersion", notNullValue());
    }

    @Test
    void listAssociations_unmatchedInstanceFilterReturnsEmptyList() {
        given()
            .header("X-Amz-Target", "AmazonSSM.ListAssociations")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "AssociationFilterList": [
                        {"key": "InstanceId", "value": "i-nonexistent-000"}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Associations.size()", equalTo(0))
            .body("$", not(hasKey("NextToken")));
    }

    // ── Read-only list operations for resources not modeled (empty results) ──

    @Test
    void describeMaintenanceWindows_returnsEmptyList() {
        given()
            .header("X-Amz-Target", "AmazonSSM.DescribeMaintenanceWindows")
            .contentType(SSM_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("WindowIdentities.size()", equalTo(0))
            .body("$", not(hasKey("NextToken")));
    }

    @Test
    void unsupportedOperation() {
        given()
            .header("X-Amz-Target", "AmazonSSM.UnsupportedAction")
            .contentType(SSM_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("UnsupportedOperation"));
    }

    /**
     * An operation SSM's model has and Floci does not serve is answered as unsupported whatever its body holds, before
     * the body is checked against the model: CreateMaintenanceWindow with a number for a boolean.
     */
    @Test
    void anOperationNotServedIsUnsupportedWhateverItsBodyHolds() {
        given()
            .header("X-Amz-Target", "AmazonSSM.CreateMaintenanceWindow")
            .contentType(SSM_CONTENT_TYPE)
            .body("{\"AllowUnassociatedTargets\": 1}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("UnsupportedOperation"))
            .body("message", equalTo("Operation CreateMaintenanceWindow is not supported."));
    }

    @Test
    void getDocument_unknownReturnsInvalidDocument() {
        given()
            .header("X-Amz-Target", "AmazonSSM.GetDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "No-Such-Document"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidDocument"));
    }

    @Test
    void document_createGetUpdateRoundTrip() {
        try {
            // Create — mirrors LZA's session-manager-settings Lambda (DocumentType Session)
            given()
                .header("X-Amz-Target", "AmazonSSM.CreateDocument")
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "SSM-SessionManagerRunShell",
                        "DocumentType": "Session",
                        "Content": "{\\"schemaVersion\\":\\"1.0\\",\\"inputs\\":{\\"runAsEnabled\\":false}}"
                    }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("DocumentDescription.Name", equalTo("SSM-SessionManagerRunShell"))
                .body("DocumentDescription.DocumentType", equalTo("Session"))
                .body("DocumentDescription.DocumentVersion", equalTo("1"))
                .body("DocumentDescription.Status", equalTo("Active"));

            given()
                .header("X-Amz-Target", "AmazonSSM.GetDocument")
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "SSM-SessionManagerRunShell"
                    }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("Name", equalTo("SSM-SessionManagerRunShell"))
                .body("DocumentType", equalTo("Session"))
                .body("DocumentVersion", equalTo("1"))
                .body("Content", containsString("runAsEnabled"));

            // Update with changed content bumps the version
            given()
                .header("X-Amz-Target", "AmazonSSM.UpdateDocument")
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "SSM-SessionManagerRunShell",
                        "DocumentVersion": "$LATEST",
                        "Content": "{\\"schemaVersion\\":\\"1.0\\",\\"inputs\\":{\\"runAsEnabled\\":true}}"
                    }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("DocumentDescription.DocumentVersion", equalTo("2"));

            // Update with identical content fails DuplicateDocumentContent
            given()
                .header("X-Amz-Target", "AmazonSSM.UpdateDocument")
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "SSM-SessionManagerRunShell",
                        "DocumentVersion": "$LATEST",
                        "Content": "{\\"schemaVersion\\":\\"1.0\\",\\"inputs\\":{\\"runAsEnabled\\":true}}"
                    }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("DuplicateDocumentContent"));
        } finally {
            given()
                .header("X-Amz-Target", "AmazonSSM.DeleteDocument")
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    { "Name": "SSM-SessionManagerRunShell" }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(200);
        }
    }

    // ── Document parameter validation (botocore: DocumentName ^[a-zA-Z0-9_\-.]{3,128}$) ──

    @Test
    void documentOperations_blankNameReturnsValidationException() {
        for (String target : new String[]{
                "GetDocument", "DescribeDocument", "DeleteDocument",
                "CreateDocument", "UpdateDocument"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM." + target)
                .contentType(SSM_CONTENT_TYPE)
                .body("{}")
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
        }
    }

    @Test
    void documentOperations_nameViolatingPatternReturnsValidationException() {
        for (String target : new String[]{"DeleteDocument", "CreateDocument", "UpdateDocument"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM." + target)
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "/floci/test-doc",
                        "Content": "{\\"schemaVersion\\":\\"1.0\\"}"
                    }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
        }
    }

    // GetDocument/DescribeDocument model a wider Name pattern than the other five document
    // operations (botocore: ^[a-zA-Z0-9_\-.:/]{3,128}$, vs ^[a-zA-Z0-9_\-.]{3,128}$ elsewhere) —
    // DescribeDocument's own docs say Name is the document's ARN when reading a document shared
    // from another account, so the read path must accept ARN shapes even though the other five
    // reject them.
    @Test
    void getDocumentAndDescribeDocument_acceptArnShapedName() {
        for (String target : new String[]{"GetDocument", "DescribeDocument"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM." + target)
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "arn:aws:ssm:us-east-1:000000000000:document/No-Such-Document"
                    }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidDocument"));
        }
    }

    @Test
    void getDocumentAndDescribeDocument_stillRejectTrulyInvalidName() {
        for (String target : new String[]{"GetDocument", "DescribeDocument"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM." + target)
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "not a valid name!"
                    }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
        }
    }

    @Test
    void documentPermissionOperations_blankNameReturnsValidationException() {
        for (String target : new String[]{
                "ModifyDocumentPermission", "DescribeDocumentPermission"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM." + target)
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    { "PermissionType": "Share" }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
        }
    }

    @Test
    void createDocument_missingContentReturnsValidationException() {
        given()
            .header("X-Amz-Target", "AmazonSSM.CreateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "Floci-Missing-Content-Doc" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void createDocument_nonTextContentReturnsValidationException() {
        given()
            .header("X-Amz-Target", "AmazonSSM.CreateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Floci-Object-Content-Doc",
                    "Content": {"schemaVersion": "2.2", "mainSteps": []}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void updateDocument_missingContentReturnsValidationExceptionWithoutErasingExistingContent() {
        given()
            .header("X-Amz-Target", "AmazonSSM.CreateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Floci-Update-Missing-Content-Doc",
                    "Content": "{\\"schemaVersion\\":\\"1.0\\"}"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.UpdateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "Floci-Update-Missing-Content-Doc" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "Floci-Update-Missing-Content-Doc" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Content", containsString("schemaVersion"));
    }

    // ── PermissionType (botocore: required, enum with the single value "Share") ──

    @Test
    void documentPermissionOperations_rejectUnsupportedPermissionType() {
        for (String target : new String[]{
                "ModifyDocumentPermission", "DescribeDocumentPermission"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM." + target)
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "Doc-That-Was-Never-Created",
                        "PermissionType": "Own"
                    }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidPermissionType"));
        }
    }

    @Test
    void documentPermissionOperations_missingPermissionTypeIsRejected() {
        for (String target : new String[]{
                "ModifyDocumentPermission", "DescribeDocumentPermission"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM." + target)
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    { "Name": "Doc-That-Was-Never-Created" }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
        }
    }

    @Test
    void deleteDocument_clearsSharePermissionsSoARecreatedDocumentStartsUnshared() {
        given()
            .header("X-Amz-Target", "AmazonSSM.CreateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Floci-Recreated-Shared-Doc",
                    "Content": "{\\"schemaVersion\\":\\"1.0\\"}"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.ModifyDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Floci-Recreated-Shared-Doc",
                    "PermissionType": "Share",
                    "AccountIdsToAdd": ["444444444444"]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.DeleteDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "Floci-Recreated-Shared-Doc" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.CreateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Floci-Recreated-Shared-Doc",
                    "Content": "{\\"schemaVersion\\":\\"1.0\\"}"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.DescribeDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Floci-Recreated-Shared-Doc",
                    "PermissionType": "Share"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AccountIds", empty());
    }

    // ── Permission ops agree with the document store (botocore models InvalidDocument) ──

    @Test
    void documentPermissionOperations_unknownDocumentReturnsInvalidDocument() {
        for (String target : new String[]{
                "ModifyDocumentPermission", "DescribeDocumentPermission"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM." + target)
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "Doc-That-Was-Never-Created",
                        "PermissionType": "Share",
                        "AccountIdsToAdd": ["444444444444"]
                    }
                    """)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidDocument"));
        }
    }

    /**
     * Only the document's owner may share it. Ownership is the storage partition:
     * the document store is account-aware, so another account's ModifyDocumentPermission
     * cannot resolve the document and gets InvalidDocument — AWS's own answer for a
     * document the caller cannot see.
     */
    @Test
    void modifyDocumentPermission_otherAccountCannotShareOwnersDocument() {
        String ownerAuth = "AWS4-HMAC-SHA256 Credential=000000000001/20260215/us-east-1/ssm/aws4_request,"
                + " SignedHeaders=host, Signature=abc";
        String otherAuth = "AWS4-HMAC-SHA256 Credential=000000000002/20260215/us-east-1/ssm/aws4_request,"
                + " SignedHeaders=host, Signature=abc";

        given()
            .header("Authorization", ownerAuth)
            .header("X-Amz-Target", "AmazonSSM.CreateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Owner-Only-Document",
                    "DocumentType": "Session",
                    "Content": "{\\"schemaVersion\\":\\"1.0\\"}"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("Authorization", otherAuth)
            .header("X-Amz-Target", "AmazonSSM.ModifyDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Owner-Only-Document",
                    "PermissionType": "Share",
                    "AccountIdsToAdd": ["444444444444"]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidDocument"));

        // …and the owner's own share state is untouched.
        given()
            .header("Authorization", ownerAuth)
            .header("X-Amz-Target", "AmazonSSM.DescribeDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Owner-Only-Document",
                    "PermissionType": "Share"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AccountIds", not(hasItem("444444444444")));
    }

    // ── DocumentType (botocore: enum, 17 values) ──

    @Test
    void createDocument_rejectsAnUnmodelledDocumentType() {
        given()
            .header("X-Amz-Target", "AmazonSSM.CreateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Bad-Document-Type",
                    "DocumentType": "NotADocumentType",
                    "Content": "{\\"schemaVersion\\":\\"1.0\\"}"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        // The rejected document must not have been stored.
        given()
            .header("X-Amz-Target", "AmazonSSM.GetDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "Bad-Document-Type" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidDocument"));
    }

    @Test
    void createDocument_acceptsEveryModelledDocumentType() {
        String[] documentTypes = {
                "Command", "Policy", "Automation", "Session", "Package",
                "ApplicationConfiguration", "ApplicationConfigurationSchema", "DeploymentStrategy",
                "ChangeCalendar", "Automation.ChangeTemplate", "ProblemAnalysis",
                "ProblemAnalysisTemplate", "CloudFormation", "ConformancePackTemplate",
                "QuickSetup", "ManualApprovalPolicy", "AutoApprovalPolicy"};
        for (int i = 0; i < documentTypes.length; i++) {
            given()
                .header("X-Amz-Target", "AmazonSSM.CreateDocument")
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    {
                        "Name": "Modelled-Type-%d",
                        "DocumentType": "%s",
                        "Content": "{\\"schemaVersion\\":\\"1.0\\",\\"n\\":%d}"
                    }
                    """.formatted(i, documentTypes[i], i))
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("DocumentDescription.DocumentType", equalTo(documentTypes[i]));
        }
    }

    @Test
    void modifyDocumentPermission_nonListAccountIdsToAddIsRefusedBeforeItIsRead() {
        createSharableDocument("Non-List-Account-Ids-Document");

        given()
            .header("X-Amz-Target", "AmazonSSM.ModifyDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Non-List-Account-Ids-Document",
                    "PermissionType": "Share",
                    "AccountIdsToAdd": "444444444444"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            // The body check refuses a scalar where the model gives a list, before the handler reads it.
            .body("__type", equalTo("SerializationException"))
            .body("message", equalTo("Expected list or null"));

        // Nothing may have been shared — the scalar must not be silently treated as empty.
        given()
            .header("X-Amz-Target", "AmazonSSM.DescribeDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "Non-List-Account-Ids-Document", "PermissionType": "Share" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AccountIds", empty());
    }

    // ── AccountIdsToAdd/Remove (botocore: list max 20, member (?i)all|[0-9]{12}) ──

    @Test
    void modifyDocumentPermission_rejectsAnAccountIdThatIsNotAnAccountId() {
        createSharableDocument("Bad-Account-Id-Document");

        given()
            .header("X-Amz-Target", "AmazonSSM.ModifyDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Bad-Account-Id-Document",
                    "PermissionType": "Share",
                    "AccountIdsToAdd": ["not-an-account"]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        // Nothing may have been shared.
        given()
            .header("X-Amz-Target", "AmazonSSM.DescribeDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "Bad-Account-Id-Document", "PermissionType": "Share" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AccountIds", not(hasItem("not-an-account")));
    }

    /** The model spells the wildcard {@code (?i)all}, so "all" and "All" are both account ids. */
    @Test
    void modifyDocumentPermission_acceptsTheAllWildcard() {
        createSharableDocument("All-Wildcard-Document");

        given()
            .header("X-Amz-Target", "AmazonSSM.ModifyDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "All-Wildcard-Document",
                    "PermissionType": "Share",
                    "AccountIdsToAdd": ["All"]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void modifyDocumentPermission_rejectsMoreThanTwentyAccountIds() {
        createSharableDocument("Too-Many-Accounts-Document");

        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < 21; i++) {
            ids.append(i == 0 ? "" : ",").append("\"%012d\"".formatted(100000000000L + i));
        }

        given()
            .header("X-Amz-Target", "AmazonSSM.ModifyDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "Too-Many-Accounts-Document",
                    "PermissionType": "Share",
                    "AccountIdsToAdd": [%s]
                }
                """.formatted(ids))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    // ── ModifyDocumentPermission: at least one of AccountIdsToAdd/AccountIdsToRemove
    // required (botocore: documented on both members, not a JSON `required` or shape
    // constraint — "You must specify a value for this parameter or the
    // AccountIdsToRemove/AccountIdsToAdd parameter.") ──

    @Test
    void modifyDocumentPermission_neitherAccountListSpecifiedReturnsValidationException() {
        createSharableDocument("No-Account-Lists-Document");

        given()
            .header("X-Amz-Target", "AmazonSSM.ModifyDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "No-Account-Lists-Document",
                    "PermissionType": "Share"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        given()
            .header("X-Amz-Target", "AmazonSSM.DescribeDocumentPermission")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "No-Account-Lists-Document", "PermissionType": "Share" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AccountIds", empty());
    }

    @Test
    @Order(15)
    void publicAmiParametersResolveWithoutSetup() {
        String al2023 = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64";

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "%s" }
                """.formatted(al2023))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Name", equalTo(al2023))
            .body("Parameter.Value", equalTo("ami-0abcdef1234567891"))
            .body("Parameter.Type", equalTo("String"))
            .body("Parameter.Version", equalTo(1))
            .body("Parameter.ARN", equalTo("arn:aws:ssm:us-east-1::parameter" + al2023));

        String al2023Arm64 = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64";

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "%s" }
                """.formatted(al2023Arm64))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Name", equalTo(al2023Arm64))
            .body("Parameter.Value", equalTo("ami-amazonlinux2023-arm64"))
            .body("Parameter.Type", equalTo("String"))
            .body("Parameter.Version", equalTo(1))
            .body("Parameter.ARN", equalTo("arn:aws:ssm:us-east-1::parameter" + al2023Arm64));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Names": ["%s", "/aws/service/ami-amazon-linux-latest/no-such-variant"] }
                """.formatted(al2023))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters.Name", contains(al2023))
            .body("InvalidParameters", contains("/aws/service/ami-amazon-linux-latest/no-such-variant"));

        String eksOptimizedAmi = "/aws/service/eks/optimized-ami/1.31/amazon-linux-2023/x86_64/standard/recommended/image_id";

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "%s" }
                """.formatted(eksOptimizedAmi))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Name", equalTo(eksOptimizedAmi))
            .body("Parameter.Value", equalTo("ami-0abcdef1234567891"))
            .body("Parameter.Type", equalTo("String"))
            .body("Parameter.Version", equalTo(1))
            .body("Parameter.ARN", equalTo("arn:aws:ssm:us-east-1::parameter" + eksOptimizedAmi));

        String ecsRecommended = "/aws/service/ecs/optimized-ami/amazon-linux-2023/recommended";
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "%s" }
                """.formatted(ecsRecommended))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Value", containsString("\"image_id\":\"ami-0abcdef1234567891\""));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Names": ["%s", "%s/image_id"] }
                """.formatted(ecsRecommended, ecsRecommended))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters.Name", hasItems(ecsRecommended, ecsRecommended + "/image_id"));

        String ecsArm64Recommended =
                "/aws/service/ecs/optimized-ami/amazon-linux-2023/arm64/recommended";
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "%s" }
                """.formatted(ecsArm64Recommended))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Value", containsString("\"image_id\":\"ami-amazonlinux2023-arm64\""));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Names": ["%s/image_name", "%s/image_id"] }
                """.formatted(ecsRecommended, ecsArm64Recommended))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("InvalidParameters", empty())
            .body("Parameters.Value", hasItems(
                    "al2023-ami-2023.0.20230315.0-kernel-6.1-x86_64", "ami-amazonlinux2023-arm64"));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParametersByPath")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Path": "%s" }
                """.formatted(ecsArm64Recommended))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters.Name", hasItems(ecsArm64Recommended + "/image_name",
                    ecsArm64Recommended + "/os", ecsArm64Recommended + "/schema_version"));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParametersByPath")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Path": "/aws/service/ami-amazon-linux-latest" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters.Name", hasItems(al2023, al2023Arm64,
                    "/aws/service/ami-amazon-linux-latest/amzn2-ami-hvm-x86_64-gp2"));

        given()
            .header("X-Amz-Target", "AmazonSSM.DescribeParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters.Name", not(hasItem(al2023)));
    }

    @Test
    @Order(16)
    void putParameterRejectsReservedPrefixes() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64",
                    "Value": "ami-mine",
                    "Type": "String",
                    "Overwrite": true
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", containsString("can't be prefixed with \"aws\" or \"ssm\""));

        // Only the aws and ssm path segments are reserved, so a CloudFormation-generated name
        // for a stack called ssm-auto-stack still writes.
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "ssm-auto-stack-Param-ABC123", "Value": "ok", "Type": "String" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Version", equalTo(1));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Value", equalTo("ami-0abcdef1234567891"));
    }

    private static void createSharableDocument(String name) {
        given()
            .header("X-Amz-Target", "AmazonSSM.CreateDocument")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "%s",
                    "DocumentType": "Session",
                    "Content": "{\\"schemaVersion\\":\\"1.0\\",\\"doc\\":\\"%s\\"}"
                }
                """.formatted(name, name))
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(17)
    void putParameterWithTagsAndListTagsForResource() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "/demo/tagged-param",
                    "Value": "hello",
                    "Type": "String",
                    "Tags": [
                        {"Key": "Project", "Value": "demo"},
                        {"Key": "Env", "Value": "test"}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Version", equalTo(1));

        given()
            .header("X-Amz-Target", "AmazonSSM.ListTagsForResource")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "ResourceType": "Parameter",
                    "ResourceId": "/demo/tagged-param"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TagList", hasSize(2))
            .body("TagList.find { it.Key == 'Project' }.Value", equalTo("demo"))
            .body("TagList.find { it.Key == 'Env' }.Value", equalTo("test"));
    }

    @Test
    @Order(18)
    void putParameterOverwritePreservesExistingTags() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "/demo/tagged-param",
                    "Value": "world",
                    "Type": "String",
                    "Overwrite": true
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Version", equalTo(2));

        given()
            .header("X-Amz-Target", "AmazonSSM.ListTagsForResource")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "ResourceType": "Parameter",
                    "ResourceId": "/demo/tagged-param"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TagList", hasSize(2))
            .body("TagList.find { it.Key == 'Project' }.Value", equalTo("demo"));
    }

    @Test
    @Order(19)
    void putParameterOverwriteWithTagsReturns400() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "Name": "/demo/tagged-param",
                    "Value": "updated",
                    "Type": "String",
                    "Overwrite": true,
                    "Tags": [
                        {"Key": "Project", "Value": "demo2"}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void addTagsToResourceWithAKeyOutsideTheAwsPatternReturns400BeforeTheLookup() {
        given()
            .header("X-Amz-Target", "AmazonSSM.AddTagsToResource")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                {
                    "ResourceType": "Parameter",
                    "ResourceId": "/demo/no-such-param-for-tag-validation",
                    "Tags": [
                        {"Key": "a,b", "Value": "x"}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'tags.1.member.key' failed to"
                    + " satisfy constraint: Member must satisfy regular expression pattern:"
                    + " ^([\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*)$"));
    }

    @Test
    @Order(20)
    void describeParametersAppliesParameterFilters() {
        putFilterFixture("/dpf/prod/db", "String", "");
        putFilterFixture("/dpf/prod/api/key", "SecureString", "");
        putFilterFixture("/dpf/dev/db", "String", ", \"Tags\": [{\"Key\": \"Team\", \"Value\": \"core\"}]");

        describeParameters("""
                { "ParameterFilters": [{ "Key": "Path", "Values": ["/dpf/prod"] }] }
                """)
            .body("Parameters.Name", contains("/dpf/prod/db"));

        describeParameters("""
                { "ParameterFilters": [{ "Key": "Path", "Option": "Recursive", "Values": ["/dpf/prod"] }] }
                """)
            .body("Parameters.Name", containsInAnyOrder("/dpf/prod/db", "/dpf/prod/api/key"));

        describeParameters("""
                { "ParameterFilters": [
                    { "Key": "Name", "Option": "BeginsWith", "Values": ["/dpf/"] },
                    { "Key": "Type", "Values": ["SecureString"] }
                ] }
                """)
            .body("Parameters.Name", contains("/dpf/prod/api/key"));

        describeParameters("""
                { "ParameterFilters": [{ "Key": "tag:Team", "Values": ["core"] }] }
                """)
            .body("Parameters.Name", contains("/dpf/dev/db"));

        describeParameters("""
                { "Filters": [{ "Key": "Name", "Values": ["/dpf/dev/db"] }] }
                """)
            .body("Parameters.Name", contains("/dpf/dev/db"));
    }

    @Test
    @Order(21)
    void describeParametersPagesWithMaxResultsAndNextToken() {
        String filter = "\"ParameterFilters\": [{ \"Key\": \"Name\", \"Option\": \"BeginsWith\", \"Values\": [\"/dpf/\"] }]";

        String token = describeParameters("{ " + filter + ", \"MaxResults\": 2 }")
            .body("Parameters.Name", contains("/dpf/dev/db", "/dpf/prod/api/key"))
            .body("NextToken", notNullValue())
            .extract().path("NextToken");

        describeParameters("{ " + filter + ", \"MaxResults\": 2, \"NextToken\": \"" + token + "\" }")
            .body("Parameters.Name", contains("/dpf/prod/db"))
            .body("NextToken", nullValue());
    }

    @Test
    @Order(22)
    void describeParametersRejectsUnsupportedFilters() {
        describeParametersError("""
                { "ParameterFilters": [{ "Key": "Label", "Values": ["prod"] }] }
                """, "InvalidFilterKey");
        describeParametersError("""
                { "ParameterFilters": [{ "Key": "Type", "Option": "Contains", "Values": ["String"] }] }
                """, "InvalidFilterOption");
        describeParametersError("""
                { "ParameterFilters": [{ "Key": "Path", "Values": ["dpf"] }] }
                """, "InvalidFilterValue");
        describeParametersError("{ \"MaxResults\": 51 }", "ValidationException");
    }

    @Test
    void parameterArn_hasParameterSlashAndAddressesTagOperations() {
        String suffix = Long.toString(System.nanoTime());
        String plain = "arn-plain-" + suffix;
        String nested = "/arn/nested-" + suffix;
        putFilterFixture(plain, "String", "");
        putFilterFixture(nested, "String", "");

        String plainArn = parameterArn(plain, ":parameter/" + plain);
        parameterArn(nested, ":parameter" + nested);

        given()
            .header("X-Amz-Target", "AmazonSSM.AddTagsToResource")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "ResourceType": "Parameter", "ResourceId": "%s", "Tags": [{"Key": "env", "Value": "dev"}] }
                """.formatted(plainArn))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.ListTagsForResource")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "ResourceType": "Parameter", "ResourceId": "%s" }
                """.formatted(plainArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TagList", hasSize(1))
            .body("TagList[0].Key", equalTo("env"))
            .body("TagList[0].Value", equalTo("dev"));

        given()
            .header("X-Amz-Target", "AmazonSSM.DeleteParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Names\": [\"" + plain + "\", \"" + nested + "\"] }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DeletedParameters", hasSize(2));
    }

    @Test
    void taggingRefusesAResourceTypeWhoseTagsAreNotKept() {
        String name = "tag-type-" + System.nanoTime();
        putFilterFixture(name, "String", "");

        given()
            .header("X-Amz-Target", "AmazonSSM.AddTagsToResource")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "ResourceType": "MaintenanceWindow", "ResourceId": "%s", "Tags": [{"Key": "env", "Value": "dev"}] }
                """.formatted(name))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidResourceType"));

        given()
            .header("X-Amz-Target", "AmazonSSM.ListTagsForResource")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "ResourceType": "Bucket", "ResourceId": "%s" }
                """.formatted(name))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", containsString("'resourceType'"));

        given()
            .header("X-Amz-Target", "AmazonSSM.RemoveTagsFromResource")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "ResourceId": "%s", "TagKeys": ["env"] }
                """.formatted(name))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", containsString("'resourceType'"));

        given()
            .header("X-Amz-Target", "AmazonSSM.DeleteParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Name\": \"" + name + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void getParametersByPathRefusesARequestWithoutAPath() {
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParametersByPath")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Recursive\": true }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", containsString("'path'"));
    }

    private String parameterArn(String name, String expectedArnSuffix) {
        return given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Name\": \"" + name + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.ARN", endsWith(expectedArnSuffix))
            .extract().path("Parameter.ARN");
    }

    @Test
    void describeParametersReturnsKeyIdAllowedPatternTierAndPolicies() {
        String policy = "{\\\"Type\\\":\\\"Expiration\\\",\\\"Version\\\":\\\"1.0\\\","
                + "\\\"Attributes\\\":{\\\"Timestamp\\\":\\\"2099-01-01T00:00:00.000Z\\\"}}";
        putFilterFixture("/attr/secure", "SecureString", ", \"KeyId\": \"alias/custom\", \"AllowedPattern\": \"^v$\","
                + " \"Tier\": \"Advanced\", \"Policies\": \"[" + policy + "]\"");
        putFilterFixture("/attr/default-key", "SecureString", "");
        putFilterFixture("/attr/plain", "String", "");

        String policyText = describeParameters("""
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/attr/secure"] }] }
                """)
            .body("Parameters[0].KeyId", equalTo("alias/custom"))
            .body("Parameters[0].AllowedPattern", equalTo("^v$"))
            .body("Parameters[0].Tier", equalTo("Advanced"))
            .body("Parameters[0].Policies", hasSize(1))
            .body("Parameters[0].Policies[0].PolicyType", equalTo("Expiration"))
            .body("Parameters[0].Policies[0].PolicyStatus", equalTo("Pending"))
            .extract().path("Parameters[0].Policies[0].PolicyText");
        assertEquals("2099-01-01T00:00:00.000Z", JsonPath.from(policyText).getString("Attributes.Timestamp"));

        describeParameters("""
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/attr/default-key"] }] }
                """)
            .body("Parameters[0].KeyId", equalTo("alias/aws/ssm"))
            .body("Parameters[0].Tier", equalTo("Standard"))
            .body("Parameters[0]", not(hasKey("AllowedPattern")))
            .body("Parameters[0]", not(hasKey("Policies")));
        describeParameters("""
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/attr/plain"] }] }
                """)
            .body("Parameters[0]", not(hasKey("KeyId")))
            .body("Parameters[0].Tier", equalTo("Standard"));

        // The stored tier and key, not the defaults, are what the filters see.
        describeParameters("""
                { "ParameterFilters": [
                    { "Key": "Name", "Option": "BeginsWith", "Values": ["/attr/"] },
                    { "Key": "Tier", "Values": ["Advanced"] }
                ] }
                """)
            .body("Parameters.Name", contains("/attr/secure"));
        describeParameters("""
                { "ParameterFilters": [
                    { "Key": "Name", "Option": "BeginsWith", "Values": ["/attr/"] },
                    { "Key": "KeyId", "Values": ["alias/custom"] }
                ] }
                """)
            .body("Parameters.Name", contains("/attr/secure"));

        // An overwrite that omits Tier keeps the Advanced tier.
        putFilterFixture("/attr/secure", "SecureString", ", \"Overwrite\": true");
        describeParameters("""
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/attr/secure"] }] }
                """)
            .body("Parameters[0].Version", equalTo(2))
            .body("Parameters[0].Tier", equalTo("Advanced"));
    }

    @Test
    void putParameterIntelligentTieringResolvesToAdvancedOnlyWhenNeeded() {
        putFilterFixture("/attr-it/small", "String", ", \"Tier\": \"Intelligent-Tiering\"");
        putFilterFixture("/attr-it/policy", "String", ", \"Tier\": \"Intelligent-Tiering\", \"Policies\":"
                + " \"[{\\\"Type\\\":\\\"NoChangeNotification\\\",\\\"Version\\\":\\\"1.0\\\","
                + "\\\"Attributes\\\":{\\\"After\\\":\\\"30\\\",\\\"Unit\\\":\\\"Days\\\"}}]\"");
        describeParameters("""
                { "ParameterFilters": [{ "Key": "Path", "Values": ["/attr-it"] }] }
                """)
            .body("Parameters.find { it.Name == '/attr-it/small' }.Tier", equalTo("Standard"))
            .body("Parameters.find { it.Name == '/attr-it/policy' }.Tier", equalTo("Advanced"));
    }

    @Test
    void putParameterIntelligentTieringCutsOverAbove4096Utf8Bytes() {
        // An e-acute is one char but two UTF-8 bytes, so the multibyte values sit under 4096 chars.
        putIntelligentTiering("/attr-it-size/ascii-4096", "a".repeat(4096));
        putIntelligentTiering("/attr-it-size/ascii-4097", "a".repeat(4097));
        putIntelligentTiering("/attr-it-size/utf8-4096", "\\u00e9".repeat(2048));
        putIntelligentTiering("/attr-it-size/utf8-4098", "\\u00e9".repeat(2049));
        describeParameters("""
                { "ParameterFilters": [{ "Key": "Path", "Values": ["/attr-it-size"] }] }
                """)
            .body("Parameters.find { it.Name == '/attr-it-size/ascii-4096' }.Tier", equalTo("Standard"))
            .body("Parameters.find { it.Name == '/attr-it-size/ascii-4097' }.Tier", equalTo("Advanced"))
            .body("Parameters.find { it.Name == '/attr-it-size/utf8-4096' }.Tier", equalTo("Standard"))
            .body("Parameters.find { it.Name == '/attr-it-size/utf8-4098' }.Tier", equalTo("Advanced"));
    }

    @Test
    void putParameterIntelligentTieringOverwriteKeepsAnAdvancedParameterAdvanced() {
        putFilterFixture("/attr-it-keep/p", "String", ", \"Tier\": \"Advanced\"");
        putFilterFixture("/attr-it-keep/p", "String", ", \"Tier\": \"Intelligent-Tiering\", \"Overwrite\": true");
        describeParameters("""
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/attr-it-keep/p"] }] }
                """)
            .body("Parameters[0].Version", equalTo(2))
            .body("Parameters[0].Tier", equalTo("Advanced"));
    }

    @Test
    void putParameterRejectsATierOutsideTheEnumAndStoresNothing() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/attr-bad-tier/p", "Value": "v", "Type": "String", "Tier": "Premium" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", containsString("Value 'Premium' at 'tier'"));
        describeParameters("""
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/attr-bad-tier/p"] }] }
                """)
            .body("Parameters", hasSize(0));
    }

    private static final String STANDARD_TOO_LARGE = "Standard tier parameters support a maximum parameter value of"
            + " 4096 characters. To create a larger parameter value, upgrade the parameter to use the"
            + " advanced-parameter tier. For more information, see"
            + " https://docs.aws.amazon.com/systems-manager/latest/userguide/"
            + "parameter-store-advanced-parameters.html";
    private static final String ADVANCED_TOO_LARGE = "The specified parameter value is too large."
            + " Advanced-tier parameters support a maximum parameter value of 8192 characters.";

    static Stream<Arguments> valuesOverTheTierLimit() {
        return Stream.of(
                Arguments.of("", 4097, STANDARD_TOO_LARGE),
                Arguments.of(", \"Tier\": \"Standard\"", 4097, STANDARD_TOO_LARGE),
                Arguments.of(", \"Tier\": \"Advanced\"", 8193, ADVANCED_TOO_LARGE),
                Arguments.of(", \"Tier\": \"Intelligent-Tiering\"", 8193,
                        ADVANCED_TOO_LARGE));
    }

    @ParameterizedTest
    @MethodSource("valuesOverTheTierLimit")
    void putParameterRejectsAValueOverTheTierLimitAndStoresNothing(String tier, int length, String message) {
        String name = "/tier-limit/" + UUID.randomUUID();
        putSizedValue(name, tier, length)
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(message));
        describeParameters("{ \"ParameterFilters\": [{ \"Key\": \"Name\", \"Values\": [\"" + name + "\"] }] }")
            .body("Parameters", hasSize(0));
    }

    @ParameterizedTest
    @MethodSource("valuesAtTheTierLimit")
    void putParameterAcceptsAValueAtTheTierLimit(String tier, int length) {
        putSizedValue("/tier-limit-ok/" + UUID.randomUUID(), tier, length).statusCode(200);
    }

    static Stream<Arguments> valuesAtTheTierLimit() {
        return Stream.of(
                Arguments.of("", 4096),
                Arguments.of(", \"Tier\": \"Advanced\"", 8192),
                Arguments.of(", \"Tier\": \"Intelligent-Tiering\"", 8192));
    }

    private ValidatableResponse putSizedValue(String name, String extra, int length) {
        return given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Name\": \"" + name + "\", \"Value\": \"" + "a".repeat(length)
                    + "\", \"Type\": \"String\"" + extra + " }")
        .when()
            .post("/")
        .then();
    }

    @Test
    void putParameterRejectsANameOutsideTheParameterNameSyntaxAndStoresNothing() {
        for (String name : List.of("/name-syntax/db:secret", "/name-syntax/db secret", "/name-syntax/db\\t",
                "\\u00a0/name-syntax/db")) {
            String exactNameFilter = """
                    {
                      "ParameterFilters": [
                        {
                          "Key": "Name",
                          "Option": "Equals",
                          "Values": ["%s"]
                        }
                      ]
                    }
                    """.formatted(name);
            describeParameters(exactNameFilter)
                .body("Parameters", hasSize(0))
                .body("NextToken", nullValue());
            given()
                .header("X-Amz-Target", "AmazonSSM.PutParameter")
                .contentType(SSM_CONTENT_TYPE)
                .body("{ \"Name\": \"" + name + "\", \"Value\": \"v\", \"Type\": \"String\" }")
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Parameter name: can't be prefixed with \"aws\" or \"ssm\" "
                        + "(case-insensitive). If formed as a path, it can consist of sub-paths divided by slash "
                        + "symbol; each sub-path can be formed as a mix of letters, numbers and the following 3 "
                        + "symbols .-_"));
            given()
                .header("X-Amz-Target", "AmazonSSM.GetParameter")
                .contentType(SSM_CONTENT_TYPE)
                .body("{ \"Name\": \"" + name + "\" }")
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo(name.contains(" ") ? "ValidationException" : "ParameterNotFound"));
            describeParameters(exactNameFilter)
                .body("Parameters", hasSize(0))
                .body("NextToken", nullValue());
        }
    }

    @Test
    void putParameterStoresANameWithoutItsSurroundingSpaces() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Name\": \" /name-spaces/db \", \"Value\": \"v\", \"Type\": \"String\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Version", equalTo(1));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Name\": \"/name-spaces/db\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Name", equalTo("/name-spaces/db"))
            .body("Parameter.Value", equalTo("v"));
    }

    @Test
    void aDoubleSlashArnDoesNotReadTheParameterUnderOneSlash() {
        String name = "/double-slash-" + UUID.randomUUID();
        String doubleSlashArn = "arn:aws:ssm:us-east-1:000000000000:parameter/" + name;
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Name\": \"" + name + "\", \"Value\": \"v\", \"Type\": \"String\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        for (String selected : List.of(doubleSlashArn, doubleSlashArn + ":1")) {
            given()
                .header("X-Amz-Target", "AmazonSSM.GetParameter")
                .contentType(SSM_CONTENT_TYPE)
                .body("{ \"Name\": \"" + selected + "\" }")
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("__type", equalTo("ParameterNotFound"));
            given()
                .header("X-Amz-Target", "AmazonSSM.GetParameters")
                .contentType(SSM_CONTENT_TYPE)
                .body("{ \"Names\": [\"" + selected + "\"] }")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("Parameters", hasSize(0))
                .body("InvalidParameters", contains(selected));
        }
    }

    private void putIntelligentTiering(String name, String jsonEscapedValue) {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Name\": \"" + name + "\", \"Value\": \"" + jsonEscapedValue
                    + "\", \"Type\": \"String\", \"Tier\": \"Intelligent-Tiering\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void putParameterRejectsAValueOutsideAllowedPattern() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/attr/pattern", "Value": "nope", "Type": "String", "AllowedPattern": "^v$" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ParameterPatternMismatchException"));
    }

    @Test
    void putParameterTreatsAnEmptyAllowedPatternAsNoPattern() {
        putFilterFixture("/attr/empty-pattern", "String", ", \"AllowedPattern\": \"\"");
        describeParameters("""
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/attr/empty-pattern"] }] }
                """)
            .body("Parameters[0].Version", equalTo(1))
            .body("Parameters[0]", not(hasKey("AllowedPattern")));
    }

    @Test
    void putParameterOverwriteKeepsPoliciesUntilNewOrEmptyPoliciesAreSent() {
        putFilterFixture("/pol/keep", "String", ", \"Tier\": \"Advanced\", \"Policies\":"
                + " \"[{\\\"Type\\\":\\\"NoChangeNotification\\\",\\\"Version\\\":\\\"1.0\\\","
                + "\\\"Attributes\\\":{\\\"After\\\":\\\"30\\\",\\\"Unit\\\":\\\"Days\\\"}}]\"");
        String byName = """
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/pol/keep"] }] }
                """;

        putFilterFixture("/pol/keep", "String", ", \"Overwrite\": true");
        describeParameters(byName)
            .body("Parameters[0].Version", equalTo(2))
            .body("Parameters[0].Policies.PolicyType", contains("NoChangeNotification"));

        putFilterFixture("/pol/keep", "String", ", \"Overwrite\": true, \"Policies\": \"[]\"");
        describeParameters(byName)
            .body("Parameters[0].Version", equalTo(3))
            .body("Parameters[0]", not(hasKey("Policies")));
    }

    @Test
    void putParameterRejectsMalformedAllowedPattern() {
        putParameterError("""
                { "Name": "/pol/bad-pattern", "Value": "v", "Type": "String", "AllowedPattern": "[" }
                """, "InvalidAllowedPatternException");
    }

    @Test
    void putParameterBoundsCatastrophicAllowedPatternBacktracking() {
        // Nested groups defeat the JDK's loop memoization; unbounded, this match runs for hours.
        String body = "{ \"Name\": \"/pol/redos\", \"Value\": \"" + "a".repeat(40)
                + "!\", \"Type\": \"String\", \"AllowedPattern\": \"^((a+)+)+$\" }";
        assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> putParameterError(body, "InvalidAllowedPatternException"));
    }

    @Test
    void putParameterRejectsAllowedPatternOver1024Chars() {
        putParameterError("{ \"Name\": \"/pol/long-pattern\", \"Value\": \"a\", \"Type\": \"String\","
                + " \"AllowedPattern\": \"" + "a".repeat(1025) + "\" }", "ValidationException");
    }

    @Test
    void putParameterRejectsPoliciesThatAreNotAJsonArray() {
        putParameterError("""
                { "Name": "/pol/bad-policies", "Value": "v", "Type": "String", "Policies": "{}" }
                """, "ValidationException");
    }

    @Test
    void putParameterTreatsEmptyOptionalFieldsAsAbsent() {
        // Terraform's aws_ssm_parameter sends every optional field, unset ones as "".
        putFilterFixture("/empty/plain", "String",
                ", \"AllowedPattern\": \"\", \"Tier\": \"\", \"Policies\": \"\"");
        putFilterFixture("/empty/secure", "SecureString", ", \"KeyId\": \"\", \"AllowedPattern\": \"\"");

        describeParameters("""
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/empty/plain"] }] }
                """)
            .body("Parameters[0]", not(hasKey("AllowedPattern")))
            .body("Parameters[0]", not(hasKey("Policies")))
            .body("Parameters[0].Tier", equalTo("Standard"));
        describeParameters("""
                { "ParameterFilters": [{ "Key": "Name", "Values": ["/empty/secure"] }] }
                """)
            .body("Parameters[0].KeyId", equalTo("alias/aws/ssm"))
            .body("Parameters[0]", not(hasKey("AllowedPattern")));
    }

    private void putParameterError(String body, String errorType) {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo(errorType));
    }

    private void putFilterFixture(String name, String type, String extra) {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Name\": \"" + name + "\", \"Value\": \"v\", \"Type\": \"" + type + "\"" + extra + " }")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void getParameterWithVersionAndLabelSelectors() {
        for (String value : new String[] {"key1", "key2"}) {
            given()
                .header("X-Amz-Target", "AmazonSSM.PutParameter")
                .contentType(SSM_CONTENT_TYPE)
                .body("""
                    { "Name": "/selector/param", "Value": "%s", "Type": "SecureString", "Overwrite": true }
                    """.formatted(value))
            .when()
                .post("/")
            .then()
                .statusCode(200);
        }
        given()
            .header("X-Amz-Target", "AmazonSSM.LabelParameterVersion")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/selector/param", "ParameterVersion": 1, "Labels": ["previous", "2", "aws:reserved"] }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ParameterVersion", equalTo(1))
            .body("InvalidLabels", containsInAnyOrder("2", "aws:reserved"));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/selector/param:1", "WithDecryption": true }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Name", equalTo("/selector/param"))
            .body("Parameter.Selector", equalTo(":1"))
            .body("Parameter.Value", equalTo("key1"))
            .body("Parameter.Version", equalTo(1));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/selector/param:2", "WithDecryption": true }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Name", equalTo("/selector/param"))
            .body("Parameter.Selector", equalTo(":2"))
            .body("Parameter.Value", equalTo("key2"))
            .body("Parameter.Version", equalTo(2));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/selector/param:previous" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.Selector", equalTo(":previous"))
            .body("Parameter.Version", equalTo(1));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/selector/param:9" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ParameterVersionNotFound"));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Names": ["/selector/param:1", "/selector/param:9"], "WithDecryption": true }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters.Value", contains("key1"))
            .body("InvalidParameters", contains("/selector/param:9"));
    }

    @Test
    void labelParameterVersion_validationErrors() {
        String prefix = "1 validation error detected: ";
        String memberRange = "Member must satisfy constraint: [Member must have length less than or equal to 100, "
                + "Member must have length greater than or equal to 1]";
        labelParameterVersion("""
                { "Name": "/test/param", "Labels": [] }
                """)
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(prefix + "Value '[]' at 'labels' failed to satisfy constraint: "
                    + "Member must have length greater than or equal to 1"));

        labelParameterVersion("""
                { "Name": "/test/param", "Labels": [""] }
                """)
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(prefix + "Value '[]' at 'labels' failed to satisfy constraint: " + memberRange));

        String tooLong = "a".repeat(101);
        labelParameterVersion("""
                { "Name": "/test/param", "Labels": ["%s"] }
                """.formatted(tooLong))
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(prefix + "Value '[" + tooLong + "]' at 'labels' failed to satisfy constraint: "
                    + memberRange));

        labelParameterVersion("""
                { "Name": "/test/param", "Labels": ["l1","l2","l3","l4","l5","l6","l7","l8","l9","l10","l11"] }
                """)
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(prefix + "Value '[l1, l2, l3, l4, l5, l6, l7, l8, l9, l10, l11]' at 'labels' "
                    + "failed to satisfy constraint: Member must have length less than or equal to 10"));

        labelParameterVersion("""
                { "Name": "/test/param", "Labels": [5] }
                """)
            .statusCode(400)
            .body("__type", equalTo("SerializationException"))
            .body("message", equalTo("NUMBER_VALUE can not be converted to a String"));
    }

    private ValidatableResponse labelParameterVersion(String body) {
        return given()
            .header("X-Amz-Target", "AmazonSSM.LabelParameterVersion")
            .contentType(SSM_CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    @Test
    void unlabelParameterVersionRemovesLabels() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/unlabel/param", "Value": "v1", "Type": "String" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        given()
            .header("X-Amz-Target", "AmazonSSM.LabelParameterVersion")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/unlabel/param", "ParameterVersion": 1, "Labels": ["prod", "stable"] }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "AmazonSSM.UnlabelParameterVersion")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/unlabel/param", "ParameterVersion": 1, "Labels": ["prod", "missing"] }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RemovedLabels", contains("prod"))
            .body("InvalidLabels", contains("missing"));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/unlabel/param:prod" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ParameterVersionNotFound"));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameterHistory")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/unlabel/param" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters[0].Labels", contains("stable"));
    }

    @Test
    void unlabelParameterVersion_errors() {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/unlabel/errors", "Value": "v1", "Type": "String" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        given()
            .header("X-Amz-Target", "AmazonSSM.LabelParameterVersion")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/unlabel/errors", "ParameterVersion": 1, "Labels": ["prod"] }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        unlabel("{}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("3 validation errors detected: "
                    + "Value null at 'name' failed to satisfy constraint: Member must not be null; "
                    + "Value null at 'parameterVersion' failed to satisfy constraint: Member must not be null; "
                    + "Value null at 'labels' failed to satisfy constraint: Member must not be null"));
        unlabel("""
                { "Name": "", "ParameterVersion": 1, "Labels": [] }
                """)
            .statusCode(400)
            .body("message", equalTo("2 validation errors detected: "
                    + "Value '' at 'name' failed to satisfy constraint: Member must have length greater than or equal to 1; "
                    + "Value '[]' at 'labels' failed to satisfy constraint: Member must have length greater than or equal to 1"));
        unlabel("""
                { "Name": "/unlabel/errors", "ParameterVersion": "1", "Labels": ["prod"] }
                """)
            .statusCode(400)
            .body("__type", equalTo("SerializationException"))
            .body("message", equalTo("STRING_VALUE can not be converted to a Long"));
        unlabel("""
                { "Name": "/unlabel/errors", "ParameterVersion": 1, "Labels": [5] }
                """)
            .statusCode(400)
            .body("__type", equalTo("SerializationException"))
            .body("message", equalTo("NUMBER_VALUE can not be converted to a String"));
        unlabel("""
                { "Name": "arn:aws:ssm:us-east-1:000000000000:parameter/unlabel/errors", "ParameterVersion": 1, "Labels": ["prod"] }
                """)
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Parameter ARN is not supported for this operation."));
        unlabel("""
                { "Name": "/unlabel/errors", "ParameterVersion": 5, "Labels": ["prod"] }
                """)
            .statusCode(400)
            .body("__type", equalTo("ParameterVersionNotFound"))
            .body("message", equalTo("Systems Manager could not find version 5 of /unlabel/errors. "
                    + "Verify the version and try again."));
        unlabel("""
                { "Name": "/unlabel/no-such-param", "ParameterVersion": 1, "Labels": ["prod"] }
                """)
            .statusCode(400)
            .body("__type", equalTo("ParameterNotFound"))
            .body("message", equalTo("Parameter /unlabel/no-such-param not found."));

        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameterHistory")
            .contentType(SSM_CONTENT_TYPE)
            .body("""
                { "Name": "/unlabel/errors" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameters[0].Labels", contains("prod"));

        // AWS truncates a fractional version rather than rejecting it.
        unlabel("""
                { "Name": "/unlabel/errors", "ParameterVersion": 1.9, "Labels": ["prod"] }
                """)
            .statusCode(200)
            .body("RemovedLabels", contains("prod"));
    }

    static Stream<Arguments> malformedUnlabelScalars() {
        return Stream.of(
                Arguments.of("ParameterVersion", "\"1\"", "STRING_VALUE can not be converted to a Long"),
                Arguments.of("ParameterVersion", "{}", "Start of structure or map found where not expected."),
                Arguments.of("ParameterVersion", "[]", "Start of list found where not expected"),
                Arguments.of("ParameterVersion", "true", "TRUE_VALUE can not be converted to a Long"),
                Arguments.of("ParameterVersion", "false", "FALSE_VALUE can not be converted to a Long"),
                Arguments.of("Name", "{}", "Start of structure or map found where not expected."),
                Arguments.of("Name", "[]", "Start of list found where not expected"),
                Arguments.of("Name", "5", "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("Labels", "[{}]", "Start of structure or map found where not expected."),
                Arguments.of("Labels", "[[]]", "Start of list found where not expected"),
                Arguments.of("Labels", "[5]", "NUMBER_VALUE can not be converted to a String"));
    }

    @ParameterizedTest
    @MethodSource("malformedUnlabelScalars")
    void unlabelScalarErrorsPreserveLabels(String field, String input, String expectedMessage) {
        String name = "/scalar-errors/" + UUID.randomUUID();
        given().header("X-Amz-Target", "AmazonSSM.PutParameter").contentType(SSM_CONTENT_TYPE)
                .body("{\"Name\":\"" + name + "\",\"Type\":\"String\",\"Value\":\"original\"}")
                .when().post("/").then().statusCode(200);
        try {
            String valid = "{\"Name\":\"" + name + "\",\"ParameterVersion\":1,\"Labels\":[\"prod\"]}";
            labelParameterVersion(valid).statusCode(200);
            String malformed = "{\"Name\":" + ("Name".equals(field) ? input : "\"" + name + "\"")
                    + ",\"ParameterVersion\":" + ("ParameterVersion".equals(field) ? input : "1")
                    + ",\"Labels\":" + ("Labels".equals(field) ? input : "[\"prod\"]") + "}";
            Response rejected = unlabel(malformed).extract().response();
            Response history = given().header("X-Amz-Target", "AmazonSSM.GetParameterHistory")
                    .contentType(SSM_CONTENT_TYPE).body("{\"Name\":\"" + name + "\"}")
                    .when().post("/");
            assertAll("deserialization errors preserve parameter labels",
                    () -> assertEquals(400, rejected.statusCode()),
                    () -> assertEquals("SerializationException", rejected.jsonPath().getString("__type")),
                    () -> assertEquals(expectedMessage, rejected.jsonPath().getString("message")),
                    () -> assertEquals(200, history.statusCode()),
                    () -> assertEquals(List.of("prod"), history.jsonPath().getList("Parameters[0].Labels")));
            unlabel(valid).statusCode(200).body("RemovedLabels", contains("prod"));
        } finally {
            given().header("X-Amz-Target", "AmazonSSM.DeleteParameter").contentType(SSM_CONTENT_TYPE)
                    .body("{\"Name\":\"" + name + "\"}")
                    .when().post("/").then().statusCode(200);
        }
    }

    private ValidatableResponse unlabel(String body) {
        return given()
            .header("X-Amz-Target", "AmazonSSM.UnlabelParameterVersion")
            .contentType(SSM_CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    @Test
    void parameterChangesArePublishedToTheDefaultEventBus() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String base = "/events-" + suffix;
        String queueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "ssm-events-" + suffix)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        String queueArn = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueAttributes")
            .formParam("QueueUrl", queueUrl)
            .formParam("AttributeName.1", "QueueArn")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("**.find { it.Name == 'QueueArn' }.Value");
        String pattern = "{\"source\":[\"aws.ssm\"],\"detail-type\":[\"Parameter Store Change\"],"
                + "\"detail\":{\"name\":[{\"prefix\":\"" + base + "/\"}]}}";
        events("PutRule", MAPPER.createObjectNode().put("Name", "ssm-events-" + suffix).put("EventPattern", pattern));
        events("PutTargets", MAPPER.readTree("{\"Rule\":\"ssm-events-" + suffix + "\","
                + "\"Targets\":[{\"Id\":\"1\",\"Arn\":\"" + queueArn + "\"}]}"));

        ssm("PutParameter", "{\"Name\":\"" + base + "/a\",\"Value\":\"v1\",\"Type\":\"String\",\"Description\":\"d\"}")
            .statusCode(200);
        ssm("PutParameter", "{\"Name\":\"" + base + "/a\",\"Value\":\"v2\",\"Type\":\"String\",\"Description\":\"d\","
                + "\"Overwrite\":true}")
            .statusCode(200);
        ssm("LabelParameterVersion", "{\"Name\":\"" + base + "/a\",\"ParameterVersion\":2,\"Labels\":[\"stable\"]}")
            .statusCode(200);
        ssm("UnlabelParameterVersion", "{\"Name\":\"" + base + "/a\",\"ParameterVersion\":2,\"Labels\":[\"stable\"]}")
            .statusCode(200);
        ssm("PutParameter", "{\"Name\":\"" + base + "/a\",\"Value\":\"v3\",\"Type\":\"String\"}")
            .statusCode(400)
            .body("__type", equalTo("ParameterAlreadyExists"));
        String arn = ssm("GetParameter", "{\"Name\":\"" + base + "/a\"}").statusCode(200)
            .extract().path("Parameter.ARN");
        ssm("DeleteParameter", "{\"Name\":\"" + base + "/a\"}").statusCode(200);
        ssm("PutParameter", "{\"Name\":\"" + base + "/b\",\"Value\":\"v\",\"Type\":\"String\"}").statusCode(200);
        ssm("DeleteParameters", "{\"Names\":[\"" + base + "/b\",\"" + base + "/missing\"]}").statusCode(200);

        String stack = "ssm-events-" + suffix;
        cfn("CreateStack", stack).formParam("TemplateBody", "{\"Resources\":{\"P\":{\"Type\":\"AWS::SSM::Parameter\","
                + "\"Properties\":{\"Name\":\"" + base + "/cfn\",\"Type\":\"String\",\"Value\":\"v\"}}}}")
            .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");
        cfn("DeleteStack", stack).when().post("/").then().statusCode(200);

        List<JsonNode> received = receiveEvents(queueUrl, 9);
        assertEquals(List.of("Create " + base + "/a", "Update " + base + "/a",
                        "LabelParameterVersion " + base + "/a", "UnlabelParameterVersion " + base + "/a",
                        "Delete " + base + "/a",
                        "Create " + base + "/b", "Delete " + base + "/b",
                        "Create " + base + "/cfn", "Delete " + base + "/cfn"),
                received.stream().map(e -> e.at("/detail/operation").asString() + " " + e.at("/detail/name").asString())
                        .toList());
        JsonNode created = received.getFirst();
        assertEquals("aws.ssm", created.path("source").asString());
        assertEquals("Parameter Store Change", created.path("detail-type").asString());
        assertEquals(arn, created.at("/resources/0").asString());
        assertEquals("us-east-1", created.path("region").asString());
        assertFalse(created.path("account").asString().isEmpty());
        assertEquals(MAPPER.readTree("{\"operation\":\"Create\",\"name\":\"" + base + "/a\",\"type\":\"String\","
                + "\"description\":\"d\"}"), created.path("detail"));
        assertEquals(MAPPER.readTree("{\"operation\":\"LabelParameterVersion\",\"name\":\"" + base + "/a\","
                + "\"type\":\"String\",\"description\":\"d\",\"label\":\"stable\",\"fromVersion\":\"\",\"toVersion\":\"2\"}"),
                received.get(2).path("detail"));
        assertEquals(MAPPER.readTree("{\"operation\":\"UnlabelParameterVersion\",\"name\":\"" + base + "/a\","
                + "\"type\":\"String\",\"description\":\"d\",\"labels\":[\"stable\"],\"fromVersion\":\"2\",\"toVersion\":\"\"}"),
                received.get(3).path("detail"));

        events("RemoveTargets", MAPPER.readTree("{\"Rule\":\"ssm-events-" + suffix + "\",\"Ids\":[\"1\"]}"));
        events("DeleteRule", MAPPER.createObjectNode().put("Name", "ssm-events-" + suffix));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteQueue")
            .formParam("QueueUrl", queueUrl)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static ValidatableResponse ssm(String action, String body) {
        return given()
            .header("X-Amz-Target", "AmazonSSM." + action)
            .contentType(SSM_CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    private static void events(String action, JsonNode body) {
        given()
            .header("X-Amz-Target", "AWSEvents." + action)
            .contentType(SSM_CONTENT_TYPE)
            .body(body.toString())
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static List<JsonNode> receiveEvents(String queueUrl, int expected) throws Exception {
        List<JsonNode> received = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 10_000;
        while (received.size() < expected && System.currentTimeMillis() < deadline) {
            List<String> bodies = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", queueUrl)
                .formParam("MaxNumberOfMessages", "10")
                .formParam("WaitTimeSeconds", "1")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().xmlPath().getList("ReceiveMessageResponse.ReceiveMessageResult.Message.Body");
            for (String body : bodies) {
                received.add(MAPPER.readTree(body));
            }
        }
        return received;
    }

    private ValidatableResponse describeParameters(String body) {
        return given()
            .header("X-Amz-Target", "AmazonSSM.DescribeParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private void describeParametersError(String body, String errorType) {
        given()
            .header("X-Amz-Target", "AmazonSSM.DescribeParameters")
            .contentType(SSM_CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo(errorType));
    }
}

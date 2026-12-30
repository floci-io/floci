package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.DynamoDbRequests.awaitCompletedExport;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class DynamoDbImportIntegrationTest {

    private static final String BUCKET_NAME = "import-test-bucket";
    private static final String TABLE_ARN_PREFIX = "arn:aws:dynamodb:us-east-1:000000000000:table/";

    private static boolean setupDone = false;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void ensureSetup() {
        if (setupDone) {
            return;
        }
        given()
            .when().put("/" + BUCKET_NAME)
            .then().statusCode(anyOf(equalTo(200), equalTo(409)));
        setupDone = true;
    }

    @Test
    void importTable_loadsNdjsonIntoNewTable() {
        putObject("plain/data.json",
                "{\"Item\":{\"pk\":{\"S\":\"imported1\"}}}\n{\"Item\":{\"pk\":{\"S\":\"imported2\"}}}\n");

        String importArn = ddb("ImportTable", importRequest("ImportPlain", BUCKET_NAME, "plain/", "DYNAMODB_JSON", "NONE"))
            .statusCode(200)
            .body("ImportTableDescription.ImportArn", containsString("/import/"))
            .body("ImportTableDescription.ImportStatus", equalTo("IN_PROGRESS"))
            .body("ImportTableDescription.TableArn", equalTo(TABLE_ARN_PREFIX + "ImportPlain"))
            .body("ImportTableDescription.TableId", notNullValue())
            .body("ImportTableDescription.S3BucketSource.S3Bucket", equalTo(BUCKET_NAME))
            .body("ImportTableDescription.S3BucketSource.S3KeyPrefix", equalTo("plain/"))
            .body("ImportTableDescription.InputFormat", equalTo("DYNAMODB_JSON"))
            .body("ImportTableDescription.InputCompressionType", equalTo("NONE"))
            .body("ImportTableDescription.TableCreationParameters.TableName", equalTo("ImportPlain"))
            .body("ImportTableDescription.StartTime", notNullValue())
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");

        ddb("ListImports", "{}")
            .statusCode(200)
            .body("ImportSummaryList.ImportArn", hasItem(importArn));

        ddb("ListImports", "{\"TableArn\": \"" + TABLE_ARN_PREFIX + "ImportPlain\"}")
            .statusCode(200)
            .body("ImportSummaryList.ImportArn", hasItem(importArn))
            .body("ImportSummaryList.find { it.ImportArn == '" + importArn + "' }.InputFormat", equalTo("DYNAMODB_JSON"));

        ddb("ListImports", "{\"TableArn\": \"" + TABLE_ARN_PREFIX + "SomeOtherTable\"}")
            .statusCode(200)
            .body("ImportSummaryList.ImportArn", not(hasItem(importArn)));

        assertEquals("COMPLETED", pollUntilDone(importArn));

        describeImport(importArn)
            .statusCode(200)
            .body("ImportTableDescription.ImportArn", equalTo(importArn))
            .body("ImportTableDescription.ImportStatus", equalTo("COMPLETED"))
            .body("ImportTableDescription.ProcessedItemCount", equalTo(2))
            .body("ImportTableDescription.ImportedItemCount", equalTo(2))
            .body("ImportTableDescription.ErrorCount", equalTo(0))
            .body("ImportTableDescription.ProcessedSizeBytes", greaterThan(0))
            .body("ImportTableDescription.EndTime", notNullValue());

        ddb("DescribeTable", "{\"TableName\": \"ImportPlain\"}")
            .statusCode(200)
            .body("Table.TableStatus", equalTo("ACTIVE"))
            .body("Table.ItemCount", equalTo(2));

        ddb("GetItem", "{\"TableName\": \"ImportPlain\", \"Key\": {\"pk\": {\"S\": \"imported1\"}}}")
            .statusCode(200)
            .body("Item.pk.S", equalTo("imported1"));
    }

    @Test
    void importTable_storesALoneSurrogateKeyAsItIsRead() {
        putObject("surrogate/data.json", "{\"Item\":{\"pk\":{\"S\":\"\\ud800\"}}}\n");

        String importArn = ddb("ImportTable",
                importRequest("ImportSurrogate", BUCKET_NAME, "surrogate/", "DYNAMODB_JSON", "NONE"))
            .statusCode(200)
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");
        assertEquals("COMPLETED", pollUntilDone(importArn));

        ddb("GetItem", "{\"TableName\": \"ImportSurrogate\", \"Key\": {\"pk\": {\"S\": \"\\ud800\"}}}")
            .statusCode(200)
            .body("Item.pk.S", equalTo("?"));
    }

    @Test
    void importTable_gzip_roundTripsAnExport() {
        createCompositeTable("RoundTripSource");
        ddb("UpdateContinuousBackups", """
                {"TableName": "RoundTripSource", "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": true}}
                """).statusCode(200);
        for (int i = 1; i <= 3; i++) {
            ddb("PutItem", "{\"TableName\": \"RoundTripSource\", \"Item\": {\"pk\": {\"S\": \"user-" + i
                    + "\"}, \"sk\": {\"S\": \"order-" + i + "\"}, \"total\": {\"N\": \"" + (i * 10) + "\"}}}")
                .statusCode(200);
        }

        String exportArn = ddb("ExportTableToPointInTime", """
                {
                    "TableArn": "%s",
                    "S3Bucket": "%s",
                    "S3Prefix": "roundtrip"
                }
                """.formatted(TABLE_ARN_PREFIX + "RoundTripSource", BUCKET_NAME))
            .statusCode(200)
            .extract().jsonPath().getString("ExportDescription.ExportArn");
        awaitCompletedExport(exportArn);

        String exportId = exportArn.substring(exportArn.lastIndexOf('/') + 1);
        String dataPrefix = "roundtrip/AWSDynamoDB/" + exportId + "/data/";

        String importArn = ddb("ImportTable", """
                {
                    "S3BucketSource": {"S3Bucket": "%s", "S3KeyPrefix": "%s"},
                    "InputFormat": "DYNAMODB_JSON",
                    "InputCompressionType": "GZIP",
                    "TableCreationParameters": {
                        "TableName": "RoundTripTarget",
                        "AttributeDefinitions": [
                            {"AttributeName": "pk", "AttributeType": "S"},
                            {"AttributeName": "sk", "AttributeType": "S"}
                        ],
                        "KeySchema": [
                            {"AttributeName": "pk", "KeyType": "HASH"},
                            {"AttributeName": "sk", "KeyType": "RANGE"}
                        ],
                        "BillingMode": "PAY_PER_REQUEST"
                    }
                }
                """.formatted(BUCKET_NAME, dataPrefix))
            .statusCode(200)
            .body("ImportTableDescription.ImportStatus", equalTo("IN_PROGRESS"))
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");

        assertEquals("COMPLETED", pollUntilDone(importArn));

        describeImport(importArn)
            .statusCode(200)
            .body("ImportTableDescription.ImportedItemCount", equalTo(3))
            .body("ImportTableDescription.ErrorCount", equalTo(0));

        ddb("Scan", "{\"TableName\": \"RoundTripTarget\"}")
            .statusCode(200)
            .body("Count", equalTo(3))
            .body("Items.total.N", containsInAnyOrder("10", "20", "30"));
    }

    @Test
    void importTable_leavesOutTableParametersAnImportDoesNotHave() {
        putObject("extra/data.json", "{\"Item\":{\"pk\":{\"S\":\"a\"},\"sk\":{\"S\":\"b\"}}}\n");

        String importArn = ddb("ImportTable", """
                {
                    "S3BucketSource": {"S3Bucket": "%s", "S3KeyPrefix": "extra/"},
                    "InputFormat": "DYNAMODB_JSON",
                    "TableCreationParameters": {
                        "TableName": "ImportExtra",
                        "AttributeDefinitions": [
                            {"AttributeName": "pk", "AttributeType": "S"},
                            {"AttributeName": "sk", "AttributeType": "S"}
                        ],
                        "KeySchema": [
                            {"AttributeName": "pk", "KeyType": "HASH"},
                            {"AttributeName": "sk", "KeyType": "RANGE"}
                        ],
                        "BillingMode": "PAY_PER_REQUEST",
                        "LocalSecondaryIndexes": [{
                            "IndexName": "lsi",
                            "KeySchema": [
                                {"AttributeName": "pk", "KeyType": "HASH"},
                                {"AttributeName": "sk", "KeyType": "RANGE"}
                            ],
                            "Projection": {"ProjectionType": "ALL"}
                        }],
                        "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "KEYS_ONLY"},
                        "DeletionProtectionEnabled": true,
                        "TableClass": "STANDARD_INFREQUENT_ACCESS"
                    }
                }
                """.formatted(BUCKET_NAME))
            .statusCode(200)
            .body("ImportTableDescription.TableCreationParameters.keySet()",
                    containsInAnyOrder("TableName", "AttributeDefinitions", "KeySchema", "BillingMode"))
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");

        assertEquals("COMPLETED", pollUntilDone(importArn));

        ddb("DescribeTable", "{\"TableName\": \"ImportExtra\"}")
            .statusCode(200)
            .body("Table.LocalSecondaryIndexes", nullValue())
            .body("Table.StreamSpecification", nullValue())
            .body("Table.DeletionProtectionEnabled", equalTo(false))
            .body("Table.TableClassSummary.TableClass", equalTo("STANDARD"));
    }

    @Test
    void importTable_skipsMalformedLinesAndCountsThem() {
        putObject("bad/data.json",
                "{\"Item\":{\"pk\":{\"S\":\"good\"}}}\nnot json at all\n{\"NoItem\":1}\n\n{\"Item\":{\"other\":{\"S\":\"missing key\"}}}\n");

        String importArn = ddb("ImportTable", importRequest("ImportBadLines", BUCKET_NAME, "bad/", "DYNAMODB_JSON", "NONE"))
            .statusCode(200)
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");

        assertEquals("COMPLETED", pollUntilDone(importArn));

        describeImport(importArn)
            .statusCode(200)
            .body("ImportTableDescription.ProcessedItemCount", equalTo(4))
            .body("ImportTableDescription.ImportedItemCount", equalTo(1))
            .body("ImportTableDescription.ErrorCount", equalTo(3));
    }

    @Test
    void importTable_missingBucket_failsWithS3NoSuchBucket() {
        String importArn = ddb("ImportTable", importRequest("ImportNoBucket", "no-such-import-bucket", "imp/", "DYNAMODB_JSON", "NONE"))
            .statusCode(200)
            .body("ImportTableDescription.ImportStatus", equalTo("IN_PROGRESS"))
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");

        assertEquals("FAILED", pollUntilDone(importArn));

        describeImport(importArn)
            .statusCode(200)
            .body("ImportTableDescription.FailureCode", equalTo("S3NoSuchBucket"))
            .body("ImportTableDescription.FailureMessage", containsString("no-such-import-bucket"))
            .body("ImportTableDescription.EndTime", notNullValue());

        ddb("DescribeTable", "{\"TableName\": \"ImportNoBucket\"}")
            .statusCode(200)
            .body("Table.TableStatus", equalTo("ACTIVE"))
            .body("Table.ItemCount", equalTo(0));
    }

    @Test
    void importTable_bucketOfAnotherAccount_failsWithS3AccessDenied() {
        String importArn = ddb("ImportTable", """
                {
                    "S3BucketSource": {"S3Bucket": "%s", "S3KeyPrefix": "plain/", "S3BucketOwner": "111111111111"},
                    "InputFormat": "DYNAMODB_JSON",
                    "TableCreationParameters": {
                        "TableName": "ImportForeignBucket",
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "BillingMode": "PAY_PER_REQUEST"
                    }
                }
                """.formatted(BUCKET_NAME))
            .statusCode(200)
            .body("ImportTableDescription.S3BucketSource.S3BucketOwner", equalTo("111111111111"))
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");

        assertEquals("FAILED", pollUntilDone(importArn));

        describeImport(importArn)
            .statusCode(200)
            .body("ImportTableDescription.FailureCode", equalTo("S3AccessDenied"))
            .body("ImportTableDescription.FailureMessage", startsWith("Access Denied"))
            .body("ImportTableDescription.ProcessedItemCount", equalTo(0));
    }

    @Test
    void importTable_emptyPrefix_fails() {
        String importArn = ddb("ImportTable", importRequest("ImportEmptyPrefix", BUCKET_NAME, "nothing-here/", "DYNAMODB_JSON", "NONE"))
            .statusCode(200)
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");

        assertEquals("FAILED", pollUntilDone(importArn));

        describeImport(importArn)
            .statusCode(200)
            .body("ImportTableDescription.FailureCode", equalTo("S3NoSuchKey"));
    }

    @Test
    void importTable_sameClientToken_returnsTheSameImport() {
        putObject("token/data.json", "{\"Item\":{\"pk\":{\"S\":\"one\"}}}\n");
        String body = """
                {
                    "ClientToken": "import-token-1",
                    "S3BucketSource": {"S3Bucket": "%s", "S3KeyPrefix": "token/"},
                    "InputFormat": "DYNAMODB_JSON",
                    "TableCreationParameters": {
                        "TableName": "ImportToken",
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "BillingMode": "PAY_PER_REQUEST"
                    }
                }
                """.formatted(BUCKET_NAME);

        String first = ddb("ImportTable", body)
            .statusCode(200)
            .body("ImportTableDescription.ClientToken", equalTo("import-token-1"))
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");

        String second = ddb("ImportTable", body)
            .statusCode(200)
            .extract().jsonPath().getString("ImportTableDescription.ImportArn");

        assertEquals(first, second);
    }

    /** Real DynamoDB hands identical concurrent requests the same ImportArn. */
    @Test
    void importTable_concurrentSameClientToken_startsOneImport() throws Exception {
        putObject("race/data.json", "{\"Item\":{\"pk\":{\"S\":\"one\"}}}\n");
        String body = """
                {
                    "ClientToken": "import-token-race",
                    "S3BucketSource": {"S3Bucket": "%s", "S3KeyPrefix": "race/"},
                    "InputFormat": "DYNAMODB_JSON",
                    "TableCreationParameters": {
                        "TableName": "ImportRace",
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "BillingMode": "PAY_PER_REQUEST"
                    }
                }
                """.formatted(BUCKET_NAME);
        int threads = 8;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            ArrayList<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await();
                    return ddb("ImportTable", body)
                        .statusCode(200)
                        .extract().jsonPath().getString("ImportTableDescription.ImportArn");
                }));
            }
            startGate.countDown();
            HashSet<String> importArns = new HashSet<>();
            for (Future<String> future : futures) {
                importArns.add(future.get(30, TimeUnit.SECONDS));
            }
            assertEquals(1, importArns.size(), importArns.toString());
        } finally {
            pool.shutdownNow();
        }

        ddb("ListImports", "{\"TableArn\": \"" + TABLE_ARN_PREFIX + "ImportRace\"}")
            .statusCode(200)
            .body("ImportSummaryList", hasSize(1));
    }

    @Test
    void importTable_existingTable_returnsResourceInUseException() {
        createCompositeTable("ImportExisting");

        ddb("ImportTable", importRequest("ImportExisting", BUCKET_NAME, "plain/", "DYNAMODB_JSON", "NONE"))
            .statusCode(400)
            .body("__type", containsString("ResourceInUseException"))
            .body("message", containsString("ImportExisting"));
    }

    @Test
    void importTable_csvFormat_returnsValidationException() {
        ddb("ImportTable", importRequest("ImportCsv", BUCKET_NAME, "plain/", "CSV", "NONE"))
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", containsString("CSV"));

        ddb("DescribeTable", "{\"TableName\": \"ImportCsv\"}")
            .statusCode(400)
            .body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    void importTable_invalidBillingMode_returnsValidationException() {
        String request = importRequest("ImportBadBilling", BUCKET_NAME, "plain/", "DYNAMODB_JSON", "NONE")
                .replace("\"PAY_PER_REQUEST\"", "\"INVALID_MODE\"");
        ddb("ImportTable", request)
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value 'INVALID_MODE' at "
                    + "'tableCreationParameters.billingMode' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]"));

        ddb("DescribeTable", "{\"TableName\": \"ImportBadBilling\"}")
            .statusCode(400)
            .body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    void importTable_invalidBillingModeOnARetry_isAValidationErrorNotAConflict() {
        putObject("token-billing/data.json", "{\"Item\":{\"pk\":{\"S\":\"one\"}}}\n");
        String body = """
                {
                    "ClientToken": "import-token-billing",
                    "S3BucketSource": {"S3Bucket": "%s", "S3KeyPrefix": "token-billing/"},
                    "InputFormat": "DYNAMODB_JSON",
                    "TableCreationParameters": {
                        "TableName": "ImportTokenBilling",
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "BillingMode": "PAY_PER_REQUEST"
                    }
                }
                """.formatted(BUCKET_NAME);
        ddb("ImportTable", body).statusCode(200);

        ddb("ImportTable", body.replace("\"PAY_PER_REQUEST\"", "\"INVALID_MODE\""))
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value 'INVALID_MODE' at "
                    + "'tableCreationParameters.billingMode' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]"));
    }

    @Test
    void importTable_zstdCompression_returnsValidationException() {
        ddb("ImportTable", importRequest("ImportZstd", BUCKET_NAME, "plain/", "DYNAMODB_JSON", "ZSTD"))
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", containsString("ZSTD"));
    }

    @Test
    void importTable_missingBucketName_returnsValidationException() {
        ddb("ImportTable", "{\"InputFormat\": \"DYNAMODB_JSON\", \"TableCreationParameters\": {\"TableName\": \"ImportNoSource\"}}")
            .statusCode(400)
            .body("__type", containsString("ValidationException"));
    }

    @Test
    void describeImport_notFound_returnsImportNotFoundException() {
        String importArn = TABLE_ARN_PREFIX + "Unknown/import/01700000000000-0a1b2c3d";
        describeImport(importArn)
            .statusCode(400)
            .body("__type", containsString("ImportNotFoundException"))
            .body("message", equalTo("Import not found: Import with arn: " + importArn + " doesn't exist"));
    }

    // --- Helpers ---

    private void putObject(String key, String body) {
        given()
            .header("Content-Type", "application/octet-stream")
            .body(body.getBytes(StandardCharsets.UTF_8))
            .when().put("/" + BUCKET_NAME + "/" + key)
            .then().statusCode(200);
    }

    private void createCompositeTable(String tableName) {
        ddb("CreateTable", """
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
            .statusCode(200);
    }

    private String importRequest(String tableName, String bucket, String prefix, String format, String compression) {
        return """
                {
                    "S3BucketSource": {"S3Bucket": "%s", "S3KeyPrefix": "%s"},
                    "InputFormat": "%s",
                    "InputCompressionType": "%s",
                    "TableCreationParameters": {
                        "TableName": "%s",
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "BillingMode": "PAY_PER_REQUEST"
                    }
                }
                """.formatted(bucket, prefix, format, compression, tableName);
    }

    private ValidatableResponse describeImport(String importArn) {
        return ddb("DescribeImport", "{\"ImportArn\": \"" + importArn + "\"}");
    }

    private String pollUntilDone(String importArn) {
        return await().alias("DescribeImport for " + importArn)
                .pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(10))
                .until(() -> describeImport(importArn).statusCode(200)
                                .extract().<String>path("ImportTableDescription.ImportStatus"),
                        status -> !"IN_PROGRESS".equals(status) && !"CANCELLING".equals(status));
    }
}

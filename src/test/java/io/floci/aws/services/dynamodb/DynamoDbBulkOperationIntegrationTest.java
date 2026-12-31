package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.GzipFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class DynamoDbBulkOperationIntegrationTest {

    private static final String DYNAMODB_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String INPUT_BUCKET = "bulk-input-bucket";
    private static final String OUTPUT_BUCKET = "bulk-output-bucket";
    private static final String ACCOUNT = "000000000000";
    private static final String ARN_PREFIX = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":bulk-operation/";

    @Inject
    DynamoDbBulkOperationService bulkOperations;

    /** Workers a test holds back, so its operations stay in progress until it runs them. */
    private final List<Runnable> heldWorkers = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createBuckets() {
        for (String bucket : List.of(INPUT_BUCKET, OUTPUT_BUCKET)) {
            given().when().put("/" + bucket).then().statusCode(anyOf(equalTo(200), equalTo(409)));
        }
    }

    @AfterEach
    void releaseWorkers() {
        unwrapped().useWorkers(work -> Thread.ofVirtual().start(work));
        heldWorkers.forEach(Runnable::run);
        heldWorkers.clear();
    }

    @Test
    void startBulkPutItems_writesEveryRecordAndWritesTheManifest() {
        createTable("BulkPlain");
        putObject("plain/part-1.json", """
                {"Item":{"pk":{"S":"a"},"n":{"N":"1"}}}
                {"Item":{"pk":{"S":"b"},"n":{"N":"2"}}}
                """);
        putObject("plain/part-2.json", "{\"Item\":{\"pk\":{\"S\":\"c\"}}}\n");

        String arn = ddb("StartBulkPutItems", startRequest("BulkPlain", "plain/", "NONE", "[\"ERROR\"]", "out"))
            .statusCode(200)
            .body("BulkOperationDescription.BulkOperationArn", startsWith(ARN_PREFIX))
            .body("BulkOperationDescription.BulkOperationArn", matchesPattern(".*:bulk-operation/\\d{14}-[0-9a-f]{8}"))
            .body("BulkOperationDescription.BulkOperationStatus", equalTo("IN_PROGRESS"))
            .body("BulkOperationDescription.TableDetails[0].TableName", equalTo("BulkPlain"))
            .body("BulkOperationDescription.TableDetails[0].TableId", notNullValue())
            .body("BulkOperationDescription.InputS3Configuration.S3Bucket", equalTo(INPUT_BUCKET))
            .body("BulkOperationDescription.OutputS3Configuration.OutputType", contains("ERROR"))
            .body("BulkOperationDescription.PerformanceTier", equalTo("STANDARD"))
            .body("BulkOperationDescription.StartTime", notNullValue())
            .body("BulkOperationDescription", not(hasKey("EndTime")))
            .extract().jsonPath().getString("BulkOperationDescription.BulkOperationArn");

        assertEquals("COMPLETED", pollUntilDone(arn));
        describe(arn)
            .then()
            .statusCode(200)
            .body("BulkOperationDescription.ProcessedItemCount", equalTo(3))
            .body("BulkOperationDescription.FailedItemCount", equalTo(0))
            .body("BulkOperationDescription.TotalInputBytes", greaterThan(0))
            .body("BulkOperationDescription.ProcessedInputBytes",
                    equalTo(describe(arn).jsonPath().getInt("BulkOperationDescription.TotalInputBytes")))
            .body("BulkOperationDescription.EndTime", notNullValue())
            .body("BulkOperationDescription", not(hasKey("FailureCode")));

        ddb("GetItem", "{\"TableName\": \"BulkPlain\", \"Key\": {\"pk\": {\"S\": \"b\"}}}")
            .statusCode(200).body("Item.n.N", equalTo("2"));
        ddb("DescribeTable", "{\"TableName\": \"BulkPlain\"}")
            .statusCode(200).body("Table.ItemCount", equalTo(3));

        String root = "out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":" + operationId(arn);
        List<String> manifest = lines(getObject(root + "/manifest-files.json"));
        assertEquals(2, manifest.size());
        assertTrue(manifest.get(0).contains("\"inputSourceArn\":\"arn:aws:s3:::" + INPUT_BUCKET + "/plain/part-1.json\""));
        assertTrue(manifest.get(0).contains("\"fileProcessingStatus\":\"FULLY_PROCESSED\""));
        assertTrue(manifest.get(0).contains("\"processedRanges\":[[0,1]]"));
        given().when().get("/" + OUTPUT_BUCKET + "/" + root + "-0/output/errors/output-00000.json.gz")
            .then().statusCode(404);
    }

    @Test
    void failedConditionSkipsTheRecordAndReportsBothImages() throws IOException {
        createTable("BulkConditions");
        ddb("PutItem", "{\"TableName\": \"BulkConditions\", \"Item\": {\"pk\": {\"S\": \"kept\"}, \"v\": {\"N\": \"5\"}}}")
            .statusCode(200);
        putObject("conditions/data.json", """
                {"Item":{"pk":{"S":"kept"},"v":{"N":"1"}},"ConditionExpression":"attribute_not_exists(pk)"}
                {"Item":{"pk":{"S":"new"},"v":{"N":"1"}},"ConditionExpression":"attribute_not_exists(pk)"}
                {"Item":{"pk":{"S":"kept"},"v":{"N":"9"}},"ConditionExpression":"#v < :v","ExpressionAttributeNames":{"#v":"v"},"ExpressionAttributeValues":{":v":{"N":"9"}}}
                """);

        String arn = start(startRequest("BulkConditions", "conditions/", "NONE",
                "[\"ERROR\", \"CONDITION_CHECK_FAILURE\"]", "cond-out"));
        assertEquals("COMPLETED", pollUntilDone(arn));
        describe(arn).then()
            .body("BulkOperationDescription.ProcessedItemCount", equalTo(3))
            .body("BulkOperationDescription.FailedItemCount", equalTo(0));

        ddb("GetItem", "{\"TableName\": \"BulkConditions\", \"Key\": {\"pk\": {\"S\": \"kept\"}}}")
            .statusCode(200).body("Item.v.N", equalTo("9"));
        ddb("GetItem", "{\"TableName\": \"BulkConditions\", \"Key\": {\"pk\": {\"S\": \"new\"}}}")
            .statusCode(200).body("Item.pk.S", equalTo("new"));

        String reportKey = "cond-out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":" + operationId(arn)
                + "-0/output/condition-check-failures/output-00000.json.gz";
        List<String> failures = gzippedLines(reportKey);
        assertEquals(1, failures.size());
        String failure = failures.get(0);
        assertTrue(failure.contains("\"itemIndex\":0"), failure);
        assertTrue(failure.contains("\"newImage\":{\"pk\":{\"S\":\"kept\"},\"v\":{\"N\":\"1\"}}"), failure);
        assertTrue(failure.contains("\"oldImage\":{\"pk\":{\"S\":\"kept\"},\"v\":{\"N\":\"5\"}}"), failure);
    }

    @Test
    void eachWriteProducesAStreamRecordAndASkippedRecordNone() {
        ddb("CreateTable", """
                {
                    "TableName": "BulkStream",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "NEW_AND_OLD_IMAGES"}
                }
                """).statusCode(200);
        putObject("stream/data.json", """
                {"Item":{"pk":{"S":"s1"}}}
                {"Item":{"pk":{"S":"s1"}},"ConditionExpression":"attribute_not_exists(pk)"}
                {"Item":{"pk":{"S":"s2"}}}
                """);

        String arn = start(startRequest("BulkStream", "stream/", "NONE", "[\"ERROR\"]", "stream-out"));
        assertEquals("COMPLETED", pollUntilDone(arn));

        String streamArn = ddb("DescribeTable", "{\"TableName\": \"BulkStream\"}")
            .statusCode(200).extract().jsonPath().getString("Table.LatestStreamArn");
        String shardId = streams("DescribeStream", "{\"StreamArn\": \"" + streamArn + "\"}")
            .then().statusCode(200).extract().jsonPath().getString("StreamDescription.Shards[0].ShardId");
        String iterator = streams("GetShardIterator", """
                {"StreamArn": "%s", "ShardId": "%s", "ShardIteratorType": "TRIM_HORIZON"}
                """.formatted(streamArn, shardId))
            .then().statusCode(200).extract().jsonPath().getString("ShardIterator");
        streams("GetRecords", "{\"ShardIterator\": \"" + iterator + "\"}")
            .then()
            .statusCode(200)
            .body("Records.eventName", contains("INSERT", "INSERT"))
            .body("Records.dynamodb.Keys.pk.S", contains("s1", "s2"));
    }

    @Test
    void invalidRecordsCompleteWithErrorsAndAMalformedLineStopsOnlyItsObject() throws IOException {
        createTable("BulkErrors");
        putObject("errors/a.json", """
                {"Item":{"other":{"S":"no key"}}}
                {"Item":{"pk":{"S":"a1"}}}
                not json
                {"Item":{"pk":{"S":"after-malformed"}}}
                """);
        putObject("errors/b.json", """
                {"Item":{"pk":{"S":"b1"}},"Unknown":1}
                """);
        putObject("errors/c.json", "{\"Item\":{\"pk\":{\"S\":\"c1\"}}}\n");

        String arn = start(startRequest("BulkErrors", "errors/", "NONE", "[\"ERROR\"]", "err-out"));
        assertEquals("COMPLETED_WITH_ERRORS", pollUntilDone(arn));
        describe(arn).then()
            .body("BulkOperationDescription.ProcessedItemCount", equalTo(5))
            .body("BulkOperationDescription.FailedItemCount", equalTo(3));

        ddb("GetItem", "{\"TableName\": \"BulkErrors\", \"Key\": {\"pk\": {\"S\": \"a1\"}}}")
            .body("Item.pk.S", equalTo("a1"));
        ddb("GetItem", "{\"TableName\": \"BulkErrors\", \"Key\": {\"pk\": {\"S\": \"after-malformed\"}}}")
            .body("$", not(hasKey("Item")));
        ddb("GetItem", "{\"TableName\": \"BulkErrors\", \"Key\": {\"pk\": {\"S\": \"c1\"}}}")
            .body("Item.pk.S", equalTo("c1"));

        String root = "err-out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":" + operationId(arn);
        List<String> errors = gzippedLines(root + "-0/output/errors/output-00000.json.gz");
        assertEquals(3, errors.size());
        assertTrue(errors.get(0).contains("\"itemIndex\":0") && errors.get(0).contains("\"newImage\""), errors.get(0));
        assertTrue(errors.get(1).contains("Invalid JSON") && !errors.get(1).contains("newImage"), errors.get(1));
        assertFalse(errors.get(1).contains("itemIndex"), errors.get(1));
        assertTrue(errors.get(2).contains("errors/b.json") && errors.get(2).contains("Unknown"), errors.get(2));

        List<String> manifest = lines(getObject(root + "/manifest-files.json"));
        assertTrue(manifest.get(0).contains("\"fileProcessingStatus\":\"PARTIALLY_PROCESSED\""), manifest.get(0));
        // The malformed third line is not in the processed range.
        assertTrue(manifest.get(0).contains("\"processedRanges\":[[0,1]]"), manifest.get(0));
        assertTrue(manifest.get(2).contains("\"fileProcessingStatus\":\"FULLY_PROCESSED\""), manifest.get(2));
    }

    @Test
    void gzipInputIsRead() throws IOException {
        createTable("BulkGzip");
        putObjectBytes("gzip/data.json.gz",
                GzipFixtures.gzip("{\"Item\":{\"pk\":{\"S\":\"zipped\"}}}\n".getBytes(StandardCharsets.UTF_8)));

        String arn = start(startRequest("BulkGzip", "gzip/", "GZIP", "[\"ERROR\"]", "gz-out"));
        assertEquals("COMPLETED", pollUntilDone(arn));
        ddb("GetItem", "{\"TableName\": \"BulkGzip\", \"Key\": {\"pk\": {\"S\": \"zipped\"}}}")
            .body("Item.pk.S", equalTo("zipped"));
    }

    @Test
    void anEmptyPrefixOrMissingBucketFailsTheOperation() {
        createTable("BulkNoInput");
        String arn = start(startRequest("BulkNoInput", "nothing-here/", "NONE", "[\"ERROR\"]", "none-out"));
        assertEquals("FAILED", pollUntilDone(arn));
        describe(arn).then()
            .body("BulkOperationDescription.FailureCode", equalTo("ValidationException"))
            .body("BulkOperationDescription.EndTime", notNullValue());

        String missing = start(startRequest("BulkNoInput", "x/", "NONE", "[\"ERROR\"]", "none-out")
                .replace("\"" + INPUT_BUCKET + "\"", "\"no-such-bulk-bucket\""));
        assertEquals("FAILED", pollUntilDone(missing));
        describe(missing).then().body("BulkOperationDescription.FailureCode", equalTo("S3NoSuchBucket"));
    }

    @Test
    void startValidatesTheRequest() {
        createTable("BulkValidation");
        ddb("StartBulkPutItems", "{\"TableName\": \"BulkValidation\"}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("2 validation errors detected: "
                    + "Value null at 'inputS3Configuration' failed to satisfy constraint: Member must not be null; "
                    + "Value null at 'outputS3Configuration' failed to satisfy constraint: Member must not be null"));

        ddb("StartBulkPutItems", startRequest("BulkValidation", "p/", "NONE", "[\"ERROR\", \"NOPE\"]", "o")
                .replace("\"InputFormat\": \"DYNAMODB_JSON\"", "\"InputFormat\": \"CSV\"")
                .replace("}\n}", "},\n\"MaxWriteRequestUnits\": 10\n}"))
            .statusCode(400)
            .body("message", startsWith("3 validation errors detected: "))
            .body("message", containsString("Value 'CSV' at 'inputS3Configuration.inputFormat' failed to satisfy "
                    + "constraint: Member must satisfy enum value set: [DYNAMODB_JSON, ION]"))
            .body("message", containsString("Value '[ERROR, NOPE]' at 'outputS3Configuration.outputType'"))
            .body("message", containsString("Value '10' at 'maxWriteRequestUnits' failed to satisfy constraint: "
                    + "Member must have value greater than or equal to 1024"));

        ddb("StartBulkPutItems", startRequest("BulkValidation", "p/", "NONE", "[\"ERROR\"]", "o")
                .replace("\"InputFormat\": \"DYNAMODB_JSON\"", "\"InputFormat\": \"ION\""))
            .statusCode(400)
            .body("message", equalTo("Unsupported InputFormat: ION. Floci reads DYNAMODB_JSON only"));

        ddb("StartBulkPutItems", startRequest("BulkValidation", "p/", "NONE", "[\"ERROR\"]", "o")
                .replace("\"OutputType\"", "\"S3SseAlgorithm\": \"KMS\", \"OutputType\""))
            .statusCode(400)
            .body("message", equalTo("S3SseKmsKeyId is required when S3SseAlgorithm is KMS"));

        ddb("StartBulkPutItems", startRequest("NoSuchBulkTable", "p/", "NONE", "[\"ERROR\"]", "o"))
            .statusCode(400)
            .body("__type", endsWith("ResourceNotFoundException"));
    }

    @Test
    void aClientTokenReturnsTheSameOperationAndRefusesOtherParameters() {
        createTable("BulkToken");
        putObject("token/data.json", "{\"Item\":{\"pk\":{\"S\":\"t\"}}}\n");
        String request = startRequest("BulkToken", "token/", "NONE", "[\"ERROR\"]", "token-out")
                .replace("\"TableName\"", "\"ClientToken\": \"bulk-token-1\", \"TableName\"");

        String arn = start(request);
        assertEquals("COMPLETED", pollUntilDone(arn));
        ddb("StartBulkPutItems", request)
            .statusCode(200)
            .body("BulkOperationDescription.BulkOperationArn", equalTo(arn))
            .body("BulkOperationDescription.BulkOperationStatus", equalTo("COMPLETED"));

        // The retry is compared as the first call resolved it: the table by its ARN, the default tier spelled out.
        String tableArn = ddb("DescribeTable", "{\"TableName\": \"BulkToken\"}")
            .statusCode(200).extract().path("Table.TableArn");
        ddb("StartBulkPutItems", request
                .replace("\"TableName\": \"BulkToken\"", "\"TableName\": \"" + tableArn + "\"")
                .replace("\"ClientToken\"", "\"PerformanceTier\": \"STANDARD\", \"ClientToken\""))
            .statusCode(200)
            .body("BulkOperationDescription.BulkOperationArn", equalTo(arn));

        ddb("StartBulkPutItems", request.replace("\"token-out\"", "\"other-out\""))
            .statusCode(400)
            .body("__type", endsWith("IdempotentParameterMismatchException"));
    }

    @Test
    void aTableTakesOneOperationAtATimeAndATierTakesFive() {
        holdWorkers();
        for (int i = 0; i < 6; i++) {
            createTable("BulkLimit" + i);
        }
        start(startRequest("BulkLimit0", "limit/", "NONE", "[\"ERROR\"]", "limit-out"));
        ddb("StartBulkPutItems", startRequest("BulkLimit0", "limit/", "NONE", "[\"ERROR\"]", "limit-out"))
            .statusCode(400)
            .body("__type", endsWith("ResourceInUseException"));

        for (int i = 1; i < 5; i++) {
            start(startRequest("BulkLimit" + i, "limit/", "NONE", "[\"ERROR\"]", "limit-out"));
        }
        ddb("StartBulkPutItems", startRequest("BulkLimit5", "limit/", "NONE", "[\"ERROR\"]", "limit-out"))
            .statusCode(400)
            .body("__type", endsWith("LimitExceededException"))
            .body("message", equalTo("Too many operations for a given subscriber."));
        start(startRequest("BulkLimit5", "limit/", "NONE", "[\"ERROR\"]", "limit-out")
                .replace("\"TableName\"", "\"PerformanceTier\": \"ACCELERATED\", \"TableName\""));
    }

    @Test
    void cancelStopsAnOperationBeforeItReadsItsInput() {
        holdWorkers();
        createTable("BulkCancel");
        putObject("cancel/data.json", "{\"Item\":{\"pk\":{\"S\":\"never\"}}}\n");
        String arn = start(startRequest("BulkCancel", "cancel/", "NONE", "[\"ERROR\"]", "cancel-out"));

        ddb("CancelBulkOperation", "{\"BulkOperationArn\": \"" + arn + "\"}")
            .statusCode(200)
            .body("BulkOperationArn", equalTo(arn))
            .body("BulkOperationStatus", equalTo("CANCELLING"));
        describe(arn).then().body("BulkOperationDescription.BulkOperationStatus", equalTo("CANCELLING"));

        releaseWorkers();
        assertEquals("CANCELLED", pollUntilDone(arn));
        describe(arn).then()
            .body("BulkOperationDescription.FailureCode", equalTo("RequestCancelled"))
            .body("BulkOperationDescription.ProcessedItemCount", equalTo(0));
        ddb("GetItem", "{\"TableName\": \"BulkCancel\", \"Key\": {\"pk\": {\"S\": \"never\"}}}")
            .body("$", not(hasKey("Item")));
        List<String> manifest = lines(getObject("cancel-out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":"
                + operationId(arn) + "/manifest-files.json"));
        assertTrue(manifest.get(0).contains("\"fileProcessingStatus\":\"NOT_PROCESSED\""), manifest.get(0));

        ddb("CancelBulkOperation", "{\"BulkOperationArn\": \"" + arn + "\"}")
            .statusCode(200).body("BulkOperationStatus", equalTo("CANCELLED"));
    }

    @Test
    void aTableDeletedUnderTheOperationFailsIt() {
        holdWorkers();
        createTable("BulkDeleted");
        putObject("deleted/data.json", "{\"Item\":{\"pk\":{\"S\":\"orphan\"}}}\n");
        String arn = start(startRequest("BulkDeleted", "deleted/", "NONE", "[\"ERROR\"]", "deleted-out"));
        ddb("DeleteTable", "{\"TableName\": \"BulkDeleted\"}").statusCode(200);

        releaseWorkers();
        assertEquals("FAILED", pollUntilDone(arn));
        describe(arn).then()
            .body("BulkOperationDescription.FailureCode", equalTo("DynamoDBResourceNotFoundException"));
    }

    /** The order itself is covered with a controlled clock in DynamoDbBulkOperationServiceTest. */
    @Test
    void listReturnsEveryOperationInPages() {
        holdWorkers();
        List<String> started = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            createTable("BulkList" + i);
            started.add(start(startRequest("BulkList" + i, "list/", "NONE", "[\"ERROR\"]", "list-out")));
        }

        Response first = ddb("ListBulkOperations", "{\"MaxResults\": 2}").extract().response();
        first.then()
            .statusCode(200)
            .body("BulkOperationsSummaryList", hasSize(2))
            .body("BulkOperationsSummaryList[0].BulkOperationStatus", notNullValue())
            .body("BulkOperationsSummaryList[0].StartTime", notNullValue())
            .body("NextToken", matchesPattern("([0-9a-f]{16})+"));
        List<String> listed = new ArrayList<>(first.jsonPath().getList("BulkOperationsSummaryList.BulkOperationArn"));
        String token = first.jsonPath().getString("NextToken");
        while (token != null) {
            Response page = ddb("ListBulkOperations", "{\"MaxResults\": 25, \"NextToken\": \"" + token + "\"}")
                .extract().response();
            page.then().statusCode(200);
            listed.addAll(page.jsonPath().getList("BulkOperationsSummaryList.BulkOperationArn"));
            token = page.jsonPath().getString("NextToken");
        }
        assertTrue(listed.containsAll(started), listed.toString());
        assertEquals(listed.size(), new HashSet<>(listed).size(), "an operation listed twice: " + listed);

        ddb("ListBulkOperations", "{\"MaxResults\": 26}")
            .statusCode(400)
            .body("message", equalTo("1 validation error detected: Value '26' at 'maxResults' failed to satisfy "
                    + "constraint: Member must have value less than or equal to 25"));
        ddb("ListBulkOperations", "{\"NextToken\": \"xyz\"}")
            .statusCode(400)
            .body("message", containsString("Member must satisfy regular expression pattern: ([0-9a-f]{16})+"));
    }

    @Test
    void describeAndCancelRequireAKnownArn() {
        String unknown = ARN_PREFIX + "01759414677739-041d6d92";
        describe(unknown).then().statusCode(400).body("__type", endsWith("ResourceNotFoundException"));
        ddb("CancelBulkOperation", "{\"BulkOperationArn\": \"" + unknown + "\"}")
            .statusCode(400).body("__type", endsWith("ResourceNotFoundException"));
        describe("arn:too-short")
            .then()
            .statusCode(400)
            .body("message", equalTo("1 validation error detected: Value 'arn:too-short' at 'bulkOperationArn' "
                    + "failed to satisfy constraint: Member must have length greater than or equal to 37"));
    }

    // --- helpers ---

    @Test
    void aRecordPutItemWouldRefuseIsAnErrorAndTrailingContentStopsItsObject() {
        createTable("BulkRefused");
        putObject("refused/a.json", """
                {"Item":{"pk":{"S":"empty-set"},"tags":{"SS":[]}}}
                {"Item":{"pk":{"S":"null-false"},"d":{"NULL":false}}}
                {"Item":{"pk":{"S":"empty-condition"}},"ConditionExpression":""}
                {"Item":{"pk":{"S":"written"}}}
                """);
        putObject("refused/b.json", """
                {"Item":{"pk":{"S":"trailing"}}} garbage
                {"Item":{"pk":{"S":"after-trailing"}}}
                """);

        String arn = start(startRequest("BulkRefused", "refused/", "NONE", "[\"ERROR\"]", "refused-out"));
        assertEquals("COMPLETED_WITH_ERRORS", pollUntilDone(arn));
        describe(arn).then()
            .body("BulkOperationDescription.ProcessedItemCount", equalTo(5))
            .body("BulkOperationDescription.FailedItemCount", equalTo(4));
        for (String key : List.of("empty-set", "null-false", "empty-condition", "trailing", "after-trailing")) {
            ddb("GetItem", "{\"TableName\": \"BulkRefused\", \"Key\": {\"pk\": {\"S\": \"" + key + "\"}}}")
                .statusCode(200).body("$", not(hasKey("Item")));
        }
        ddb("GetItem", "{\"TableName\": \"BulkRefused\", \"Key\": {\"pk\": {\"S\": \"written\"}}}")
            .body("Item.pk.S", equalTo("written"));

        String root = "refused-out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":" + operationId(arn);
        List<String> manifest = lines(getObject(root + "/manifest-files.json"));
        assertTrue(manifest.get(1).contains("\"fileProcessingStatus\":\"PARTIALLY_PROCESSED\""), manifest.get(1));
    }

    @Test
    void aRecordWithANullValueGetsTheErrorOfPutItem() throws IOException {
        createTable("BulkNulls");
        List<String> members = List.of(
                "\"Item\":{\"pk\":{\"S\":\"a\"},\"b\":null}",
                "\"Item\":{\"pk\":{\"S\":\"a\"},\"b\":{\"M\":{\"c\":null}}}",
                "\"Item\":{\"pk\":{\"S\":\"a\"},\"b\":{\"L\":[null]}}",
                "\"Item\":{\"pk\":{\"S\":\"a\"},\"b\":{\"NS\":[\"1\",null]}}",
                "\"Item\":{\"pk\":{\"S\":null}}",
                "\"Item\":{\"pk\":{\"S\":\"a\"}},\"ConditionExpression\":\"a = :v\",\"ExpressionAttributeValues\":{\":v\":null}");
        putObject("nulls/data.json", members.stream().map(record -> "{" + record + "}").collect(Collectors.joining("\n")));

        String arn = start(startRequest("BulkNulls", "nulls/", "NONE", "[\"ERROR\"]", "nulls-out"));
        assertEquals("COMPLETED_WITH_ERRORS", pollUntilDone(arn));

        List<String> errors = gzippedLines("nulls-out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":" + operationId(arn)
                + "-0/output/errors/output-00000.json.gz");
        assertEquals(members.size(), errors.size());
        for (int i = 0; i < members.size(); i++) {
            String refusal = ddb("PutItem", "{\"TableName\":\"BulkNulls\"," + members.get(i) + "}")
                    .statusCode(400).body("__type", endsWith("ValidationException")).extract().path("message");
            assertTrue(errors.get(i).contains("\"" + refusal + "\""), refusal + " in " + errors.get(i));
        }
    }

    @Test
    void aRecordPutItemCannotReadStopsItsObject() throws IOException {
        createTable("BulkUnreadable");
        List<String> members = List.of(
                "\"Item\":{\"pk\":{\"S\":\"a\"},\"b\":{\"S\":5}}",
                "\"Item\":{\"pk\":{\"S\":\"a\"},\"b\":{\"BOOL\":\"x\"}}",
                "\"Item\":{\"pk\":{\"S\":\"a\"},\"b\":{\"B\":\"*\"}}",
                "\"Item\":{\"pk\":{\"S\":\"a\"},\"b\":\"text\"}",
                "\"Item\":{\"pk\":{\"S\":\"a\"}},\"ExpressionAttributeValues\":{\":v\":{\"SS\":\"x\"}}");
        for (int i = 0; i < members.size(); i++) {
            putObject("unreadable/" + i + ".json", """
                    {"Item":{"pk":{"S":"before-%d"}}}
                    {%s}
                    {"Item":{"pk":{"S":"after-%d"}}}
                    """.formatted(i, members.get(i), i));
        }

        String arn = start(startRequest("BulkUnreadable", "unreadable/", "NONE", "[\"ERROR\"]", "unreadable-out"));
        assertEquals("COMPLETED_WITH_ERRORS", pollUntilDone(arn));
        ddb("Scan", "{\"TableName\": \"BulkUnreadable\"}")
            .body("Items.pk.S", containsInAnyOrder("before-0", "before-1", "before-2", "before-3", "before-4"));

        String root = "unreadable-out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":" + operationId(arn);
        List<String> errors = gzippedLines(root + "-0/output/errors/output-00000.json.gz");
        assertEquals(members.size(), errors.size());
        for (int i = 0; i < members.size(); i++) {
            String refusal = ddb("PutItem", "{\"TableName\":\"BulkUnreadable\"," + members.get(i) + "}")
                    .statusCode(400).body("__type", endsWith("SerializationException")).extract().path("message");
            JsonPath error = JsonPath.from(errors.get(i));
            assertEquals(List.of("Invalid record: " + refusal), error.getList("errorMessages"));
            assertEquals(Set.of("inputSourceArn"), error.getMap("itemLocation").keySet());
        }
        for (String line : lines(getObject(root + "/manifest-files.json"))) {
            assertTrue(line.contains("\"PARTIALLY_PROCESSED\",\"processedRanges\":[[0,0]]"), line);
        }
    }

    @Test
    void anObjectNotReadToItsEndFailsTheOperationAfterTheOthers() {
        createTable("BulkUnread");
        putObject("unread/a.json", "not json\n" + "{\"Item\":{\"pk\":{\"S\":\"unread\"}}}\n".repeat(1000));
        putObject("unread/b.json", "{\"Item\":{\"pk\":{\"S\":\"other\"}}}\n");

        String arn = start(startRequest("BulkUnread", "unread/", "NONE", "[\"ERROR\"]", "unread-out"));
        assertEquals("FAILED", pollUntilDone(arn));
        describe(arn).then()
            .body("BulkOperationDescription.FailureCode", equalTo("ValidationException"))
            .body("BulkOperationDescription.FailedItemCount", equalTo(1));
        ddb("Scan", "{\"TableName\": \"BulkUnread\"}").body("Items.pk.S", contains("other"));

        List<String> manifest = lines(getObject("unread-out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":"
                + operationId(arn) + "/manifest-files.json"));
        assertTrue(manifest.get(0).contains("\"PARTIALLY_PROCESSED\",\"processedRanges\":[]"), manifest.get(0));
        assertTrue(manifest.get(1).contains("\"FULLY_PROCESSED\""), manifest.get(1));
    }

    @Test
    void aTableDeletedAndCreatedAgainIsNotWritten() {
        holdWorkers();
        createTable("BulkRecreated");
        putObject("recreated/data.json", "{\"Item\":{\"pk\":{\"S\":\"stale\"}}}\n");
        String arn = start(startRequest("BulkRecreated", "recreated/", "NONE", "[\"ERROR\"]", "recreated-out"));
        ddb("DeleteTable", "{\"TableName\": \"BulkRecreated\"}").statusCode(200);
        createTable("BulkRecreated");

        releaseWorkers();
        assertEquals("FAILED", pollUntilDone(arn));
        describe(arn).then()
            .body("BulkOperationDescription.FailureCode", equalTo("DynamoDBResourceNotFoundException"));
        ddb("GetItem", "{\"TableName\": \"BulkRecreated\", \"Key\": {\"pk\": {\"S\": \"stale\"}}}")
            .statusCode(200).body("$", not(hasKey("Item")));
    }

    @Test
    void aResetStopsAWorkerStartedBeforeIt() {
        holdWorkers();
        createTable("BulkReset");
        putObject("reset/data.json", "{\"Item\":{\"pk\":{\"S\":\"before-reset\"}}}\n");
        // ACCELERATED, so the operation this leaves in progress (a real reset wipes it) takes no STANDARD slot.
        String arn = start(startRequest("BulkReset", "reset/", "NONE", "[\"ERROR\"]", "reset-out")
                .replace("\"TableName\"", "\"PerformanceTier\": \"ACCELERATED\", \"TableName\""));

        unwrapped().beforeReset();
        unwrapped().afterReset();
        releaseWorkers();

        ddb("GetItem", "{\"TableName\": \"BulkReset\", \"Key\": {\"pk\": {\"S\": \"before-reset\"}}}")
            .statusCode(200).body("$", not(hasKey("Item")));
        describe(arn).then()
            .body("BulkOperationDescription.BulkOperationStatus", equalTo("IN_PROGRESS"))
            .body("BulkOperationDescription.ProcessedItemCount", equalTo(0));
    }

    @Test
    void anOutputBucketOfAnotherOwnerFailsTheOperation() {
        createTable("BulkOutputOwner");
        putObject("owner/data.json", "{\"Item\":{\"pk\":{\"S\":\"o\"}}}\n");
        String arn = start(startRequest("BulkOutputOwner", "owner/", "NONE", "[\"ERROR\"]", "owner-out")
                .replace("\"OutputType\"", "\"S3BucketOwner\": \"111111111111\", \"OutputType\""));

        assertEquals("FAILED", pollUntilDone(arn));
        describe(arn).then()
            .body("BulkOperationDescription.FailureCode", equalTo("S3AccessDenied"))
            .body("BulkOperationDescription.FailureMessage", startsWith("Manifest is not available."));
    }

    @Test
    void anSseCObjectIsReportedAndLeftUnread() throws Exception {
        createTable("BulkSseC");
        // New buckets refuse SSE-C uploads, as on AWS; this one takes them.
        String bucket = "bulk-ssec-bucket";
        given().when().put("/" + bucket).then().statusCode(anyOf(equalTo(200), equalTo(409)));
        given()
            .body("<ServerSideEncryptionConfiguration><Rule><BlockedEncryptionTypes>"
                    + "<EncryptionType>NONE</EncryptionType></BlockedEncryptionTypes></Rule>"
                    + "</ServerSideEncryptionConfiguration>")
            .when().put("/" + bucket + "?encryption")
            .then().statusCode(200);
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 7);
        String keyBase64 = Base64.getEncoder().encodeToString(key);
        String keyMd5 = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(key));
        given()
            .header("Content-Type", "application/octet-stream")
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", keyBase64)
            .header("x-amz-server-side-encryption-customer-key-MD5", keyMd5)
            .body("{\"Item\":{\"pk\":{\"S\":\"secret\"}}}\n".getBytes(StandardCharsets.UTF_8))
            .when().put("/" + bucket + "/ssec/data.json")
            .then().statusCode(200);

        String arn = start(startRequest("BulkSseC", "ssec/", "NONE", "[\"ERROR\"]", "ssec-out")
                .replaceFirst(INPUT_BUCKET, bucket));
        assertEquals("FAILED", pollUntilDone(arn));
        ddb("GetItem", "{\"TableName\": \"BulkSseC\", \"Key\": {\"pk\": {\"S\": \"secret\"}}}")
            .statusCode(200).body("$", not(hasKey("Item")));
        String root = "ssec-out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":" + operationId(arn);
        assertTrue(getObject(root + "/manifest-files.json").contains("\"fileProcessingStatus\":\"NOT_PROCESSED\""));
    }

    @Test
    void malformedUtf8StopsItsObjectAndKeepsTheRecordsBeforeIt() throws IOException {
        createTable("BulkUtf8");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (String pk : List.of("u0", "u1", "u2")) {
            body.writeBytes(("{\"Item\":{\"pk\":{\"S\":\"" + pk + "\"}}}\n").getBytes(StandardCharsets.UTF_8));
        }
        body.writeBytes("{\"Item\":{\"pk\":{\"S\":\"bad".getBytes(StandardCharsets.UTF_8));
        body.write(0xff);
        body.writeBytes("\"}}}\n{\"Item\":{\"pk\":{\"S\":\"after\"}}}\n".getBytes(StandardCharsets.UTF_8));
        putObjectBytes("utf8/data.json", body.toByteArray());

        String arn = start(startRequest("BulkUtf8", "utf8/", "NONE", "[\"ERROR\"]", "utf8-out"));
        assertEquals("COMPLETED_WITH_ERRORS", pollUntilDone(arn));
        ddb("Scan", "{\"TableName\": \"BulkUtf8\"}").statusCode(200).body("Count", equalTo(3));
        ddb("GetItem", "{\"TableName\": \"BulkUtf8\", \"Key\": {\"pk\": {\"S\": \"after\"}}}")
            .statusCode(200).body("$", not(hasKey("Item")));

        String root = "utf8-out/AWSDynamoDB/BulkOperation/" + ACCOUNT + ":" + operationId(arn);
        String manifest = getObject(root + "/manifest-files.json");
        assertTrue(manifest.contains("\"fileProcessingStatus\":\"PARTIALLY_PROCESSED\""), manifest);
        assertTrue(manifest.contains("\"processedRanges\":[[0,2]]"), manifest);
        List<String> errors = gzippedLines(root + "-0/output/errors/output-00000.json.gz");
        assertEquals(1, errors.size());
        assertTrue(!errors.get(0).contains("itemIndex") && errors.get(0).contains("UTF-8"), errors.get(0));
    }

    private DynamoDbBulkOperationService unwrapped() {
        return ClientProxy.unwrap(bulkOperations);
    }

    private void holdWorkers() {
        Executor holding = heldWorkers::add;
        unwrapped().useWorkers(holding);
    }

    private static String startRequest(String table, String inputPrefix, String compression, String outputTypes,
                                       String outputPrefix) {
        return """
                {
                    "TableName": "%s",
                    "InputS3Configuration": {"S3Bucket": "%s", "S3KeyPrefix": "%s", "InputFormat": "DYNAMODB_JSON", "InputCompressionType": "%s"},
                    "OutputS3Configuration": {"S3Bucket": "%s", "S3KeyPrefix": "%s", "OutputType": %s}
                }
                """.formatted(table, INPUT_BUCKET, inputPrefix, compression, OUTPUT_BUCKET, outputPrefix, outputTypes);
    }

    private String start(String request) {
        return ddb("StartBulkPutItems", request)
            .statusCode(200)
            .extract().jsonPath().getString("BulkOperationDescription.BulkOperationArn");
    }

    private Response describe(String arn) {
        return ddb("DescribeBulkOperation", "{\"BulkOperationArn\": \"" + arn + "\"}").extract().response();
    }

    private String pollUntilDone(String arn) {
        return await().alias("DescribeBulkOperation for " + arn)
                .pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(10))
                .until(() -> describe(arn).then().statusCode(200)
                                .extract().<String>path("BulkOperationDescription.BulkOperationStatus"),
                        status -> !"IN_PROGRESS".equals(status) && !"CANCELLING".equals(status));
    }

    private static String operationId(String arn) {
        return arn.substring(arn.lastIndexOf('/') + 1);
    }

    private void createTable(String tableName) {
        ddb("CreateTable", """
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName)).statusCode(200);
    }

    private Response streams(String action, String body) {
        return given()
            .header("X-Amz-Target", "DynamoDBStreams_20120810." + action)
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body(body)
            .when().post("/");
    }

    private void putObject(String key, String body) {
        putObjectBytes(key, body.getBytes(StandardCharsets.UTF_8));
    }

    private void putObjectBytes(String key, byte[] body) {
        given()
            .header("Content-Type", "application/octet-stream")
            .body(body)
            .when().put("/" + INPUT_BUCKET + "/" + key)
            .then().statusCode(200);
    }

    private byte[] getObjectBytes(String key) {
        return given().when().get("/" + OUTPUT_BUCKET + "/" + key)
            .then().statusCode(200).extract().asByteArray();
    }

    private String getObject(String key) {
        return new String(getObjectBytes(key), StandardCharsets.UTF_8);
    }

    private static List<String> lines(String text) {
        return text.lines().filter(line -> !line.isBlank()).toList();
    }

    private List<String> gzippedLines(String key) throws IOException {
        return lines(new String(GzipFixtures.gunzip(getObjectBytes(key)), StandardCharsets.UTF_8));
    }
}

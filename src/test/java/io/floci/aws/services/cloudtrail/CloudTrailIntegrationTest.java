package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.GZIPInputStream;

import static io.floci.aws.testing.CloudTrailRequests.invokeCloudTrail;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end smoke test for the CloudTrail control plane + S3 hook + log
 * writer pipeline. Sets up a trail, exercises the five hooked S3 ops, forces
 * a flush, and verifies that a gzipped CloudTrail log file lands in the
 * destination bucket with the right record shape.
 */
@QuarkusTest
class CloudTrailIntegrationTest {

    private static final String CT_TARGET = "CloudTrail_20131101.";
    private static final String JSON11 = "application/x-amz-json-1.1";

    @Inject
    CloudTrailLogWriter writer;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void s3DataEventsLandAsGzippedLogFilesInDestinationBucket() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String sourceBucket = "audit-source-" + suffix;
        String destBucket = "audit-logs-" + suffix;
        String trailName = "audit-trail-" + suffix;

        // 1. Buckets
        createBucket(sourceBucket);
        createBucket(destBucket);

        // 2. CreateTrail
        invokeCloudTrail("CreateTrail", String.format("""
                {
                  "Name": "%s",
                  "S3BucketName": "%s",
                  "IsMultiRegionTrail": true,
                  "IncludeGlobalServiceEvents": true,
                  "EnableLogFileValidation": true
                }
                """, trailName, destBucket))
            .then()
                .statusCode(200)
                .body(containsString("\"TrailARN\""));

        // 3. PutEventSelectors — match all S3 objects in the source bucket
        invokeCloudTrail("PutEventSelectors", String.format("""
                {
                  "TrailName": "%s",
                  "EventSelectors": [
                    {
                      "ReadWriteType": "All",
                      "IncludeManagementEvents": false,
                      "DataResources": [
                        {
                          "Type": "AWS::S3::Object",
                          "Values": ["arn:aws:s3:::%s/"]
                        }
                      ]
                    }
                  ]
                }
                """, trailName, sourceBucket))
            .then()
                .statusCode(200)
                .body(containsString("\"EventSelectors\""));

        // 4. StartLogging
        invokeCloudTrail("StartLogging",
                String.format("{\"Name\":\"%s\"}", trailName))
            .then()
                .statusCode(200);

        // 5. Drive S3 traffic against the source bucket — covers all five
        //    hooked ops plus a denial path (NoSuchKey on a missing GetObject).
        putObject(sourceBucket, "documents/hello.txt", "hello-world");
        getObject(sourceBucket, "documents/hello.txt", 200);
        headObject(sourceBucket, "documents/hello.txt", 200);
        listObjects(sourceBucket);
        getObject(sourceBucket, "documents/missing.txt", 404);
        // Ranged reads are recorded too, a range that starts past the end of the object as InvalidRange.
        given().header("Range", "bytes=0-4")
            .when().get("/" + sourceBucket + "/documents/hello.txt")
            .then().statusCode(206);
        given().header("Range", "bytes=100-")
            .when().get("/" + sourceBucket + "/documents/hello.txt")
            .then().statusCode(416);
        given().header("Range", "bytes=100-")
            .when().head("/" + sourceBucket + "/documents/hello.txt")
            .then().statusCode(416);
        deleteObject(sourceBucket, "documents/hello.txt");

        // 6. Force the writer to flush — bypasses the scheduled cadence.
        writer.flushNow();

        // 7. List the destination bucket and find the log file.
        String listingXml = given()
            .when().get("/" + destBucket + "?list-type=2")
            .then().statusCode(200)
            .extract().asString();

        // Expect AWS-shaped key: AWSLogs/<account>/CloudTrail/<region>/yyyy/MM/dd/<file>.json.gz
        assertTrue(listingXml.contains("AWSLogs/"),
                "Destination bucket missing AWSLogs prefix; got:\n" + listingXml);
        assertTrue(listingXml.contains("/CloudTrail/"),
                "Destination bucket missing CloudTrail segment; got:\n" + listingXml);
        assertTrue(listingXml.contains(".json.gz"),
                "Destination bucket missing .json.gz file; got:\n" + listingXml);

        String logKey = extractFirstKey(listingXml);
        assertNotNull(logKey, "Could not parse first <Key> from listing:\n" + listingXml);

        // 8. Download the log file and decompress.
        byte[] gz = given()
            .when().get("/" + destBucket + "/" + logKey)
            .then().statusCode(200)
            .extract().asByteArray();

        byte[] json;
        try (GZIPInputStream gzin = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            json = gzin.readAllBytes();
        }

        // 9. Verify record shape.
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        JsonNode envelope = mapper.readTree(json);
        JsonNode records = envelope.get("Records");
        assertNotNull(records, "Missing Records[] in log file:\n" + new String(json));
        assertTrue(records.isArray(), "Records is not an array");
        assertTrue(records.size() >= 5,
                "Expected at least 5 records (Put/Get/Head/List/Delete + denial), got " + records.size()
                        + ":\n" + new String(json));

        boolean sawPut = false, sawGet = false, sawDelete = false, sawNoSuchKey = false;
        boolean sawRangedGet = false, sawGetInvalidRange = false, sawHeadInvalidRange = false;
        for (JsonNode rec : records) {
            assertEquals("1.11", rec.path("eventVersion").asString(),
                    "Bad eventVersion: " + rec);
            assertEquals("s3.amazonaws.com", rec.path("eventSource").asString(),
                    "Bad eventSource: " + rec);
            assertEquals("Data", rec.path("eventCategory").asString(),
                    "Bad eventCategory: " + rec);
            assertEquals("AwsApiCall", rec.path("eventType").asString(),
                    "Bad eventType: " + rec);
            assertNotNull(rec.path("eventID").asString(null), "Missing eventID");
            assertNotNull(rec.path("requestID").asString(null), "Missing requestID");
            assertEquals("IAMUser", rec.path("userIdentity").path("type").asString(),
                    "Bad userIdentity.type: " + rec);

            String name = rec.path("eventName").asString();
            if ("PutObject".equals(name)) sawPut = true;
            if ("GetObject".equals(name) && rec.path("errorCode").isMissingNode()) sawGet = true;
            if ("DeleteObject".equals(name)) sawDelete = true;
            if ("NoSuchKey".equals(rec.path("errorCode").asString(null))) sawNoSuchKey = true;
            if ("GetObject".equals(name) && rec.path("errorCode").isMissingNode()
                    && rec.path("additionalEventData").path("bytesTransferredOut").asLong() == 5) {
                sawRangedGet = true;
            }
            if ("InvalidRange".equals(rec.path("errorCode").asString(null))) {
                sawGetInvalidRange |= "GetObject".equals(name);
                sawHeadInvalidRange |= "HeadObject".equals(name);
            }
        }
        assertTrue(sawPut, "Expected a PutObject record");
        assertTrue(sawGet, "Expected a successful GetObject record");
        assertTrue(sawDelete, "Expected a DeleteObject record");
        assertTrue(sawNoSuchKey, "Expected a GetObject NoSuchKey record");
        assertTrue(sawRangedGet, "Expected a GetObject record of the 5 bytes of a ranged read");
        assertTrue(sawGetInvalidRange, "Expected a GetObject InvalidRange record");
        assertTrue(sawHeadInvalidRange, "Expected a HeadObject InvalidRange record");
    }

    @Test
    void lookupEventsRefusesMalformedTimeBoundsAndLookupAttributes() {
        invokeCloudTrail("LookupEvents", "{\"StartTime\":\"2026-01-01\"}")
            .then().statusCode(400).body(containsString("SerializationException"));
        invokeCloudTrail("LookupEvents", "{\"EndTime\":true}")
            .then().statusCode(400).body(containsString("SerializationException"));
        invokeCloudTrail("LookupEvents", "{\"LookupAttributes\":{}}")
            .then().statusCode(400).body(containsString("SerializationException"));
        invokeCloudTrail("LookupEvents", "{\"LookupAttributes\":[\"EventName\"]}")
            .then().statusCode(400).body(containsString("SerializationException"));
        invokeCloudTrail("LookupEvents",
                "{\"LookupAttributes\":[{\"AttributeKey\":\"EventName\",\"AttributeValue\":\"\"}]}")
            .then().statusCode(400)
                .body("__type", containsString("InvalidLookupAttributesException"))
                .body("message", equalTo("Lookup attribute key is invalid"));
    }

    @Test
    void lookupEventsAnswersAwsFixedRejectionMessages() {
        invokeCloudTrail("LookupEvents", "{\"StartTime\":1790000000,\"EndTime\":1780000000}")
            .then().statusCode(400)
                .body("__type", containsString("InvalidTimeRangeException"))
                .body("message", equalTo("The start time precedes the end time."));
        invokeCloudTrail("LookupEvents", "{\"NextToken\":\"not-a-real-token\"}")
            .then().statusCode(400)
                .body("__type", containsString("InvalidNextTokenException"))
                .body("message", equalTo("Can't decrypt marker"));
        invokeCloudTrail("LookupEvents", "{\"EventCategory\":\"not-a-category\"}")
            .then().statusCode(400)
                .body("__type", containsString("InvalidEventCategoryException"))
                .body("message", equalTo("Invalid event category specified."));
        invokeCloudTrail("LookupEvents",
                "{\"LookupAttributes\":[{\"AttributeKey\":\"NotARealAttributeKey\",\"AttributeValue\":\"x\"}]}")
            .then().statusCode(400)
                .body("__type", containsString("InvalidLookupAttributesException"))
                .body("message", equalTo("Lookup attribute key cannot be null or empty."));
        invokeCloudTrail("LookupEvents",
                "{\"LookupAttributes\":[{\"AttributeKey\":\"ReadOnly\",\"AttributeValue\":\"maybe\"}]}")
            .then().statusCode(400)
                .body("__type", containsString("InvalidLookupAttributesException"))
                .body("message", equalTo("Lookup attribute key is invalid"));
    }

    @Test
    void lookupEventsReturnsEmptyEventPage() {
        // S3 records CreateBucket as a management event, so another test's bucket would be found here.
        invokeCloudTrailInAnEmptyAccount("LookupEvents", """
                {
                    "LookupAttributes": [
                        {"AttributeKey": "EventName", "AttributeValue": "CreateBucket"}
                    ],
                    "MaxResults": 10
                }
                """)
        .then()
            .statusCode(200)
            .body("Events", hasSize(0));
    }

    @Test
    void lookupEventsAcceptsOmittedAndPositiveMaxResults() {
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":null}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":1}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":50}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":51}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":1000}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":1001}")
            .then().statusCode(200).body("Events", hasSize(0));
    }

    @Test
    void lookupEventsCoercesFractionalMaxResultsLikeTheSdkParser() {
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":0.5}")
            .then().statusCode(400)
                .body(containsString("InvalidMaxResultsException"))
                .body(containsString("A max results value of 0 is invalid."));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":-0.5}")
            .then().statusCode(400)
                .body(containsString("InvalidMaxResultsException"))
                .body(containsString("A max results value of 0 is invalid."));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":1.5}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":50.9}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":1000.5}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":2147483648}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":-2147483649}")
            .then().statusCode(400)
                .body(containsString("InvalidMaxResultsException"))
                .body(containsString("A max results value of -2147483648 is invalid."));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":1e309}")
            .then().statusCode(200).body("Events", hasSize(0));
        invokeCloudTrailInAnEmptyAccount("LookupEvents", "{\"MaxResults\":-1e309}")
            .then().statusCode(400)
                .body(containsString("InvalidMaxResultsException"))
                .body(containsString("A max results value of -2147483648 is invalid."));
    }

    @Test
    void lookupEventsRejectsNonPositiveMaxResults() {
        invokeCloudTrail("LookupEvents", "{\"MaxResults\":0}")
            .then().statusCode(400)
                .body(containsString("\"__type\""))
                .body(containsString("InvalidMaxResultsException"))
                .body(containsString("A max results value of 0 is invalid."))
                .body(containsString("Specify max results between 1 and 1000."));
        invokeCloudTrail("LookupEvents", "{\"MaxResults\":-1}")
            .then().statusCode(400)
                .body(containsString("InvalidMaxResultsException"))
                .body(containsString("A max results value of -1 is invalid."))
                .body(containsString("Specify max results between 1 and 1000."));
    }

    @Test
    void lookupEventsRejectsNonNumericMaxResultsAsSerializationErrors() {
        invokeCloudTrail("LookupEvents", "{\"MaxResults\":\"ten\"}")
            .then().statusCode(400)
                .body(containsString("SerializationException"))
                .body(containsString("STRING_VALUE can not be converted to an Integer"));
        invokeCloudTrail("LookupEvents", "{\"MaxResults\":[1]}")
            .then().statusCode(400)
                .body(containsString("SerializationException"))
                .body(containsString("Start of list found where not expected"));
        invokeCloudTrail("LookupEvents", "{\"MaxResults\":{\"a\":1}}")
            .then().statusCode(400)
                .body(containsString("SerializationException"))
                .body(containsString("Start of structure or map found where not expected"));
    }

    @Test
    void describeTrailsRoundTripsCreatedTrail() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trailName = "rt-" + suffix;
        String destBucket = "rt-logs-" + suffix;

        createBucket(destBucket);
        invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s"}
                """, trailName, destBucket))
            .then().statusCode(200);

        invokeCloudTrail("DescribeTrails",
                String.format("{\"trailNameList\":[\"%s\"]}", trailName))
            .then()
                .statusCode(200)
                .body(containsString("\"" + trailName + "\""))
                .body(containsString(destBucket));
    }

    @Test
    void getTrailStatusReflectsStartStopLogging() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trailName = "ss-" + suffix;
        String destBucket = "ss-logs-" + suffix;

        createBucket(destBucket);
        invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s"}
                """, trailName, destBucket))
            .then().statusCode(200);

        invokeCloudTrail("GetTrailStatus",
                String.format("{\"Name\":\"%s\"}", trailName))
            .then().statusCode(200).body(containsString("\"IsLogging\":false"));

        invokeCloudTrail("StartLogging",
                String.format("{\"Name\":\"%s\"}", trailName))
            .then().statusCode(200);

        invokeCloudTrail("GetTrailStatus",
                String.format("{\"Name\":\"%s\"}", trailName))
            .then().statusCode(200).body(containsString("\"IsLogging\":true"));

        invokeCloudTrail("StopLogging",
                String.format("{\"Name\":\"%s\"}", trailName))
            .then().statusCode(200);

        invokeCloudTrail("GetTrailStatus",
                String.format("{\"Name\":\"%s\"}", trailName))
            .then().statusCode(200).body(containsString("\"IsLogging\":false"));
    }

    @Test
    void deleteTrailRemovesItFromDescribeTrails() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trailName = "del-" + suffix;
        String destBucket = "del-logs-" + suffix;

        createBucket(destBucket);
        invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s"}
                """, trailName, destBucket))
            .then().statusCode(200);

        invokeCloudTrail("DescribeTrails",
                String.format("{\"trailNameList\":[\"%s\"]}", trailName))
            .then().statusCode(200).body(containsString(trailName));

        invokeCloudTrail("DeleteTrail",
                String.format("{\"Name\":\"%s\"}", trailName))
            .then().statusCode(200);

        // After deletion, DescribeTrails with the same name yields an empty list
        String body = invokeCloudTrail("DescribeTrails",
                String.format("{\"trailNameList\":[\"%s\"]}", trailName))
            .then().statusCode(200).extract().asString();
        assertTrue(body.contains("\"trailList\":[]"),
                "Expected empty trailList after delete, got: " + body);
    }

    @Test
    void updateTrailReplacesS3BucketName() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trailName = "upd-" + suffix;
        String oldBucket = "upd-old-" + suffix;
        String newBucket = "upd-new-" + suffix;

        createBucket(oldBucket);
        createBucket(newBucket);
        invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s"}
                """, trailName, oldBucket))
            .then().statusCode(200);

        invokeCloudTrail("UpdateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s","IsMultiRegionTrail":true}
                """, trailName, newBucket))
            .then().statusCode(200)
                .body(containsString("\"S3BucketName\":\"" + newBucket + "\""))
                .body(containsString("\"IsMultiRegionTrail\":true"));

        invokeCloudTrail("DescribeTrails",
                String.format("{\"trailNameList\":[\"%s\"]}", trailName))
            .then().statusCode(200)
                .body(containsString(newBucket));
    }

    @Test
    void tagLifecycleAddsListsAndRemovesTags() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trailName = "tag-" + suffix;
        String destBucket = "tag-logs-" + suffix;

        createBucket(destBucket);
        String trailArn = invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s"}
                """, trailName, destBucket))
            .then().statusCode(200)
            .extract().path("TrailARN");

        // A trail with no tags yet returns an entry with an empty TagsList, not an
        // omitted entry.
        invokeCloudTrail("ListTags", String.format("""
                {"ResourceIdList":["%s"]}
                """, trailArn))
            .then().statusCode(200)
                .body("ResourceTagList[0].ResourceId", equalTo(trailArn))
                .body("ResourceTagList[0].TagsList", hasSize(0));

        invokeCloudTrail("AddTags", String.format("""
                {"ResourceId":"%s","TagsList":[{"Key":"env","Value":"prod"},{"Key":"team","Value":"sec"}]}
                """, trailArn))
            .then().statusCode(200);

        invokeCloudTrail("ListTags", String.format("""
                {"ResourceIdList":["%s"]}
                """, trailArn))
            .then().statusCode(200)
                .body("ResourceTagList[0].TagsList", hasSize(2));

        // AddTags overwrites an existing key's value rather than duplicating it.
        invokeCloudTrail("AddTags", String.format("""
                {"ResourceId":"%s","TagsList":[{"Key":"env","Value":"staging"}]}
                """, trailArn))
            .then().statusCode(200);

        invokeCloudTrail("ListTags", String.format("""
                {"ResourceIdList":["%s"]}
                """, trailArn))
            .then().statusCode(200)
                .body("ResourceTagList[0].TagsList", hasSize(2))
                .body("ResourceTagList[0].TagsList.find { it.Key == 'env' }.Value", equalTo("staging"));

        invokeCloudTrail("RemoveTags", String.format("""
                {"ResourceId":"%s","TagsList":[{"Key":"env"}]}
                """, trailArn))
            .then().statusCode(200);

        invokeCloudTrail("ListTags", String.format("""
                {"ResourceIdList":["%s"]}
                """, trailArn))
            .then().statusCode(200)
                .body("ResourceTagList[0].TagsList", hasSize(1))
                .body("ResourceTagList[0].TagsList[0].Key", equalTo("team"));
    }

    @Test
    void createTrailWithTagsListIsVisibleThroughListTags() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trailName = "created-tagged-" + suffix;
        String destBucket = "created-tagged-logs-" + suffix;

        createBucket(destBucket);
        // The Terraform AWS provider never calls AddTags on create: it sends the resource's
        // tags inside CreateTrail and then reads them back with ListTags on the post-create
        // refresh, so tags dropped here would show up as a perpetual diff.
        String trailArn = invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s","TagsList":[{"Key":"Environment","Value":"compat-test"},{"Key":"Owner","Value":"floci"}]}
                """, trailName, destBucket))
            .then().statusCode(200)
            .extract().path("TrailARN");

        invokeCloudTrail("ListTags", String.format("""
                {"ResourceIdList":["%s"]}
                """, trailArn))
            .then().statusCode(200)
                .body("ResourceTagList[0].ResourceId", equalTo(trailArn))
                .body("ResourceTagList[0].TagsList", hasSize(2))
                .body("ResourceTagList[0].TagsList.find { it.Key == 'Environment' }.Value", equalTo("compat-test"))
                .body("ResourceTagList[0].TagsList.find { it.Key == 'Owner' }.Value", equalTo("floci"));
    }

    @Test
    void createTrailWithMoreThanFiftyTagsIsRejected() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trailName = "too-many-tags-" + suffix;
        String destBucket = "too-many-tags-logs-" + suffix;

        createBucket(destBucket);
        StringBuilder tagsList = new StringBuilder();
        for (int i = 0; i < 51; i++) {
            if (i > 0) {
                tagsList.append(',');
            }
            tagsList.append("{\"Key\":\"k").append(i).append("\",\"Value\":\"v\"}");
        }
        invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s","TagsList":[%s]}
                """, trailName, destBucket, tagsList))
            .then().statusCode(400)
                .body(containsString("TagsLimitExceededException"));

        // A rejected CreateTrail must not leave a half-created trail behind.
        invokeCloudTrail("DescribeTrails",
                String.format("{\"trailNameList\":[\"%s\"]}", trailName))
            .then().statusCode(200)
                .body("trailList", hasSize(0));
    }

    @Test
    void listTagsOmitsValueForTagWithNoValue() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trailName = "novalue-" + suffix;
        String destBucket = "novalue-logs-" + suffix;

        createBucket(destBucket);
        String trailArn = invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s"}
                """, trailName, destBucket))
            .then().statusCode(200)
            .extract().path("TrailARN");

        invokeCloudTrail("AddTags", String.format("""
                {"ResourceId":"%s","TagsList":[{"Key":"novalue"}]}
                """, trailArn))
            .then().statusCode(200);

        // AWS omits absent optionals: a valueless tag must come back as
        // {"Key":"novalue"} with no "Value" member at all, not "Value":null.
        invokeCloudTrail("ListTags", String.format("""
                {"ResourceIdList":["%s"]}
                """, trailArn))
            .then().statusCode(200)
                .body(containsString("{\"Key\":\"novalue\"}"))
                .body(not(containsString("\"Value\":null")));
    }

    @Test
    void listTagsForUnknownTrailArnReturnsResourceNotFound() {
        invokeCloudTrail("ListTags", """
                {"ResourceIdList":["arn:aws:cloudtrail:us-east-1:000000000000:trail/does-not-exist"]}
                """)
            .then().statusCode(400)
                .body(containsString("ResourceNotFoundException"));
    }

    @Test
    void addTagsWithMalformedArnReturnsCloudTrailArnInvalid() {
        invokeCloudTrail("AddTags", """
                {"ResourceId":"not-an-arn","TagsList":[{"Key":"env","Value":"prod"}]}
                """)
            .then().statusCode(400)
                .body(containsString("CloudTrailARNInvalidException"));
    }

    @Test
    void addTagsWithNonTrailArnReturnsCloudTrailArnInvalid() {
        invokeCloudTrail("AddTags", """
                {"ResourceId":"arn:aws:s3:::some-bucket","TagsList":[{"Key":"env","Value":"prod"}]}
                """)
            .then().statusCode(400)
                .body(containsString("CloudTrailARNInvalidException"));
    }

    @Test
    void aRecursiveLoggingThatIsNoBooleanIsRefusedBeforeTheTrailIsStored() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trailName = "recursive-" + suffix;
        String destBucket = "recursive-logs-" + suffix;
        createBucket(destBucket);

        invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s","RecursiveLogging":"maybe"}
                """, trailName, destBucket))
            .then().statusCode(400)
                .body(containsString("SerializationException"));
        invokeCloudTrail("GetTrail", String.format("{\"Name\":\"%s\"}", trailName))
            .then().statusCode(400)
                .body(containsString("TrailNotFoundException"));

        invokeCloudTrail("CreateTrail", String.format("""
                {"Name":"%s","S3BucketName":"%s"}
                """, trailName, destBucket))
            .then().statusCode(200);
        invokeCloudTrail("UpdateTrail", String.format("""
                {"Name":"%s","EnableLogFileValidation":true,"RecursiveLogging":[false]}
                """, trailName))
            .then().statusCode(400)
                .body(containsString("SerializationException"));
        invokeCloudTrail("GetTrail", String.format("{\"Name\":\"%s\"}", trailName))
            .then().statusCode(200)
                .body("Trail.LogFileValidationEnabled", equalTo(false))
                .body("Trail.RecursiveLogging", equalTo(true));
        invokeCloudTrail("DeleteTrail", String.format("{\"Name\":\"%s\"}", trailName))
            .then().statusCode(200);
    }

    // --- Helpers ---

    /**
     * Each call runs in an account of its own, which no other call writes to, so its history is empty: a
     * CloudTrail call is itself a management event, which a second call in the same account would find.
     */
    private static Response invokeCloudTrailInAnEmptyAccount(String action, String body) {
        String account = String.format("%012d", ThreadLocalRandom.current().nextLong(1_000_000_000_000L));
        return given()
            .header("X-Amz-Target", CT_TARGET + action)
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                    + "/20260101/us-east-1/cloudtrail/aws4_request, SignedHeaders=host, Signature=0")
            .contentType(JSON11)
            .body(body)
        .when().post("/");
    }

    private static void createBucket(String name) {
        given().when().put("/" + name).then().statusCode(200);
    }

    private static void putObject(String bucket, String key, String body) {
        given().body(body)
            .when().put("/" + bucket + "/" + key)
            .then().statusCode(200);
    }

    private static void getObject(String bucket, String key, int expectedStatus) {
        given().when().get("/" + bucket + "/" + key)
            .then().statusCode(expectedStatus);
    }

    private static void headObject(String bucket, String key, int expectedStatus) {
        given().when().head("/" + bucket + "/" + key)
            .then().statusCode(expectedStatus);
    }

    private static void listObjects(String bucket) {
        given().when().get("/" + bucket + "?list-type=2")
            .then().statusCode(200);
    }

    private static void deleteObject(String bucket, String key) {
        given().when().delete("/" + bucket + "/" + key)
            .then().statusCode(204);
    }

    /** Extract the first <Key>...</Key> from an S3 ListObjectsV2 XML response. */
    private static String extractFirstKey(String xml) {
        int open = xml.indexOf("<Key>");
        if (open < 0) return null;
        int close = xml.indexOf("</Key>", open);
        if (close < 0) return null;
        return xml.substring(open + "<Key>".length(), close);
    }
}

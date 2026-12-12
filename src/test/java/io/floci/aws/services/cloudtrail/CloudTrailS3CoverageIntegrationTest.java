package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CloudTrailLogFiles;
import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * The S3 operations the S3 User Guide lists as CloudTrail events reach a trail's log files under
 * the names and categories it gives them: bucket-level calls as management events, object-level
 * calls, {@code DeleteObjects}, {@code ListObjectVersions} and {@code HeadBucket} as data events.
 */
@QuarkusTest
class CloudTrailS3CoverageIntegrationTest {


    @Inject
    CloudTrailLogWriter writer;

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void bucketConfigurationChangesAreManagementEvents() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-config-" + suffix;
        String logs = startTrail(suffix, bucket);
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        given().body("<VersioningConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                        + "<Status>Suspended</Status></VersioningConfiguration>")
                .when().put("/" + bucket + "?versioning").then().statusCode(200);
        given().when().get("/" + bucket + "?versioning").then().statusCode(200);
        given().body("<Tagging><TagSet><Tag><Key>owner</Key><Value>  it  </Value></Tag>"
                        + "<Tag><Key>env</Key><Value>prod</Value></Tag></TagSet></Tagging>")
                .when().put("/" + bucket + "?tagging").then().statusCode(lessThan(300));
        given().body("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\","
                        + "\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}")
                .when().put("/" + bucket + "?policy").then().statusCode(lessThan(300));
        given().when().delete("/" + bucket + "?policy").then().statusCode(lessThan(300));
        given().when().delete("/" + bucket).then().statusCode(204);

        List<JsonNode> records = records(logs, bucket);
        assertThat(names(records), contains("CreateBucket", "PutBucketVersioning", "GetBucketVersioning",
                "PutBucketTagging", "PutBucketPolicy", "DeleteBucketPolicy", "DeleteBucket"));
        for (JsonNode record : records) {
            assertThat(record.path("eventCategory").asString(), equalTo("Management"));
            assertThat(record.path("managementEvent").asBoolean(), equalTo(true));
            assertThat(record.path("eventSource").asString(), equalTo("s3.amazonaws.com"));
            assertThat(record.path("readOnly").asBoolean(), equalTo(record.path("eventName").asString().startsWith("Get")));
            assertThat(record.path("requestParameters").path("bucketName").asString(), equalTo(bucket));
            assertThat(record.path("responseElements").isNull(), equalTo(true));
        }
        JsonNode versioning = records.get(1).path("requestParameters");
        assertThat(versioning.has("versioning"), equalTo(true));
        assertThat(versioning.path("VersioningConfiguration").path("Status").asString(), equalTo("Suspended"));
        assertThat(versioning.path("VersioningConfiguration").path("xmlns").asString(),
                equalTo("http://s3.amazonaws.com/doc/2006-03-01/"));
        JsonNode tags = records.get(3).path("requestParameters").path("Tagging").path("TagSet").path("Tag");
        assertThat(tags.size(), equalTo(2));
        assertThat(tags.get(0).path("Value").asString(), equalTo("  it  "));
        JsonNode policy = records.get(4).path("requestParameters");
        assertThat(policy.path("policy").asString(), equalTo(""));
        assertThat(policy.path("bucketPolicy").path("Statement").get(0).path("Effect").asString(), equalTo("Deny"));
        assertThat(records.get(0).has("resources"), equalTo(false));
        assertThat(records.get(1).path("resources").get(0).path("type").asString(), equalTo("AWS::S3::Bucket"));
        assertThat(records.get(1).path("resources").get(0).path("ARN").asString(), equalTo("arn:aws:s3:::" + bucket));
        assertThat(records.get(1).path("additionalEventData").path("bytesTransferredIn").asLong() > 0,
                equalTo(true));
    }

    @Test
    void createBucketRecordsTheConfigurationItWasSent() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String located = "ct-s3-located-" + suffix;
        String plain = "ct-s3-plain-" + suffix;
        String logs = startTrail(suffix, located);
        given().body("<CreateBucketConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                        + "<LocationConstraint>eu-west-1</LocationConstraint></CreateBucketConfiguration>")
                .when().put("/" + located).then().statusCode(200);
        // S3 answers a request for a bucket in another Region with a redirect, so it is removed in its own.
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), auth("test", "eu-west-1", "s3"),
                located));
        given().when().put("/" + plain).then().statusCode(200);
        removeBucketAfterTest(plain);

        List<JsonNode> records = records(logs, located);
        assertThat(names(records), contains("CreateBucket"));
        JsonNode configuration = records.get(0).path("requestParameters").path("CreateBucketConfiguration");
        assertThat(configuration.path("LocationConstraint").asString(), equalTo("eu-west-1"));
        assertThat(configuration.path("xmlns").asString(), equalTo("http://s3.amazonaws.com/doc/2006-03-01/"));
        List<JsonNode> unconfigured = records(logs, plain);
        assertThat(names(unconfigured), contains("CreateBucket"));
        assertThat(unconfigured.get(0).path("requestParameters").has("CreateBucketConfiguration"), equalTo(false));
    }

    @Test
    void bucketCallsReachTheEventHistoryWithoutATrail() {
        String account = String.valueOf(ThreadLocalRandom.current().nextLong(100_000_000_000L, 1_000_000_000_000L));
        String bucket = "ct-s3-history-" + UUID.randomUUID().toString().substring(0, 8);
        String s3 = auth(account, "s3");
        given().header("Authorization", s3).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), s3, bucket));
        given().header("Authorization", s3)
                .body("<VersioningConfiguration><Status>Suspended</Status></VersioningConfiguration>")
                .when().put("/" + bucket + "?versioning").then().statusCode(200);
        given().header("Authorization", s3).body("x").when().put("/" + bucket + "/a.txt").then().statusCode(200);

        List<JsonNode> events = CloudTrailRequests.invokeCloudTrail(auth(account, "cloudtrail"), "LookupEvents",
                        "{\"LookupAttributes\":[{\"AttributeKey\":\"EventSource\","
                                + "\"AttributeValue\":\"s3.amazonaws.com\"}]}")
                .then().statusCode(200).extract().jsonPath().getList("Events.CloudTrailEvent", String.class).stream()
                .map(CloudTrailS3CoverageIntegrationTest::json).toList();
        assertThat(names(events), containsInAnyOrder("CreateBucket", "PutBucketVersioning"));
        JsonNode versioning = events.stream()
                .filter(event -> "PutBucketVersioning".equals(event.path("eventName").asString())).findFirst()
                .orElseThrow().path("requestParameters");
        assertThat(versioning.path("bucketName").asString(), equalTo(bucket));
        assertThat(versioning.path("VersioningConfiguration").path("Status").asString(), equalTo("Suspended"));
    }

    @Test
    void aConfigurationOverTheRecordedLimitIsAppliedWholeAndRecordedWithoutItsBody() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-large-" + suffix;
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        String logs = startTrail(suffix, bucket);
        given().body("<Tagging><TagSet>" + " ".repeat(70 * 1024) + "<Tag><Key>owner</Key><Value>it</Value></Tag>"
                        + "</TagSet></Tagging>")
                .when().put("/" + bucket + "?tagging").then().statusCode(lessThan(300));
        given().when().get("/" + bucket + "?tagging").then().statusCode(200)
                .body("Tagging.TagSet.Tag.Key", equalTo("owner"));

        List<JsonNode> records = records(logs, bucket);
        assertThat(names(records), contains("PutBucketTagging", "GetBucketTagging"));
        assertThat(records.get(0).path("requestParameters").has("Tagging"), equalTo(false));
        assertThat(records.get(0).path("requestParameters").has("tagging"), equalTo(true));
    }

    @Test
    void objectLevelCallsBeyondTheBasicOnesAreDataEvents() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-data-" + suffix;
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        String logs = startTrail(suffix, bucket);
        given().body("a").when().put("/" + bucket + "/a.txt").then().statusCode(200);
        given().body("b").when().put("/" + bucket + "/b.txt").then().statusCode(200);
        String copyEncryption = given().header("x-amz-copy-source", "/" + bucket + "/a.txt")
                .when().put("/" + bucket + "/c.txt").then().statusCode(200)
                .extract().header("x-amz-server-side-encryption");
        given().body("<Tagging><TagSet><Tag><Key>k</Key><Value>v</Value></Tag></TagSet></Tagging>")
                .when().put("/" + bucket + "/a.txt?tagging").then().statusCode(200);
        given().when().head("/" + bucket).then().statusCode(200);
        given().when().get("/" + bucket + "?versions").then().statusCode(200);
        String uploadId = given().when().post("/" + bucket + "/big.bin?uploads")
                .then().statusCode(200).extract().xmlPath().getString("InitiateMultipartUploadResult.UploadId");
        String etag = given().body("part").when().put("/" + bucket + "/big.bin?partNumber=1&uploadId=" + uploadId)
                .then().statusCode(200).extract().header("ETag");
        String completeEncryption = given().body("<CompleteMultipartUpload><Part><PartNumber>1</PartNumber><ETag>"
                        + etag + "</ETag></Part></CompleteMultipartUpload>")
                .when().post("/" + bucket + "/big.bin?uploadId=" + uploadId).then().statusCode(200)
                .extract().header("x-amz-server-side-encryption");
        given().body("<Delete><Object><Key>a.txt</Key></Object><Object><Key>b.txt</Key></Object></Delete>")
                .when().post("/" + bucket + "?delete").then().statusCode(200);

        List<JsonNode> records = records(logs, bucket);
        assertThat(names(records), contains("PutObject", "PutObject", "CopyObject", "PutObjectTagging", "HeadBucket",
                "ListObjectVersions", "CreateMultipartUpload", "UploadPart", "CompleteMultipartUpload",
                "DeleteObjects", "DeleteObject", "DeleteObject"));
        for (JsonNode record : records) {
            assertThat(record.path("eventCategory").asString(), equalTo("Data"));
            assertThat(record.path("managementEvent").asBoolean(), equalTo(false));
        }
        JsonNode batch = records.get(9);
        assertThat(batch.path("requestParameters").has("delete"), equalTo(true));
        assertThat(batch.path("readOnly").asBoolean(), equalTo(false));
        List<String> deleted = records.subList(10, 12).stream()
                .map(record -> record.path("requestParameters").path("key").asString()).toList();
        assertThat(deleted, containsInAnyOrder("a.txt", "b.txt"));
        assertThat(records.get(5).path("readOnly").asBoolean(), equalTo(true));
        assertThat(copyEncryption, not(nullValue()));
        assertThat(records.get(2).path("responseElements").path("x-amz-server-side-encryption").asString(),
                equalTo(copyEncryption));
        assertThat(records.get(8).path("responseElements").path("x-amz-server-side-encryption").asString(),
                equalTo(completeEncryption));
        assertThat(records.get(8).path("requestParameters").path("uploadId").asString(), equalTo(uploadId));
        assertThat(records.get(7).path("requestParameters").path("partNumber").asString(), equalTo("1"));
        assertThat(records.get(4).path("responseElements").isNull(), equalTo(true));
        assertThat(batch.path("responseElements").isNull(), equalTo(true));
    }

    @Test
    void aQuietDeleteObjectsRecordsADeleteObjectForEachObjectItDeleted() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-quiet-" + suffix;
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        given().body("a").when().put("/" + bucket + "/a.txt").then().statusCode(200);
        given().body("b").when().put("/" + bucket + "/b.txt").then().statusCode(200);
        String logs = startTrail(suffix, bucket);
        given().body("<Delete><Quiet>true</Quiet><Object><Key>a.txt</Key></Object><Object><Key>b.txt</Key></Object>"
                        + "</Delete>")
                .when().post("/" + bucket + "?delete").then().statusCode(200);

        List<JsonNode> records = records(logs, bucket);
        assertThat(names(records), contains("DeleteObjects", "DeleteObject", "DeleteObject"));
        assertThat(records.subList(1, 3).stream().map(record -> record.path("requestParameters").path("key")
                .asString()).toList(), containsInAnyOrder("a.txt", "b.txt"));
    }

    @Test
    void aQueryParameterNamedAfterTheTargetDoesNotReplaceIt() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-target-" + suffix;
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        String logs = startTrail(suffix, bucket);
        given().body("x").when().put("/" + bucket + "/real.txt").then().statusCode(200);
        given().when().get("/" + bucket + "/real.txt?tagging&bucketName=other&key=hidden&Host=elsewhere")
                .then().statusCode(200);
        given().when().get("/" + bucket + "?versioning&bucketName=other&Host=elsewhere").then().statusCode(200);

        List<JsonNode> records = records(logs, bucket);
        assertThat(names(records), contains("PutObject", "GetObjectTagging", "GetBucketVersioning"));
        assertThat(records.get(1).path("requestParameters").path("key").asString(), equalTo("real.txt"));
        for (JsonNode record : records.subList(1, 3)) {
            assertThat(record.path("requestParameters").path("Host").asString(), not(equalTo("elsewhere")));
        }
    }

    @Test
    void aBucketSubResourceTheGuideListsNoEventForIsNotRecordedAsTheBucketsOwnCall() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-abac-" + suffix;
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        String logs = startTrail(suffix, bucket);
        given().body("<AbacStatus><Status>Enabled</Status></AbacStatus>")
                .when().put("/" + bucket + "?abac").then().statusCode(200);
        given().when().get("/" + bucket + "?abac").then().statusCode(200);
        given().when().get("/" + bucket + "?versioning").then().statusCode(200);

        assertThat(names(records(logs, bucket)), contains("GetBucketVersioning"));
    }

    @Test
    void aKeyThatStartsWithASlashIsRecordedAsTheKeyS3Served() throws IOException, InterruptedException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-slash-" + suffix;
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        String logs = startTrail(suffix, bucket);
        // RestAssured collapses the double slash that names the key "/lead.txt"; the JDK client sends it as is.
        String object = baseUri.toString().replaceAll("/$", "") + "/" + bucket + "//lead.txt";
        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> put = client.send(HttpRequest.newBuilder(URI.create(object))
                .PUT(HttpRequest.BodyPublishers.ofString("x")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(put.statusCode(), equalTo(200));
        HttpResponse<String> tag = client.send(HttpRequest.newBuilder(URI.create(object + "?tagging"))
                .PUT(HttpRequest.BodyPublishers.ofString(
                        "<Tagging><TagSet><Tag><Key>k</Key><Value>v</Value></Tag></TagSet></Tagging>")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(tag.statusCode(), equalTo(200));

        List<JsonNode> records = records(logs, bucket);
        assertThat(names(records), contains("PutObject", "PutObjectTagging"));
        for (JsonNode record : records) {
            assertThat(record.path("requestParameters").path("key").asString(), equalTo("/lead.txt"));
        }
    }

    @Test
    void annotationReadsAreRecordedAsTheReadTheRequestNames() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-notes-" + suffix;
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        String logs = startTrail(suffix, bucket);
        given().body("x").when().put("/" + bucket + "/doc.txt").then().statusCode(200);
        given().body("{\"classification\": \"report\"}")
                .when().put("/" + bucket + "/doc.txt?annotation&annotationName=labels").then().statusCode(200);
        given().when().get("/" + bucket + "/doc.txt?annotation").then().statusCode(200);
        given().when().get("/" + bucket + "/doc.txt?annotation&annotationName=labels").then().statusCode(200);

        assertThat(names(records(logs, bucket)), contains("PutObject", "PutObjectAnnotation",
                "ListObjectAnnotations", "GetObjectAnnotation"));
    }

    @Test
    void objectLockCallsAreRecordedWithTheRetentionAndLegalHoldTheyLeave() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-lock-" + suffix;
        String logs = startTrail(suffix, bucket);
        given().header("x-amz-bucket-object-lock-enabled", "true")
                .when().put("/" + bucket).then().statusCode(200);
        given().body("x").when().put("/" + bucket + "/held.txt").then().statusCode(200);
        given().body("<LegalHold><Status>ON</Status></LegalHold>")
                .when().put("/" + bucket + "/held.txt?legal-hold").then().statusCode(200);
        given().body("<Retention><Mode>GOVERNANCE</Mode><RetainUntilDate>2099-01-01T00:00:00Z</RetainUntilDate>"
                        + "</Retention>")
                .when().put("/" + bucket + "/held.txt?retention").then().statusCode(200);
        given().when().get("/" + bucket + "/held.txt?retention").then().statusCode(200);

        List<JsonNode> records = records(logs, bucket);
        assertThat(names(records), contains("CreateBucket", "PutObject", "PutObjectLockLegalHold",
                "PutObjectLockRetention", "GetObjectLockRetention"));
        JsonNode hold = records.get(2).path("additionalEventData").path("objectRetentionInfo");
        assertThat(hold.path("legalHoldInfo").path("isUnderLegalHold").asBoolean(), equalTo(true));
        assertThat(hold.path("legalHoldInfo").path("lastModifiedTime").isNumber(), equalTo(true));
        assertThat(hold.has("retentionInfo"), equalTo(false));
        JsonNode set = records.get(3);
        assertThat(set.path("requestParameters").has("retention"), equalTo(true));
        JsonNode retention = set.path("additionalEventData").path("objectRetentionInfo");
        assertThat(retention.path("retentionInfo").path("retainUntilMode").asString(), equalTo("GOVERNANCE"));
        assertThat(retention.path("retentionInfo").path("retainUntilTime").asLong(), equalTo(4070908800000L));
        assertThat(retention.path("retentionInfo").path("lastModifiedTime").isNumber(), equalTo(true));
        assertThat(retention.path("legalHoldInfo").path("isUnderLegalHold").asBoolean(), equalTo(true));
        JsonNode read = records.get(4).path("additionalEventData").path("objectRetentionInfo");
        assertThat(read.has("retentionInfo"), equalTo(true));
        assertThat(read.has("legalHoldInfo"), equalTo(false));
        assertThat(records.get(4).path("readOnly").asBoolean(), equalTo(true));
        assertThat(records.stream().filter(record -> "PutObjectRetention".equals(record.path("eventName").asString()))
                .toList(), empty());
    }

    @Test
    void objectWritesRecordTheVersionTheyLeaveAndEveryCallItsQueryParameters() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-versions-" + suffix;
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        given().body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
                .when().put("/" + bucket + "?versioning").then().statusCode(200);
        String logs = startTrail(suffix, bucket);
        String first = given().body("one").when().put("/" + bucket + "/doc.txt")
                .then().statusCode(200).extract().header("x-amz-version-id");
        String encryption = given().when().head("/" + bucket + "/doc.txt?versionId=" + first)
                .then().statusCode(200).extract().header("x-amz-server-side-encryption");
        given().when().get("/" + bucket + "/doc.txt?versionId=" + first).then().statusCode(200);
        given().body("<Tagging><TagSet><Tag><Key>k</Key><Value>v</Value></Tag></TagSet></Tagging>")
                .when().put("/" + bucket + "/doc.txt?tagging&versionId=" + first).then().statusCode(200);
        String marker = given().when().delete("/" + bucket + "/doc.txt")
                .then().statusCode(204).extract().header("x-amz-version-id");
        given().when().delete("/" + bucket + "/doc.txt?versionId=" + first).then().statusCode(204);
        given().when().get("/" + bucket + "?list-type=2&prefix=doc").then().statusCode(200);
        given().when().get("/" + bucket + "/missing.txt").then().statusCode(404);

        List<JsonNode> records = records(logs, bucket);
        assertThat(names(records), contains("PutObject", "HeadObject", "GetObject", "PutObjectTagging",
                "DeleteObject", "DeleteObject", "ListObjects", "GetObject"));
        JsonNode put = records.get(0).path("responseElements");
        assertThat(put.path("x-amz-version-id").asString(), equalTo(first));
        assertThat(put.path("x-amz-server-side-encryption").asString(""),
                equalTo(encryption == null ? "" : encryption));
        for (JsonNode read : records.subList(1, 3)) {
            assertThat(read.path("requestParameters").path("versionId").asString(), equalTo(first));
            assertThat(read.path("responseElements").isNull(), equalTo(true));
        }
        assertThat(records.get(3).path("requestParameters").path("versionId").asString(), equalTo(first));
        assertThat(records.get(3).path("requestParameters").has("tagging"), equalTo(true));
        assertThat(records.get(3).path("responseElements").path("x-amz-version-id").asString(), equalTo(first));
        JsonNode deleteMarker = records.get(4).path("responseElements");
        assertThat(deleteMarker.path("x-amz-delete-marker").asString(), equalTo("true"));
        assertThat(deleteMarker.path("x-amz-version-id").asString(), equalTo(marker));
        JsonNode versionDelete = records.get(5);
        assertThat(versionDelete.path("requestParameters").path("versionId").asString(), equalTo(first));
        assertThat(versionDelete.path("responseElements").path("x-amz-version-id").asString(), equalTo(first));
        assertThat(versionDelete.path("responseElements").has("x-amz-delete-marker"), equalTo(false));
        JsonNode list = records.get(6).path("requestParameters");
        assertThat(list.path("list-type").asString(), equalTo("2"));
        assertThat(list.path("prefix").asString(), equalTo("doc"));
        assertThat(records.get(7).path("errorCode").asString(), equalTo("NoSuchKey"));
        assertThat(records.get(7).path("responseElements").isNull(), equalTo(true));
    }

    @Test
    void anUnversionedWriteRecordsNoVersionAndALegalHoldTheVersionItNamed() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-plain-" + suffix;
        String locked = "ct-s3-held-" + suffix;
        given().when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        given().header("x-amz-bucket-object-lock-enabled", "true")
                .when().put("/" + locked).then().statusCode(200);
        removeBucketAfterTest(locked);
        String logs = startTrail(suffix, bucket);
        given().body("x").when().put("/" + bucket + "/plain.txt").then().statusCode(200);
        given().when().delete("/" + bucket + "/plain.txt").then().statusCode(204);
        List<JsonNode> plain = records(logs, bucket);
        assertThat(names(plain), contains("PutObject", "DeleteObject"));
        assertThat(plain.get(0).path("responseElements").has("x-amz-version-id"), equalTo(false));
        assertThat(plain.get(1).path("responseElements").isNull(), equalTo(true));

        CloudTrailRequests.selectS3Data(null, "ct-s3-" + suffix, locked);
        String version = given().body("x").when().put("/" + locked + "/held.txt")
                .then().statusCode(200).extract().header("x-amz-version-id");
        given().body("<LegalHold><Status>ON</Status></LegalHold>")
                .when().put("/" + locked + "/held.txt?legal-hold&versionId=" + version).then().statusCode(200);
        given().body("<LegalHold><Status>OFF</Status></LegalHold>")
                .when().put("/" + locked + "/held.txt?legal-hold").then().statusCode(200);
        List<JsonNode> held = records(logs, locked);
        assertThat(names(held), contains("PutObject", "PutObjectLockLegalHold", "PutObjectLockLegalHold"));
        assertThat(held.get(1).path("requestParameters").path("versionId").asString(), equalTo(version));
        assertThat(held.get(1).path("responseElements").path("x-amz-version-id").asString(), equalTo(version));
    }

    @Test
    void recordsCarryTheRequestHeadersS3RecordsAndNoOther() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-s3-headers-" + suffix;
        String logs = startTrail(suffix, bucket);
        String grant = "id=\"" + "0123456789abcdef".repeat(4) + "\"";
        given().header("x-amz-object-ownership", "ObjectWriter").header("x-amz-grant-read", grant)
                .when().put("/" + bucket).then().statusCode(200);
        removeBucketAfterTest(bucket);
        given().header("x-amz-request-payer", "requester").header("x-amz-expected-bucket-owner", "000000000000")
                .when().get("/" + bucket + "?versioning").then().statusCode(200);
        String first = given().body("one").when().put("/" + bucket + "/a.txt")
                .then().statusCode(200).extract().header("ETag");
        String second = given().header("If-Match", first).header("x-amz-server-side-encryption", "AES256")
                .header("x-amz-storage-class", "STANDARD").header("x-amz-acl", "bucket-owner-full-control")
                .header("x-amz-tagging", "k=v").header("x-amz-meta-note", "left out")
                .body("two").when().put("/" + bucket + "/a.txt").then().statusCode(200).extract().header("ETag");
        given().header("x-amz-copy-source", bucket + "/a.txt").header("x-amz-copy-source-if-match", second)
                .header("x-amz-metadata-directive", "COPY")
                .when().put("/" + bucket + "/b.txt").then().statusCode(200);
        given().header("x-amz-copy-source", "/" + bucket + "/a.txt").header("If-None-Match", "*")
                .when().put("/" + bucket + "/c.txt").then().statusCode(200);
        given().header("If-Match", second).when().get("/" + bucket + "/a.txt").then().statusCode(200);

        List<JsonNode> records = records(logs, bucket);
        assertThat(names(records), contains("CreateBucket", "GetBucketVersioning", "PutObject", "PutObject",
                "CopyObject", "CopyObject", "GetObject"));
        JsonNode create = records.get(0).path("requestParameters");
        assertThat(create.path("x-amz-object-ownership").asString(), equalTo("ObjectWriter"));
        assertThat(create.path("accessControlList").path("x-amz-grant-read").asString(), equalTo(grant));
        JsonNode versioning = records.get(1).path("requestParameters");
        assertThat(versioning.path("x-amz-request-payer").asString(), equalTo("requester"));
        assertThat(versioning.has("x-amz-expected-bucket-owner"), equalTo(false));
        assertThat(records.get(2).path("requestParameters").has("If-Match"), equalTo(false));
        JsonNode put = records.get(3).path("requestParameters");
        assertThat(put.path("If-Match").asString(), equalTo(first));
        assertThat(put.path("x-amz-server-side-encryption").asString(), equalTo("AES256"));
        assertThat(put.path("x-amz-storage-class").asString(), equalTo("STANDARD"));
        assertThat(put.path("x-amz-acl").asString(), equalTo("bucket-owner-full-control"));
        assertThat(put.has("x-amz-tagging") || put.has("x-amz-meta-note"), equalTo(false));
        JsonNode copy = records.get(4).path("requestParameters");
        assertThat(copy.path("x-amz-copy-source").asString(), equalTo(bucket + "/a.txt"));
        assertThat(copy.path("x-amz-copy-source-if-match").asString(), equalTo(second));
        assertThat(copy.has("x-amz-metadata-directive"), equalTo(false));
        JsonNode conditional = records.get(5).path("requestParameters");
        assertThat(conditional.path("x-amz-copy-source").asString(), equalTo("/" + bucket + "/a.txt"));
        assertThat(conditional.path("If-None-Match").asString(), equalTo("*"));
        assertThat(records.get(6).path("requestParameters").has("If-Match"), equalTo(false));
    }

    private String startTrail(String suffix, String bucket) {
        String logs = "ct-s3-logs-" + suffix;
        given().when().put("/" + logs).then().statusCode(200);
        removeBucketAfterTest(logs);
        CloudTrailRequests.startS3Trail(cleanup, null, "ct-s3-" + suffix, logs, bucket);
        return logs;
    }

    private void removeBucketAfterTest(String bucket) {
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), auth("test", "s3"), bucket));
    }

    /** The records naming {@code bucket}, in the order the trail buffered them, from every delivered file. */
    private List<JsonNode> records(String logs, String bucket) throws IOException {
        writer.flushNow();
        List<JsonNode> records = CloudTrailLogFiles.records(logs).stream()
                .filter(record -> bucket.equals(record.path("requestParameters").path("bucketName").asString()))
                .toList();
        assertThat(records, not(empty()));
        return records;
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }

    private static List<String> names(List<JsonNode> records) {
        return records.stream().map(record -> record.path("eventName").asString()).toList();
    }
}

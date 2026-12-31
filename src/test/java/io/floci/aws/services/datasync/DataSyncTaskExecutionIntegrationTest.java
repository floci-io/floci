package io.floci.aws.services.datasync;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.StorageClass;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.datasync.DataSyncTransferFixture.TARGET;
import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static io.floci.aws.testing.RestAssuredJsonUtils.awsActionJson;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Copies between two S3 buckets, with the outcomes AWS records for the same tasks. */
@QuarkusTest
class DataSyncTaskExecutionIntegrationTest {

    private static final String ONLY_TRANSFERRED = ", \"Options\": {\"VerifyMode\": \"ONLY_FILES_TRANSFERRED\"}";
    private static final int LARGE = 160 * 1024;

    private DataSyncTransferFixture fixture;
    private String source;
    private String destination;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createBuckets() {
        fixture = new DataSyncTransferFixture();
        source = fixture.bucket();
        destination = fixture.bucket();
        fixture.put(source, "alpha.txt", "A".repeat(100));
        fixture.put(source, "beta.txt", "B".repeat(250));
        fixture.put(source, "logs/gamma.log", "C".repeat(500));
    }

    @AfterEach
    void deleteBuckets() {
        fixture.close();
    }

    private static void assertPhases(JsonNode execution, String prepare, String transfer, String verify) {
        JsonNode result = execution.path("Result");
        assertEquals(List.of(prepare, transfer, verify), List.of(result.path("PrepareStatus").asString(),
                result.path("TransferStatus").asString(), result.path("VerifyStatus").asString()), result.toString());
    }

    private static void assertCounter(long expected, JsonNode execution, String counter) {
        assertEquals(expected, execution.path(counter).asLong(-1), counter + " of " + execution);
    }

    @Test
    void copiesEveryObjectAndCountsIt() throws Exception {
        String task = fixture.taskBetween(source, destination, ", \"Options\": {\"TransferMode\": \"ALL\"}");

        JsonNode execution = fixture.run(task);

        assertEquals("SUCCESS", execution.path("Status").asString(), execution.toString());
        assertPhases(execution, "SUCCESS", "SUCCESS", "SUCCESS");
        for (String files : List.of("EstimatedFilesToTransfer", "FilesTransferred", "FilesVerified")) {
            assertCounter(3, execution, files);
        }
        for (String bytes : List.of("EstimatedBytesToTransfer", "BytesTransferred", "BytesWritten")) {
            assertCounter(850, execution, bytes);
        }
        assertCounter(0, execution, "FilesDeleted");
        assertEquals("NONE", execution.at("/Options/PosixPermissions").asString());
        assertFalse(execution.path("Result").has("ErrorCode"));
        assertEquals(fixture.sizes(source), fixture.sizes(destination));
        assertEquals("B".repeat(250), fixture.read(destination, "beta.txt"));
        awsAction(TARGET, "DescribeTask", "{\"TaskArn\": \"" + task + "\"}").then()
                .body("Status", equalTo("AVAILABLE"))
                .body("CurrentTaskExecutionArn", equalTo(execution.path("TaskExecutionArn").asString()));
    }

    @Test
    void leavesAnIdenticalDestinationAsItIsAndVerifiesIt() throws Exception {
        fixture.sizes(source).keySet().forEach(key -> fixture.put(destination, key, fixture.read(source, key)));

        JsonNode execution = fixture.run(fixture.taskBetween(source, destination, ""));

        assertEquals("SUCCESS", execution.path("Status").asString(), execution.toString());
        assertCounter(0, execution, "EstimatedFilesToTransfer");
        assertCounter(0, execution, "BytesWritten");
        assertCounter(3, execution, "FilesSkipped");
        assertCounter(3, execution, "FilesVerified");
    }

    @Test
    void overwriteModeNeverKeepsTheDestinationAndFailsVerification() throws Exception {
        fixture.sizes(source).keySet().forEach(key -> fixture.put(destination, key, "preexisting"));

        JsonNode execution = fixture.run(
                fixture.taskBetween(source, destination, ", \"Options\": {\"OverwriteMode\": \"NEVER\"}"));

        assertEquals("ERROR", execution.path("Status").asString());
        assertPhases(execution, "SUCCESS", "SUCCESS", "ERROR");
        assertEquals("CompleteWithErrorNoLogsWithVerificationError",
                execution.at("/Result/ErrorCode").asString());
        assertCounter(3, execution, "FilesSkipped");
        assertCounter(0, execution, "BytesWritten");
        assertEquals("preexisting", fixture.read(destination, "alpha.txt"));
    }

    @Test
    void filterOfOneRunAppliesToThatRunOnly() throws Exception {
        String task = fixture.taskBetween(source, destination, ONLY_TRANSFERRED);
        String logs = "[{\"FilterType\": \"SIMPLE_PATTERN\", \"Value\": \"/logs*\"}]";

        JsonNode filtered = fixture.run(task, ", \"Includes\": " + logs);

        assertCounter(1, filtered, "FilesTransferred");
        assertCounter(500, filtered, "BytesTransferred");
        assertEquals("/logs*", filtered.at("/Includes/0/Value").asString());
        assertEquals(Map.of("logs/gamma.log", 500L), fixture.sizes(destination));

        JsonNode rest = fixture.run(task);
        assertTrue(rest.path("Includes").isEmpty());
        assertCounter(2, rest, "FilesTransferred");
        assertEquals(fixture.sizes(source), fixture.sizes(destination));
    }

    @Test
    void excludedObjectsStay() throws Exception {
        JsonNode execution = fixture.run(fixture.taskBetween(source, destination,
                ", \"Excludes\": [{\"FilterType\": \"SIMPLE_PATTERN\", \"Value\": \"/logs|*.nothing\"}]"));

        assertEquals("SUCCESS", execution.path("Status").asString(), execution.toString());
        assertEquals(Map.of("alpha.txt", 100L, "beta.txt", 250L), fixture.sizes(destination));
    }

    @Test
    void removesWhatTheSourceDoesNotHaveUnderTheSubdirectoryOnly() throws Exception {
        fixture.put(destination, "copy/old.txt", "old");
        fixture.put(destination, "other.txt", "other");
        String task = fixture.task(fixture.location(source, "/logs/"), fixture.location(destination, "/copy"),
                ", \"Options\": {\"PreserveDeletedFiles\": \"REMOVE\"}");

        JsonNode execution = fixture.run(task);

        assertCounter(1, execution, "EstimatedFilesToDelete");
        assertCounter(1, execution, "FilesDeleted");
        assertEquals(Map.of("copy/gamma.log", 500L, "other.txt", 5L), fixture.sizes(destination));
    }

    @Test
    void removesNothingOutsideTheIncludeFilter() throws Exception {
        fixture.put(destination, "logs/old.log", "old");
        fixture.put(destination, "other.txt", "other");
        String task = fixture.taskBetween(source, destination, ", \"Options\": {\"PreserveDeletedFiles\": \"REMOVE\"}");

        JsonNode execution = fixture.run(task,
                ", \"Includes\": [{\"FilterType\": \"SIMPLE_PATTERN\", \"Value\": \"/logs\"}]");

        assertCounter(1, execution, "FilesDeleted");
        assertEquals(Map.of("logs/gamma.log", 500L, "other.txt", 5L), fixture.sizes(destination));
    }

    @Test
    void changedTagsAreCopiedAndAChangedContentTypeAloneIsNot() throws Exception {
        String task = fixture.taskBetween(source, destination, "");
        fixture.run(task);
        fixture.s3.putObjectTagging(request -> request.bucket(source).key("alpha.txt")
                .tagging(tagging -> tagging.tagSet(tag -> tag.key("tier").value("gold"))));
        fixture.s3.putObject(request -> request.bucket(source).key("beta.txt").contentType("text/csv"),
                RequestBody.fromString("B".repeat(250)));

        JsonNode execution = fixture.run(task);

        assertCounter(1, execution, "FilesTransferred");
        assertEquals("gold", fixture.s3.getObjectTagging(request -> request.bucket(destination).key("alpha.txt"))
                .tagSet().getFirst().value());
    }

    @Test
    void archivedObjectIsLeftOutAndTheRestIsCopied() throws Exception {
        fixture.s3.putObject(request -> request.bucket(source).key("archived.txt").storageClass(StorageClass.GLACIER),
                RequestBody.fromString("archived"));

        JsonNode execution = fixture.run(fixture.taskBetween(source, destination, ONLY_TRANSFERRED));

        assertEquals("ERROR", execution.path("Status").asString());
        assertPhases(execution, "SUCCESS", "ERROR", "SUCCESS");
        assertEquals("CompleteWithErrorNoLogsWithNoVerificationError",
                execution.at("/Result/ErrorCode").asString());
        assertCounter(3, execution, "FilesTransferred");
        assertFalse(fixture.sizes(destination).containsKey("archived.txt"));
    }

    @Test
    void copiesTagsAndMetadataUnlessToldNotTo() throws Exception {
        fixture.s3.putObject(request -> request.bucket(source).key("tagged.csv").tagging("tier=gold")
                .metadata(Map.of("owner", "ledger")).contentType("text/csv").contentEncoding("identity"),
                RequestBody.fromString("id,amount"));
        String task = fixture.taskBetween(source, destination, "");
        String bare = fixture.bucket();

        fixture.run(task);
        fixture.run(fixture.taskBetween(source, bare, ""),
                ", \"OverrideOptions\": {\"ObjectTags\": \"NONE\", \"ObjectMetadata\": \"NONE\"}");

        HeadObjectResponse kept = fixture.s3.headObject(request -> request.bucket(destination).key("tagged.csv"));
        assertEquals(Map.of("owner", "ledger"), kept.metadata());
        assertEquals("text/csv", kept.contentType());
        assertEquals("identity", kept.contentEncoding());
        assertEquals("gold", fixture.s3.getObjectTagging(request -> request.bucket(destination).key("tagged.csv"))
                .tagSet().getFirst().value());
        HeadObjectResponse stripped = fixture.s3.headObject(request -> request.bucket(bare).key("tagged.csv"));
        assertTrue(stripped.metadata().isEmpty());
        assertEquals("text/csv", stripped.contentType());
        assertTrue(fixture.s3.getObjectTagging(request -> request.bucket(bare).key("tagged.csv")).tagSet().isEmpty());

        fixture.s3.putObject(request -> request.bucket(source).key("tagged.csv").metadata(Map.of("owner", "audit")),
                RequestBody.fromString("id,amount"));
        assertCounter(1, fixture.run(task), "FilesTransferred");
    }

    @Test
    void largeObjectsTakeTheStorageClassOfTheLocationAndKeepTheOneTheyHave() throws Exception {
        fixture.put(source, "large.dat", "L".repeat(LARGE));
        String destinationLocation = fixture.location(destination, "/", "STANDARD_IA",
                "arn:aws:iam::000000000000:role/datasync");
        String task = fixture.task(fixture.location(source, "/"), destinationLocation, "");

        fixture.run(task);

        assertEquals("STANDARD_IA", storageClass("large.dat"));
        assertEquals("STANDARD", storageClass("alpha.txt"));

        fixture.s3.putObject(request -> request.bucket(destination).key("large.dat"),
                RequestBody.fromString("changed"));
        fixture.run(task);
        assertEquals(LARGE, fixture.sizes(destination).get("large.dat"));
        assertEquals("STANDARD", storageClass("large.dat"));
        fixture.run(task, ", \"OverrideOptions\": {\"TransferMode\": \"ALL\"}");
        assertEquals("STANDARD_IA", storageClass("large.dat"));
    }

    private String storageClass(String key) {
        return fixture.s3.listObjectsV2(request -> request.bucket(destination).prefix(key)).contents().getFirst()
                .storageClassAsString();
    }

    /** A multipart upload's ETag is not its content's digest, which the copy's is. */
    @Test
    void objectOfAMultipartUploadIsTheSameAsItsCopy() throws Exception {
        String uploadId = fixture.s3.createMultipartUpload(request -> request.bucket(source).key("parts")).uploadId();
        String etag = fixture.s3.uploadPart(request -> request.bucket(source).key("parts").uploadId(uploadId)
                .partNumber(1), RequestBody.fromString("one part")).eTag();
        fixture.s3.completeMultipartUpload(request -> request.bucket(source).key("parts").uploadId(uploadId)
                .multipartUpload(upload -> upload.parts(CompletedPart.builder().partNumber(1).eTag(etag).build())));
        String task = fixture.taskBetween(source, destination, "");

        assertEquals("SUCCESS", fixture.run(task).path("Status").asString());
        assertCounter(0, fixture.run(task), "FilesTransferred");
    }

    @Test
    void missingBucketEndsTheExecutionWhilePreparing() throws Exception {
        String task = fixture.taskBetween("datasync-no-such-bucket", destination, "");

        JsonNode execution = fixture.run(task);

        assertEquals("ERROR", execution.path("Status").asString());
        assertPhases(execution, "ERROR", "PENDING", "PENDING");
        assertEquals("FsS3UnableToConnectToEndpoint", execution.at("/Result/ErrorCode").asString());
    }

    @Test
    void executionsArePagedWithATokenAfterEveryFullPage() throws Exception {
        String task = fixture.taskBetween(source, destination, "");
        List<String> started = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            started.add(fixture.run(task).path("TaskExecutionArn").asString());
        }

        assertEquals(List.of(1, 1, 1, 0), pages(task, 1, started));
        assertEquals(List.of(2, 1), pages(task, 2, started));
    }

    private static List<Integer> pages(String task, int size, List<String> expected) throws Exception {
        List<Integer> sizes = new ArrayList<>();
        List<String> listed = new ArrayList<>();
        String token = "";
        do {
            JsonNode page = awsActionJson(TARGET, "ListTaskExecutions", """
                    {"TaskArn": "%s", "MaxResults": %d%s}
                    """.formatted(task, size, token.isEmpty() ? "" : ", \"NextToken\": \"" + token + "\""));
            page.path("TaskExecutions").forEach(entry -> listed.add(entry.path("TaskExecutionArn").asString()));
            sizes.add(page.path("TaskExecutions").size());
            token = page.path("NextToken").asString("");
        } while (!token.isEmpty());
        assertEquals(expected, listed);
        return sizes;
    }

    @Test
    void deletedTaskTakesItsExecutionsWithIt() throws Exception {
        String task = fixture.taskBetween(source, destination, "");
        String execution = fixture.run(task).path("TaskExecutionArn").asString();

        awsAction(TARGET, "DeleteTask", "{\"TaskArn\": \"" + task + "\"}").then().statusCode(200);

        awsAction(TARGET, "DescribeTaskExecution", "{\"TaskExecutionArn\": \"" + execution + "\"}").then()
                .statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", equalTo("Task execution " + execution.substring(execution.lastIndexOf('/') + 1)
                        + " is not found."));
    }

    @Test
    void accessPointLocationIsRefused() throws Exception {
        String accessPoint = awsActionJson(TARGET, "CreateLocationS3", """
                {"S3BucketArn": "arn:aws:s3:us-east-1:000000000000:accesspoint/reports",
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """).path("LocationArn").asString();
        String task = fixture.task(accessPoint, fixture.location(destination, "/"), "");

        awsAction(TARGET, "StartTaskExecution", "{\"TaskArn\": \"" + task + "\"}").then()
                .statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", containsString("only between two Amazon S3 buckets"));
    }
}

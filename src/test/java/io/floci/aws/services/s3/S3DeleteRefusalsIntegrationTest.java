package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** The deletes S3 was recorded refusing: each answers S3's error and leaves the object where it is. */
@QuarkusTest
class S3DeleteRefusalsIntegrationTest {

    private static final String KEY = "kept.txt";
    private static final String OTHER = "other.txt";
    private static final String CONTENT = "hello";
    private static final String E_TAG = "\"5d41402abc4b2a76b9719d911017c592\"";
    private static final String BYPASS = "x-amz-bypass-governance-retention";
    private static final String BYPASS_REFUSED = BYPASS + " is only applicable to Object Lock enabled buckets.";
    private static final String MALFORMED =
            "The XML you provided was not well-formed or did not validate against our published schema";

    private String bucket;

    @BeforeEach
    void anObject() {
        bucket = "delete-refusals-" + UUID.randomUUID().toString().substring(0, 8);
        given().when().put("/" + bucket).then().statusCode(200);
        given().body(CONTENT).when().put("/" + bucket + "/" + KEY).then().statusCode(200).header("ETag", E_TAG);
    }

    @AfterEach
    void deleteTheBucket() {
        for (String key : List.of(KEY, OTHER)) {
            given().when().delete("/" + bucket + "/" + key).then().statusCode(204);
        }
        given().when().delete("/" + bucket).then().statusCode(204);
    }

    @ParameterizedTest
    @CsvSource({"acl, ACL", "retention, OBJECT_LOCK_RETENTION", "legal-hold, OBJECT_LOCK_LEGALHOLD",
            "torrent, TORRENT"})
    void aDeleteOfASubresourceThatHasNoneKeepsTheObject(String subresource, String resourceType) {
        assertRefused(given(), KEY + "?" + subresource, 405, "MethodNotAllowed",
                "The specified method is not allowed against this resource.")
                .body("Error.Method", equalTo("DELETE"))
                .body("Error.ResourceType", equalTo(resourceType));
    }

    @Test
    void aDeleteOfAVersionsAclKeepsTheObject() {
        assertRefused(given(), KEY + "?acl&versionId=null", 400, "InvalidArgument",
                "This operation does not accept a version-id.")
                .body("Error.ArgumentName", equalTo("versionId"))
                .body("Error.ArgumentValue", equalTo("null"));
    }

    @ParameterizedTest
    @CsvSource({"x-amz-if-match-size, 5", "x-amz-if-match-size, abc",
            "x-amz-if-match-last-modified-time, 'Mon, 01 Jan 2001 00:00:00 GMT'"})
    void aConditionOnlyDirectoryBucketsHaveKeepsTheObject(String header, String value) {
        assertRefused(given().header(header, value), KEY, 501, "NotImplemented",
                "A header you provided implies functionality that is not implemented")
                .body("Error.Header", equalTo(header));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"1111\", " + E_TAG, E_TAG + ", " + E_TAG})
    void aListOfETagsMatchesNoObject(String ifMatch) {
        assertRefused(given().header("If-Match", ifMatch), KEY, 412, "PreconditionFailed",
                "At least one of the pre-conditions you specified did not hold")
                .body("Error.Condition", equalTo("If-Match"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\"\""})
    void anEmptyETagIsRefused(String ifMatch) {
        assertRefused(given().header("If-Match", ifMatch), KEY, 400, "InvalidArgument",
                "The value provided for the If-Match query parameter cannot be empty for this API.")
                .body("Error.ArgumentName", equalTo("If-Match"));
    }

    @ParameterizedTest
    @CsvSource({"kept.txt, true", "kept.txt, false", "kept.txt?versionId=null, true", "missing.txt, true"})
    void aBypassInABucketWithoutObjectLockIsRefused(String path, String value) {
        assertRefused(given().header(BYPASS, value), path, 400, "InvalidArgument", BYPASS_REFUSED)
                .body("Error.ArgumentName", equalTo(BYPASS));
    }

    @Test
    void aBatchWithABypassInABucketWithoutObjectLockIsRefused() {
        assertBatchRefused(given().header(BYPASS, "true"), batch("<Key>" + KEY + "</Key>"), "InvalidArgument",
                BYPASS_REFUSED)
                .body("Error.ArgumentName", equalTo(BYPASS));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<Key>kept.txt</Key><Size>5</Size>",
            "<Key>kept.txt</Key><LastModifiedTime>2020-01-01T00:00:00.000Z</LastModifiedTime>",
            "<Key>kept.txt</Key></Object><Object><VersionId>null</VersionId>",
            "<Key>kept.txt</Key></Object><Object><Key>other<b/>.txt</Key>",
            "<Key>kept.txt</Key></Object><Object><Key>other&unknown;.txt</Key>"})
    void aBatchWithAnEntryS3DoesNotTakeDeletesNothing(String entry) {
        assertBatchRefused(given(), batch(entry), "MalformedXML", MALFORMED);
    }

    @Test
    void aBatchOfMoreThanAThousandEntriesDeletesNothing() {
        String others = IntStream.range(0, 1000).mapToObj(i -> "</Object><Object><Key>none-" + i + "</Key>")
                .collect(Collectors.joining());
        assertBatchRefused(given(), batch("<Key>" + KEY + "</Key>" + others), "MalformedXML", MALFORMED);
    }

    @Test
    void aBatchNestedThousandsOfElementsDeepDeletesNothing() {
        String nested = "<a>".repeat(20_000) + "</a>".repeat(20_000);
        assertBatchRefused(given(), batch("<Key>" + KEY + "</Key>" + nested), "MalformedXML", MALFORMED);
    }

    @Test
    void aBatchWithAnEmptyKeyDeletesNothing() {
        assertBatchRefused(given(), batch("<Key>" + KEY + "</Key></Object><Object><Key></Key>"),
                "UserKeyMustBeSpecified", "User key must be specified.");
    }

    @Test
    void anEntryNamingAVersionAndItsETagIsRefusedAlone() {
        given().body(CONTENT).when().put("/" + bucket + "/" + OTHER).then().statusCode(200);
        given().contentType("application/xml")
                .body(batch("<Key>" + KEY + "</Key><VersionId>null</VersionId><ETag>" + E_TAG
                        + "</ETag></Object><Object><Key>" + OTHER + "</Key>"))
                .when().post("/" + bucket + "?delete")
                .then().statusCode(200)
                .body("DeleteResult.Error.Key", equalTo(KEY))
                .body("DeleteResult.Error.VersionId", equalTo("null"))
                .body("DeleteResult.Error.Code", equalTo("NotImplemented"))
                .body("DeleteResult.Error.Message",
                        equalTo("A form field you provided implies functionality that is not implemented"))
                .body("DeleteResult.Deleted.Key", equalTo(OTHER));
        assertKept();
        given().when().get("/" + bucket + "/" + OTHER).then().statusCode(404);
    }

    private ValidatableResponse assertRefused(RequestSpecification request, String path, int status, String code,
                                              String message) {
        return assertRefused(request.when().delete("/" + bucket + "/" + path), status, code, message);
    }

    private ValidatableResponse assertBatchRefused(RequestSpecification request, String document, String code,
                                                   String message) {
        return assertRefused(request.contentType("application/xml").body(document).when()
                .post("/" + bucket + "?delete"), 400, code, message);
    }

    private ValidatableResponse assertRefused(Response response, int status, String code, String message) {
        assertKept();
        return response.then().statusCode(status)
                .body("Error.Code", equalTo(code))
                .body("Error.Message", equalTo(message));
    }

    private void assertKept() {
        given().when().get("/" + bucket + "/" + KEY).then().statusCode(200).body(equalTo(CONTENT));
    }

    private static String batch(String entry) {
        return "<Delete xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Object>" + entry + "</Object></Delete>";
    }
}

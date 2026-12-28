package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlParser;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.services.s3.S3RestFixtures.createBucket;
import static io.floci.aws.services.s3.S3RestFixtures.putObject;
import static io.floci.aws.testing.EnforcementFixtures.presignedQuery;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * A request is refused when the bucket's owner is not the account it expects. Requests here are unsigned, or
 * presigned with a key of the default account, so the owner is the default account.
 */
@QuarkusTest
class S3ExpectedBucketOwnerIntegrationTest {
    private static final String OWNER = "000000000000";
    private static final String OTHER = "111111111111";
    private static final String EXPECTED = "x-amz-expected-bucket-owner";
    private static final String SOURCE_EXPECTED = "x-amz-source-expected-bucket-owner";

    @ParameterizedTest
    @CsvSource({"GET,/k.txt,false", "HEAD,/k.txt,false", "PUT,/k.txt,false", "DELETE,/k.txt,false",
            "GET,/k.txt?tagging,false", "HEAD,'',false", "GET,?list-type=2,false", "GET,?versioning,false",
            "DELETE,?tagging,false", "DELETE,'',false", "GET,/k.txt,true", "HEAD,/k.txt,true", "PUT,/k.txt,true",
            "DELETE,/k.txt,true", "GET,'',true", "PUT,?tagging,true", "DELETE,'',true"})
    void aRequestThatExpectsAnotherOwnerIsRefusedAndChangesNothing(String method, String path, boolean presigned) {
        String bucket = createBucket("owner");
        putObject(bucket, "k.txt", "body");
        String resource = "/" + bucket + path.replaceFirst("\\?.*", "");

        ValidatableResponse refused = send(given(), method, "/" + bucket + path, EXPECTED, OTHER, presigned)
                .then().statusCode(403);
        if (!"HEAD".equals(method)) {
            refused.contentType(ContentType.XML).body("Error.Code", equalTo("AccessDenied"))
                    .body("Error.Message", equalTo("Access Denied")).body("Error.Resource", equalTo(resource));
        }

        send(given(), "GET", "/" + bucket + "/k.txt", EXPECTED, OWNER, presigned)
                .then().statusCode(200).body(equalTo("body"));
    }

    @Test
    void createBucketAndListBucketsIgnoreTheExpectedOwner() {
        given().header(EXPECTED, OTHER).when().put("/" + uniqueName("owner-create")).then().statusCode(200);
        given().header(EXPECTED, OTHER).when().get("/").then().statusCode(200);
    }

    @Test
    void aMissingBucketIsStillNoSuchBucket() {
        given().header(EXPECTED, OTHER).when().get("/" + uniqueName("owner-missing") + "/k.txt")
                .then().statusCode(404).body("Error.Code", equalTo("NoSuchBucket"));
    }

    /**
     * AWS answers 400 InvalidBucketOwnerAWSAccountID for a value that is no 12-digit account ID, with this message
     * (aws-emulator-evaluation-suite, wire/s3/oc-expected-bucket-owner-guard.json and
     * request-header-refusals-across-operations.json). They send no empty value, which is no account ID either.
     */
    @ParameterizedTest
    @ValueSource(strings = {"not-an-account", "12345678901", ""})
    void anOwnerThatIsNoAccountIdIsRefusedAsMalformed(String owner) {
        String bucket = createBucket("owner-malformed");
        putObject(bucket, "k.txt", "body");
        String message = "The value of the expected bucket owner parameter must be an AWS Account ID... ["
                + owner + "]";

        given().header(EXPECTED, owner).when().get("/" + bucket + "/k.txt")
                .then().statusCode(400).body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"))
                .body("Error.Message", equalTo(message));
        send(given(), "GET", "/" + bucket + "/k.txt", EXPECTED, owner, true)
                .then().statusCode(400).body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"));
        given().header(EXPECTED, owner).when().get("/" + bucket + "?ownershipControls")
                .then().statusCode(400).body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"));
        given().header(EXPECTED, owner).body("changed").when().put("/" + bucket + "/k.txt")
                .then().statusCode(400).body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"));

        given().when().get("/" + bucket + "/k.txt").then().statusCode(200).body(equalTo("body"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-an-account", ""})
    void aSourceOwnerThatIsNoAccountIdIsRefusedTheSameWay(String owner) {
        String bucket = createBucket("owner-copy-malformed");
        putObject(bucket, "src.txt", "source");

        given().header("x-amz-copy-source", "/" + bucket + "/src.txt").header(SOURCE_EXPECTED, owner)
                .when().put("/" + bucket + "/dst.txt").then().statusCode(400)
                .body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"));
        given().when().head("/" + bucket + "/dst.txt").then().statusCode(404);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void aCopyChecksTheOwnerOfItsSourceBucketToo(boolean part, boolean presigned) {
        String bucket = createBucket("owner-copy");
        putObject(bucket, "src.txt", "source");
        String copy = "/" + bucket + "/dst.txt";
        if (part) {
            copy += "?partNumber=1&uploadId=" + given().when().post(copy + "?uploads").then().statusCode(200)
                    .extract().xmlPath().getString("InitiateMultipartUploadResult.UploadId");
        }

        send(given().header("x-amz-copy-source", "/" + bucket + "/src.txt"), "PUT", copy, SOURCE_EXPECTED, OTHER,
                presigned).then().statusCode(403).body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Resource", equalTo("/" + bucket + "/src.txt"));
        given().when().head("/" + bucket + "/dst.txt").then().statusCode(404);
        send(given().header("x-amz-copy-source", "/" + bucket + "/src.txt"), "PUT", copy, SOURCE_EXPECTED, OWNER,
                presigned).then().statusCode(200);
    }

    /**
     * The signature's own parameters name no sub-resource, whether the owner is sent as a header or beside them. In
     * us-east-1 the owner may create the bucket again.
     */
    @Test
    void aPresignedCreateBucketIgnoresTheExpectedOwner() {
        String bucket = createBucket("owner-presigned-create");

        given().urlEncodingEnabled(false).header(EXPECTED, OTHER)
                .when().put("/" + bucket + "?" + presignedQuery("test", "s3")).then().statusCode(200);
        send(given(), "PUT", "/" + bucket, EXPECTED, OTHER, true).then().statusCode(200);
    }

    /** Through an access point the expected owner is still the bucket's, here for a read and for a copy's source. */
    @Test
    void aRequestThroughAnAccessPointIsCheckedAgainstTheOwnerOfItsBucket() {
        String bucket = createBucket("owner-point");
        putObject(bucket, "k.txt", "body");
        String name = uniqueName("owner");
        String alias = XmlParser.extractFirst(given().header("x-amz-account-id", OWNER).contentType("application/xml")
                .body("<CreateAccessPointRequest><Bucket>" + bucket + "</Bucket></CreateAccessPointRequest>")
                .when().put("/v20180820/accesspoint/" + name).then().statusCode(200)
                .extract().asString(), "Alias", null);
        String object = "/" + alias + "/k.txt";

        given().header(EXPECTED, OTHER).when().get(object).then().statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));
        given().header(EXPECTED, OWNER).when().get(object).then().statusCode(200).body(equalTo("body"));
        given().header("x-amz-copy-source", object).header(SOURCE_EXPECTED, OTHER)
                .when().put("/" + bucket + "/copy.txt").then().statusCode(403);
        given().header("x-amz-copy-source", object).header(SOURCE_EXPECTED, OWNER)
                .when().put("/" + bucket + "/copy.txt").then().statusCode(200);
    }

    /**
     * Sends {@code owner} in the header {@code name} or, presigned, in the query parameter the Go and JavaScript
     * SDKs' presigners make of it.
     */
    private static Response send(RequestSpecification request, String method, String path, String name, String owner,
                                 boolean presigned) {
        request.urlEncodingEnabled(false);
        if (!presigned) {
            return request.header(name, owner).when().request(method, path);
        }
        return request.when().request(method, path + (path.contains("?") ? "&" : "?") + presignedQuery("test", "s3")
                + "&" + name + "=" + owner);
    }
}

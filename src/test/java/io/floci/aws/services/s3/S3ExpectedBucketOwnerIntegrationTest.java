package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlParser;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.services.s3.S3RestFixtures.createBucket;
import static io.floci.aws.services.s3.S3RestFixtures.putObject;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * A request is refused when the bucket's owner is not the account it expects. Requests here are unsigned, so the
 * owner is the default account.
 */
@QuarkusTest
class S3ExpectedBucketOwnerIntegrationTest {
    private static final String OWNER = "000000000000";
    private static final String OTHER = "111111111111";
    private static final String EXPECTED = "x-amz-expected-bucket-owner";
    private static final String SOURCE_EXPECTED = "x-amz-source-expected-bucket-owner";

    @ParameterizedTest
    @CsvSource({"GET,/k.txt", "HEAD,/k.txt", "PUT,/k.txt", "DELETE,/k.txt", "GET,/k.txt?tagging", "HEAD,''",
            "GET,?list-type=2", "GET,?versioning", "DELETE,?tagging", "DELETE,''"})
    void aRequestThatExpectsAnotherOwnerIsRefusedAndChangesNothing(String method, String path) {
        String bucket = createBucket("owner");
        putObject(bucket, "k.txt", "body");
        String resource = "/" + bucket + path.replaceFirst("\\?.*", "");

        ValidatableResponse refused = given().header(EXPECTED, OTHER).when().request(method, "/" + bucket + path)
                .then().statusCode(403);
        if (!"HEAD".equals(method)) {
            refused.contentType(ContentType.XML).body("Error.Code", equalTo("AccessDenied"))
                    .body("Error.Message", equalTo("Access Denied")).body("Error.Resource", equalTo(resource));
        }

        given().header(EXPECTED, OWNER).when().get("/" + bucket + "/k.txt")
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
    @ValueSource(booleans = {false, true})
    void aCopyChecksTheOwnerOfItsSourceBucketToo(boolean part) {
        String bucket = createBucket("owner-copy");
        putObject(bucket, "src.txt", "source");
        String copy = "/" + bucket + "/dst.txt";
        if (part) {
            copy += "?partNumber=1&uploadId=" + given().when().post(copy + "?uploads").then().statusCode(200)
                    .extract().xmlPath().getString("InitiateMultipartUploadResult.UploadId");
        }

        given().header("x-amz-copy-source", "/" + bucket + "/src.txt").header(SOURCE_EXPECTED, OTHER)
                .when().put(copy).then().statusCode(403).body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Resource", equalTo("/" + bucket + "/src.txt"));
        given().when().head("/" + bucket + "/dst.txt").then().statusCode(404);
        given().header("x-amz-copy-source", "/" + bucket + "/src.txt").header(SOURCE_EXPECTED, OWNER)
                .when().put(copy).then().statusCode(200);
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
}

package io.floci.aws.services.s3;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3AuthEnforcementIntegrationTest {

    @Inject
    IamService iamService;

    private static final String PUBLIC_BUCKET = "auth-public-bucket";
    private static final String PRIVATE_BUCKET = "auth-private-bucket";
    private static final String WEBSITE_BUCKET = "auth-website-bucket";
    private static final String WEBSITE_ERROR_BUCKET = "auth-website-error-bucket";
    private static final String BUCKET_ACL_BUCKET = "auth-bucket-acl-bucket";
    private static final String DENY_BUCKET = "auth-deny-bucket";
    private static final String GET_ONLY_BUCKET = "auth-get-only-bucket";
    private static final String VERSION_BUCKET = "auth-version-bucket";
    private static final String WRITE_BUCKET = "auth-write-bucket";
    private static final String PUBLIC_WRITE_BUCKET = "auth-public-write-bucket";
    private static final String PUBLIC_WRITE_ACL_BUCKET = "auth-public-write-acl-bucket";
    private static final String DENY_WRITE_ACL_BUCKET = "auth-deny-write-acl-bucket";
    private static final String DELETE_VERSION_BUCKET = "auth-delete-version-bucket";
    private static final String BATCH_DELETE_VERSION_BUCKET = "auth-batch-delete-version-bucket";
    private static final String BYPASS_BUCKET = "auth-bypass-governance-bucket";
    private static final String BYPASS_KEY = "bypass-target.txt";
    private static final String CONDITIONAL_DENY_ACL_BUCKET = "auth-conditional-deny-acl-bucket";
    private static final String BUCKET_CONFIG_BUCKET = "auth-bucket-config-bucket";
    private static final String PUBLIC_KEY = "public.txt";
    private static final String PRIVATE_KEY = "private.txt";
    private static final String ERROR_KEY = "error.html";
    private static final String ACL_KEY = "acl-list.txt";
    private static final String DENY_KEY = "deny.txt";
    private static final String VERSION_KEY = "versioned.txt";
    private static final String WRITE_KEY = "signed.txt";
    private static final String ANON_WRITE_KEY = "anon.txt";
    private static final String ANON_POST_KEY = "anon-posted.txt";
    private static final String TAGGED_KEY = "tagged.txt";
    private static final String SIGNING_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC)
            .format(Instant.now());
    private static final String SIGNING_DATE = SIGNING_TIMESTAMP.substring(0, 8);
    private static final S3RequestSigner LOCAL_SIGNER = S3RequestSigner.signedAs("test", "test");
    private static final S3RequestSigner BAD_KEY_SIGNER = S3RequestSigner.signedAs("bad-key", "bad-secret");
    private static final S3RequestSigner ACCOUNT_SHAPED_SIGNER = S3RequestSigner.signedAs("123456789012", "test");

    @Test
    @Order(60)
    void legacyHeadersRemainRejectedWhenS3AuthenticationIsEnforced() {
        given().header("Authorization", "AWS 000000000001:local-signature")
                .put("/legacy-auth-rejected")
                .then().statusCode(400).body(containsString("AuthorizationHeaderMalformed"));
    }

    private static void createBucketWithoutPublicAccessBlock(String bucket) {
        given().filter(LOCAL_SIGNER).when().put("/" + bucket).then().statusCode(200);
        deletePublicAccessBlock(bucket);
    }

    private static void deletePublicAccessBlock(String bucket) {
        given().filter(LOCAL_SIGNER).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
    }

    private static void enableLegacyAcls(String bucket) {
        given().filter(LOCAL_SIGNER)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
    }

    @Test
    @Order(1)
    void createBucketsAndObjects() {
        given().filter(LOCAL_SIGNER).when().put("/" + PUBLIC_BUCKET).then().statusCode(200);
        given().filter(LOCAL_SIGNER).when().put("/" + PRIVATE_BUCKET).then().statusCode(200);
        enableLegacyAcls(PUBLIC_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .body("public body")
        .when()
            .put("/" + PUBLIC_BUCKET + "/" + PUBLIC_KEY)
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .body("private body")
        .when()
            .put("/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .delete("/" + PUBLIC_BUCKET + "?publicAccessBlock")
        .then()
            .statusCode(204);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicReadPolicy(PUBLIC_BUCKET))
        .when()
            .put("/" + PUBLIC_BUCKET + "?policy")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(2)
    void unsignedRequestCanReadPublicObject() {
        given()
        .when()
            .get("/" + PUBLIC_BUCKET + "/" + PUBLIC_KEY)
        .then()
            .statusCode(200)
            .body(equalTo("public body"));

        given()
        .when()
            .head("/" + PUBLIC_BUCKET + "/" + PUBLIC_KEY)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(3)
    void unsignedRequestCanListPublicBucket() {
        given()
        .when()
            .get("/" + PUBLIC_BUCKET + "?list-type=2")
        .then()
            .statusCode(200)
            .body(containsString("<Key>" + PUBLIC_KEY + "</Key>"));
    }

    @Test
    @Order(4)
    void unsignedRequestCannotReadPrivateObject() {
        given()
        .when()
            .get("/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
        .when()
            .head("/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(403);
    }

    @Test
    @Order(5)
    void unsignedRequestCannotListPrivateBucket() {
        given()
        .when()
            .get("/" + PRIVATE_BUCKET + "?list-type=2")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    @Test
    @Order(5)
    void unsignedRequestCannotListTheAccountsBuckets() {
        // ListBuckets acts on no bucket, so no bucket policy can grant it to an anonymous caller.
        given()
        .when()
            .get("/")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .body(containsString("<Name>" + PRIVATE_BUCKET + "</Name>"));
    }

    @Test
    @Order(6)
    void signedRequestWithBadAccessKeyCannotUsePublicAccess() {
        given()
            .filter(BAD_KEY_SIGNER)
        .when()
            .get("/" + PUBLIC_BUCKET + "/" + PUBLIC_KEY)
        .then()
            .statusCode(403)
            .body(containsString("InvalidAccessKeyId"));
    }

    @Test
    @Order(7)
    void signedRequestWithAccountShapedAccessKeyCannotReadPrivateObject() {
        given()
            .filter(ACCOUNT_SHAPED_SIGNER)
        .when()
            .get("/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("InvalidAccessKeyId"));
    }

    @Test
    @Order(8)
    void presignedRequestWithBadAccessKeyCannotUsePublicAccess() {
        String path = "/" + PUBLIC_BUCKET + "/" + PUBLIC_KEY;
        String sig = presignedSignature("GET", path, "bad-key", "bad-key", "3600");
        given()
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .queryParam("X-Amz-Credential", credential("bad-key"))
            .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
            .queryParam("X-Amz-Expires", "3600")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Signature", sig)
        .when()
            .get(path)
        .then()
            .statusCode(403)
            .body(containsString("InvalidAccessKeyId"));
    }

    @Test
    @Order(9)
    void malformedPresignedRequestCannotUsePublicAccess() {
        given()
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
        .when()
            .get("/" + PUBLIC_BUCKET + "/" + PUBLIC_KEY)
        .then()
            .statusCode(400)
            .body("Error.Code", equalTo("AuthorizationQueryParametersError"))
            .body(containsString("Query-string authentication version 4 requires the X-Amz-Algorithm"));
    }

    @Test
    @Order(10)
    void signedRequestWithLocalAccessKeyCanReadPrivateObject() {
        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(200)
            .body(equalTo("private body"));
    }

    @Test
    @Order(11)
    void presignedRequestWithLocalAccessKeyCanReadPrivateObject() {
        String path = "/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY;
        String sig = presignedSignature("GET", path, "test", "test", "3600");
        given()
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .queryParam("X-Amz-Credential", credential("test"))
            .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
            .queryParam("X-Amz-Expires", "3600")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Signature", sig)
        .when()
            .get(path)
        .then()
            .statusCode(200)
            .body(equalTo("private body"));
    }

    @Test
    @Order(12)
    void websiteRootAuthorizesIndexObjectReadNotBucketList() {
        createBucketWithoutPublicAccessBlock(WEBSITE_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("text/html")
            .body("<html>index</html>")
        .when()
            .put("/" + WEBSITE_BUCKET + "/index.html")
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/xml")
            .body(websiteConfiguration())
        .when()
            .put("/" + WEBSITE_BUCKET + "?website")
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicGetObjectPolicy(WEBSITE_BUCKET))
        .when()
            .put("/" + WEBSITE_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
            .header("Host", WEBSITE_BUCKET + ".s3-website-us-east-1.localhost:"
                    + RestAssured.port)
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .body(equalTo("<html>index</html>"));

        given()
        .when()
            .get("/" + WEBSITE_BUCKET + "?list-type=2")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    @Test
    @Order(13)
    void websiteRootUsesErrorDocumentForDeniedIndexObject() {
        createBucketWithoutPublicAccessBlock(WEBSITE_ERROR_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("text/html")
            .body("<html>private index</html>")
        .when()
            .put("/" + WEBSITE_ERROR_BUCKET + "/index.html")
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("text/html")
            .body("<html>denied</html>")
        .when()
            .put("/" + WEBSITE_ERROR_BUCKET + "/" + ERROR_KEY)
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/xml")
            .body(websiteConfiguration(ERROR_KEY))
        .when()
            .put("/" + WEBSITE_ERROR_BUCKET + "?website")
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicGetObjectPolicy(WEBSITE_ERROR_BUCKET, ERROR_KEY))
        .when()
            .put("/" + WEBSITE_ERROR_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
            .header("Host", WEBSITE_ERROR_BUCKET + ".s3-website-us-east-1.localhost:"
                    + RestAssured.port)
        .when()
            .get("/")
        .then()
            .statusCode(403)
            .header("x-amz-error-code", "AccessDenied")
            .body(equalTo("<html>denied</html>"));
    }

    @Test
    @Order(61)
    void privateWebsiteRedirectsByPrefixAndForbiddenRulesOnly() {
        String bucket = "auth-website-routing-bucket";
        given().filter(LOCAL_SIGNER).when().put("/" + bucket).then().statusCode(200);
        given().filter(LOCAL_SIGNER).body("private").when().put("/" + bucket + "/guide/setup.html")
                .then().statusCode(200);
        given().filter(LOCAL_SIGNER).contentType("application/xml")
                .body("<WebsiteConfiguration><IndexDocument><Suffix>index.html</Suffix></IndexDocument><RoutingRules>"
                        + routingRule("<KeyPrefixEquals>guide/</KeyPrefixEquals>", "manual/")
                        + routingRule("<KeyPrefixEquals>lost/</KeyPrefixEquals>"
                                + "<HttpErrorCodeReturnedEquals>404</HttpErrorCodeReturnedEquals>", "found/")
                        + routingRule("<KeyPrefixEquals>members/</KeyPrefixEquals>"
                                + "<HttpErrorCodeReturnedEquals>403</HttpErrorCodeReturnedEquals>", "signin/")
                        + "</RoutingRules></WebsiteConfiguration>")
                .when().put("/" + bucket + "?website").then().statusCode(200);
        String host = bucket + ".s3-website-us-east-1.localhost:" + RestAssured.port;

        given().header("Host", host).redirects().follow(false).when().get("/guide/setup.html").then()
                .statusCode(301).header("Location", equalTo("http://" + host + "/manual/setup.html"));
        given().header("Host", host).redirects().follow(false).when().get("/members/area.html").then()
                .statusCode(301).header("Location", equalTo("http://" + host + "/signin/area.html"));
        given().header("Host", host).redirects().follow(false).when().get("/lost/page.html").then()
                .statusCode(403).header("x-amz-error-code", "AccessDenied");
    }

    private static String routingRule(String condition, String replacePrefixWith) {
        return "<RoutingRule><Condition>" + condition + "</Condition><Redirect><ReplaceKeyPrefixWith>"
                + replacePrefixWith + "</ReplaceKeyPrefixWith></Redirect></RoutingRule>";
    }

    @Test
    @Order(14)
    void bucketAclPublicReadAllowsUnsignedList() {
        createBucketWithoutPublicAccessBlock(BUCKET_ACL_BUCKET);
        enableLegacyAcls(BUCKET_ACL_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .body("listed")
        .when()
            .put("/" + BUCKET_ACL_BUCKET + "/" + ACL_KEY)
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/xml")
            .body(publicReadAcl())
        .when()
            .put("/" + BUCKET_ACL_BUCKET + "?acl")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + BUCKET_ACL_BUCKET + "?list-type=2")
        .then()
            .statusCode(200)
            .body(containsString("<Key>" + ACL_KEY + "</Key>"));
    }

    @Test
    @Order(15)
    void explicitBucketPolicyDenyOverridesPublicObjectAcl() {
        createBucketWithoutPublicAccessBlock(DENY_BUCKET);
        enableLegacyAcls(DENY_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .header("x-amz-acl", "public-read")
            .body("denied")
        .when()
            .put("/" + DENY_BUCKET + "/" + DENY_KEY)
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(denyGetObjectPolicy(DENY_BUCKET))
        .when()
            .put("/" + DENY_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + DENY_BUCKET + "/" + DENY_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    @Test
    @Order(16)
    void unsignedRequestCannotReadPrivateBucketSubresources() {
        given()
        .when()
            .get("/" + PRIVATE_BUCKET + "?acl")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        given()
        .when()
            .get("/" + PRIVATE_BUCKET + "?versions")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    @Order(17)
    void publicGetObjectPolicyDoesNotAuthorizeObjectSubresources() {
        given()
        .when()
            .get("/" + PUBLIC_BUCKET + "/" + PUBLIC_KEY + "?acl")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        given()
        .when()
            .get("/" + PUBLIC_BUCKET + "/" + PUBLIC_KEY + "?tagging")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    @Order(18)
    void headBucketHonorsAuthEnforcement() {
        given()
        .when()
            .head("/" + PRIVATE_BUCKET)
        .then()
            .statusCode(403);

        given()
            .filter(BAD_KEY_SIGNER)
        .when()
            .head("/" + PUBLIC_BUCKET)
        .then()
            .statusCode(403);

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .head("/" + PRIVATE_BUCKET)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(19)
    void selectObjectContentHonorsReadAuthorization() {
        given()
            .contentType("application/xml")
            .body(selectRequest())
        .when()
            .post("/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY + "?select&select-type=2")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        given()
            .filter(BAD_KEY_SIGNER)
            .contentType("application/xml")
            .body(selectRequest())
        .when()
            .post("/" + PUBLIC_BUCKET + "/" + PUBLIC_KEY + "?select&select-type=2")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("InvalidAccessKeyId"));
    }

    @Test
    @Order(20)
    void missingObjectRequiresListBucketToReturnNoSuchKey() {
        createBucketWithoutPublicAccessBlock(GET_ONLY_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicGetObjectPolicy(GET_ONLY_BUCKET))
        .when()
            .put("/" + GET_ONLY_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + GET_ONLY_BUCKET + "/missing.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        given()
        .when()
            .get("/" + PUBLIC_BUCKET + "/missing.txt")
        .then()
            .statusCode(404)
            .body("Error.Code", equalTo("NoSuchKey"));
    }

    @Test
    @Order(21)
    void versionedObjectReadRequiresGetObjectVersion() {
        createBucketWithoutPublicAccessBlock(VERSION_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/xml")
            .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
        .when()
            .put("/" + VERSION_BUCKET + "?versioning")
        .then()
            .statusCode(200);

        String versionId = given()
            .filter(LOCAL_SIGNER)
            .body("versioned body")
        .when()
            .put("/" + VERSION_BUCKET + "/" + VERSION_KEY)
        .then()
            .statusCode(200)
            .extract().header("x-amz-version-id");

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicObjectActionPolicy(VERSION_BUCKET, "s3:GetObject"))
        .when()
            .put("/" + VERSION_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + VERSION_BUCKET + "/" + VERSION_KEY + "?versionId=" + versionId)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicObjectActionPolicy(VERSION_BUCKET, "s3:GetObjectVersion"))
        .when()
            .put("/" + VERSION_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + VERSION_BUCKET + "/" + VERSION_KEY + "?versionId=" + versionId)
        .then()
            .statusCode(200)
            .body(equalTo("versioned body"));
    }

    @Test
    @Order(22)
    void presignedRequestWithExplicitContentSha256IsAccepted() throws Exception {
        String path = "/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY;
        String contentHash = Digests.sha256Hex("private body");
        String sig = presignedSignature("GET", path, "test", "test", "3600", contentHash);
        given()
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .queryParam("X-Amz-Credential", credential("test"))
            .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
            .queryParam("X-Amz-Expires", "3600")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Content-Sha256", contentHash)
            .queryParam("X-Amz-Signature", sig)
        .when()
            .get(path)
        .then()
            .statusCode(200)
            .body(equalTo("private body"));
    }

    @Test
    @Order(23)
    void virtualHostedPresignedRequestUsesOriginalHostAndPath() throws Exception {
        String path = "/" + PRIVATE_KEY;
        String authority = PRIVATE_BUCKET + ".localhost:" + RestAssured.port;
        String signature = presignedSignature(
                "GET", path, "test", "test", "3600", "UNSIGNED-PAYLOAD", authority);

        given()
            .header("Host", authority)
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .queryParam("X-Amz-Credential", credential("test"))
            .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
            .queryParam("X-Amz-Expires", "3600")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Signature", signature)
        .when()
            .get(path)
        .then()
            .statusCode(200)
            .body(equalTo("private body"));
    }

    @Test
    @Order(24)
    void presignedRequestWithMismatchedContentSha256IsRejected() throws Exception {
        String path = "/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY;
        String contentHash = Digests.sha256Hex("private body");
        String wrongHash = Digests.sha256Hex("wrong body");
        String sig = presignedSignature("GET", path, "test", "test", "3600", contentHash);
        given()
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .queryParam("X-Amz-Credential", credential("test"))
            .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
            .queryParam("X-Amz-Expires", "3600")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Content-Sha256", wrongHash)
            .queryParam("X-Amz-Signature", sig)
        .when()
            .get(path)
        .then()
            .statusCode(403)
            .body(containsString("SignatureDoesNotMatch"));
    }

    @Test
    @Order(25)
    void presignedRequestWithTamperedSignatureIsRejected() {
        String path = "/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY;
        String signature = presignedSignature("GET", path, "test", "test", "3600");
        String tampered = signature.substring(0, signature.length() - 1)
                + (signature.endsWith("0") ? "1" : "0");
        given()
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .queryParam("X-Amz-Credential", credential("test"))
            .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
            .queryParam("X-Amz-Expires", "3600")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Signature", tampered)
        .when()
            .get(path)
        .then()
            .statusCode(403)
            .body(containsString("SignatureDoesNotMatch"));
    }

    @Test
    @Order(25)
    void presignedPutWithUnsignedChecksumHeaderIsRejected() {
        String bucket = "auth-presigned-checksum-bucket";
        String key = "part.bin";
        String path = "/" + bucket + "/" + key;
        given().filter(LOCAL_SIGNER).when().put("/" + bucket).then().statusCode(200);

        try {
            String signature = presignedSignature("PUT", path, "test", "test", "3600");
            Map<String, String> checksumHeaders = Map.of(
                    "x-amz-checksum-algorithm", "CRC32",
                    "x-amz-checksum-crc32", "y/Q5Jg==",
                    "x-amz-checksum-crc32c", "4waSgw==",
                    "x-amz-checksum-crc64nvme", "rosUhgp5mIg=",
                    "x-amz-checksum-sha1", "98O8HYCOBHMq32eZZczDTKeuNEE=",
                    "x-amz-checksum-sha256", "FeKw08M4keuw8e9gnsQZQgwg4yDOlMZfvIwzEkSOsiU=",
                    "x-amz-sdk-checksum-algorithm", "CRC32");
            for (Map.Entry<String, String> checksum : checksumHeaders.entrySet()) {
                presignedRequest(signature)
                    .header(checksum.getKey(), checksum.getValue())
                    .body("123456789")
                .when()
                    .put(path)
                .then()
                    .statusCode(403)
                    .body("Error.Code", equalTo("AccessDenied"))
                    .body("Error.Message", equalTo(
                            "There were headers present in the request which were not signed"))
                    .body("Error.HeadersNotSigned", equalTo(checksum.getKey()));
            }

            given()
                .filter(LOCAL_SIGNER)
            .when()
                .get(path)
            .then()
                .statusCode(404);
        } finally {
            given().filter(LOCAL_SIGNER).when().delete("/" + bucket);
        }
    }

    @Test
    @Order(26)
    void presignedRequestWithExpiresExceedingMaxIsRejected() {
        given()
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .queryParam("X-Amz-Credential", credential("test"))
            .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
            .queryParam("X-Amz-Expires", "604801")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Signature", "dummy")
        .when()
            .get("/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(400)
            .body(containsString("AuthorizationQueryParametersError"));
    }

    @Test
    @Order(27)
    void presignedRequestWithExpiresZeroIsRejected() {
        given()
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .queryParam("X-Amz-Credential", credential("test"))
            .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
            .queryParam("X-Amz-Expires", "0")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Signature", "dummy")
        .when()
            .get("/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(400)
            .body(containsString("AuthorizationQueryParametersError"));
    }

    @Test
    @Order(28)
    void presignedRequestWithUnsupportedAlgorithmIsRejected() {
        given()
            .queryParam("X-Amz-Algorithm", "BOGUS-ALGORITHM")
            .queryParam("X-Amz-Credential", credential("test"))
            .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
            .queryParam("X-Amz-Expires", "3600")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Signature", "dummy")
        .when()
            .get("/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(400)
            .body(containsString("AuthorizationQueryParametersError"));
    }

    @Test
    @Order(29)
    void unsignedRequestCannotPutObject() {
        given().filter(LOCAL_SIGNER).when().put("/" + WRITE_BUCKET).then().statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .body("signed body")
        .when()
            .put("/" + WRITE_BUCKET + "/" + WRITE_KEY)
        .then()
            .statusCode(200);

        given()
            .body("injected-by-anonymous")
        .when()
            .put("/" + WRITE_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        anonymousPostForm(WRITE_BUCKET, ANON_WRITE_KEY, "posted-by-anonymous")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + WRITE_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(404);
    }

    /**
     * A browser POST form naming no credential and carrying no policy, which S3 decides as anonymous from the bucket
     * policy and ACLs, as it does an anonymous PutObject.
     */
    private static Response anonymousPostForm(String bucket, String key, String body) {
        return given()
            .multiPart("key", key)
            .multiPart("file", key, body.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket);
    }

    @Test
    @Order(30)
    void unsignedRequestCannotDeleteObject() {
        given()
        .when()
            .delete("/" + WRITE_BUCKET + "/" + WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + WRITE_BUCKET + "/" + WRITE_KEY)
        .then()
            .statusCode(200)
            .body(equalTo("signed body"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .delete("/" + WRITE_BUCKET + "/" + WRITE_KEY)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(31)
    void signedRequestWithBadAccessKeyCannotWriteObject() {
        given()
            .filter(BAD_KEY_SIGNER)
            .body("bad key body")
        .when()
            .put("/" + WRITE_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("InvalidAccessKeyId"));

        given()
            .filter(BAD_KEY_SIGNER)
        .when()
            .delete("/" + WRITE_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("InvalidAccessKeyId"));
    }

    @Test
    @Order(32)
    void bucketPolicyCanExplicitlyAllowAnonymousWrite() {
        createBucketWithoutPublicAccessBlock(PUBLIC_WRITE_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicObjectActionPolicy(PUBLIC_WRITE_BUCKET, "s3:PutObject"))
        .when()
            .put("/" + PUBLIC_WRITE_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
            .body("public write body")
        .when()
            .put("/" + PUBLIC_WRITE_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicObjectActionPolicy(PUBLIC_WRITE_BUCKET, "s3:DeleteObject"))
        .when()
            .put("/" + PUBLIC_WRITE_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
        .when()
            .delete("/" + PUBLIC_WRITE_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(33)
    void unsignedRequestCannotWriteObjectSubresources() {
        given()
            .filter(LOCAL_SIGNER)
            .body("subresource body")
        .when()
            .put("/" + WRITE_BUCKET + "/subresource.txt")
        .then()
            .statusCode(200);

        given()
            .contentType("application/xml")
            .body("<Tagging><TagSet><Tag><Key>a</Key><Value>b</Value></Tag></TagSet></Tagging>")
        .when()
            .put("/" + WRITE_BUCKET + "/subresource.txt?tagging")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .contentType("application/xml")
            .body("<Retention><Mode>GOVERNANCE</Mode><RetainUntilDate>2099-01-01T00:00:00Z</RetainUntilDate></Retention>")
        .when()
            .put("/" + WRITE_BUCKET + "/subresource.txt?retention")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        // The caller's permission is checked before the body, so a cut-off one is denied too.
        given()
            .contentType("application/xml")
            .body("<Retention><Mode>GOVERNANCE</Mode>")
        .when()
            .put("/" + WRITE_BUCKET + "/subresource.txt?retention")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .contentType("application/xml")
            .body("<LegalHold><Status>ON</Status></LegalHold>")
        .when()
            .put("/" + WRITE_BUCKET + "/subresource.txt?legal-hold")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .contentType("application/xml")
            .body(publicReadAcl())
        .when()
            .put("/" + WRITE_BUCKET + "/subresource.txt?acl")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
        .when()
            .delete("/" + WRITE_BUCKET + "/subresource.txt?tagging")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    @Test
    @Order(34)
    void unsignedRequestCannotWriteViaMultipartOrRestore() {
        given()
        .when()
            .post("/" + WRITE_BUCKET + "/multipart.txt?uploads")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        String uploadId = given()
            .filter(LOCAL_SIGNER)
        .when()
            .post("/" + WRITE_BUCKET + "/multipart.txt?uploads")
        .then()
            .statusCode(200)
            .extract().body().xmlPath().getString("InitiateMultipartUploadResult.UploadId");

        given()
            .body("part data")
        .when()
            .put("/" + WRITE_BUCKET + "/multipart.txt?uploadId=" + uploadId + "&partNumber=1")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .body("part data")
        .when()
            .put("/" + WRITE_BUCKET + "/multipart.txt?uploadId=" + uploadId + "&partNumber=0")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        String eTag = given()
            .filter(LOCAL_SIGNER)
            .body("part data")
        .when()
            .put("/" + WRITE_BUCKET + "/multipart.txt?uploadId=" + uploadId + "&partNumber=1")
        .then()
            .statusCode(200)
            .extract().header("ETag");

        given()
            .contentType("application/xml")
            .body(completeMultipartBody(eTag))
        .when()
            .post("/" + WRITE_BUCKET + "/multipart.txt?uploadId=" + uploadId)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
        .when()
            .delete("/" + WRITE_BUCKET + "/multipart.txt?uploadId=" + uploadId)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/xml")
            .body(completeMultipartBody(eTag))
        .when()
            .post("/" + WRITE_BUCKET + "/multipart.txt?uploadId=" + uploadId)
        .then()
            .statusCode(200);

        given()
            .contentType("application/xml")
            .body("<RestoreRequest><Days>1</Days></RestoreRequest>")
        .when()
            .post("/" + WRITE_BUCKET + "/multipart.txt?restore")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    @Test
    @Order(35)
    void unsignedRequestCannotCopyObject() {
        given()
            .filter(LOCAL_SIGNER)
            .body("copy source body")
        .when()
            .put("/" + WRITE_BUCKET + "/copy-source.txt")
        .then()
            .statusCode(200);

        given()
            .header("x-amz-copy-source", "/" + WRITE_BUCKET + "/copy-source.txt")
        .when()
            .put("/" + WRITE_BUCKET + "/copy-dest.txt")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(LOCAL_SIGNER)
            .header("x-amz-copy-source", "/" + WRITE_BUCKET + "/copy-source.txt")
        .when()
            .put("/" + WRITE_BUCKET + "/copy-dest.txt")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(36)
    void batchDeleteObjectsDeniesUnauthorizedKeysButAllowsAuthorized() {
        given()
            .filter(LOCAL_SIGNER)
            .body("batch a")
        .when()
            .put("/" + WRITE_BUCKET + "/batch-a.txt")
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .body("batch b")
        .when()
            .put("/" + WRITE_BUCKET + "/batch-b.txt")
        .then()
            .statusCode(200);

        String deleteXml = """
                <Delete>
                  <Object><Key>batch-a.txt</Key></Object>
                  <Object><Key>batch-b.txt</Key></Object>
                </Delete>
                """;

        given()
            .contentType("application/xml")
            .body(deleteXml)
        .when()
            .post("/" + WRITE_BUCKET + "?delete")
        .then()
            .statusCode(200)
            .body(containsString("<Code>AccessDenied</Code>"))
            .body(containsString("<Key>batch-a.txt</Key>"))
            .body(containsString("<Key>batch-b.txt</Key>"))
            .body(not(containsString("<Deleted>")));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + WRITE_BUCKET + "/batch-a.txt")
        .then()
            .statusCode(200)
            .body(equalTo("batch a"));

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/xml")
            .body(deleteXml)
        .when()
            .post("/" + WRITE_BUCKET + "?delete")
        .then()
            .statusCode(200)
            .body(containsString("<Deleted>"))
            .body(not(containsString("AccessDenied")));
    }

    @Test
    @Order(37)
    void batchDeleteObjectsWithUnknownAccessKeyFailsWholeRequest() {
        given()
            .filter(LOCAL_SIGNER)
            .body("bad-key batch a")
        .when()
            .put("/" + WRITE_BUCKET + "/bad-key-batch-a.txt")
        .then()
            .statusCode(200);

        String deleteXml = """
                <Delete>
                  <Object><Key>bad-key-batch-a.txt</Key></Object>
                </Delete>
                """;

        given()
            .filter(BAD_KEY_SIGNER)
            .contentType("application/xml")
            .body(deleteXml)
        .when()
            .post("/" + WRITE_BUCKET + "?delete")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("InvalidAccessKeyId"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + WRITE_BUCKET + "/bad-key-batch-a.txt")
        .then()
            .statusCode(200)
            .body(equalTo("bad-key batch a"));
    }

    @Test
    @Order(38)
    void bucketAclPublicReadWriteAllowsAnonymousCreateButNotOverwriteOrDelete() {
        // Per AWS's ACL docs, a bucket-ACL WRITE grant to a non-owner (like AllUsers) "denies
        // non-owners the ability to overwrite or delete existing objects" -- it only lets them
        // create new ones.
        createBucketWithoutPublicAccessBlock(PUBLIC_WRITE_ACL_BUCKET);
        enableLegacyAcls(PUBLIC_WRITE_ACL_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .header("x-amz-acl", "public-read-write")
        .when()
            .put("/" + PUBLIC_WRITE_ACL_BUCKET + "?acl")
        .then()
            .statusCode(200);

        given()
            .body("anonymous via public-read-write ACL")
        .when()
            .put("/" + PUBLIC_WRITE_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + PUBLIC_WRITE_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(200)
            .body(equalTo("anonymous via public-read-write ACL"));

        anonymousPostForm(PUBLIC_WRITE_ACL_BUCKET, ANON_POST_KEY, "anonymous form via public-read-write ACL")
        .then()
            .statusCode(204);
        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + PUBLIC_WRITE_ACL_BUCKET + "/" + ANON_POST_KEY)
        .then()
            .statusCode(200)
            .body(equalTo("anonymous form via public-read-write ACL"));

        given()
            .body("overwrite attempt")
        .when()
            .put("/" + PUBLIC_WRITE_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
        .when()
            .delete("/" + PUBLIC_WRITE_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    /**
     * A public ACL admits what the S3 user guide's ACL overview maps its permission to: READ on a bucket lists its
     * object versions and uploads as well as its objects, READ_ACP on it reads its ACL, and WRITE maps to
     * s3:PutObject alone, so a new object whose request also sets tags, which needs s3:PutObjectTagging, is refused.
     */
    @Test
    @Order(38)
    void aPublicAclAdmitsTheActionsTheAclOverviewMapsItsPermissionTo() {
        String bucket = "auth-acl-mapping-bucket";
        createBucketWithoutPublicAccessBlock(bucket);
        enableLegacyAcls(bucket);
        String allUsers = "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\"";
        given().filter(LOCAL_SIGNER).header("x-amz-grant-read", allUsers).header("x-amz-grant-read-acp", allUsers)
                .header("x-amz-grant-write", allUsers)
        .when()
            .put("/" + bucket + "?acl")
        .then()
            .statusCode(200);

        given().when().get("/" + bucket + "?versions").then().statusCode(200);
        given().when().get("/" + bucket + "?uploads").then().statusCode(200);
        given().when().get("/" + bucket + "?acl").then().statusCode(200).body(containsString("AllUsers"));
        given().body("new").when().put("/" + bucket + "/untagged.txt").then().statusCode(200);
        given().header("x-amz-tagging", "team=web").body("new").when().put("/" + bucket + "/tagged.txt")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    @Test
    @Order(39)
    void explicitPolicyDenyOverridesPublicWriteAcl() {
        createBucketWithoutPublicAccessBlock(DENY_WRITE_ACL_BUCKET);
        enableLegacyAcls(DENY_WRITE_ACL_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .header("x-amz-acl", "public-read-write")
        .when()
            .put("/" + DENY_WRITE_ACL_BUCKET + "?acl")
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(denyObjectActionPolicy(DENY_WRITE_ACL_BUCKET, "s3:PutObject"))
        .when()
            .put("/" + DENY_WRITE_ACL_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
            .body("should stay denied despite public-read-write ACL")
        .when()
            .put("/" + DENY_WRITE_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        anonymousPostForm(DENY_WRITE_ACL_BUCKET, ANON_POST_KEY, "should stay denied despite public-read-write ACL")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    private static String denyObjectActionPolicy(String bucket, String action) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Deny",
                    "Principal": "*",
                    "Action": "%s",
                    "Resource": "arn:aws:s3:::%s/*"
                  }
                }
                """.formatted(action, bucket);
    }

    @Test
    @Order(40)
    void publicWriteAclDoesNotAuthorizeObjectSubresources() {
        given()
            .filter(LOCAL_SIGNER)
            .body("subresource body")
        .when()
            .put("/" + PUBLIC_WRITE_ACL_BUCKET + "/acl-subresource.txt")
        .then()
            .statusCode(200);

        given()
            .contentType("application/xml")
            .body("<Tagging><TagSet><Tag><Key>a</Key><Value>b</Value></Tag></TagSet></Tagging>")
        .when()
            .put("/" + PUBLIC_WRITE_ACL_BUCKET + "/acl-subresource.txt?tagging")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .contentType("application/xml")
            .body(publicReadAcl())
        .when()
            .put("/" + PUBLIC_WRITE_ACL_BUCKET + "/acl-subresource.txt?acl")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    @Test
    @Order(41)
    void deleteObjectPolicyGrantDoesNotAuthorizeVersionedDelete() {
        createBucketWithoutPublicAccessBlock(DELETE_VERSION_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/xml")
            .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
        .when()
            .put("/" + DELETE_VERSION_BUCKET + "?versioning")
        .then()
            .statusCode(200);

        String versionId = given()
            .filter(LOCAL_SIGNER)
            .body("versioned delete target")
        .when()
            .put("/" + DELETE_VERSION_BUCKET + "/" + VERSION_KEY)
        .then()
            .statusCode(200)
            .extract().header("x-amz-version-id");

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicObjectActionPolicy(DELETE_VERSION_BUCKET, "s3:DeleteObject"))
        .when()
            .put("/" + DELETE_VERSION_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
        .when()
            .delete("/" + DELETE_VERSION_BUCKET + "/" + VERSION_KEY)
        .then()
            .statusCode(204);

        given()
        .when()
            .delete("/" + DELETE_VERSION_BUCKET + "/" + VERSION_KEY + "?versionId=" + versionId)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    @Order(42)
    void deleteObjectNeedsTheBypassPermissionOnlyToRemoveAGovernanceLockedVersion() {
        // The permissions table requires s3:BypassGovernanceRetention "if you want to delete an object
        // that's protected by governance mode", so the header alone asks for nothing more.
        given().filter(LOCAL_SIGNER).header("x-amz-bucket-object-lock-enabled", "true")
            .when().put("/" + BYPASS_BUCKET).then().statusCode(200);
        deletePublicAccessBlock(BYPASS_BUCKET);
        String free = given().filter(LOCAL_SIGNER).body("unlocked")
            .when().put("/" + BYPASS_BUCKET + "/free.txt")
            .then().statusCode(200).extract().header("x-amz-version-id");
        String locked = given().filter(LOCAL_SIGNER)
            .header("x-amz-object-lock-mode", "GOVERNANCE")
            .header("x-amz-object-lock-retain-until-date", "2031-01-01T00:00:00Z")
            .body("locked candidate")
            .when().put("/" + BYPASS_BUCKET + "/" + BYPASS_KEY)
            .then().statusCode(200).extract().header("x-amz-version-id");

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicObjectActionPolicy(BYPASS_BUCKET, "s3:DeleteObjectVersion"))
        .when()
            .put("/" + BYPASS_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
            .header("x-amz-bypass-governance-retention", "true")
            .queryParam("versionId", free)
        .when()
            .delete("/" + BYPASS_BUCKET + "/free.txt")
        .then()
            .statusCode(204);
        given()
            .header("x-amz-bypass-governance-retention", "true")
            .queryParam("versionId", locked)
        .when()
            .delete("/" + BYPASS_BUCKET + "/" + BYPASS_KEY)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(deleteAndBypassGovernancePolicy(BYPASS_BUCKET))
        .when()
            .put("/" + BYPASS_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
            .header("x-amz-bypass-governance-retention", "true")
            .queryParam("versionId", locked)
        .when()
            .delete("/" + BYPASS_BUCKET + "/" + BYPASS_KEY)
        .then()
            .statusCode(204);
    }

    private static String deleteAndBypassGovernancePolicy(String bucket) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Allow",
                    "Principal": "*",
                    "Action": ["s3:DeleteObjectVersion", "s3:BypassGovernanceRetention"],
                    "Resource": "arn:aws:s3:::%s/*"
                  }
                }
                """.formatted(bucket);
    }

    @Test
    @Order(43)
    void aConditionalPolicyDenyOverridesAPublicWriteAclOnlyWhenItsConditionHolds() {
        // A bucket policy is evaluated for an anonymous caller as IAM evaluates any resource policy, so a Deny limited
        // by a condition refuses only the requests meeting it; where it does, it overrides the ACL fallback. The
        // request offers aws:SourceIp, the address it came from: here the test's loopback client; and
        // aws:SecureTransport, false over the test's plain HTTP.
        createBucketWithoutPublicAccessBlock(CONDITIONAL_DENY_ACL_BUCKET);
        enableLegacyAcls(CONDITIONAL_DENY_ACL_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .header("x-amz-acl", "public-read-write")
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "?acl")
        .then()
            .statusCode(200);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(conditionalDenyObjectActionPolicy(CONDITIONAL_DENY_ACL_BUCKET, "s3:PutObject",
                    "\"203.0.113.0/24\""))
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "?policy")
        .then()
            .statusCode(200);
        given()
            .body("written: the request does not come from the denied range")
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(200);
        // The public ACL lets anyone create an object, not replace one, so each later attempt writes a missing key and
        // only the policy can refuse it.
        given().filter(LOCAL_SIGNER).when().delete("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(204);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(conditionalDenyObjectActionPolicy(CONDITIONAL_DENY_ACL_BUCKET, "s3:PutObject",
                    "[\"127.0.0.0/8\", \"::1/128\"]"))
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "?policy")
        .then()
            .statusCode(200);
        given()
            .body("should stay denied despite the public-read-write ACL")
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
        given()
            .filter(LOCAL_SIGNER)
            .body("a signed request comes from the denied range too")
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body("""
                {"Version":"2012-10-17","Statement":{"Effect":"Deny","Principal":"*","Action":"s3:PutObject",
                 "Resource":"arn:aws:s3:::%s/*","Condition":{"Bool":{"aws:SecureTransport":"false"}}}}
                """.formatted(CONDITIONAL_DENY_ACL_BUCKET))
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "?policy")
        .then()
            .statusCode(200);
        given()
            .body("refused: the request was not sent over TLS")
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
        given().filter(LOCAL_SIGNER).when().delete("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + ANON_WRITE_KEY)
        .then()
            .statusCode(204);

        // A read takes s3:ExistingObjectTag/<key>, the tags of the object it reads, so a deny limited by them refuses
        // an anonymous read of an object carrying them, though the policy lets everyone read. The policy replaces the
        // one refusing writes over plain HTTP, so the object can be put.
        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body("""
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*"},
                 {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"StringEquals":{"s3:ExistingObjectTag/classification":"private"}}}]}
                """.formatted(CONDITIONAL_DENY_ACL_BUCKET))
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "?policy")
        .then()
            .statusCode(200);
        given().filter(LOCAL_SIGNER).body("tagged").when().put("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + TAGGED_KEY)
        .then()
            .statusCode(200);
        given().when().get("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + TAGGED_KEY)
        .then()
            .statusCode(200);
        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/xml")
            .body("<Tagging><TagSet><Tag><Key>classification</Key><Value>private</Value></Tag></TagSet></Tagging>")
        .when()
            .put("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + TAGGED_KEY + "?tagging")
        .then()
            .statusCode(200);
        given().when().get("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + TAGGED_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
        given().filter(LOCAL_SIGNER).when().delete("/" + CONDITIONAL_DENY_ACL_BUCKET + "/" + TAGGED_KEY)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(44)
    void batchDeleteObjectsPolicyGrantDoesNotAuthorizeVersionedDelete() {
        createBucketWithoutPublicAccessBlock(BATCH_DELETE_VERSION_BUCKET);

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/xml")
            .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
        .when()
            .put("/" + BATCH_DELETE_VERSION_BUCKET + "?versioning")
        .then()
            .statusCode(200);

        String versionId = given()
            .filter(LOCAL_SIGNER)
            .body("versioned batch delete target")
        .when()
            .put("/" + BATCH_DELETE_VERSION_BUCKET + "/" + VERSION_KEY)
        .then()
            .statusCode(200)
            .extract().header("x-amz-version-id");

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicObjectActionPolicy(BATCH_DELETE_VERSION_BUCKET, "s3:DeleteObject"))
        .when()
            .put("/" + BATCH_DELETE_VERSION_BUCKET + "?policy")
        .then()
            .statusCode(200);

        String deleteXml = """
                <Delete>
                  <Object><Key>%s</Key><VersionId>%s</VersionId></Object>
                </Delete>
                """.formatted(VERSION_KEY, versionId);

        given()
            .contentType("application/xml")
            .body(deleteXml)
        .when()
            .post("/" + BATCH_DELETE_VERSION_BUCKET + "?delete")
        .then()
            .statusCode(200)
            .body(containsString("<Code>AccessDenied</Code>"))
            .body(not(containsString("<Deleted>")));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + BATCH_DELETE_VERSION_BUCKET + "?versions&prefix=" + VERSION_KEY)
        .then()
            .statusCode(200)
            .body(containsString("<VersionId>" + versionId + "</VersionId>"));
    }

    @Test
    @Order(45)
    void batchDeleteBypassPermissionOnlyAppliesToGovernanceLockedEntries() {
        String bucket = "auth-batch-bypass-scope-bucket";
        String unlockedKey = "unlocked.txt";
        String lockedKey = "locked.txt";
        given()
            .filter(LOCAL_SIGNER)
            .header("x-amz-bucket-object-lock-enabled", "true")
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200);
        deletePublicAccessBlock(bucket);

        String unlockedVersion = given()
            .filter(LOCAL_SIGNER)
            .body("unlocked")
        .when()
            .put("/" + bucket + "/" + unlockedKey)
        .then()
            .statusCode(200)
            .extract().header("x-amz-version-id");

        String lockedVersion = given()
            .filter(LOCAL_SIGNER)
            .header("x-amz-object-lock-mode", "GOVERNANCE")
            .header("x-amz-object-lock-retain-until-date", "2030-01-01T00:00:00Z")
            .body("locked")
        .when()
            .put("/" + bucket + "/" + lockedKey)
        .then()
            .statusCode(200)
            .extract().header("x-amz-version-id");

        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicObjectActionPolicy(bucket, "s3:DeleteObjectVersion"))
        .when()
            .put("/" + bucket + "?policy")
        .then()
            .statusCode(200);

        // The lock protects a version, so the entries name theirs.
        String deleteXml = """
                <Delete>
                  <Object><Key>%s</Key><VersionId>%s</VersionId></Object>
                  <Object><Key>%s</Key><VersionId>%s</VersionId></Object>
                </Delete>
                """.formatted(unlockedKey, unlockedVersion, lockedKey, lockedVersion);

        given()
            .header("x-amz-bypass-governance-retention", "true")
            .contentType("application/xml")
            .body(deleteXml)
        .when()
            .post("/" + bucket + "?delete")
        .then()
            .statusCode(200)
            .body(containsString("<Deleted><Key>" + unlockedKey + "</Key>"))
            .body(containsString("<Error><Key>" + lockedKey + "</Key>"))
            .body(containsString("<Code>AccessDenied</Code>"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + bucket + "/" + unlockedKey)
        .then()
            .statusCode(404);

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + bucket + "/" + lockedKey)
        .then()
            .statusCode(200)
            .body(equalTo("locked"));
    }

    private static String conditionalDenyObjectActionPolicy(String bucket, String action, String sourceIps) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Deny",
                    "Principal": "*",
                    "Action": "%s",
                    "Resource": "arn:aws:s3:::%s/*",
                    "Condition": {
                      "IpAddress": {
                        "aws:SourceIp": %s
                      }
                    }
                  }
                }
                """.formatted(action, bucket, sourceIps);
    }

    private static String completeMultipartBody(String eTag) {
        return """
                <CompleteMultipartUpload>
                  <Part>
                    <PartNumber>1</PartNumber>
                    <ETag>%s</ETag>
                  </Part>
                </CompleteMultipartUpload>
                """.formatted(eTag);
    }

    private static String publicReadPolicy(String bucket) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": [
                    {
                      "Effect": "Allow",
                      "Principal": "*",
                      "Action": ["s3:GetObject"],
                      "Resource": ["arn:aws:s3:::%s/*"]
                    },
                    {
                      "Effect": "Allow",
                      "Principal": "*",
                      "Action": ["s3:ListBucket"],
                      "Resource": ["arn:aws:s3:::%s"]
                    }
                  ]
                }
                """.formatted(bucket, bucket);
    }

    private static String credential(String accessKeyId) {
        return accessKeyId + "/" + SIGNING_DATE + "/us-east-1/s3/aws4_request";
    }

    @Test
    @Order(45)
    void signedRequestWithTemporaryCredentialRequiresIssuedSessionToken() {
        String accessKeyId = "ASIAS3NORMALREQUEST";
        String sessionToken = "issued-session-token";
        // A GetSessionToken session the account root minted.
        iamService.registerIssuedSession(
                accessKeyId,
                "temp-key-material",
                sessionToken,
                null,
                Instant.now().plusSeconds(3600),
                null,
                "000000000000",
                "000000000000");
        String path = "/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY;

        given().filter(S3RequestSigner.signedAs(accessKeyId, "temp-key-material", sessionToken))
                .when().get(path).then().statusCode(200).body(equalTo("private body"));

        given().filter(S3RequestSigner.signedAs(accessKeyId, "temp-key-material"))
                .when().get(path).then().statusCode(403).body(containsString("InvalidAccessKeyId"));

        given().filter(S3RequestSigner.signedAs(accessKeyId, "temp-key-material", "other-session-token"))
                .when().get(path).then().statusCode(403).body(containsString("InvalidAccessKeyId"));
    }

    @Test
    @Order(46)
    void unsignedRequestCannotCreateOrDeleteBucket() {
        given()
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(BAD_KEY_SIGNER)
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET)
        .then()
            .statusCode(403)
            .body(containsString("InvalidAccessKeyId"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .head("/" + BUCKET_CONFIG_BUCKET)
        .then()
            .statusCode(404);

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET)
        .then()
            .statusCode(200);
        deletePublicAccessBlock(BUCKET_CONFIG_BUCKET);

        given()
        .when()
            .delete("/" + BUCKET_CONFIG_BUCKET)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(BAD_KEY_SIGNER)
        .when()
            .delete("/" + BUCKET_CONFIG_BUCKET)
        .then()
            .statusCode(403)
            .body(containsString("InvalidAccessKeyId"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .head("/" + BUCKET_CONFIG_BUCKET)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(47)
    void unsignedRequestCannotRewriteBucketPolicyToExposePrivateObject() {
        given()
            .filter(LOCAL_SIGNER)
            .body("secret data")
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + BUCKET_CONFIG_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .contentType("application/json")
            .body(publicGetObjectPolicy(BUCKET_CONFIG_BUCKET))
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
        .when()
            .get("/" + BUCKET_CONFIG_BUCKET + "/" + PRIVATE_KEY)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(404)
            .body(containsString("NoSuchBucketPolicy"));

        given()
        .when()
            .delete("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    @Test
    @Order(48)
    void unsignedRequestCannotWriteBucketSubresources() {
        for (String subresource : new String[] {
                "acl", "cors", "lifecycle", "versioning", "website", "notification", "logging",
                "encryption", "publicAccessBlock", "ownershipControls", "requestPayment", "tagging",
                "accelerate", "replication", "object-lock", "metrics&id=anon"}) {
            given()
            .when()
                .put("/" + BUCKET_CONFIG_BUCKET + "?" + subresource)
            .then()
                .statusCode(403)
                .body(containsString("AccessDenied"));
        }
        for (String subresource : new String[] {
                "cors", "lifecycle", "website", "encryption", "publicAccessBlock",
                "ownershipControls", "tagging", "replication", "metrics&id=anon"}) {
            given()
            .when()
                .delete("/" + BUCKET_CONFIG_BUCKET + "?" + subresource)
            .then()
                .statusCode(403)
                .body(containsString("AccessDenied"));
        }

        given()
            .filter(BAD_KEY_SIGNER)
            .contentType("application/xml")
            .body("<Tagging><TagSet><Tag><Key>k</Key><Value>v</Value></Tag></TagSet></Tagging>")
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET + "?tagging")
        .then()
            .statusCode(403)
            .body(containsString("InvalidAccessKeyId"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + BUCKET_CONFIG_BUCKET + "?tagging")
        .then()
            .statusCode(404)
            .body(containsString("NoSuchTagSet"));
    }

    @Test
    @Order(49)
    void bucketPolicyCanExplicitlyAllowAnonymousBucketConfigWrite() {
        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicBucketActionPolicy(BUCKET_CONFIG_BUCKET, "s3:PutBucketTagging"))
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
            .contentType("application/xml")
            .body("<Tagging><TagSet><Tag><Key>anon</Key><Value>granted</Value></Tag></TagSet></Tagging>")
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET + "?tagging")
        .then()
            .statusCode(204);

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + BUCKET_CONFIG_BUCKET + "?tagging")
        .then()
            .statusCode(200)
            .body(containsString("<Key>anon</Key>"));

        given()
            .contentType("application/xml")
            .body("<CORSConfiguration><CORSRule><AllowedOrigin>*</AllowedOrigin>"
                    + "<AllowedMethod>GET</AllowedMethod></CORSRule></CORSConfiguration>")
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET + "?cors")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .delete("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(204);
    }

    /**
     * A bucket policy granting anyone PutBucketPolicy and DeleteBucketPolicy does not let an anonymous caller manage
     * it: botocore's S3 model says only an identity in the bucket owner's account may, and that a caller holding the
     * permission outside that account gets 405 Method Not Allowed.
     */
    @Test
    @Order(50)
    void bucketPolicyCannotGrantAnonymousBucketPolicyWrites() {
        String selfGrantingPolicy = """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Allow",
                    "Principal": "*",
                    "Action": ["s3:PutBucketPolicy", "s3:DeleteBucketPolicy"],
                    "Resource": "arn:aws:s3:::%s"
                  }
                }
                """.formatted(BUCKET_CONFIG_BUCKET);
        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(selfGrantingPolicy)
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body(publicGetObjectPolicy(BUCKET_CONFIG_BUCKET))
        .when()
            .put("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(405)
            .body(containsString("MethodNotAllowed"));

        given()
        .when()
            .delete("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(405)
            .body(containsString("MethodNotAllowed"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(200)
            .body(containsString("s3:DeleteBucketPolicy"))
            .body(not(containsString("s3:GetObject")));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .delete("/" + BUCKET_CONFIG_BUCKET + "?policy")
        .then()
            .statusCode(204);
    }

    @Test
    @Order(51)
    void forgedHeaderSignatureIsRejected() throws Exception {
        String key = "forged-signature.txt";

        given()
            .filter(LOCAL_SIGNER.withSignature("deadbeef"))
            .body("forged")
        .when()
            .put("/" + WRITE_BUCKET + "/" + key)
        .then()
            .statusCode(403)
            .body(containsString("SignatureDoesNotMatch"));

        given()
            .filter(S3RequestSigner.signedAs("test", "not-the-secret"))
            .body("wrong secret")
        .when()
            .put("/" + WRITE_BUCKET + "/" + key)
        .then()
            .statusCode(403)
            .body(containsString("SignatureDoesNotMatch"));

        given()
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/" + SIGNING_DATE
                    + "/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-date, Signature=deadbeef")
            .header("x-amz-date", SIGNING_TIMESTAMP)
            .header("x-amz-content-sha256", Digests.sha256Hex("forged"))
            .body("forged")
        .when()
            .put("/" + WRITE_BUCKET + "/" + key)
        .then()
            .statusCode(403)
            .body(containsString("SignatureDoesNotMatch"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + WRITE_BUCKET + "/" + key)
        .then()
            .statusCode(404);
    }

    @Test
    @Order(52)
    void headerSignatureMustBindHostAndPayload() throws Exception {
        String key = "bound-signature.txt";

        given()
            .filter(LOCAL_SIGNER.withoutSignedHost())
            .body("unbound host")
        .when()
            .put("/" + WRITE_BUCKET + "/" + key)
        .then()
            .statusCode(403)
            .body(containsString("SignatureDoesNotMatch"));

        given()
            .filter(LOCAL_SIGNER.withContentSha256(Digests.sha256Hex("the body that was signed")))
            .body("a different body")
        .when()
            .put("/" + WRITE_BUCKET + "/" + key)
        .then()
            .statusCode(400)
            .body(containsString("XAmzContentSHA256Mismatch"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + WRITE_BUCKET + "/" + key)
        .then()
            .statusCode(404);

        given()
            .filter(LOCAL_SIGNER.withContentSha256("UNSIGNED-PAYLOAD"))
            .body("unsigned payload is allowed")
        .when()
            .put("/" + WRITE_BUCKET + "/" + key)
        .then()
            .statusCode(200);

        // The AWS CLI sends bucket configuration bodies and put-object --body without a
        // Content-Type (RestAssured always adds one, hence the raw client); the declared hash
        // must still be checked against the bytes that arrived.
        byte[] suspend = "<VersioningConfiguration><Status>Suspended</Status></VersioningConfiguration>"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(putWithoutContentType(WRITE_BUCKET + "?versioning", suspend, LOCAL_SIGNER).statusCode(),
                equalTo(200));
        HttpResponse<String> mismatch = putWithoutContentType(WRITE_BUCKET + "?versioning", suspend,
                LOCAL_SIGNER.withContentSha256(Digests.sha256Hex("something else")));
        assertThat(mismatch.statusCode(), equalTo(400));
        assertThat(mismatch.body(), containsString("XAmzContentSHA256Mismatch"));

        given()
            .filter(LOCAL_SIGNER)
        .when()
            .get("/" + WRITE_BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .body(equalTo("unsigned payload is allowed"));
    }

    @Test
    @Order(53)
    void headerSignatureRequiresFreshDateAndContentHash() throws Exception {
        String path = "/" + PRIVATE_BUCKET + "/" + PRIVATE_KEY;

        given()
            .filter(LOCAL_SIGNER.signedAt(Instant.now().minusSeconds(20 * 60)))
        .when()
            .get(path)
        .then()
            .statusCode(403)
            .body(containsString("RequestTimeTooSkewed"));

        given()
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/" + SIGNING_DATE
                    + "/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-date, Signature=abc")
            .header("x-amz-date", SIGNING_TIMESTAMP)
        .when()
            .get(path)
        .then()
            .statusCode(400)
            .body(containsString("InvalidRequest"))
            .body(containsString("x-amz-content-sha256"));

        given()
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/" + SIGNING_DATE
                    + "/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-date, Signature=abc")
            .header("x-amz-content-sha256", Digests.sha256Hex(""))
        .when()
            .get(path)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"))
            .body(containsString("valid Date or x-amz-date"));

        given()
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/" + SIGNING_DATE
                    + "/us-east-1/s3/aws4_request")
            .header("x-amz-date", SIGNING_TIMESTAMP)
            .header("x-amz-content-sha256", Digests.sha256Hex(""))
        .when()
            .get(path)
        .then()
            .statusCode(400)
            .body(containsString("AuthorizationHeaderMalformed"));

        given()
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/" + SIGNING_DATE
                    + "/us-east-1/sqs/aws4_request, SignedHeaders=host;x-amz-date, Signature=abc")
            .header("x-amz-date", SIGNING_TIMESTAMP)
            .header("x-amz-content-sha256", Digests.sha256Hex(""))
        .when()
            .get(path)
        .then()
            .statusCode(400)
            .body(containsString("AuthorizationHeaderMalformed"));
    }

    @Test
    @Order(54)
    void presignedPutCorsPreflightSkipsOnlyPreflightSignatureValidation() {
        String bucket = "auth-presigned-cors-" + Long.toUnsignedString(System.nanoTime(), 36);
        String key = "upload.txt";
        String path = "/" + bucket + "/" + key;
        String signature = presignedSignature("PUT", path, "test", "test", "3600");
        String tamperedSignature = signature.substring(0, signature.length() - 1)
                + (signature.endsWith("0") ? "1" : "0");
        String corsConfiguration = """
                <CORSConfiguration>
                  <CORSRule>
                    <AllowedOrigin>https://app.example.com</AllowedOrigin>
                    <AllowedMethod>PUT</AllowedMethod>
                    <AllowedHeader>content-type</AllowedHeader>
                    <MaxAgeSeconds>600</MaxAgeSeconds>
                  </CORSRule>
                </CORSConfiguration>
                """;

        try {
            given()
                .filter(LOCAL_SIGNER)
            .when()
                .put("/" + bucket)
            .then()
                .statusCode(200);

            given()
                .filter(LOCAL_SIGNER)
                .contentType("application/xml")
                .body(corsConfiguration)
            .when()
                .put("/" + bucket + "?cors")
            .then()
                .statusCode(200);

            presignedRequest(signature)
                .header("Origin", "https://app.example.com")
                .header("Access-Control-Request-Method", "PUT")
                .header("Access-Control-Request-Headers", "content-type")
            .when()
                .options(path)
            .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo("https://app.example.com"))
                .header("Access-Control-Allow-Methods", containsString("PUT"))
                .header("Access-Control-Allow-Headers", equalTo("content-type"))
                .header("Access-Control-Max-Age", equalTo("600"));

            // OPTIONS alone is not a CORS preflight and must not turn a PUT signature into a
            // general authentication bypass.
            presignedRequest(signature)
            .when()
                .options(path)
            .then()
                .statusCode(403)
                .body(containsString("SignatureDoesNotMatch"));

            // Origin without Access-Control-Request-Method is not a preflight either.
            presignedRequest(signature)
                .header("Origin", "https://app.example.com")
            .when()
                .options(path)
            .then()
                .statusCode(403)
                .body(containsString("SignatureDoesNotMatch"));

            presignedRequest(tamperedSignature)
                .header("Origin", "https://app.example.com")
                .contentType("text/plain")
                .body("tampered")
            .when()
                .put(path)
            .then()
                .statusCode(403)
                .body(containsString("SignatureDoesNotMatch"));

            presignedRequest(signature)
                .header("Origin", "https://app.example.com")
                .contentType("text/plain")
                .body("uploaded")
            .when()
                .put(path)
            .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo("https://app.example.com"));
        } finally {
            given().filter(LOCAL_SIGNER).when().delete(path);
            given().filter(LOCAL_SIGNER).when().delete("/" + bucket);
        }
    }

    @Test
    @Order(55)
    void bucketPolicyDenyHoldsForARequestSignedInAnotherPartition() {
        String bucket = "auth-partition-deny-" + Long.toUnsignedString(System.nanoTime(), 36);
        String key = "guarded.txt";

        given().filter(LOCAL_SIGNER).when().put("/" + bucket).then().statusCode(200);
        given()
            .filter(LOCAL_SIGNER)
            .body("original")
        .when()
            .put("/" + bucket + "/" + key)
        .then()
            .statusCode(200);
        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body("""
                {
                  "Version": "2012-10-17",
                  "Statement": [
                    {
                      "Effect": "Deny",
                      "Principal": "*",
                      "Action": ["s3:GetObject", "s3:PutObject"],
                      "Resource": "arn:aws:s3:::%s/*"
                    }
                  ]
                }
                """.formatted(bucket))
        .when()
            .put("/" + bucket + "?policy")
        .then()
            .statusCode(200);

        // The bucket lives in us-east-1, so its policy names it arn:aws: even when a same-account
        // caller signs for a China region, and the deny has to match as written.
        S3RequestSigner chinaSigner = LOCAL_SIGNER.inRegion("cn-north-1");
        given()
            .filter(chinaSigner)
            .body("overwritten")
        .when()
            .put("/" + bucket + "/" + key)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .filter(chinaSigner)
        .when()
            .get("/" + bucket + "/" + key)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    private static RequestSpecification presignedRequest(String signature) {
        return given()
                .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
                .queryParam("X-Amz-Credential", credential("test"))
                .queryParam("X-Amz-Date", SIGNING_TIMESTAMP)
                .queryParam("X-Amz-Expires", "3600")
                .queryParam("X-Amz-SignedHeaders", "host")
                .queryParam("X-Amz-Signature", signature);
    }

    private static HttpResponse<String> putWithoutContentType(String pathAndQuery, byte[] body,
                                                              S3RequestSigner signer) throws Exception {
        URI uri = URI.create("http://localhost:" + RestAssured.port + "/" + pathAndQuery);
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body));
        signer.headersFor("PUT", uri, body).forEach(request::header);
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String presignedSignature(String method, String path,
                                              String accessKeyId, String secretKey, String expires) {
        return presignedSignature(method, path, accessKeyId, secretKey, expires, "UNSIGNED-PAYLOAD");
    }

    private static String presignedSignature(String method, String path,
                                              String accessKeyId, String secretKey,
                                              String expires, String payloadHash) {
        return presignedSignature(method, path, accessKeyId, secretKey, expires, payloadHash,
                "localhost:" + RestAssured.port);
    }

    private static String presignedSignature(String method, String path,
                                              String accessKeyId, String secretKey,
                                              String expires, String payloadHash, String authority) {
        try {
            String credentialScope = SIGNING_DATE + "/us-east-1/s3/aws4_request";
            String encodedCredential = URLEncoder.encode(
                    accessKeyId + "/" + credentialScope, StandardCharsets.UTF_8);

            // Build query string in sorted order (excluding Signature)
            String contentSha256Param = "UNSIGNED-PAYLOAD".equals(payloadHash)
                    ? "" : "&X-Amz-Content-Sha256=" + payloadHash;
            String canonicalQueryString = "X-Amz-Algorithm=AWS4-HMAC-SHA256"
                    + contentSha256Param
                    + "&X-Amz-Credential=" + encodedCredential
                    + "&X-Amz-Date=" + SIGNING_TIMESTAMP
                    + "&X-Amz-Expires=" + expires
                    + "&X-Amz-SignedHeaders=host";

            String canonicalRequest = method + "\n"
                    + path + "\n"
                    + canonicalQueryString + "\n"
                    + "host:" + authority + "\n\n"
                    + "host\n"
                    + payloadHash;

            String stringToSign = "AWS4-HMAC-SHA256\n"
                    + SIGNING_TIMESTAMP + "\n"
                    + credentialScope + "\n"
                    + Digests.sha256Hex(canonicalRequest);

            byte[] signingKey = deriveSigningKey(secretKey, SIGNING_DATE, "us-east-1", "s3");
            return hexEncode(hmacSha256(signingKey, stringToSign));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] deriveSigningKey(String secretKey, String date, String region,
                                           String service) throws Exception {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, date);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, "aws4_request");
    }

    private static byte[] hmacSha256(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String hexEncode(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static String websiteConfiguration() {
        return websiteConfiguration(null);
    }

    private static String websiteConfiguration(String errorDocument) {
        if (errorDocument == null) {
            return """
                    <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                      <IndexDocument>
                        <Suffix>index.html</Suffix>
                      </IndexDocument>
                    </WebsiteConfiguration>
                    """;
        }
        return """
                <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <IndexDocument>
                    <Suffix>index.html</Suffix>
                  </IndexDocument>
                  <ErrorDocument>
                    <Key>%s</Key>
                  </ErrorDocument>
                </WebsiteConfiguration>
                """.formatted(errorDocument);
    }

    private static String publicGetObjectPolicy(String bucket) {
        return publicGetObjectPolicy(bucket, "*");
    }

    private static String publicGetObjectPolicy(String bucket, String key) {
        return publicObjectActionPolicy(bucket, key, "s3:GetObject");
    }

    @Test
    @Order(56)
    void conditionalDeleteByETagAlsoNeedsGetObject() {
        String bucket = "auth-conditional-delete-bucket";
        createBucketWithoutPublicAccessBlock(bucket);
        String eTag = given().filter(LOCAL_SIGNER).body("etag-guarded")
            .when().put("/" + bucket + "/etag.txt")
            .then().statusCode(200).extract().header("ETag");
        given().filter(LOCAL_SIGNER).body("batch-guarded")
            .when().put("/" + bucket + "/batch.txt")
            .then().statusCode(200);
        given().filter(LOCAL_SIGNER).body("star-guarded")
            .when().put("/" + bucket + "/star.txt")
            .then().statusCode(200);
        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body(publicObjectActionPolicy(bucket, "s3:DeleteObject"))
        .when()
            .put("/" + bucket + "?policy")
        .then()
            .statusCode(200);

        // s3:DeleteObject alone: an ETag condition is refused, the existence check is allowed.
        given()
            .header("If-Match", eTag)
        .when()
            .delete("/" + bucket + "/etag.txt")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
        given()
            .contentType("application/xml")
            .body("<Delete><Object><Key>batch.txt</Key><ETag>" + eTag + "</ETag></Object></Delete>")
        .when()
            .post("/" + bucket + "?delete")
        .then()
            .statusCode(200)
            .body(containsString("<Error><Key>batch.txt</Key>"))
            .body(containsString("<Code>AccessDenied</Code>"));
        given()
            .header("If-Match", "*")
        .when()
            .delete("/" + bucket + "/star.txt")
        .then()
            .statusCode(204);

        // With s3:GetObject granted as well, the ETag condition is evaluated.
        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body("""
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Allow",
                    "Principal": "*",
                    "Action": ["s3:DeleteObject", "s3:GetObject"],
                    "Resource": "arn:aws:s3:::%s/*"
                  }
                }
                """.formatted(bucket))
        .when()
            .put("/" + bucket + "?policy")
        .then()
            .statusCode(200);
        given()
            .header("If-Match", eTag)
        .when()
            .delete("/" + bucket + "/etag.txt")
        .then()
            .statusCode(204);
    }

    @Test
    @Order(57)
    void signedIamPrincipalMatchesPrincipalIsAwsServiceFalseInBucketPolicy() {
        String bucket = "auth-principal-is-service-bucket";
        given().filter(LOCAL_SIGNER).when().put("/" + bucket).then().statusCode(200);
        given().filter(LOCAL_SIGNER).body("private data")
            .when().put("/" + bucket + "/data.txt")
            .then().statusCode(200);

        String denyForIamPrincipals = """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Deny",
                    "Principal": "*",
                    "Action": "s3:GetObject",
                    "Resource": "arn:aws:s3:::%s/*",
                    "Condition": {"Bool": {"aws:PrincipalIsAWSService": "false"}}
                  }
                }""".formatted(bucket);
        given().filter(LOCAL_SIGNER).contentType("application/json").body(denyForIamPrincipals)
            .when().put("/" + bucket + "?policy")
            .then().statusCode(200);

        given().filter(LOCAL_SIGNER)
            .when().get("/" + bucket + "/data.txt")
            .then().statusCode(403)
            .body(containsString("AccessDenied"));

        String denyForServicePrincipals = denyForIamPrincipals.replace(
                "\"aws:PrincipalIsAWSService\": \"false\"",
                "\"aws:PrincipalIsAWSService\": \"true\"");
        given().filter(LOCAL_SIGNER).contentType("application/json").body(denyForServicePrincipals)
            .when().put("/" + bucket + "?policy")
            .then().statusCode(200);
        given().filter(LOCAL_SIGNER)
            .when().get("/" + bucket + "/data.txt")
            .then().statusCode(200)
            .body(equalTo("private data"));
    }

    @Test
    @Order(58)
    void enforcedOwnershipIgnoresExistingPublicAclsUntilReenabled() {
        String bucket = "auth-enforced-acl-bucket";
        String controls = """
                <OwnershipControls xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <Rule><ObjectOwnership>BucketOwnerEnforced</ObjectOwnership></Rule>
                </OwnershipControls>
                """;
        createBucketWithoutPublicAccessBlock(bucket);
        enableLegacyAcls(bucket);
        given().filter(LOCAL_SIGNER).header("x-amz-acl", "public-read").body("public data")
            .when().put("/" + bucket + "/data.txt")
            .then().statusCode(200);
        given().filter(LOCAL_SIGNER).header("x-amz-acl", "public-read")
            .when().put("/" + bucket + "?acl")
            .then().statusCode(200);
        given().when().get("/" + bucket + "/data.txt").then().statusCode(200);
        given().when().get("/" + bucket + "?list-type=2").then().statusCode(200);

        given().filter(LOCAL_SIGNER).body(controls)
            .when().put("/" + bucket + "?ownershipControls")
            .then().statusCode(400).body(containsString("InvalidBucketAclWithObjectOwnership"));
        given().filter(LOCAL_SIGNER).when().get("/" + bucket + "?ownershipControls")
            .then().statusCode(200).body(containsString("<ObjectOwnership>ObjectWriter</ObjectOwnership>"));
        given().filter(LOCAL_SIGNER).header("x-amz-acl", "private")
            .when().put("/" + bucket + "?acl")
            .then().statusCode(200);
        given().filter(LOCAL_SIGNER).body(controls)
            .when().put("/" + bucket + "?ownershipControls")
            .then().statusCode(200);

        given().when().get("/" + bucket + "/data.txt").then().statusCode(403);
        given().when().get("/" + bucket + "?list-type=2").then().statusCode(403);
        given().filter(LOCAL_SIGNER).when().get("/" + bucket + "?acl")
            .then().statusCode(200).body(not(containsString("AllUsers")));
        given().filter(LOCAL_SIGNER).when().get("/" + bucket + "/data.txt?acl")
            .then().statusCode(200).body(not(containsString("AllUsers")));

        given().filter(LOCAL_SIGNER).when().delete("/" + bucket + "?ownershipControls")
            .then().statusCode(204);
        given().when().get("/" + bucket + "/data.txt").then().statusCode(200);
        given().when().get("/" + bucket + "?list-type=2").then().statusCode(403);
        given().filter(LOCAL_SIGNER).header("x-amz-acl", "public-read")
            .when().put("/" + bucket + "?acl")
            .then().statusCode(200);
        given().when().get("/" + bucket + "?list-type=2").then().statusCode(200);
    }

    @Test
    @Order(59)
    void anAnonymousReadNamingTheNullVersionIsCheckedAgainstThatVersionsAcl() {
        String bucket = "auth-null-version-acl-bucket";
        createBucketWithoutPublicAccessBlock(bucket);
        enableLegacyAcls(bucket);
        given().filter(LOCAL_SIGNER).body("old").when().put("/" + bucket + "/old").then().statusCode(200);
        given().filter(LOCAL_SIGNER)
            .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
            .when().put("/" + bucket + "?versioning")
            .then().statusCode(200);
        given().filter(LOCAL_SIGNER).header("x-amz-acl", "public-read").body("new")
            .when().put("/" + bucket + "/new")
            .then().statusCode(200);

        // "old", written before versioning, is the null version, and its own ACL makes it public.
        given().filter(LOCAL_SIGNER).queryParam("versionId", "null").header("x-amz-acl", "public-read")
            .when().put("/" + bucket + "/old?acl")
            .then().statusCode(200);
        given().queryParam("versionId", "null").when().get("/" + bucket + "/old")
            .then().statusCode(200).body(equalTo("old"));

        // "new" has no null version: its public current version does not make one readable.
        given().when().get("/" + bucket + "/new").then().statusCode(200).body(equalTo("new"));
        given().queryParam("versionId", "null").when().get("/" + bucket + "/new").then().statusCode(403);
    }

    /**
     * S3 decides a write by the keys the request sends, as IAM decides a request it checks: a bucket policy denying
     * the tags a PutObjectTagging sets refuses the request setting them, an anonymous one or a signed one, and not one
     * setting others.
     */
    @Test
    @Order(60)
    void aBucketPolicyDenyOnTheTagsARequestSetsRefusesIt() {
        String bucket = "auth-request-tag-deny-bucket";
        createBucketWithoutPublicAccessBlock(bucket);
        given().filter(LOCAL_SIGNER).body("tagged").when().put("/" + bucket + "/object.txt").then().statusCode(200);
        given()
            .filter(LOCAL_SIGNER)
            .contentType("application/json")
            .body("""
                    {"Version":"2012-10-17","Statement":[
                     {"Effect":"Allow","Principal":"*","Action":"s3:PutObjectTagging","Resource":"arn:aws:s3:::%1$s/*"},
                     {"Effect":"Deny","Principal":"*","Action":"s3:PutObjectTagging","Resource":"arn:aws:s3:::%1$s/*",
                      "Condition":{"StringEquals":{"s3:RequestObjectTag/protected":"true"}}}]}""".formatted(bucket))
        .when()
            .put("/" + bucket + "?policy")
        .then()
            .statusCode(200);
        String allowed = "<Tagging><TagSet><Tag><Key>team</Key><Value>web</Value></Tag></TagSet></Tagging>";
        String denied = "<Tagging><TagSet><Tag><Key>protected</Key><Value>true</Value></Tag></TagSet></Tagging>";
        String object = "/" + bucket + "/object.txt?tagging";

        given().contentType("application/xml").body(allowed).when().put(object)
        .then()
            .statusCode(200);
        given().contentType("application/xml").body(denied).when().put(object)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
        given().filter(LOCAL_SIGNER).contentType("application/xml").body(denied).when().put(object)
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));
    }

    private static String publicObjectActionPolicy(String bucket, String action) {
        return publicObjectActionPolicy(bucket, "*", action);
    }

    private static String publicObjectActionPolicy(String bucket, String key, String action) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Allow",
                    "Principal": "*",
                    "Action": "%s",
                    "Resource": "arn:aws:s3:::%s/%s"
                  }
                }
                """.formatted(action, bucket, key);
    }

    private static String publicBucketActionPolicy(String bucket, String action) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Allow",
                    "Principal": "*",
                    "Action": "%s",
                    "Resource": "arn:aws:s3:::%s"
                  }
                }
                """.formatted(action, bucket);
    }

    private static String denyGetObjectPolicy(String bucket) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Deny",
                    "Principal": "*",
                    "Action": "s3:GetObject",
                    "Resource": "arn:aws:s3:::%s/*"
                  }
                }
                """.formatted(bucket);
    }

    private static String publicReadAcl() {
        return """
                <AccessControlPolicy xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <Owner>
                    <ID>owner</ID>
                  </Owner>
                  <AccessControlList>
                    <Grant>
                      <Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="Group">
                        <URI>http://acs.amazonaws.com/groups/global/AllUsers</URI>
                      </Grantee>
                      <Permission>READ</Permission>
                    </Grant>
                  </AccessControlList>
                </AccessControlPolicy>
                """;
    }

    private static String selectRequest() {
        return """
                <SelectObjectContentRequest>
                  <Expression>SELECT * FROM S3Object</Expression>
                  <InputSerialization>
                    <CSV>
                      <FileHeaderInfo>NONE</FileHeaderInfo>
                    </CSV>
                  </InputSerialization>
                  <OutputSerialization>
                    <CSV />
                  </OutputSerialization>
                </SelectObjectContentRequest>
                """;
    }
}

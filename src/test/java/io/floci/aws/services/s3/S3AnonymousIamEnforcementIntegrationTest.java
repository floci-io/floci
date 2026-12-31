package io.floci.aws.services.s3;

import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on and {@code floci.services.s3.enforce-auth} off, an anonymous request is decided by S3 from
 * the bucket policy, ACLs and Block Public Access, as AWS decides it, where it used to be served whatever the bucket
 * allowed. A signed request stays IAM's to decide.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3AnonymousIamEnforcementIntegrationTest {

    private static final String ROOT = auth("test", "s3");
    private static final String BODY = "private body";
    private static final String SELECT = """
            <SelectObjectContentRequest>
              <Expression>SELECT * FROM S3Object</Expression>
              <InputSerialization><CSV><FileHeaderInfo>NONE</FileHeaderInfo></CSV></InputSerialization>
              <OutputSerialization><CSV /></OutputSerialization>
            </SelectObjectContentRequest>
            """;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anAnonymousRequestToAPrivateBucketIsDenied() {
        String bucket = bucketHoldingAnObject();

        given().when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().when().get("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().body("anonymous").when().put("/" + bucket + "/anonymous.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().when().delete("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given()
            .multiPart("key", "posted.txt")
            .multiPart("file", "posted.txt", "posted".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        given().header("Authorization", ROOT).when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(200)
            .body(equalTo(BODY));
        given().header("Authorization", ROOT).when().head("/" + bucket + "/anonymous.txt").then().statusCode(404);
        given().header("Authorization", ROOT).when().head("/" + bucket + "/posted.txt").then().statusCode(404);
    }

    /**
     * Nothing can grant an anonymous ListBuckets: its action, {@code s3:ListAllMyBuckets}, acts on no resource, so
     * there is no bucket policy to grant it, and an anonymous caller has no identity policy. A browser asking the
     * same endpoint for a page still gets Floci's landing page, and a signed listing is IAM's to decide.
     */
    @Test
    void anAnonymousListBucketsIsRefused() {
        assertTrue(RequestResources.actsOnNoResource("s3:ListBuckets"));
        bucketHoldingAnObject();

        given().when().get("/")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().header("Authorization", "Bearer not-an-aws-credential").when().get("/")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().header("Accept", "text/html").when().get("/")
        .then()
            .statusCode(200)
            .contentType(containsString("text/html"));
        given().header("Authorization", ROOT).when().get("/")
        .then()
            .statusCode(200)
            .body(containsString("<ListAllMyBucketsResult"));
    }

    @Test
    void aBucketPolicyAllowingEveryoneServesAnAnonymousRead() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        putBucketPolicy(bucket, publicRead(bucket));

        given().when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(200)
            .body(equalTo(BODY));
        // A token of another scheme names no AWS credential, so the request is the anonymous one it would be without.
        given().header("Authorization", "Bearer not-an-aws-credential").when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(200)
            .body(equalTo(BODY));
        given().body("anonymous").when().put("/" + bucket + "/anonymous.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    /**
     * A bucket policy allowing everyone {@code s3:GetObject} serves an anonymous GetObject, but not an anonymous
     * SelectObjectContent, which its botocore page refuses every anonymous request: "Amazon S3 Select does not support
     * anonymous access."
     */
    @Test
    void aBucketPolicyAllowingEveryoneServesNoAnonymousSelect() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        putBucketPolicy(bucket, publicRead(bucket));

        given().when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(200)
            .body(equalTo(BODY));
        given().contentType("application/xml").body(SELECT)
        .when()
            .post("/" + bucket + "/object.txt?select&select-type=2")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    void blockPublicAccessWithholdsWhatABucketPolicyGrantsEveryone() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        putBucketPolicy(bucket, publicRead(bucket));
        given()
            .header("Authorization", ROOT)
            .contentType("application/xml")
            .body("<PublicAccessBlockConfiguration><RestrictPublicBuckets>true</RestrictPublicBuckets>"
                    + "</PublicAccessBlockConfiguration>")
        .when()
            .put("/" + bucket + "?publicAccessBlock")
        .then()
            .statusCode(200);

        given().when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    void aBucketAclGrantingEveryoneWriteTakesAnAnonymousUpload() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        given()
            .header("Authorization", ROOT)
            .contentType("application/xml")
            .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>")
        .when()
            .put("/" + bucket + "?ownershipControls")
        .then()
            .statusCode(200);
        given().header("Authorization", ROOT).header("x-amz-acl", "public-read-write")
        .when()
            .put("/" + bucket + "?acl")
        .then()
            .statusCode(200);

        given().body("anonymous").when().put("/" + bucket + "/anonymous.txt").then().statusCode(200);
        given()
            .multiPart("key", "posted.txt")
            .multiPart("file", "posted.txt", "posted".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(204);
        given().body("overwrite").when().put("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        given().header("Authorization", ROOT).when().get("/" + bucket + "/posted.txt")
        .then()
            .statusCode(200)
            .body(equalTo("posted"));
        given().header("Authorization", ROOT).when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(200)
            .body(equalTo(BODY));
    }

    /**
     * A bucket policy is evaluated for an anonymous caller as IAM evaluates any resource policy: a statement naming
     * everyone, {@code {"AWS": "*"}} as much as {@code "*"}, applies when its conditions hold for the request, so a
     * listing grant limited to one prefix serves that prefix alone, a deny whose condition the request does not meet
     * refuses nothing, {@code aws:ResourceAccount} is the bucket owner's account, {@code aws:SourceIp} the address
     * the request came from, here the test's loopback client, and {@code aws:SecureTransport} false over the test's
     * plain HTTP, so the usual deny of requests not sent over TLS refuses it. An anonymous request offers each key the
     * IAM user guide gives an anonymous request a value for, with that value, and no
     * {@code aws:PrincipalIsAWSService}: "Anonymous requests do not include this key". It offers the keys of every
     * request too, the values the guide gives a call the principal makes directly, the bucket's Region under each key
     * that takes the Region called, and
     * {@code s3:ResourceAccount}, the bucket owner's account, which the Service Reference gives a read; each key the
     * guide says the caller provides in an HTTP header it names, from that header; and
     * {@code s3:ExistingObjectTag/<key>}, the tags of the object it reads.
     */
    @Test
    void aBucketPolicysConditionsDecideAnAnonymousRequest() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":{"AWS":"*"},"Action":"s3:ListBucket","Resource":"arn:aws:s3:::%1$s",
                  "Condition":{"StringLike":{"s3:prefix":"public/*"}}},
                 {"Effect":"Allow","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"StringEquals":{"aws:ResourceAccount":"000000000000"}}},
                 {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"IpAddress":{"aws:SourceIp":"203.0.113.0/24"}}},
                 {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"Bool":{"aws:PrincipalIsAWSService":"false"}}}]}""".formatted(bucket));

        given().queryParam("list-type", "2").queryParam("prefix", "public/").when().get("/" + bucket)
        .then()
            .statusCode(200);
        given().queryParam("list-type", "2").when().get("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(200)
            .body(equalTo(BODY));

        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*"},
                 {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"IpAddress":{"aws:SourceIp":["127.0.0.0/8","::1/128"]}}}]}""".formatted(bucket));
        given().when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*"},
                 {"Effect":"Deny","Principal":"*","Action":"s3:*","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"Bool":{"aws:SecureTransport":"false"}}}]}""".formatted(bucket));
        given().when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        IamGlobalConditionKeys.anonymousValues().forEach((key, value) ->
                assertAnonymousReadDenied(bucket, key, value, Map.of()));
        IamGlobalConditionKeys.headers().forEach((key, header) ->
                assertAnonymousReadDenied(bucket, key, "sent-" + header, Map.of(header, "sent-" + header)));
        IamGlobalConditionKeys.directCallValues().forEach((key, value) ->
                assertAnonymousReadDenied(bucket, key, value, Map.of()));
        IamGlobalConditionKeys.regionCalledKeys().forEach(key ->
                assertAnonymousReadDenied(bucket, key, "us-east-1", Map.of()));
        assertAnonymousReadDenied(bucket, "s3:ResourceAccount", "000000000000", Map.of());
        given().header("Authorization", ROOT).contentType("application/xml")
            .body("<Tagging><TagSet><Tag><Key>classification</Key><Value>private</Value></Tag></TagSet></Tagging>")
        .when().put("/" + bucket + "/object.txt?tagging")
        .then()
            .statusCode(200);
        assertAnonymousReadDenied(bucket, "s3:ExistingObjectTag/classification", "private", Map.of());

        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                 "Resource":"arn:aws:s3:::%s/*",
                 "Condition":{"StringLike":{"aws:Referer":"https://www.example.com/*"}}}]}""".formatted(bucket));
        given().when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().header("Referer", "https://www.example.com/page.html").when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(200)
            .body(equalTo(BODY));
    }

    /**
     * An anonymous listing carries the keys its query string names, as the generated request condition key table
     * gives them for its operation: a deny of listings asking for more than ten keys refuses one asking for a
     * hundred, of the objects or of their versions, and not one asking for five. A bearer token is no SigV4
     * credential, so a listing carrying one is anonymous to S3 and carries the same keys.
     */
    /**
     * A request S3 reads as anonymous, sending a token of another scheme in its Authorization header, was signed in no
     * way the signing keys hold, so a grant to header- or query-string-signed requests serves it nothing.
     */
    @Test
    void anAnonymousRequestCarriesNoWayOfSigning() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
                  "Condition":{"StringEquals":{"s3:authType":["REST-HEADER","REST-QUERY-STRING"]}}}]}"""
                .formatted(bucket));

        given().header("Authorization", "Bearer not-an-aws-credential").when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    void anAnonymousListingCarriesTheKeysItsQueryStringNames() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":"*","Action":["s3:ListBucket","s3:ListBucketVersions"],
                  "Resource":"arn:aws:s3:::%1$s"},
                 {"Effect":"Deny","Principal":"*","Action":["s3:ListBucket","s3:ListBucketVersions"],
                  "Resource":"arn:aws:s3:::%1$s","Condition":{"NumericGreaterThan":{"s3:max-keys":"10"}}}]}"""
                .formatted(bucket));

        given().queryParam("list-type", "2").queryParam("max-keys", "5").when().get("/" + bucket)
        .then()
            .statusCode(200);
        given().queryParam("list-type", "2").queryParam("max-keys", "100").when().get("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().queryParam("max-keys", "100").when().get("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().queryParam("versions", "").queryParam("max-keys", "100").when().get("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().header("Authorization", "Bearer anything").queryParam("list-type", "2").queryParam("max-keys", "5")
        .when().get("/" + bucket)
        .then()
            .statusCode(200);
        given().header("Authorization", "Bearer anything").queryParam("list-type", "2").queryParam("max-keys", "100")
        .when().get("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    /**
     * An anonymous write carries the keys its own members set, as the filter reads them for a signed one: the tags a
     * PutObjectTagging body sets. A deny limited by one refuses the request setting it, and not one setting another. A
     * PutBucketTagging body sets no key, the Service Reference giving {@code s3:PutBucketTagging} no tag key, so a
     * deny limited by {@code aws:RequestTag} refuses neither.
     */
    @Test
    void anAnonymousWriteCarriesTheKeysItsMembersSet() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":"*","Action":"s3:PutBucketTagging","Resource":"arn:aws:s3:::%1$s"},
                 {"Effect":"Allow","Principal":"*","Action":"s3:PutObjectTagging","Resource":"arn:aws:s3:::%1$s/*"},
                 {"Effect":"Deny","Principal":"*","Action":"s3:PutBucketTagging","Resource":"arn:aws:s3:::%1$s",
                  "Condition":{"StringEquals":{"aws:RequestTag/protected":"true"}}},
                 {"Effect":"Deny","Principal":"*","Action":"s3:PutObjectTagging","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"StringEquals":{"s3:RequestObjectTag/protected":"true"}}}]}""".formatted(bucket));

        given().contentType("application/xml").body(tagging("team", "web")).when().put("/" + bucket + "?tagging")
        .then()
            .statusCode(204);
        given().contentType("application/xml").body(tagging("protected", "true")).when().put("/" + bucket + "?tagging")
        .then()
            .statusCode(204);
        given().contentType("application/xml").body(tagging("team", "web"))
        .when().put("/" + bucket + "/object.txt?tagging")
        .then()
            .statusCode(200);
        given().contentType("application/xml").body(tagging("protected", "true"))
        .when().put("/" + bucket + "/object.txt?tagging")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    /**
     * An anonymous write carries the keys the generated table reads from the headers botocore sends under the keys'
     * own names: the canned ACL a PutObjectAcl sets as {@code s3:x-amz-acl}, and the source a CopyObject names as
     * {@code s3:x-amz-copy-source}. A deny limited by one refuses the request sending it, and not one sending another.
     */
    @Test
    void anAnonymousWriteCarriesTheKeysItsHeadersName() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        given().header("Authorization", ROOT).body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter"
                + "</ObjectOwnership></Rule></OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        given().header("Authorization", ROOT).contentType("text/plain").body(BODY)
                .when().put("/" + bucket + "/secret/object.txt").then().statusCode(200);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":"*","Action":["s3:GetObject","s3:PutObject","s3:PutObjectAcl"],
                  "Resource":"arn:aws:s3:::%1$s/*"},
                 {"Effect":"Deny","Principal":"*","Action":"s3:PutObjectAcl","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"StringEquals":{"s3:x-amz-acl":"public-read-write"}}},
                 {"Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"StringLike":{"s3:x-amz-copy-source":"%1$s/secret/*"}}}]}""".formatted(bucket));

        given().header("x-amz-acl", "public-read").when().put("/" + bucket + "/object.txt?acl")
        .then()
            .statusCode(200);
        given().header("x-amz-acl", "public-read-write").when().put("/" + bucket + "/object.txt?acl")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
        given().header("x-amz-copy-source", bucket + "/object.txt").when().put("/" + bucket + "/copied.txt")
        .then()
            .statusCode(200);
        given().header("x-amz-copy-source", bucket + "/secret/object.txt").when().put("/" + bucket + "/leaked.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    private static String tagging(String key, String value) {
        return "<Tagging><TagSet><Tag><Key>%s</Key><Value>%s</Value></Tag></TagSet></Tagging>".formatted(key, value);
    }

    /** {@code RestrictPublicBuckets} withholds an anonymous bucket write a public policy grants, as it does a read. */
    @Test
    void blockPublicAccessWithholdsABucketWriteAPolicyGrantsEveryone() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", ROOT).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:PutBucketTagging",
                 "Resource":"arn:aws:s3:::%s"}]}""".formatted(bucket));
        String tagging = "<Tagging><TagSet><Tag><Key>team</Key><Value>web</Value></Tag></TagSet></Tagging>";

        given().contentType("application/xml").body(tagging).when().put("/" + bucket + "?tagging")
        .then()
            .statusCode(204);
        given()
            .header("Authorization", ROOT)
            .contentType("application/xml")
            .body("<PublicAccessBlockConfiguration><RestrictPublicBuckets>true</RestrictPublicBuckets>"
                    + "</PublicAccessBlockConfiguration>")
        .when()
            .put("/" + bucket + "?publicAccessBlock")
        .then()
            .statusCode(200);
        given().contentType("application/xml").body(tagging).when().put("/" + bucket + "?tagging")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    /**
     * DeleteObjects and a browser POST form are routes {@code IamEnforcementFilter} maps no action for, so it leaves
     * their keys to S3. A key IAM does not hold is refused, as AWS refuses it, rather than read as a signed request IAM
     * decided, which would skip the checks S3 makes of an anonymous one. A form credential S3 cannot read is refused
     * too.
     */
    @Test
    void aKeyIamDoesNotHoldIsRefusedOnTheRoutesTheFilterLeavesToS3() {
        String bucket = bucketHoldingAnObject();
        String madeUp = "AKIA" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase();

        given().header("Authorization", auth(madeUp, "s3")).contentType("application/xml")
            .body("<Delete><Object><Key>object.txt</Key></Object></Delete>")
        .when()
            .post("/" + bucket + "?delete")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("InvalidAccessKeyId"));
        given()
            .multiPart("key", "posted.txt")
            .multiPart("x-amz-credential", madeUp + "/20260629/us-east-1/s3/aws4_request")
            .multiPart("file", "posted.txt", "posted".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("InvalidAccessKeyId"));
        given()
            .multiPart("key", "posted.txt")
            .multiPart("x-amz-credential", "not-a-credential")
            .multiPart("file", "posted.txt", "posted".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));

        given().header("Authorization", ROOT).when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(200)
            .body(equalTo(BODY));
        given().header("Authorization", ROOT).when().head("/" + bucket + "/posted.txt").then().statusCode(404);
    }

    /**
     * A public read of the bucket's object, with a deny of it where {@code key} equals {@code value}, refuses an
     * anonymous read sending {@code headers}.
     */
    private void assertAnonymousReadDenied(String bucket, String key, String value, Map<String, String> headers) {
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*"},
                 {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%1$s/*",
                  "Condition":{"StringEquals":{"%2$s":"%3$s"}}}]}""".formatted(bucket, key, value));
        given().headers(headers).when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    private String bucketHoldingAnObject() {
        int port = endpoint.getPort();
        String bucket = "anonymous-iam-" + UUID.randomUUID().toString().substring(0, 8);
        given().header("Authorization", ROOT).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(port, ROOT, bucket));
        given().header("Authorization", ROOT).contentType("text/plain").body(BODY)
        .when()
            .put("/" + bucket + "/object.txt")
        .then()
            .statusCode(200);
        return bucket;
    }

    private static void putBucketPolicy(String bucket, String policy) {
        given().header("Authorization", ROOT).contentType("application/json").body(policy)
        .when()
            .put("/" + bucket + "?policy")
        .then()
            .statusCode(200);
    }

    private static String publicRead(String bucket) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                 "Resource":"arn:aws:s3:::%s/*"}]}""".formatted(bucket);
    }
}

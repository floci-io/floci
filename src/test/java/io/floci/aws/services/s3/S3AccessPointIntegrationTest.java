package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.XmlParser;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class S3AccessPointIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void fullAccessPointManagementAndDataPlaneRoutingLifecycle() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ap-bucket-" + suffix;
        String apName = "ap-" + suffix;

        try {
            // 1. Create backing bucket
            given()
            .when()
                    .put("/" + bucket)
            .then()
                    .statusCode(200);

            // 1b. Wrong XML root on CreateAccessPoint is rejected with 400 MalformedXML
            given()
                    .header("x-amz-account-id", ACCOUNT)
                    .contentType("application/xml")
                    .body("<WrongRequest><Bucket>" + bucket + "</Bucket></WrongRequest>")
            .when()
                    .put("/v20180820/accesspoint/" + apName)
            .then()
                    .statusCode(400)
                    .body(containsString("<Code>MalformedXML</Code>"));

            // 2. CreateAccessPoint with VpcConfiguration and custom PublicAccessBlockConfiguration
            String createBody = """
                    <CreateAccessPointRequest xmlns="http://awss3control.amazonaws.com/doc/2018-08-20/">
                      <Bucket>%s</Bucket>
                      <VpcConfiguration>
                        <VpcId>vpc-abc12345</VpcId>
                      </VpcConfiguration>
                      <PublicAccessBlockConfiguration>
                        <BlockPublicAcls>true</BlockPublicAcls>
                        <IgnorePublicAcls>true</IgnorePublicAcls>
                        <BlockPublicPolicy>false</BlockPublicPolicy>
                        <RestrictPublicBuckets>false</RestrictPublicBuckets>
                      </PublicAccessBlockConfiguration>
                    </CreateAccessPointRequest>
                    """.formatted(bucket);

            String createResponse = given()
                    .header("x-amz-account-id", ACCOUNT)
                    .contentType("application/xml")
                    .body(createBody)
            .when()
                    .put("/v20180820/accesspoint/" + apName)
            .then()
                    .statusCode(200)
                    .body(containsString("<CreateAccessPointResult"))
                    .body(containsString("<AccessPointArn>arn:aws:s3:us-east-1:" + ACCOUNT + ":accesspoint/" + apName + "</AccessPointArn>"))
                    .body(containsString("-s3alias</Alias>"))
                    .extract().asString();

            String alias = XmlParser.extractFirst(createResponse, "Alias", null);
            String apArn = "arn:aws:s3:us-east-1:" + ACCOUNT + ":accesspoint/" + apName;

            // 2b. VpcConfiguration without a non-blank VpcId is rejected
            given()
                    .header("x-amz-account-id", ACCOUNT)
                    .contentType("application/xml")
                    .body("<CreateAccessPointRequest><Bucket>" + bucket
                            + "</Bucket><VpcConfiguration/></CreateAccessPointRequest>")
            .when()
                    .put("/v20180820/accesspoint/bad-vpc-" + suffix)
            .then()
                    .statusCode(400)
                    .body(containsString("<Code>InvalidRequest</Code>"));

            given()
                    .header("x-amz-account-id", ACCOUNT)
                    .contentType("application/xml")
                    .body("<CreateAccessPointRequest><Bucket>" + bucket
                            + "</Bucket><VpcConfiguration><VpcId>   </VpcId></VpcConfiguration>"
                            + "</CreateAccessPointRequest>")
            .when()
                    .put("/v20180820/accesspoint/bad-vpc-" + suffix)
            .then()
                    .statusCode(400)
                    .body(containsString("<Code>InvalidRequest</Code>"));

            // 3. GetAccessPoint
            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .get("/v20180820/accesspoint/" + apName)
            .then()
                    .statusCode(200)
                    .body(containsString("<Name>" + apName + "</Name>"))
                    .body(containsString("<Bucket>" + bucket + "</Bucket>"))
                    .body(containsString("<NetworkOrigin>VPC</NetworkOrigin>"))
                    .body(containsString("<VpcId>vpc-abc12345</VpcId>"))
                    .body(containsString("<BlockPublicPolicy>false</BlockPublicPolicy>"))
                    .body(containsString("<Alias>" + alias + "</Alias>"))
                    .body(containsString("<Endpoints>"))
                    .body(containsString("<key>ipv4</key><value>s3-accesspoint.us-east-1.amazonaws.com</value>"));

            // 3b. Missing access point returns NoSuchAccessPoint with AccessPointName
            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .get("/v20180820/accesspoint/missing-ap-" + suffix)
            .then()
                    .statusCode(404)
                    .body(containsString("<Code>NoSuchAccessPoint</Code>"))
                    .body(containsString("<Message>The specified accesspoint does not exist</Message>"))
                    .body(containsString("<AccessPointName>missing-ap-" + suffix + "</AccessPointName>"));

            // 4. ListAccessPoints filtered by bucket
            given()
                    .header("x-amz-account-id", ACCOUNT)
                    .queryParam("bucket", bucket)
            .when()
                    .get("/v20180820/accesspoint")
            .then()
                    .statusCode(200)
                    .body(containsString("<Name>" + apName + "</Name>"))
                    .body(containsString("<AccessPointArn>" + apArn + "</AccessPointArn>"));

            // 5. PutAccessPointPolicy (rejects wrong XML root, accepts valid envelope), Get, Status, Delete
            String policyJson = """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject","Resource":"%s/object/*"}]}"""
                    .formatted(apArn);
            given()
                    .header("x-amz-account-id", ACCOUNT)
                    .contentType("application/xml")
                    .body("<WrongRequest><Policy>" + policyJson + "</Policy></WrongRequest>")
            .when()
                    .put("/v20180820/accesspoint/" + apName + "/policy")
            .then()
                    .statusCode(400)
                    .body(containsString("<Code>MalformedXML</Code>"));

            String putPolicyXml = """
                    <PutAccessPointPolicyRequest xmlns="http://awss3control.amazonaws.com/doc/2018-08-20/">
                      <Policy>%s</Policy>
                    </PutAccessPointPolicyRequest>
                    """.formatted(policyJson);

            given()
                    .header("x-amz-account-id", ACCOUNT)
                    .contentType("application/xml")
                    .body(putPolicyXml)
            .when()
                    .put("/v20180820/accesspoint/" + apName + "/policy")
            .then()
                    .statusCode(200);

            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .get("/v20180820/accesspoint/" + apName + "/policy")
            .then()
                    .statusCode(200)
                    .body(containsString("<GetAccessPointPolicyResult"))
                    .body(containsString("s3:GetObject"));

            // Wildcard principal policy is classified as public under the bucket policy rules
            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .get("/v20180820/accesspoint/" + apName + "/policyStatus")
            .then()
                    .statusCode(200)
                    .body(containsString("<IsPublic>true</IsPublic>"));

            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .delete("/v20180820/accesspoint/" + apName + "/policy")
            .then()
                    .statusCode(200);

            // Second delete without a policy still succeeds
            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .delete("/v20180820/accesspoint/" + apName + "/policy")
            .then()
                    .statusCode(200);

            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .get("/v20180820/accesspoint/" + apName + "/policy")
            .then()
                    .statusCode(404)
                    .body(containsString("<Code>NoSuchAccessPointPolicy</Code>"))
                    .body(containsString("<Message>The specified accesspoint policy does not exist</Message>"))
                    .body(containsString("<AccessPointName>" + apName + "</AccessPointName>"));

            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .get("/v20180820/accesspoint/" + apName + "/policyStatus")
            .then()
                    .statusCode(404)
                    .body(containsString("<Code>NoSuchAccessPointPolicy</Code>"))
                    .body(containsString("<Message>The specified accesspoint policy does not exist</Message>"))
                    .body(containsString("<AccessPointName>" + apName + "</AccessPointName>"));

            // 6. Data-plane routing via standard AP virtual host
            given()
                    .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
                    .body("hello-via-vhost")
            .when()
                    .put("/folder/vhost.txt")
            .then()
                    .statusCode(200);

            given()
                    .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
            .when()
                    .get("/folder/vhost.txt")
            .then()
                    .statusCode(200)
                    .body(equalTo("hello-via-vhost"));

            // 6b. Access point BlockPublicAcls blocks public ACL writes even when bucket PAB is disabled
            given()
                    .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>")
            .when()
                    .put("/" + bucket + "?ownershipControls")
            .then()
                    .statusCode(200);

            given()
            .when()
                    .delete("/" + bucket + "?publicAccessBlock")
            .then()
                    .statusCode(204);

            given()
                    .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
                    .header("x-amz-acl", "public-read")
                    .body("blocked-public")
            .when()
                    .put("/folder/public.txt")
            .then()
                    .statusCode(403)
                    .body(containsString("<Code>AccessDenied</Code>"));

            given()
                    .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
                    .header("x-amz-acl", "public-read")
            .when()
                    .put("/folder/vhost.txt?acl")
            .then()
                    .statusCode(403)
                    .body(containsString("<Code>AccessDenied</Code>"));

            // 6c. Bucket management operations through an access point are rejected
            given()
                    .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
            .when()
                    .delete("/")
            .then()
                    .statusCode(405)
                    .body(containsString("<Code>MethodNotAllowed</Code>"))
                    .body(containsString(
                            "<Message>The specified method is not allowed against this resource.</Message>"));

            given()
                    .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
                    .contentType("application/json")
                    .body("{\"Version\":\"2012-10-17\",\"Statement\":[]}")
            .when()
                    .put("/?policy")
            .then()
                    .statusCode(400)
                    .body(containsString("<Code>InvalidRequest</Code>"));

            // Bucket-level CORS preflight OPTIONS / through an access point is allowed (not 400 InvalidRequest)
            given()
                    .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
                    .header("Origin", "https://example.com")
                    .header("Access-Control-Request-Method", "GET")
            .when()
                    .options("/")
            .then()
                    .statusCode(403)
                    .body(not(containsString("<Code>InvalidRequest</Code>")));

            // 7. Data-plane routing via alias virtual host
            given()
                    .header("Host", alias + ".s3.us-east-1.localhost")
            .when()
                    .get("/folder/vhost.txt")
            .then()
                    .statusCode(200)
                    .body(equalTo("hello-via-vhost"));

            // 8. Data-plane routing via path-style ARN (unencoded and percent-encoded) and path-style alias
            given()
                    .body("hello-via-arn")
            .when()
                    .put("/" + apArn + "/arn.txt")
            .then()
                    .statusCode(200);

            // 8b. Path-style alias key containing /<bucket>/ and path-style ARN key starting with object/ preserve the full key
            given()
                    .body("nested-bucket-name-key")
            .when()
                    .put("/" + alias + "/docs/" + bucket + "/report.csv")
            .then()
                    .statusCode(200);

            given()
            .when()
                    .get("/" + bucket + "/docs/" + bucket + "/report.csv")
            .then()
                    .statusCode(200)
                    .body(equalTo("nested-bucket-name-key"));

            given()
                    .body("literal-object-prefix")
            .when()
                    .put("/" + apArn + "/object/report.txt")
            .then()
                    .statusCode(200);

            given()
            .when()
                    .get("/" + bucket + "/object/report.txt")
            .then()
                    .statusCode(200)
                    .body(equalTo("literal-object-prefix"));

            // 8c. CopyObject with x-amz-copy-source using access point ARN and alias
            given()
                    .header("x-amz-copy-source", "/" + apArn + "/object/arn.txt")
            .when()
                    .put("/" + bucket + "/copied-from-arn.txt")
            .then()
                    .statusCode(200);

            given()
            .when()
                    .get("/" + bucket + "/copied-from-arn.txt")
            .then()
                    .statusCode(200)
                    .body(equalTo("hello-via-arn"));

            given()
                    .header("x-amz-copy-source", "/" + alias + "/arn.txt")
            .when()
                    .put("/" + bucket + "/copied-from-alias.txt")
            .then()
                    .statusCode(200);

            given()
            .when()
                    .get("/" + bucket + "/copied-from-alias.txt")
            .then()
                    .statusCode(200)
                    .body(equalTo("hello-via-arn"));

            // Clean up extra objects created in 8b/8c so bucket deletion succeeds
            given().when().delete("/" + bucket + "/docs/" + bucket + "/report.csv").then().statusCode(204);
            given().when().delete("/" + bucket + "/object/report.txt").then().statusCode(204);
            given().when().delete("/" + bucket + "/copied-from-arn.txt").then().statusCode(204);
            given().when().delete("/" + bucket + "/copied-from-alias.txt").then().statusCode(204);

            // 8d. XML comment mentioning PublicAccessBlockConfiguration does not disable all-true defaults
            String commentAp = "cmt-" + suffix;
            given()
                    .header("x-amz-account-id", ACCOUNT)
                    .contentType("application/xml")
                    .body("<CreateAccessPointRequest>"
                            + "<!-- PublicAccessBlockConfiguration -->"
                            + "<Bucket>" + bucket + "</Bucket>"
                            + "</CreateAccessPointRequest>")
            .when()
                    .put("/v20180820/accesspoint/" + commentAp)
            .then()
                    .statusCode(200);

            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .get("/v20180820/accesspoint/" + commentAp)
            .then()
                    .statusCode(200)
                    .body(containsString("<BlockPublicAcls>true</BlockPublicAcls>"))
                    .body(containsString("<BlockPublicPolicy>true</BlockPublicPolicy>"));

            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .delete("/v20180820/accesspoint/" + commentAp)
            .then()
                    .statusCode(200);

            // 8e. Unsupported ?abac bucket subresource is rejected; slash-only object key "/" works on vhost AP
            String apVhost = apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost";
            given()
                    .header("Host", apVhost)
            .when()
                    .get("/?abac")
            .then()
                    .statusCode(400)
                    .body(containsString("<Code>InvalidRequest</Code>"));

            RawResponse putSlash = sendRaw("PUT", "///", apVhost, "slash-only-value");
            assertEquals(200, putSlash.status(), "PUT /// failed: " + putSlash.raw());

            RawResponse getSlash = sendRaw("GET", "///", apVhost, "");
            assertEquals(200, getSlash.status(), "GET /// failed: " + getSlash.raw());
            assertEquals("slash-only-value", getSlash.body());

            RawResponse deleteSlash = sendRaw("DELETE", "///", apVhost, "");
            assertEquals(204, deleteSlash.status(), "DELETE /// failed: " + deleteSlash.raw());

            // 8f. Path-style alias slash-only key "/" routes as an object, not a bucket operation
            RawResponse putPathSlash = sendRaw("PUT", "/" + alias + "//", "localhost", "path-slash-value");
            assertEquals(200, putPathSlash.status(), "PUT /alias// failed: " + putPathSlash.raw());

            RawResponse getPathSlash = sendRaw("GET", "/" + alias + "//", "localhost", "");
            assertEquals(200, getPathSlash.status(), "GET /alias// failed: " + getPathSlash.raw());
            assertEquals("path-slash-value", getPathSlash.body());

            RawResponse deletePathSlash = sendRaw("DELETE", "/" + alias + "//", "localhost", "");
            assertEquals(204, deletePathSlash.status(), "DELETE /alias// failed: " + deletePathSlash.raw());

            // 8g. CopyObject with encoded AP ARN and ":accesspoint/" inside the source object key
            String trickyKey = "docs/:accesspoint/x/report.txt";
            given().body("tricky-copy-body").when().put("/" + bucket + "/" + trickyKey).then().statusCode(200);
            String encodedArnForCopy = "arn%3Aaws%3As3%3Aus-east-1%3A" + ACCOUNT + "%3Aaccesspoint%2F" + apName;
            given()
                    .header("x-amz-copy-source", "/" + encodedArnForCopy + "/object/" + trickyKey)
            .when()
                    .put("/" + bucket + "/copied-tricky.txt")
            .then()
                    .statusCode(200);
            given().when().get("/" + bucket + "/copied-tricky.txt")
                    .then().statusCode(200).body(equalTo("tricky-copy-body"));
            given().when().delete("/" + bucket + "/" + trickyKey).then().statusCode(204);
            given().when().delete("/" + bucket + "/copied-tricky.txt").then().statusCode(204);

            String encodedArn = "arn%3Aaws%3As3%3Aus-east-1%3A" + ACCOUNT + "%3Aaccesspoint%2F" + apName;
            given()
                    .urlEncodingEnabled(false)
            .when()
                    .get("/" + encodedArn + "/arn.txt")
            .then()
                    .statusCode(200)
                    .body(equalTo("hello-via-arn"));

            given()
            .when()
                    .get("/" + alias + "/arn.txt")
            .then()
                    .statusCode(200)
                    .body(equalTo("hello-via-arn"));

            // 9. Unknown access point or unknown -s3alias returns 404 NoSuchAccessPoint instead of falling through
            given()
                    .header("Host", "missing-ap-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
            .when()
                    .get("/anything.txt")
            .then()
                    .statusCode(404)
                    .body(containsString("<Code>NoSuchAccessPoint</Code>"));

            given()
                    .header("Host", "unknown-1234567890123-s3alias.s3.us-east-1.localhost")
            .when()
                    .get("/anything.txt")
            .then()
                    .statusCode(404)
                    .body(containsString("<Code>NoSuchAccessPoint</Code>"));

            given()
            .when()
                    .get("/unknown-1234567890123-s3alias/anything.txt")
            .then()
                    .statusCode(404)
                    .body(containsString("<Code>NoSuchAccessPoint</Code>"));

            // 10. Deleting bucket through an access point alias or ARN fails with 405 MethodNotAllowed
            given()
            .when()
                    .delete("/" + alias)
            .then()
                    .statusCode(405)
                    .body(containsString("<Code>MethodNotAllowed</Code>"))
                    .body(containsString(
                            "<Message>The specified method is not allowed against this resource.</Message>"));

            String encodedArnForDelete = "arn%3Aaws%3As3%3Aus-east-1%3A" + ACCOUNT + "%3Aaccesspoint%2F" + apName;
            given()
                    .urlEncodingEnabled(false)
            .when()
                    .delete("/" + encodedArnForDelete)
            .then()
                    .statusCode(405)
                    .body(containsString("<Code>MethodNotAllowed</Code>"))
                    .body(containsString(
                            "<Message>The specified method is not allowed against this resource.</Message>"));

            // 10b. Deleting bucket while access point is attached fails with 400 BucketHasAccessPointsAttached
            given().when().delete("/" + bucket + "/folder/vhost.txt").then().statusCode(204);
            given().when().delete("/" + bucket + "/arn.txt").then().statusCode(204);
            given()
            .when()
                    .delete("/" + bucket)
            .then()
                    .statusCode(400)
                    .body(containsString("<Code>BucketHasAccessPointsAttached</Code>"))
                    .body(containsString(
                            "<Message>Bucket has access points attached and cannot be deleted.</Message>"));

            // 11. DeleteAccessPoint then DeleteBucket succeeds
            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .delete("/v20180820/accesspoint/" + apName)
            .then()
                    .statusCode(200);

            given()
                    .header("x-amz-account-id", ACCOUNT)
                    .queryParam("bucket", bucket)
            .when()
                    .get("/v20180820/accesspoint")
            .then()
                    .statusCode(200)
                    .body(not(containsString("<Name>" + apName + "</Name>")));

            given()
            .when()
                    .delete("/" + bucket)
            .then()
                    .statusCode(204);
        } finally {
            given().when().delete("/" + bucket + "/folder/vhost.txt");
            given().when().delete("/" + bucket + "/folder/public.txt");
            given().when().delete("/" + bucket + "/arn.txt");
            given().header("x-amz-account-id", ACCOUNT).when().delete("/v20180820/accesspoint/" + apName);
            given().when().delete("/" + bucket);
        }
    }

    @Test
    void crossAccountAccessPointRouteUsesBucketAccountId() {
        String accountA = "111111111111";
        String accountB = "222222222222";
        String authA = "AWS4-HMAC-SHA256 Credential=" + accountA
                + "/20260101/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=00";
        String authB = "AWS4-HMAC-SHA256 Credential=" + accountB
                + "/20260101/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=00";
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "shared-ap-" + suffix;
        String apName = "xacct-" + suffix;
        String apHost = apName + "-" + accountA + ".s3-accesspoint.us-east-1.localhost";
        String apArn = "arn:aws:s3:us-east-1:" + accountA + ":accesspoint/" + apName;

        try {
            // Both accounts create a bucket with the exact same name under per-account bucket namespace
            given().header("Authorization", authA).when().put("/" + bucket).then().statusCode(200);
            given().header("Authorization", authB).when().put("/" + bucket).then().statusCode(200);

            given().header("Authorization", authA).body("from-account-a")
                    .when().put("/" + bucket + "/note.txt").then().statusCode(200);
            given().header("Authorization", authB).body("from-account-b")
                    .when().put("/" + bucket + "/note.txt").then().statusCode(200);

            // Account A creates an access point backed by Account A's bucket
            String createResponse = given()
                    .header("Authorization", authA)
                    .header("x-amz-account-id", accountA)
                    .contentType("application/xml")
                    .body("<CreateAccessPointRequest><Bucket>" + bucket + "</Bucket></CreateAccessPointRequest>")
            .when()
                    .put("/v20180820/accesspoint/" + apName)
            .then()
                    .statusCode(200)
                    .extract().asString();
            String alias = XmlParser.extractFirst(createResponse, "Alias", null);

            // Account B reads via Account A's access point (vhost, alias, path-style ARN) -> reaches Account A's bucket
            given().header("Authorization", authB).header("Host", apHost)
                    .when().get("/note.txt")
                    .then().statusCode(200).body(equalTo("from-account-a"));

            given().header("Authorization", authB).header("Host", alias + ".s3.us-east-1.localhost")
                    .when().get("/note.txt")
                    .then().statusCode(200).body(equalTo("from-account-a"));

            given().header("Authorization", authB)
                    .when().get("/" + apArn + "/note.txt")
                    .then().statusCode(200).body(equalTo("from-account-a"));

            // Account B reads bucket ACL via Account A's access point -> names Account A as owner
            given().header("Authorization", authB).header("Host", apHost)
                    .when().get("/?acl")
                    .then().statusCode(200)
                    .body(containsString("<ID>" + AwsCanonicalUserId.forAccount(accountA) + "</ID>"))
                    .body(not(containsString("<ID>" + AwsCanonicalUserId.forAccount(accountB) + "</ID>")));

            // Account B writes via Account A's access point -> lands in Account A's bucket, not Account B's
            given().header("Authorization", authB).header("Host", apHost).body("written-by-b")
                    .when().put("/from-b.txt")
                    .then().statusCode(200);

            given().header("Authorization", authA)
                    .when().get("/" + bucket + "/from-b.txt")
                    .then().statusCode(200).body(equalTo("written-by-b"));

            given().header("Authorization", authB)
                    .when().get("/" + bucket + "/from-b.txt")
                    .then().statusCode(404);

            // Account B lists via Account A's access point -> lists Account A's objects
            given().header("Authorization", authB).header("Host", apHost).queryParam("list-type", "2")
                    .when().get("/")
                    .then().statusCode(200)
                    .body(containsString("<Key>note.txt</Key>"))
                    .body(containsString("<Key>from-b.txt</Key>"));

            // Account B copies from Account A's access point into Account B's same-named bucket
            given().header("Authorization", authB)
                    .header("x-amz-copy-source", "/" + apArn + "/object/note.txt")
                    .when().put("/" + bucket + "/copied-from-a.txt")
                    .then().statusCode(200);

            given().header("Authorization", authB)
                    .when().get("/" + bucket + "/copied-from-a.txt")
                    .then().statusCode(200).body(equalTo("from-account-a"));

            // Account B deletes via Account A's access point -> deletes from Account A's bucket
            given().header("Authorization", authB).header("Host", apHost)
                    .when().delete("/from-b.txt")
                    .then().statusCode(204);

            given().header("Authorization", authA)
                    .when().get("/" + bucket + "/from-b.txt")
                    .then().statusCode(404);

            // Account B's own same-named bucket object is untouched
            given().header("Authorization", authB)
                    .when().get("/" + bucket + "/note.txt")
                    .then().statusCode(200).body(equalTo("from-account-b"));
        } finally {
            given().header("Authorization", authA).when().delete("/" + bucket + "/note.txt");
            given().header("Authorization", authA).when().delete("/" + bucket + "/from-b.txt");
            given().header("Authorization", authA).header("x-amz-account-id", accountA)
                    .when().delete("/v20180820/accesspoint/" + apName);
            given().header("Authorization", authA).when().delete("/" + bucket);
            given().header("Authorization", authB).when().delete("/" + bucket + "/note.txt");
            given().header("Authorization", authB).when().delete("/" + bucket + "/copied-from-a.txt");
            given().header("Authorization", authB).when().delete("/" + bucket);
        }
    }

    private static RawResponse sendRaw(String method, String target, String host, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = method + " " + target + " HTTP/1.1\r\n"
                + "Host: " + host + ":" + RestAssured.port + "\r\n"
                + "Connection: close\r\n"
                + "Content-Length: " + bytes.length + "\r\n\r\n";
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            OutputStream out = socket.getOutputStream();
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            out.write(bytes);
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            in.transferTo(buffer);
            String raw = buffer.toString(StandardCharsets.UTF_8);
            int status = Integer.parseInt(raw.substring(9, 12));
            int bodyStart = raw.indexOf("\r\n\r\n");
            return new RawResponse(status, bodyStart >= 0 ? raw.substring(bodyStart + 4) : "", raw);
        }
    }

    private record RawResponse(int status, String body, String raw) {
    }
}

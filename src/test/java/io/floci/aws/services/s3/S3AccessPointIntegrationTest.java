package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlParser;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusTest
class S3AccessPointIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void fullAccessPointManagementAndDataPlaneRoutingLifecycle() {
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
                    .body(containsString("<Alias>" + alias + "</Alias>"));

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

            // VPC-origin access points are never public in AWS
            given()
                    .header("x-amz-account-id", ACCOUNT)
            .when()
                    .get("/v20180820/accesspoint/" + apName + "/policyStatus")
            .then()
                    .statusCode(200)
                    .body(containsString("<IsPublic>false</IsPublic>"));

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
                    .body(containsString("NoSuchAccessPointPolicy"));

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

            // 6c. Bucket management operations through an access point are rejected with 400 InvalidRequest
            given()
                    .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
            .when()
                    .delete("/")
            .then()
                    .statusCode(400)
                    .body(containsString("<Code>InvalidRequest</Code>"));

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

            // 10. Deleting bucket while access point is attached fails with 409 InvalidBucketState
            given().when().delete("/" + bucket + "/folder/vhost.txt").then().statusCode(204);
            given().when().delete("/" + bucket + "/arn.txt").then().statusCode(204);
            given()
            .when()
                    .delete("/" + bucket)
            .then()
                    .statusCode(409)
                    .body(containsString("InvalidBucketState"));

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
}

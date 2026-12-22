package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3AccessPointIamEnforcementIntegrationTest {

    @TestHTTPResource
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static final String ACCOUNT = "000000000000";

    @Test
    void bucketPolicyDelegatesToAccessPointViaDataAccessPointConditionKeys() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ap-iam-bucket-" + suffix;
        String apName = "ap-iam-" + suffix;
        String apArn = "arn:aws:s3:us-east-1:" + ACCOUNT + ":accesspoint/" + apName;

        // Admin user creates bucket, object, and access point
        String adminKey = userWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""");
        given().header("Authorization", auth(adminKey, "s3"))
                .when().put("/" + bucket).then().statusCode(200);
        given().header("Authorization", auth(adminKey, "s3"))
                .body("secret-doc")
                .when().put("/" + bucket + "/docs/report.txt").then().statusCode(200);

        // Create access point with BlockPublicPolicy=false so we can test policy rules freely
        String createApXml = """
                <CreateAccessPointRequest xmlns="http://awss3control.amazonaws.com/doc/2018-08-20/">
                  <Bucket>%s</Bucket>
                  <PublicAccessBlockConfiguration>
                    <BlockPublicAcls>true</BlockPublicAcls>
                    <IgnorePublicAcls>true</IgnorePublicAcls>
                    <BlockPublicPolicy>false</BlockPublicPolicy>
                    <RestrictPublicBuckets>false</RestrictPublicBuckets>
                  </PublicAccessBlockConfiguration>
                </CreateAccessPointRequest>
                """.formatted(bucket);
        given()
                .header("Authorization", auth(adminKey, "s3"))
                .header("x-amz-account-id", ACCOUNT)
                .contentType("application/xml")
                .body(createApXml)
        .when()
                .put("/v20180820/accesspoint/" + apName)
        .then()
                .statusCode(200);

        // Restricted user has NO identity policy allowing S3: access must come from BOTH bucket policy AND AP policy
        String readerName = "ap-reader-" + suffix;
        EnforcementFixtures.UserCredentials readerCreds = EnforcementFixtures.createUser(
                cleanup, baseUri.getPort(), auth("test", "iam"), readerName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth("test", "iam"), readerName, "p", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sts:GetCallerIdentity","Resource":"*"}]}""");
        String readerKey = readerCreds.accessKeyId();
        String readerArn = "arn:aws:iam::" + ACCOUNT + ":user/" + readerName;

        // Bucket policy delegates to access points in this account using s3:DataAccessPointAccount
        String bucketPolicy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                   "Resource":"arn:aws:s3:::%s/*",
                   "Condition":{"StringEquals":{"s3:DataAccessPointAccount":"%s"}}}]}"""
                .formatted(bucket, ACCOUNT);
        given()
                .header("Authorization", auth(adminKey, "s3"))
                .contentType("application/json")
                .body(bucketPolicy)
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(200);

        // Direct bucket access is denied (no s3:DataAccessPointAccount in condition context)
        given()
                .header("Authorization", auth(readerKey, "s3"))
        .when()
                .get("/" + bucket + "/docs/report.txt")
        .then()
                .statusCode(403);

        // Access via AP is STILL denied because AP has no policy granting readerArn (AND semantics)
        given()
                .header("Authorization", auth(readerKey, "s3"))
                .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
        .when()
                .get("/docs/report.txt")
        .then()
                .statusCode(403);

        // Attach AP policy granting readerArn access to docs/*
        String apPolicy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"s3:GetObject",
                   "Resource":"%s/object/docs/*"}]}"""
                .formatted(readerArn, apArn);
        given()
                .header("Authorization", auth(adminKey, "s3"))
                .header("x-amz-account-id", ACCOUNT)
                .contentType("application/xml")
                .body("<PutAccessPointPolicyRequest><Policy>" + apPolicy + "</Policy></PutAccessPointPolicyRequest>")
        .when()
                .put("/v20180820/accesspoint/" + apName + "/policy")
        .then()
                .statusCode(200);

        // Now BOTH bucket policy (via s3:DataAccessPointAccount) and AP policy allow -> 200!
        given()
                .header("Authorization", auth(readerKey, "s3"))
                .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
        .when()
                .get("/docs/report.txt")
        .then()
                .statusCode(200)
                .body(equalTo("secret-doc"));

        // Identity policy granting ONLY the access point object ARN (not the bucket ARN) succeeds
        // for both GetObject and CopyObject source reads when the bucket policy delegates via s3:DataAccessPointAccount
        String apOnlyUserKey = userWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:GetObject","Resource":"%s/object/docs/*"},
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/copied/*"}]}"""
                .formatted(apArn, bucket));
        given()
                .header("Authorization", auth(apOnlyUserKey, "s3"))
                .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
        .when()
                .get("/docs/report.txt")
        .then()
                .statusCode(200)
                .body(equalTo("secret-doc"));

        given()
                .header("Authorization", auth(apOnlyUserKey, "s3"))
                .header("x-amz-copy-source", "/" + apArn + "/object/docs/report.txt")
        .when()
                .put("/" + bucket + "/copied/report.txt")
        .then()
                .statusCode(200);

        // Explicit Deny in AP policy overrides an admin's Allow identity policy
        String apDenyPolicy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                   "Resource":"%s/object/docs/*"}]}"""
                .formatted(apArn);
        given()
                .header("Authorization", auth(adminKey, "s3"))
                .header("x-amz-account-id", ACCOUNT)
                .contentType("application/xml")
                .body("<PutAccessPointPolicyRequest><Policy>" + apDenyPolicy + "</Policy></PutAccessPointPolicyRequest>")
        .when()
                .put("/v20180820/accesspoint/" + apName + "/policy")
        .then()
                .statusCode(200);

        given()
                .header("Authorization", auth(adminKey, "s3"))
                .header("Host", apName + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost")
        .when()
                .get("/docs/report.txt")
        .then()
                .statusCode(403);
    }

    private String userWith(String policy) {
        String userName = "ap-user-" + UUID.randomUUID().toString().substring(0, 8);
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, baseUri.getPort(), auth("test", "iam"), userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth("test", "iam"), userName, "p", policy);
        return credentials.accessKeyId();
    }
}

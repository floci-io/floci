package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;

/**
 * CloudFront's reads of an S3 origin, anonymous, through an origin access control or identity, and with a viewer's
 * forwarded signature, are decided as under {@code floci.services.s3.enforce-auth} when IAM enforcement alone is on.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFrontS3IamServingTest extends CloudFrontS3AuthServingTest {

    @Test
    void aForwardedViewerSignatureNeedsItsPrincipalsIdentityGrant() {
        // Under enforce-auth alone the same read is served: S3 checks only the bucket policy, which denies nothing.
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-viewer-identity-" + suffix;
        Distribution distribution =
                distribution(bucket, false, originAccessControl(suffix, "no-override").getId(), null);
        IamUser user = iamService.createUser("cf-viewer-ungranted-" + suffix, "/");
        String accessKeyId = iamService.createAccessKey(user.getUserName()).getAccessKeyId();

        given().header("Host", distribution.getDomainName())
                .header("Authorization", viewerAuthorization(accessKeyId))
                .when().get("/index.html").then().statusCode(403);
    }

    /**
     * The read a forwarded viewer signature stands for reaches S3 from CloudFront, not over the viewer's connection, so
     * it carries neither the viewer's address nor its transport: a grant limited to the viewer's address, or to
     * requests not sent over TLS, does not cover it.
     */
    @Test
    void aForwardedViewerSignatureIsNotReadWithTheViewersConnection() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-viewer-connection-" + suffix;
        Distribution distribution =
                distribution(bucket, false, originAccessControl(suffix, "no-override").getId(), null);
        IamUser user = iamService.createUser("cf-viewer-connection-" + suffix, "/");
        String accessKeyId = iamService.createAccessKey(user.getUserName()).getAccessKeyId();
        String grant = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"%s}]}""";

        iamService.putUserPolicy(user.getUserName(), "read", grant.formatted(""));
        given().header("Host", distribution.getDomainName())
                .header("Authorization", viewerAuthorization(accessKeyId))
                .when().get("/index.html").then().statusCode(200);
        for (String condition : new String[] {
                "{\"IpAddress\":{\"aws:SourceIp\":[\"127.0.0.0/8\",\"::1/128\"]}}",
                "{\"Bool\":{\"aws:SecureTransport\":\"false\"}}"}) {
            iamService.putUserPolicy(user.getUserName(), "read", grant.formatted(",\"Condition\":" + condition));
            given().header("Host", distribution.getDomainName())
                    .header("Authorization", viewerAuthorization(accessKeyId))
                    .when().get("/index.html").then().statusCode(403);
        }
    }

    /**
     * The read a forwarded viewer signature stands for carries the tags of the object it reads, as S3 checks the read
     * itself, so a grant limited to objects carrying a tag covers it while the object carries the tag, and not once
     * the tag changes.
     */
    @Test
    void aForwardedViewerSignatureIsReadWithTheObjectsTags() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-viewer-tags-" + suffix;
        Distribution distribution =
                distribution(bucket, false, originAccessControl(suffix, "no-override").getId(), null);
        IamUser user = iamService.createUser("cf-viewer-tags-" + suffix, "/");
        String accessKeyId = iamService.createAccessKey(user.getUserName()).getAccessKeyId();
        iamService.putUserPolicy(user.getUserName(), "read", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*",
                 "Condition":{"StringEquals":{"s3:ExistingObjectTag/env":"public"}}}]}""");

        s3Service.putObjectTagging(bucket, "index.html", Map.of("env", "public"));
        given().header("Host", distribution.getDomainName())
                .header("Authorization", viewerAuthorization(accessKeyId))
                .when().get("/index.html").then().statusCode(200);
        s3Service.putObjectTagging(bucket, "index.html", Map.of("env", "private"));
        given().header("Host", distribution.getDomainName())
                .header("Authorization", viewerAuthorization(accessKeyId))
                .when().get("/index.html").then().statusCode(403);
    }

    /**
     * A viewer signing with temporary credentials sends their session token beside the signature, and S3 reads the
     * session with it, as it reads any request signed with temporary credentials.
     */
    @Test
    void aForwardedViewerSignatureMadeWithTemporaryCredentialsIsReadWithItsSessionToken() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-viewer-session-" + suffix;
        Distribution distribution =
                distribution(bucket, false, originAccessControl(suffix, "no-override").getId(), null);
        IamUser user = iamService.createUser("cf-viewer-session-" + suffix, "/");
        String accessKeyId = iamService.createAccessKey(user.getUserName()).getAccessKeyId();
        iamService.putUserPolicy(user.getUserName(), "read", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:GetObject","sts:GetSessionToken"],
                 "Resource":"*"}]}""");
        XmlPath session = given().header("Authorization", EnforcementFixtures.auth(accessKeyId, "sts"))
                .formParam("Action", "GetSessionToken").formParam("Version", "2011-06-15")
                .when().post("/").then().statusCode(200).extract().xmlPath();
        String credentials = "GetSessionTokenResponse.GetSessionTokenResult.Credentials.";
        String sessionKey = session.getString(credentials + "AccessKeyId");

        given().header("Host", distribution.getDomainName())
                .header("Authorization", viewerAuthorization(sessionKey))
                .header("X-Amz-Security-Token", session.getString(credentials + "SessionToken"))
                .when().get("/index.html").then().statusCode(200);
        given().header("Host", distribution.getDomainName())
                .header("Authorization", viewerAuthorization(sessionKey))
                .when().get("/index.html").then().statusCode(403);
    }

    /**
     * Under IAM enforcement a forwarded viewer signature also stands for its user's identity policies, as S3 evaluates
     * it on AWS, so the user is granted the read; the bucket policy still keeps a missing key from being told apart.
     */
    @Override
    @Test
    void oacNoOverrideSignedViewerIsDeniedAMissingObjectItsBucketPolicyKeepsItFromListing() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-viewer-missing-" + suffix;
        Distribution distribution =
                distribution(bucket, false, originAccessControl(suffix, "no-override").getId(), null);
        IamUser user = iamService.createUser("cf-viewer-" + suffix, "/");
        String accessKeyId = iamService.createAccessKey(user.getUserName()).getAccessKeyId();
        iamService.putUserPolicy(user.getUserName(), "read", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket"],
                 "Resource":["arn:aws:s3:::%1$s","arn:aws:s3:::%1$s/*"]}]}""".formatted(bucket));
        s3Service.putBucketPolicy("s3:PutBucketPolicy", bucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":{"AWS":"%s"},
                 "Action":"s3:ListBucket","Resource":"arn:aws:s3:::%s"}]}""".formatted(user.getArn(), bucket));

        given().header("Host", distribution.getDomainName())
                .header("Authorization", viewerAuthorization(accessKeyId))
                .when().get("/index.html").then().statusCode(200);
        given().header("Host", distribution.getDomainName())
                .header("Authorization", viewerAuthorization(accessKeyId))
                .when().get("/missing.html").then().statusCode(403);
    }
}

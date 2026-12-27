package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.CloudFrontOriginAccessIdentity;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusTest
class S3BucketErrorResponseIntegrationTest {

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    IamService iamService;

    @Test
    void missingBucketIncludesBucketNameForBucketAndObjectRequests() {
        String bucket = "error-response-missing-bucket";

        given().when().get("/" + bucket).then().statusCode(404)
                .body(containsString("<Code>NoSuchBucket</Code>"))
                .body(containsString("<BucketName>" + bucket + "</BucketName>"));

        given().when().get("/" + bucket + "/key").then().statusCode(404)
                .body(containsString("<Code>NoSuchBucket</Code>"))
                .body(containsString("<BucketName>" + bucket + "</BucketName>"));
    }

    @Test
    void noSuchBucketAndNoSuchUploadCarryAwsMessages() {
        String bucket = "error-message-bucket";

        given().when().get("/" + bucket).then().statusCode(404)
                .body(containsString("<Code>NoSuchBucket</Code>"))
                .body(containsString("<Message>The specified bucket does not exist</Message>"));

        given().when().put("/" + bucket).then().statusCode(200);
        given().when().delete("/" + bucket + "/key?uploadId=missing").then().statusCode(404)
                .body(containsString("<Code>NoSuchUpload</Code>"))
                .body(containsString("<Message>The specified upload does not exist. The upload ID may be invalid, "
                        + "or the upload may have been aborted or completed.</Message>"));
        given().when().delete("/" + bucket).then().statusCode(204);
    }

    @Test
    void bucketNotEmptyMessageDependsOnVersioningState() {
        String plain = "error-message-not-empty";
        given().when().put("/" + plain).then().statusCode(200);
        given().body("data").when().put("/" + plain + "/key").then().statusCode(200);
        given().when().delete("/" + plain).then().statusCode(409)
                .body(containsString("<Code>BucketNotEmpty</Code>"))
                .body(containsString("<Message>The bucket you tried to delete is not empty</Message>"));
        given().when().delete("/" + plain + "/key").then().statusCode(204);
        given().when().delete("/" + plain).then().statusCode(204);

        String versioned = "error-message-not-empty-versioned";
        given().when().put("/" + versioned).then().statusCode(200);
        given().contentType("application/xml")
                .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
                .when().put("/" + versioned + "?versioning").then().statusCode(200);
        given().when().delete("/" + versioned + "/never-written").then().statusCode(204);
        given().when().delete("/" + versioned).then().statusCode(409)
                .body(containsString("<Code>BucketNotEmpty</Code>"))
                .body(containsString("<Message>The bucket you tried to delete is not empty. "
                        + "You must delete all versions in the bucket.</Message>"));
    }

    @Test
    void invalidAnnotationPrefixMessage() {
        String bucket = "error-message-annotation-prefix";
        given().when().put("/" + bucket).then().statusCode(200);
        given().body("data").when().put("/" + bucket + "/key").then().statusCode(200);
        given().when().get("/" + bucket + "/key?annotation&annotation-prefix=bad%20prefix")
                .then().statusCode(400).body(containsString("<Code>InvalidPrefix</Code>"))
                .body(containsString("<Message>The annotation prefix you have provided is invalid.</Message>"));
    }

    @Test
    void bucketConfigurationErrorsIncludeBucketName() {
        String bucket = "error-response-config-bucket";
        given().when().put("/" + bucket).then().statusCode(200);

        given().when().get("/" + bucket + "?tagging").then().statusCode(404)
                .body(containsString("<Code>NoSuchTagSet</Code>"))
                .body(containsString("<BucketName>" + bucket + "</BucketName>"));

        given().when().get("/" + bucket + "?policy").then().statusCode(404)
                .body(containsString("<Code>NoSuchBucketPolicy</Code>"))
                .body(containsString("<BucketName>" + bucket + "</BucketName>"));

        given().body("data").when().put("/" + bucket + "/key").then().statusCode(200);
        given().when().delete("/" + bucket).then().statusCode(409)
                .body(containsString("<Code>BucketNotEmpty</Code>"))
                .body(containsString("<BucketName>" + bucket + "</BucketName>"));

        given().when().delete("/" + bucket + "/key").then().statusCode(204);
        given().when().delete("/" + bucket).then().statusCode(204);
    }

    @Test
    void missingCorsConfigurationIncludesBucketNameButMissingMetricsDoesNot() {
        String bucket = "error-response-cors-bucket";
        String corsXml = "<CORSConfiguration><CORSRule><AllowedOrigin>*</AllowedOrigin>"
                + "<AllowedMethod>GET</AllowedMethod></CORSRule></CORSConfiguration>";
        given().when().put("/" + bucket).then().statusCode(200);

        given().when().get("/" + bucket + "?cors").then().statusCode(404)
                .body(containsString("<Code>NoSuchCORSConfiguration</Code>"))
                .body(containsString("<BucketName>" + bucket + "</BucketName>"));

        given().contentType("application/xml").body(corsXml)
                .when().put("/" + bucket + "?cors").then().statusCode(200);
        given().when().delete("/" + bucket + "?cors").then().statusCode(204);
        given().when().get("/" + bucket + "?cors").then().statusCode(404)
                .body(containsString("<Code>NoSuchCORSConfiguration</Code>"))
                .body(containsString("<BucketName>" + bucket + "</BucketName>"));

        given().when().get("/" + bucket + "?metrics&id=absent").then().statusCode(404)
                .body(containsString("<Code>NoSuchConfiguration</Code>"))
                .body(not(containsString("<BucketName>")));

        given().when().delete("/" + bucket).then().statusCode(204);
    }

    @Test
    void objectAndRequestErrorsDoNotIncludeBucketName() {
        String bucket = "error-response-object-bucket";
        given().when().put("/" + bucket).then().statusCode(200);

        given().when().get("/" + bucket + "/missing-key").then().statusCode(404)
                .body(containsString("<Code>NoSuchKey</Code>"))
                .body(not(containsString("<BucketName>")));

        given().when().post("/" + bucket).then().statusCode(400)
                .body(containsString("<Code>InvalidArgument</Code>"))
                .body(not(containsString("<BucketName>")));

        given().when().delete("/" + bucket).then().statusCode(204);
    }

    @Test
    void virtualHostedMissingBucketUsesResolvedName() {
        String bucket = "error-response-vhost-bucket";

        given().header("Host", bucket + ".localhost").when().get("/").then().statusCode(404)
                .body(containsString("<Code>NoSuchBucket</Code>"))
                .body(containsString("<BucketName>" + bucket + "</BucketName>"));
    }

    @Test
    void multipartPreconditionErrorRetainsCondition() {
        String bucket = "error-response-multipart-bucket";
        String key = "key";
        given().when().put("/" + bucket).then().statusCode(200);
        String eTag = given().body("existing").when().put("/" + bucket + "/" + key)
                .then().statusCode(200).extract().header("ETag");
        String uploadId = given().when().post("/" + bucket + "/" + key + "?uploads")
                .then().statusCode(200).extract().xmlPath().getString("InitiateMultipartUploadResult.UploadId");
        String completeXml = "<CompleteMultipartUpload><Part><PartNumber>1</PartNumber>"
                + "<ETag>unused</ETag></Part></CompleteMultipartUpload>";

        given().header("If-Match", "wrong-etag").body(completeXml)
                .when().post("/" + bucket + "/" + key + "?uploadId=" + uploadId)
                .then().statusCode(412)
                .body(containsString("<Code>PreconditionFailed</Code>"))
                .body(containsString("<Condition>If-Match</Condition>"))
                .body(not(containsString("<BucketName>")));
        given().header("If-None-Match", eTag).body(completeXml)
                .when().post("/" + bucket + "/" + key + "?uploadId=" + uploadId)
                .then().statusCode(412)
                .body(containsString("<Condition>If-None-Match</Condition>"));

        given().when().delete("/" + bucket + "/" + key + "?uploadId=" + uploadId).then().statusCode(204);
        given().when().delete("/" + bucket + "/" + key).then().statusCode(204);
        given().when().delete("/" + bucket).then().statusCode(204);
    }

    @Test
    void malformedBucketPolicyIsRejectedAndNotStored() {
        String bucket = "error-response-policy-bucket";
        given().when().put("/" + bucket).then().statusCode(200);

        given().body("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}")
                .when().put("/" + bucket + "?policy").then().statusCode(400)
                .body(containsString("<Code>MalformedPolicy</Code>"))
                .body(containsString("<Message>Missing required field Principal</Message>"));
        given().when().get("/" + bucket + "?policy").then().statusCode(404)
                .body(containsString("<Code>NoSuchBucketPolicy</Code>"));

        given().body("not json").when().put("/error-response-policy-missing?policy").then().statusCode(404)
                .body(containsString("<Code>NoSuchBucket</Code>"));

        given().when().delete("/" + bucket).then().statusCode(204);
    }

    /**
     * A policy refused for an action of a statement that acts on none of its resources names the action and the
     * statement in its Detail, as AWS sent it ("Action \"s3:GetObject\" in Statement
     * \"AllowCloudFrontServicePrincipal\"", AWS's emulator's record of real AWS's wire traffic).
     */
    @Test
    void aStatementWhoseActionActsOnNoneOfItsResourcesIsLocatedInTheRefusal() {
        String bucket = "error-response-policy-detail-bucket";
        given().when().put("/" + bucket).then().statusCode(200);

        given().body("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"AllowTheRead\",\"Effect\":\"Allow\","
                        + "\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},"
                        + "\"Action\":[\"s3:ListBucket\",\"s3:GetObject\"],"
                        + "\"Resource\":\"arn:aws:s3:::" + bucket + "\"}]}")
                .when().put("/" + bucket + "?policy").then().statusCode(400)
                .body("Error.Code", equalTo("MalformedPolicy"))
                .body("Error.Message", equalTo("Action does not apply to any resource(s) in statement"))
                .body("Error.Detail", equalTo("Action \"s3:GetObject\" in Statement \"AllowTheRead\""));

        given().when().delete("/" + bucket).then().statusCode(204);
    }

    /**
     * A policy refused for its action or its principal names the value refused in its Detail, as AWS's evaluation suite
     * recorded S3 sending it ("s3:GetObjects", {@code "AWS" : "<principal>"}), and a group is refused as no principal a
     * policy can name (the IAM User Guide: "You cannot identify a user group as a principal in a policy").
     */
    @Test
    void aPolicyRefusedForItsActionOrItsPrincipalIsLocatedInTheRefusal() {
        String bucket = "error-response-policy-value-bucket";
        given().when().put("/" + bucket).then().statusCode(200);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"%s\"},\"Action\":\"%s\",\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}";

        given().body(policy.formatted("arn:aws:iam::000000000000:root", "s3:GetObjects"))
                .when().put("/" + bucket + "?policy").then().statusCode(400)
                .body("Error.Code", equalTo("MalformedPolicy"))
                .body("Error.Message", equalTo("Policy has invalid action"))
                .body("Error.Detail", equalTo("s3:GetObjects"));
        given().body(policy.formatted("arn:aws:iam::000000000000:group/readers", "s3:GetObject"))
                .when().put("/" + bucket + "?policy").then().statusCode(400)
                .body("Error.Code", equalTo("MalformedPolicy"))
                .body("Error.Message", equalTo("Invalid principal in policy"))
                .body("Error.Detail", equalTo("\"AWS\" : \"arn:aws:iam::000000000000:group/readers\""));

        given().when().delete("/" + bucket).then().statusCode(204);
    }

    /**
     * A bucket policy naming a CloudFront origin access identity is resolved against CloudFront, in any account, the
     * principal naming none: one CloudFront holds is saved, an unknown one refused and the policy before kept
     * ("S3 resolves an origin-access-identity principal against CloudFront: an unknown one is MalformedPolicy", as a
     * check of AWS's evaluation suite asserts).
     */
    @Test
    void aBucketPolicyNamingAnOriginAccessIdentityIsResolvedAgainstCloudFront() {
        String bucket = "error-response-policy-oai-" + Long.toUnsignedString(System.nanoTime(), 36);
        CloudFrontOriginAccessIdentity identity = RequestScopes.callAs("222233334444", () -> {
            CloudFrontOriginAccessIdentity created = new CloudFrontOriginAccessIdentity();
            created.setCallerReference(bucket);
            return cloudFrontService.createCloudFrontOriginAccessIdentity(created);
        });
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":"
                + "\"arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity %s\"},\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}";
        try {
            given().when().put("/" + bucket).then().statusCode(200);

            given().body(policy.formatted(identity.getId())).when().put("/" + bucket + "?policy").then()
                    .statusCode(200);
            given().body(policy.formatted("EUNKNOWN")).when().put("/" + bucket + "?policy").then().statusCode(400)
                    .body("Error.Code", equalTo("MalformedPolicy"))
                    .body("Error.Message", equalTo("Invalid principal in policy"))
                    .body("Error.Detail", equalTo(
                            "\"AWS\" : \"arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity EUNKNOWN\""));
            given().body(policy.formatted(identity.getId()).replace("arn:aws:iam::", "arn:aws-cn:iam::")).when()
                    .put("/" + bucket + "?policy").then().statusCode(400)
                    .body("Error.Code", equalTo("MalformedPolicy"))
                    .body("Error.Message", equalTo("Invalid principal in policy"))
                    .body("Error.Detail", equalTo("\"AWS\" : \"arn:aws-cn:iam::cloudfront:user/"
                            + "CloudFront Origin Access Identity " + identity.getId() + "\""));
            given().when().get("/" + bucket + "?policy").then().statusCode(200)
                    .body(equalTo(policy.formatted(identity.getId())));
        } finally {
            given().when().delete("/" + bucket + "?policy");
            given().when().delete("/" + bucket);
            RequestScopes.runAs("222233334444",
                    () -> cloudFrontService.deleteCloudFrontOriginAccessIdentity(identity.getId(), identity.getEtag()));
        }
    }

    /**
     * A bucket policy keeps the user it names by its unique id, which {@code GetBucketPolicy} shows once the user is
     * deleted, as AWS's evaluation suite records it answering, and still shows once a user is created again under the
     * name, the IAM User Guide saying "The policy no longer applies, even if you recreate the user".
     */
    @Test
    void aBucketPolicyShowsADeletedUserByItsUniqueId() {
        String bucket = "error-response-policy-deleted-user-" + Long.toUnsignedString(System.nanoTime(), 36);
        IamUser user = iamService.createUser(bucket, "/");
        String arn = "arn:aws:iam::000000000000:user/" + bucket;
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + arn + "\"},\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}";
        try {
            given().when().put("/" + bucket).then().statusCode(200);
            given().body(policy).when().put("/" + bucket + "?policy").then().statusCode(200);
            given().when().get("/" + bucket + "?policy").then().statusCode(200).body(equalTo(policy));

            iamService.deleteUser(bucket);
            given().when().get("/" + bucket + "?policy").then().statusCode(200)
                    .body(equalTo(policy.replace(arn, user.getUserId())));
            iamService.createUser(bucket, "/");
            given().when().get("/" + bucket + "?policy").then().statusCode(200)
                    .body(equalTo(policy.replace(arn, user.getUserId())));
        } finally {
            given().when().delete("/" + bucket + "?policy");
            given().when().delete("/" + bucket);
            if (iamService.findUser(bucket).isPresent()) {
                iamService.deleteUser(bucket);
            }
        }
    }

    @Test
    void malformedBucketPolicyKeepsThePreviousPolicy() {
        String bucket = "error-response-policy-keep-bucket";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},"
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}";
        given().when().put("/" + bucket).then().statusCode(200);
        given().body(policy).when().put("/" + bucket + "?policy").then().statusCode(200);

        given().body("not json").when().put("/" + bucket + "?policy").then().statusCode(400)
                .body(containsString("<Code>MalformedPolicy</Code>"));
        given().when().get("/" + bucket + "?policy").then().statusCode(200)
                .body(equalTo(policy));

        given().when().delete("/" + bucket + "?policy").then().statusCode(204);
        given().when().delete("/" + bucket).then().statusCode(204);
    }
}

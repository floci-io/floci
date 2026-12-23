package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.S3TablesRequests.s3tables;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Provisions an {@code AWS::S3Tables::TableBucket} and its {@code AWS::S3Tables::Namespace}
 * resources through CloudFormation stacks, and checks them against what the S3 Tables API serves.
 */
@QuarkusTest
class S3TablesCfnIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260905/us-east-1/cloudformation/aws4_request";
    private static final String KMS_KEY_ARN =
            "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";

    private static final String TEMPLATE = """
        {
          "Conditions": {"Always": {"Fn::Equals": ["a", "a"]}},
          "Resources": {
            "TableBucket": {
              "Type": "AWS::S3Tables::TableBucket",
              "Properties": {
                "TableBucketName": "%s",
                "EncryptionConfiguration": {"Fn::If": ["Always", %s, {"Ref": "AWS::NoValue"}]},
                "Tags": [{"Key": "stack", "Value": "%s"}]
              }
            },
            "RawNamespace": {
              "Type": "AWS::S3Tables::Namespace",
              "Properties": {
                "TableBucketARN": {"Fn::GetAtt": ["TableBucket", "TableBucketARN"]},
                "Namespace": "raw"
              }
            },
            "AnalyticsNamespace": {
              "Type": "AWS::S3Tables::Namespace",
              "Properties": {
                "TableBucketARN": {"Fn::GetAtt": ["TableBucket", "TableBucketARN"]},
                "Namespace": "analytics"
              }
            }%s
          },
          "Outputs": {
            "BucketRef": {"Value": {"Ref": "TableBucket"}},
            "BucketArn": {"Value": {"Fn::GetAtt": ["TableBucket", "TableBucketARN"]}},
            "RawRef": {"Value": {"Ref": "RawNamespace"}}
          }
        }
        """;

    private static final String KMS = "{\"SSEAlgorithm\": \"aws:kms\", \"KMSKeyArn\": \"" + KMS_KEY_ARN + "\"}";
    private static final String AES = "{\"SSEAlgorithm\": \"AES256\"}";

    private static final String FAILING_NAMESPACE = """
        ,
            "Orphan": {
              "Type": "AWS::S3Tables::Namespace",
              "DependsOn": "TableBucket",
              "Properties": {
                "TableBucketARN": "arn:aws:s3tables:us-east-1:000000000000:bucket/no-such-bucket",
                "Namespace": "orphan"
              }
            }""";

    @Test
    void createUpdateAndDeleteATableBucketWithItsNamespaces() {
        String name = "s3tables-cfn-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name, TEMPLATE.formatted(name, KMS, "v1", ""),
                    CFN_AUTH, "CREATE_COMPLETE");
            XmlPath created = CfnRequests.describe(name, CFN_AUTH);
            String arn = CfnRequests.output(created, "BucketArn");

            assertEquals(arn, CfnRequests.output(created, "BucketRef"));
            assertEquals(arn + "|raw", CfnRequests.output(created, "RawRef"));
            get("/buckets/", arn, "").statusCode(200).body("arn", equalTo(arn)).body("name", equalTo(name));
            get("/buckets/", arn, "/encryption").statusCode(200)
                    .body("encryptionConfiguration.sseAlgorithm", equalTo("aws:kms"));
            namespaces(arn);
            get("/tag/", arn, "").statusCode(200).body("tags.stack", equalTo("v1"));

            CfnRequests.deploy("UpdateStack", name, TEMPLATE.formatted(name, AES, "v2", ""),
                    CFN_AUTH, "UPDATE_COMPLETE");

            get("/buckets/", arn, "/encryption").statusCode(200)
                    .body("encryptionConfiguration.sseAlgorithm", equalTo("AES256"));
            get("/tag/", arn, "").statusCode(200).body("tags.stack", equalTo("v2"));
            namespaces(arn);

            deleteStack(name);

            get("/buckets/", arn, "").statusCode(404);
            get("/namespaces/", arn, "").statusCode(404);
        } finally {
            deleteStack(name);
        }
    }

    @Test
    void aFailedUpdateRestoresTheBucketSettings() {
        String name = "s3tables-cfn-rb-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name, TEMPLATE.formatted(name, AES, "v1", ""),
                    CFN_AUTH, "CREATE_COMPLETE");
            String arn = CfnRequests.output(CfnRequests.describe(name, CFN_AUTH), "BucketArn");

            CfnRequests.deploy("UpdateStack", name, TEMPLATE.formatted(name, KMS, "v2", FAILING_NAMESPACE),
                    CFN_AUTH, "UPDATE_ROLLBACK_COMPLETE");

            get("/buckets/", arn, "/encryption").statusCode(200)
                    .body("encryptionConfiguration.sseAlgorithm", equalTo("AES256"));
            get("/tag/", arn, "").statusCode(200).body("tags.stack", equalTo("v1"));
        } finally {
            deleteStack(name);
        }
    }

    @Test
    void anInvalidEncryptionConfigurationCreatesNoBucket() {
        String name = "s3tables-cfn-bad-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name,
                    TEMPLATE.formatted(name, "{\"SSEAlgorithm\": \"aws:kms\"}", "v1", ""),
                    CFN_AUTH, "ROLLBACK_COMPLETE");

            s3tables().queryParam("prefix", name).get("/buckets").then().statusCode(200)
                    .body("tableBuckets", empty());
        } finally {
            deleteStack(name);
        }
    }

    private static void namespaces(String arn) {
        get("/namespaces/", arn, "").statusCode(200)
                .body("namespaces.namespace.flatten()", containsInAnyOrder("raw", "analytics"));
    }

    private static ValidatableResponse get(String prefix, String arn, String suffix) {
        String path = prefix + URLEncoder.encode(arn, StandardCharsets.UTF_8) + suffix;
        return s3tables().urlEncodingEnabled(false).get(path).then();
    }

    private static void deleteStack(String name) {
        CfnRequests.cfn("DeleteStack", name).header("Authorization", CFN_AUTH)
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(name, CFN_AUTH);
    }
}

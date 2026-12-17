package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.S3TablesRequests.s3tables;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Provisions an {@code AWS::S3Tables::TableBucket} and two {@code AWS::S3Tables::Namespace}
 * resources through a CloudFormation stack. Asserts that {@code Ref} and
 * {@code Fn::GetAtt TableBucketARN} of the bucket are the ARN the S3 Tables API serves, that a
 * namespace's {@code Ref} is the bucket ARN and the name joined by a pipe, that an update changes the
 * bucket's tags in place, and that deleting the stack removes all three.
 */
@QuarkusTest
class S3TablesCfnIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260905/us-east-1/cloudformation/aws4_request";
    private static final String STACK = "s3tables-cfn-it";
    private static final String BUCKET = "s3tables-cfn-it-analytics";

    private static final String TEMPLATE = """
        {
          "Parameters": {"TagValue": {"Type": "String"}},
          "Resources": {
            "TableBucket": {
              "Type": "AWS::S3Tables::TableBucket",
              "Properties": {
                "TableBucketName": "%s",
                "Tags": [{"Key": "stack", "Value": {"Ref": "TagValue"}}]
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
            }
          },
          "Outputs": {
            "BucketRef": {"Value": {"Ref": "TableBucket"}},
            "BucketArn": {"Value": {"Fn::GetAtt": ["TableBucket", "TableBucketARN"]}},
            "RawRef": {"Value": {"Ref": "RawNamespace"}}
          }
        }
        """.formatted(BUCKET);

    @Test
    void createUpdateAndDeleteATableBucketWithItsNamespaces() {
        cloudFormation("CreateStack", "v1");
        String created = describeStacks("CREATE_COMPLETE");
        String arn = outputValue(created, "BucketArn");

        assertEquals(arn, outputValue(created, "BucketRef"));
        assertEquals(arn + "|raw", outputValue(created, "RawRef"));
        getBucket(arn).statusCode(200).body("arn", equalTo(arn)).body("name", equalTo(BUCKET));
        s3tables().urlEncodingEnabled(false).get("/namespaces/" + encode(arn)).then().statusCode(200)
                .body("namespaces.namespace.flatten()", containsInAnyOrder("raw", "analytics"));
        s3tables().urlEncodingEnabled(false).get("/tag/" + encode(arn)).then().statusCode(200)
                .body("tags.stack", equalTo("v1"));

        cloudFormation("UpdateStack", "v2");
        String updated = describeStacks("UPDATE_COMPLETE");

        assertEquals(arn, outputValue(updated, "BucketArn"));
        s3tables().urlEncodingEnabled(false).get("/tag/" + encode(arn)).then().statusCode(200)
                .body("tags.stack", equalTo("v2"));
        s3tables().urlEncodingEnabled(false).get("/namespaces/" + encode(arn)).then().statusCode(200)
                .body("namespaces.namespace.flatten()", containsInAnyOrder("raw", "analytics"));

        cloudFormation("DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(STACK);

        getBucket(arn).statusCode(404);
    }

    private static ValidatableResponse getBucket(String arn) {
        return s3tables().urlEncodingEnabled(false).get("/buckets/" + encode(arn)).then();
    }

    private static String encode(String arn) {
        return URLEncoder.encode(arn, StandardCharsets.UTF_8);
    }

    private static void cloudFormation(String action, String tagValue) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", STACK);
        if (tagValue != null) {
            request.formParam("TemplateBody", TEMPLATE);
            request.formParam("Parameters.member.1.ParameterKey", "TagValue");
            request.formParam("Parameters.member.1.ParameterValue", tagValue);
        }
        request.when().post("/").then().statusCode(200);
    }

    private static String describeStacks(String expectedStatus) {
        CfnStackWaits.awaitStatus(STACK, expectedStatus, CFN_AUTH);
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", STACK)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
    }

    private static String outputValue(String xml, String key) {
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue").get(key);
    }
}

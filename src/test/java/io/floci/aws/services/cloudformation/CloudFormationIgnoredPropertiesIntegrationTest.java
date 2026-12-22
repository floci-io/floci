package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.CloudFormationLambdaMissingS3CodeIntegrationTest.CFN_AUTH;
import static io.floci.aws.services.cloudformation.CloudFormationLambdaMissingS3CodeIntegrationTest.createStack;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack's resource that sets properties Floci accepts and does not apply still completes, and its
 * {@code CREATE_COMPLETE} and {@code UPDATE_COMPLETE} events name those properties, leaving out one that
 * {@code AWS::NoValue} removed.
 */
@QuarkusTest
class CloudFormationIgnoredPropertiesIntegrationTest {

    @Test
    void aBucketsCreateAndUpdateEventsNameThePropertiesFlociDoesNotApply() {
        String stack = "cfn-ignored-" + Long.toString(System.nanoTime(), 36);

        createStack(stack, template(stack, """
                "LoggingConfiguration": {"LogFilePrefix": "logs/"},
                "MetricsConfigurations": [{"Id": "counts"}],
                "WebsiteConfiguration": {"Fn::If": ["Never", {"IndexDocument": "index.html"}, {"Ref": "AWS::NoValue"}]}
                """));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", CFN_AUTH);
        assertEquals("Floci does not apply these properties of AWS::S3::Bucket: AccelerateConfiguration, "
                + "MetricsConfigurations. They were accepted and have no effect.", reason(stack, "CREATE_COMPLETE"));

        cfn("UpdateStack", stack).formParam("TemplateBody", template(stack, """
                "WebsiteConfiguration": {"IndexDocument": "index.html"}
                """)).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", CFN_AUTH);
        assertEquals("Floci does not apply these properties of AWS::S3::Bucket: AccelerateConfiguration, "
                + "WebsiteConfiguration. They were accepted and have no effect.", reason(stack, "UPDATE_COMPLETE"));

        cfn("DeleteStack", stack).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    private static String template(String bucketName, String moreProperties) {
        return """
                {
                  "Conditions": {"Never": {"Fn::Equals": ["a", "b"]}},
                  "Resources": {
                    "Bucket": {
                      "Type": "AWS::S3::Bucket",
                      "Properties": {
                        "BucketName": "%s",
                        "AccelerateConfiguration": {"AccelerationStatus": "Enabled"},
                        %s
                      }
                    }
                  }
                }
                """.formatted(bucketName, moreProperties);
    }

    /** The status reason of the bucket's event with {@code status}. */
    private static String reason(String stack, String status) {
        String body = cfn("DescribeStackEvents", stack).when().post("/").then().statusCode(200).extract().asString();
        List<Map<String, String>> events = XmlParser.extractGroups(body, "member").stream()
                .filter(event -> "Bucket".equals(event.get("LogicalResourceId"))
                        && status.equals(event.get("ResourceStatus")))
                .toList();
        assertEquals(1, events.size(), body);
        return events.get(0).get("ResourceStatusReason");
    }

    private static RequestSpecification cfn(String action, String stack) {
        return given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", stack);
    }
}

package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * DescribeStackResource requires StackName and LogicalResourceId (botocore's DescribeStackResourceInput). SDKs check
 * them client side, so only a raw Query call leaves one out; CloudFormation answers it with the model validation error.
 */
@QuarkusTest
class CloudFormationDescribeStackResourceRequiredIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260101/us-east-1/cloudformation/aws4_request";

    @Test
    void aMissingLogicalResourceIdIsAValidationError() {
        describeStackResource().formParam("StackName", "no-such-stack")
            .when().post("/")
            .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", equalTo("1 validation error detected: Value null at "
                    + "'logicalResourceId' failed to satisfy constraint: Member must not be null"));
    }

    @Test
    void bothMembersMissingAreReportedTogether() {
        describeStackResource()
            .when().post("/")
            .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", equalTo("2 validation errors detected: Value null at 'stackName' "
                    + "failed to satisfy constraint: Member must not be null; Value null at 'logicalResourceId' "
                    + "failed to satisfy constraint: Member must not be null"));
    }

    private static RequestSpecification describeStackResource() {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackResource");
    }
}

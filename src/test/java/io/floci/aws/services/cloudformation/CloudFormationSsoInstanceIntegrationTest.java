package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class CloudFormationSsoInstanceIntegrationTest {

    /** An account no other test creates an instance in: IAM Identity Center allows one per account. */
    private static final String ACCOUNT = "417263958024";
    private static final String ROLLBACK_ACCOUNT = "417263958025";
    private static final String UPDATE_ROLLBACK_ACCOUNT = "417263958026";
    private static final String OWNER_ACCOUNT = "417263958027";
    private static final String OTHER_ACCOUNT = "417263958028";

    private static final String TEMPLATE = """
            {"Resources":{"Instance":{"Type":"AWS::SSO::Instance","Properties":{
               "Name":"%s","Tags":[{"Key":"team","Value":"%s"}]}}},
             "Outputs":{
               "Ref":{"Value":{"Ref":"Instance"}},
               "InstanceArn":{"Value":{"Fn::GetAtt":["Instance","InstanceArn"]}},
               "IdentityStoreId":{"Value":{"Fn::GetAtt":["Instance","IdentityStoreId"]}},
               "OwnerAccountId":{"Value":{"Fn::GetAtt":["Instance","OwnerAccountId"]}},
               "Status":{"Value":{"Fn::GetAtt":["Instance","Status"]}}}}
            """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createsUpdatesAndDeletesARealIdentityCenterInstance() {
        String stack = "cfn-sso-instance-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(
                CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String instanceArn = null;
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack,
                        TEMPLATE.formatted("first", "blue"), "CREATE_COMPLETE");
                instanceArn = CfnStackWaits.output(created, "Ref");
                assertEquals(instanceArn, CfnStackWaits.output(created, "InstanceArn"));
                assertEquals(ACCOUNT, CfnStackWaits.output(created, "OwnerAccountId"));
                assertEquals("ACTIVE", CfnStackWaits.output(created, "Status"));
                String identityStoreId = CfnStackWaits.output(created, "IdentityStoreId");

                describeInstance(instanceArn).statusCode(200)
                        .body("InstanceArn", matchesPattern("arn:aws:sso:::instance/ssoins-[0-9a-f]{16}"))
                        .body("Name", equalTo("first"))
                        .body("OwnerAccountId", equalTo(ACCOUNT))
                        .body("IdentityStoreId", equalTo(identityStoreId));
                tags(instanceArn).body("Tags[0].Key", equalTo("team")).body("Tags[0].Value", equalTo("blue"));

                Stack updated = CfnStackWaits.updateStack(cfn, stack,
                        TEMPLATE.formatted("second", "green"), "UPDATE_COMPLETE");
                assertEquals(instanceArn, CfnStackWaits.output(updated, "Ref"));
                describeInstance(instanceArn).statusCode(200).body("Name", equalTo("second"));
                tags(instanceArn).body("Tags[0].Value", equalTo("green"));

                StackResourceDetail resource = cfn.describeStackResource(r -> r.stackName(stack)
                        .logicalResourceId("Instance")).stackResourceDetail();
                assertEquals(instanceArn, resource.physicalResourceId());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            describeInstance(instanceArn).statusCode(400)
                    .body("__type", containsString("ResourceNotFoundException"));
        }
    }

    @Test
    void aFailedCreateRollsTheInstanceBack() {
        String stack = "cfn-sso-instance-rollback-" + UUID.randomUUID();
        String template = """
                {"Resources":{"Instance":{"Type":"AWS::SSO::Instance","Properties":{"Name":"doomed"}}%s}}
                """.formatted(CfnStackWaits.failingResourceAfter("Instance"));
        try (CloudFormationClient cfn = AwsTestClients.create(
                CloudFormationClient.builder(), ROLLBACK_ACCOUNT, Region.US_EAST_1)) {
            try {
                CfnStackWaits.createStack(cfn, stack, template, "ROLLBACK_COMPLETE");
                ssoAdmin(ROLLBACK_ACCOUNT, "ListInstances", "{}").statusCode(200)
                        .body("Instances", empty());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void aFailedUpdateRestoresTheNameAndTags() {
        String stack = "cfn-sso-instance-update-rollback-" + UUID.randomUUID();
        String template = """
                {"Resources":{"Instance":{"Type":"AWS::SSO::Instance","Properties":{
                   "Name":"%s","Tags":[{"Key":"team","Value":"%s"}]}}%s}}
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(
                CloudFormationClient.builder(), UPDATE_ROLLBACK_ACCOUNT, Region.US_EAST_1)) {
            try {
                CfnStackWaits.createStack(cfn, stack, template.formatted("kept", "blue", ""), "CREATE_COMPLETE");
                String instanceArn = cfn.describeStackResource(r -> r.stackName(stack).logicalResourceId("Instance"))
                        .stackResourceDetail().physicalResourceId();

                CfnStackWaits.updateStack(cfn, stack, template.formatted("changed", "green",
                        CfnStackWaits.failingResourceAfter("Instance")), "UPDATE_ROLLBACK_COMPLETE");

                ssoAdmin(UPDATE_ROLLBACK_ACCOUNT, "DescribeInstance", "{\"InstanceArn\":\"" + instanceArn + "\"}")
                        .statusCode(200).body("Name", equalTo("kept"));
                ssoAdmin(UPDATE_ROLLBACK_ACCOUNT, "ListTagsForResource", "{\"ResourceArn\":\"" + instanceArn + "\"}")
                        .statusCode(200).body("Tags[0].Value", equalTo("blue"));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void cloudControlDeleteFromAnotherAccountLeavesTheOwnersInstance() {
        String instanceArn = ssoAdmin(OWNER_ACCOUNT, "CreateInstance", "{\"Name\":\"owned\"}")
                .statusCode(200).extract().path("InstanceArn");
        try {
            given()
                    .contentType("application/x-amz-json-1.0")
                    .header("Authorization",
                            "AWS4-HMAC-SHA256 Credential=" + OTHER_ACCOUNT + "/20260101/us-east-1/cloudcontrolapi/aws4_request")
                    .header("X-Amz-Target", "CloudApiService.DeleteResource")
                    .body("{\"TypeName\":\"AWS::SSO::Instance\",\"Identifier\":\"" + instanceArn + "\"}")
                .when()
                    .post("/")
                .then()
                    .statusCode(200);

            ssoAdmin(OWNER_ACCOUNT, "DescribeInstance", "{\"InstanceArn\":\"" + instanceArn + "\"}")
                    .statusCode(200).body("Name", equalTo("owned"));
        } finally {
            ssoAdmin(OWNER_ACCOUNT, "DeleteInstance", "{\"InstanceArn\":\"" + instanceArn + "\"}");
        }
    }

    private static ValidatableResponse describeInstance(String instanceArn) {
        return ssoAdmin(ACCOUNT, "DescribeInstance", "{\"InstanceArn\":\"" + instanceArn + "\"}");
    }

    private static ValidatableResponse tags(String instanceArn) {
        return ssoAdmin(ACCOUNT, "ListTagsForResource", "{\"ResourceArn\":\"" + instanceArn + "\"}")
                .statusCode(200);
    }

    private static ValidatableResponse ssoAdmin(String account, String action, String body) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=" + account + "/20260101/us-east-1/sso/aws4_request")
                .header("X-Amz-Target", "SWBExternalService." + action)
                .body(body)
            .when()
                .post("/")
            .then();
    }
}

package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Verifies CloudFormation provisioning and deprovisioning lifecycle for {@code AWS::IAM::User}
 * (regression test for issue #2490).
 */
@QuarkusTest
class CloudFormationIamUserIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=111122223333/20260205/us-east-1/cloudformation/aws4_request";
    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=111122223333/20260205/us-east-1/iam/aws4_request";

    @Test
    void deleteStackDeletesIamUserAndAllowsRecreation() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String userName = "probe-user-" + suffix;
        String stackName = "cfn-user-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "ProbeUser": {
                      "Type": "AWS::IAM::User",
                      "Properties": {
                        "UserName": "%s"
                      }
                    }
                  },
                  "Outputs": {
                    "UserRef": {"Value": {"Ref": "ProbeUser"}},
                    "UserArn": {"Value": {"Fn::GetAtt": ["ProbeUser", "Arn"]}}
                  }
                }
                """.formatted(userName);

        String stackId = createStack(stackName, template);
        CfnStackWaits.awaitStatus(stackId, "CREATE_COMPLETE", CFN_AUTH);

        String stackXml = describeStacks(stackId);
        assertEquals(userName, outputValue(stackXml, "UserRef"));
        String expectedArn = "arn:aws:iam::111122223333:user/" + userName;
        assertEquals(expectedArn, outputValue(stackXml, "UserArn"));

        // Verify IAM user exists and Arn matches
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "GetUser")
            .formParam("UserName", userName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<UserName>" + userName + "</UserName>"))
            .body(containsString("<Arn>" + expectedArn + "</Arn>"));

        // Delete the stack
        deleteStack(stackName);
        CfnStackWaits.awaitStatus(stackId, "DELETE_COMPLETE", CFN_AUTH);

        assertUserMissing(userName);

        // Redeploying with the same explicit UserName succeeds rather than failing with EntityAlreadyExists
        String newStackName = "cfn-user-stack-recreate-" + suffix;
        String newStackId = createStack(newStackName, template);
        CfnStackWaits.awaitStatus(newStackId, "CREATE_COMPLETE", CFN_AUTH);

        deleteStack(newStackName);
        CfnStackWaits.awaitStatus(newStackId, "DELETE_COMPLETE", CFN_AUTH);
    }

    @Test
    void deleteStackDeletesUserWithLoginProfileCreatedOutOfBand() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String userName = "probe-profile-user-" + suffix;
        String stackName = "cfn-profile-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "ProfileUser": {
                      "Type": "AWS::IAM::User",
                      "Properties": {
                        "UserName": "%s"
                      }
                    }
                  }
                }
                """.formatted(userName);

        String stackId = createStack(stackName, template);
        CfnStackWaits.awaitStatus(stackId, "CREATE_COMPLETE", CFN_AUTH);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "CreateLoginProfile")
            .formParam("UserName", userName)
            .formParam("Password", "Sup3r$ecret!")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        deleteStack(stackName);
        CfnStackWaits.awaitStatus(stackId, "DELETE_COMPLETE", CFN_AUTH);

        assertUserMissing(userName);
    }

    @Test
    void deleteStackDeletesUserWithGeneratedName() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-genuser-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "GenUser": {
                      "Type": "AWS::IAM::User"
                    }
                  },
                  "Outputs": {
                    "UserRef": {"Value": {"Ref": "GenUser"}},
                    "UserArn": {"Value": {"Fn::GetAtt": ["GenUser", "Arn"]}}
                  }
                }
                """;

        String stackId = createStack(stackName, template);
        CfnStackWaits.awaitStatus(stackId, "CREATE_COMPLETE", CFN_AUTH);

        String stackXml = describeStacks(stackId);
        String generatedUserName = outputValue(stackXml, "UserRef");
        assertNotNull(generatedUserName);
        assertEquals("arn:aws:iam::111122223333:user/" + generatedUserName, outputValue(stackXml, "UserArn"));

        // Verify generated user exists
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "GetUser")
            .formParam("UserName", generatedUserName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<UserName>" + generatedUserName + "</UserName>"))
            .body(containsString("<Arn>arn:aws:iam::111122223333:user/" + generatedUserName + "</Arn>"));

        deleteStack(stackName);
        CfnStackWaits.awaitStatus(stackId, "DELETE_COMPLETE", CFN_AUTH);

        assertUserMissing(generatedUserName);
    }

    @Test
    void updateStackReconcilesGroupsPoliciesAndPath() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String userName = "update-user-" + suffix;
        String stackName = "cfn-update-user-stack-" + suffix;

        // Pre-create two groups
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "CreateGroup")
            .formParam("GroupName", "group-a-" + suffix)
        .when().post("/").then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "CreateGroup")
            .formParam("GroupName", "group-b-" + suffix)
        .when().post("/").then().statusCode(200);

        String template1 = """
                {
                  "Resources": {
                    "TestUser": {
                      "Type": "AWS::IAM::User",
                      "Properties": {
                        "UserName": "%s",
                        "Path": "/initial/",
                        "Groups": ["group-a-%s", "group-b-%s"],
                        "ManagedPolicyArns": [
                          "arn:aws:iam::aws:policy/ReadOnlyAccess",
                          "arn:aws:iam::aws:policy/PowerUserAccess"
                        ],
                        "Policies": [
                          {
                            "PolicyName": "keep-policy",
                            "PolicyDocument": {"Version": "2012-10-17", "Statement": []}
                          },
                          {
                            "PolicyName": "drop-policy",
                            "PolicyDocument": {"Version": "2012-10-17", "Statement": []}
                          }
                        ]
                      }
                    }
                  }
                }
                """.formatted(userName, suffix, suffix);

        String stackId = createStack(stackName, template1);
        CfnStackWaits.awaitStatus(stackId, "CREATE_COMPLETE", CFN_AUTH);

        // Verify initial state
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "GetUser")
            .formParam("UserName", userName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<Path>/initial/</Path>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "ListAttachedUserPolicies")
            .formParam("UserName", userName)
        .when().post("/").then().statusCode(200)
            .body(containsString("ReadOnlyAccess"))
            .body(containsString("PowerUserAccess"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "ListUserPolicies")
            .formParam("UserName", userName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<member>keep-policy</member>"))
            .body(containsString("<member>drop-policy</member>"));

        // Update stack: change path to /updated/, drop group-b, drop PowerUserAccess, drop drop-policy
        String template2 = """
                {
                  "Resources": {
                    "TestUser": {
                      "Type": "AWS::IAM::User",
                      "Properties": {
                        "UserName": "%s",
                        "Path": "/updated/",
                        "Groups": ["group-a-%s"],
                        "ManagedPolicyArns": [
                          "arn:aws:iam::aws:policy/ReadOnlyAccess"
                        ],
                        "Policies": [
                          {
                            "PolicyName": "keep-policy",
                            "PolicyDocument": {"Version": "2012-10-17", "Statement": []}
                          }
                        ]
                      }
                    }
                  }
                }
                """.formatted(userName, suffix);

        updateStack(stackName, template2);
        CfnStackWaits.awaitStatus(stackId, "UPDATE_COMPLETE", CFN_AUTH);

        // Verify updated path
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "GetUser")
            .formParam("UserName", userName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<Path>/updated/</Path>"));

        // Verify managed policy PowerUserAccess was detached
        String attachedPolicies = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "ListAttachedUserPolicies")
            .formParam("UserName", userName)
        .when().post("/").then().statusCode(200).extract().asString();
        assertThat(attachedPolicies, containsString("ReadOnlyAccess"));
        assertThat(attachedPolicies, not(containsString("PowerUserAccess")));

        // Verify drop-policy was deleted
        String inlinePolicies = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "ListUserPolicies")
            .formParam("UserName", userName)
        .when().post("/").then().statusCode(200).extract().asString();
        assertThat(inlinePolicies, containsString("<member>keep-policy</member>"));
        assertThat(inlinePolicies, not(containsString("<member>drop-policy</member>")));

        // Verify group-b was removed
        String userGroups = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "ListGroupsForUser")
            .formParam("UserName", userName)
        .when().post("/").then().statusCode(200).extract().asString();
        assertThat(userGroups, containsString("group-a-" + suffix));
        assertThat(userGroups, not(containsString("group-b-" + suffix)));

        deleteStack(stackName);
        CfnStackWaits.awaitStatus(stackId, "DELETE_COMPLETE", CFN_AUTH);
    }

    @Test
    void createAndUpdateStackReconcilesUserTags() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String userName = "tagged-user-" + suffix;
        String stackName = "cfn-tagged-user-stack-" + suffix;

        String createTemplate = """
                {
                  "Resources": {
                    "TaggedUser": {
                      "Type": "AWS::IAM::User",
                      "Properties": {
                        "UserName": "%s",
                        "Tags": [
                          {"Key": "Environment", "Value": "test"},
                          {"Key": "Owner", "Value": "platform"}
                        ]
                      }
                    }
                  }
                }
                """.formatted(userName);

        String stackId = createStack(stackName, createTemplate);
        CfnStackWaits.awaitStatus(stackId, "CREATE_COMPLETE", CFN_AUTH);

        String createdTags = listUserTags(userName);
        assertThat(createdTags, containsString("<Key>Environment</Key>"));
        assertThat(createdTags, containsString("<Value>test</Value>"));
        assertThat(createdTags, containsString("<Key>Owner</Key>"));
        assertThat(createdTags, containsString("<Value>platform</Value>"));

        String updateTemplate = """
                {
                  "Resources": {
                    "TaggedUser": {
                      "Type": "AWS::IAM::User",
                      "Properties": {
                        "UserName": "%s",
                        "Tags": [
                          {"Key": "Environment", "Value": "production"},
                          {"Key": "Team", "Value": "identity"}
                        ]
                      }
                    }
                  }
                }
                """.formatted(userName);

        updateStack(stackName, updateTemplate);
        CfnStackWaits.awaitStatus(stackId, "UPDATE_COMPLETE", CFN_AUTH);

        String updatedTags = listUserTags(userName);
        assertThat(updatedTags, containsString("<Key>Environment</Key>"));
        assertThat(updatedTags, containsString("<Value>production</Value>"));
        assertThat(updatedTags, containsString("<Key>Team</Key>"));
        assertThat(updatedTags, containsString("<Value>identity</Value>"));
        assertThat(updatedTags, not(containsString("<Key>Owner</Key>")));

        deleteStack(stackName);
        CfnStackWaits.awaitStatus(stackId, "DELETE_COMPLETE", CFN_AUTH);
    }

    /**
     * The CDK bootstrap template's shape: PermissionsBoundary is an Fn::If whose false branch is
     * Ref AWS::NoValue. That must create the role and user with no boundary, not fail looking up a
     * policy named "".
     */
    @Test
    void noValuePermissionsBoundaryCreatesRoleAndUserWithoutOne() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String roleName = "novalue-role-" + suffix;
        String userName = "novalue-user-" + suffix;
        String stackName = "cfn-novalue-boundary-" + suffix;
        String boundary = """
                {"Fn::If": ["HasBoundary",
                  {"Fn::Sub": "arn:${AWS::Partition}:iam::${AWS::AccountId}:policy/${InputPermissionsBoundary}"},
                  {"Ref": "AWS::NoValue"}]}""";
        String template = """
                {
                  "Parameters": {"InputPermissionsBoundary": {"Type": "String", "Default": ""}},
                  "Conditions": {"HasBoundary": {"Fn::Not": [{"Fn::Equals": ["", {"Ref": "InputPermissionsBoundary"}]}]}},
                  "Resources": {
                    "ExecRole": {
                      "Type": "AWS::IAM::Role",
                      "Properties": {
                        "RoleName": "%s",
                        "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": []},
                        "PermissionsBoundary": %s
                      }
                    },
                    "ExecUser": {
                      "Type": "AWS::IAM::User",
                      "Properties": {"UserName": "%s", "PermissionsBoundary": %s}
                    }
                  }
                }
                """.formatted(roleName, boundary, userName, boundary);

        String stackId = createStack(stackName, template);
        CfnStackWaits.awaitStatus(stackId, "CREATE_COMPLETE", CFN_AUTH);

        for (String[] read : new String[][] {{"GetRole", "RoleName", roleName}, {"GetUser", "UserName", userName}}) {
            String body = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", IAM_AUTH)
                .formParam("Action", read[0])
                .formParam(read[1], read[2])
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().asString();
            assertThat(body, containsString(read[2]));
            assertThat(body, not(containsString("PermissionsBoundary")));
        }

        deleteStack(stackName);
        CfnStackWaits.awaitStatus(stackId, "DELETE_COMPLETE", CFN_AUTH);
    }

    private static String createStack(String stackName, String template) {
        return cfnQuery("CreateStack", stackName, template)
                .then()
                .statusCode(200)
                .extract()
                .xmlPath()
                .getString("CreateStackResponse.CreateStackResult.StackId");
    }

    private static void updateStack(String stackName, String template) {
        cfnQuery("UpdateStack", stackName, template)
                .then()
                .statusCode(200);
    }

    private static void deleteStack(String stackName) {
        cfnQuery("DeleteStack", stackName)
                .then()
                .statusCode(200);
    }

    private static String describeStacks(String stackId) {
        return cfnQuery("DescribeStacks", stackId).then().statusCode(200).extract().asString();
    }

    private static void assertUserMissing(String userName) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "GetUser")
            .formParam("UserName", userName)
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    private static String listUserTags(String userName) {
        return given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", IAM_AUTH)
                .formParam("Action", "ListUserTags")
                .formParam("UserName", userName)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .asString();
    }

    private static Response cfnQuery(String action, String stackName) {
        return cfnQuery(action, stackName, null);
    }

    private static Response cfnQuery(String action, String stackName, String template) {
        RequestSpecification req = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", stackName);
        if (template != null) {
            req.formParam("TemplateBody", template);
        }
        return req.when().post("/");
    }

    private static String outputValue(String xml, String key) {
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue").get(key);
    }
}

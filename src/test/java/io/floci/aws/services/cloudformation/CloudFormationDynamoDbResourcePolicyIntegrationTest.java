package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * {@code ResourcePolicy} on {@code AWS::DynamoDB::Table}: the policy a stack declares is what
 * GetResourcePolicy returns after create and after an update, a removed block detaches it, and a
 * failed update puts the previous policy back.
 */
@QuarkusTest
class CloudFormationDynamoDbResourcePolicyIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String DDB_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/dynamodb/aws4_request";

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Orders": {
                  "Type": "AWS::DynamoDB::Table",
                  "Properties": {
                    "TableName": "%s",
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "BillingMode": "PAY_PER_REQUEST"%s
                  }
                }%s
              }
            }
            """;

    private static final String POLICY = """
            ,
                    "ResourcePolicy": {"PolicyDocument": {
                      "Version": "2012-10-17",
                      "Statement": [{
                        "Sid": "%s",
                        "Effect": "Allow",
                        "Principal": {"AWS": {"Fn::Sub": "arn:${AWS::Partition}:iam::${AWS::AccountId}:root"}},
                        "Action": "dynamodb:GetItem",
                        "Resource": {"Fn::Sub": "arn:${AWS::Partition}:dynamodb:${AWS::Region}:${AWS::AccountId}:table/%s"}
                      }]
                    }}""";

    private static final String TAGS = """
            ,
                    "Tags": [{"Key": "env", "Value": "%s"}]""";

    /** A resource that fails after the table, so the update that changed the table rolls back. */
    private static final String FAILING_RESOURCE = """
            ,
                "BadSecret": {
                  "Type": "AWS::SecretsManager::Secret",
                  "DependsOn": "Orders",
                  "Properties": {
                    "Name": "policy-rollback-%s",
                    "SecretString": "explicit",
                    "GenerateSecretString": {"PasswordLength": 32}
                  }
                }""";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createAttachesTheDeclaredPolicyAndAnUpdateReplacesIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-policy-" + suffix;
        String table = "policy-table-" + suffix;

        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, POLICY.formatted("First", table), ""),
                    "CREATE_COMPLETE");
            getResourcePolicy(table)
                .statusCode(200)
                .body("Policy", containsString("\"Sid\":\"First\""))
                .body("Policy", containsString("arn:aws:iam::000000000000:root"))
                .body("Policy", containsString("arn:aws:dynamodb:us-east-1:000000000000:table/" + table));

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, POLICY.formatted("Second", table), ""),
                    "UPDATE_COMPLETE");
            getResourcePolicy(table)
                .statusCode(200)
                .body("Policy", containsString("\"Sid\":\"Second\""))
                .body("Policy", not(containsString("\"Sid\":\"First\"")));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void aDocumentJoinedFromTextIsAttachedAsWritten() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-policy-join-" + suffix;
        String table = "policy-join-table-" + suffix;
        String joined = """
                ,
                        "ResourcePolicy": {"PolicyDocument": {"Fn::Join": ["", [
                          "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{\\"Sid\\":\\"Joined\\",",
                          "\\"Effect\\":\\"Allow\\",\\"Principal\\":{\\"AWS\\":\\"arn:aws:iam::000000000000:root\\"},",
                          "\\"Action\\":\\"dynamodb:GetItem\\",\\"Resource\\":\\"*\\"}]}"
                        ]]}}""";

        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, joined, ""), "CREATE_COMPLETE");
            getResourcePolicy(table)
                .statusCode(200)
                .body("Policy", containsString("\"Sid\":\"Joined\""));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void removingTheResourcePolicyBlockDetachesThePolicy() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-policy-rm-" + suffix;
        String table = "policy-rm-table-" + suffix;

        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, POLICY.formatted("First", table), ""),
                    "CREATE_COMPLETE");
            getResourcePolicy(table).statusCode(200);

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, "", ""), "UPDATE_COMPLETE");
            getResourcePolicy(table)
                .statusCode(400)
                .body("__type", equalTo("PolicyNotFoundException"));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void anUpdateThatLeavesTheBlockAsItWasKeepsAPolicyChangedOutsideTheStack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-policy-keep-" + suffix;
        String table = "policy-keep-table-" + suffix;
        String declared = POLICY.formatted("First", table);

        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, declared + TAGS.formatted("dev"), ""),
                    "CREATE_COMPLETE");
            putResourcePolicy(table, "Outside");

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, declared + TAGS.formatted("prod"), ""),
                    "UPDATE_COMPLETE");
            getResourcePolicy(table)
                .statusCode(200)
                .body("Policy", containsString("\"Sid\":\"Outside\""));

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, declared + TAGS.formatted("test"),
                    FAILING_RESOURCE.formatted(suffix)), "UPDATE_ROLLBACK_COMPLETE");
            getResourcePolicy(table)
                .statusCode(200)
                .body("Policy", containsString("\"Sid\":\"Outside\""));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void aRollbackKeepsTheDocumentTheTemplateLastAttachedNotTheOneRestored() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-policy-mark-" + suffix;
        String table = "policy-mark-table-" + suffix;

        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, POLICY.formatted("First", table), ""),
                    "CREATE_COMPLETE");
            putResourcePolicy(table, "Outside");

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, POLICY.formatted("Second", table),
                    FAILING_RESOURCE.formatted(suffix)), "UPDATE_ROLLBACK_COMPLETE");
            getResourcePolicy(table).body("Policy", containsString("\"Sid\":\"Outside\""));

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, POLICY.formatted("First", table)
                    + TAGS.formatted("prod"), ""), "UPDATE_COMPLETE");
            getResourcePolicy(table).body("Policy", containsString("\"Sid\":\"Outside\""));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void anUpdateThatFailsOnALaterResourcePutsThePreviousPolicyBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-policy-rb-" + suffix;
        String table = "policy-rb-table-" + suffix;

        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, POLICY.formatted("First", table), ""),
                    "CREATE_COMPLETE");

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, POLICY.formatted("Second", table),
                    FAILING_RESOURCE.formatted(suffix)), "UPDATE_ROLLBACK_COMPLETE");
            getResourcePolicy(table)
                .statusCode(200)
                .body("Policy", containsString("\"Sid\":\"First\""));

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, "", FAILING_RESOURCE.formatted(suffix)),
                    "UPDATE_ROLLBACK_COMPLETE");
            getResourcePolicy(table)
                .statusCode(200)
                .body("Policy", containsString("\"Sid\":\"First\""));
        } finally {
            deleteStack(stack);
        }
    }

    private void deploy(String action, String stack, String template, String expectedStatus) {
        CfnRequests.deploy(action, stack, template, CFN_AUTH, expectedStatus);
    }

    private ValidatableResponse getResourcePolicy(String table) {
        return dynamoDb("GetResourcePolicy", "{\"ResourceArn\": \"" + tableArn(table) + "\"}");
    }

    private void putResourcePolicy(String table, String sid) {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"" + sid + "\","
                + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},"
                + "\"Action\":\"dynamodb:GetItem\",\"Resource\":\"*\"}]}";
        dynamoDb("PutResourcePolicy", "{\"ResourceArn\": \"" + tableArn(table) + "\", \"Policy\": "
                + JacksonConfig.jsonMapper().writeValueAsString(policy) + "}").statusCode(200);
    }

    private String tableArn(String table) {
        return dynamoDb("DescribeTable", "{\"TableName\": \"" + table + "\"}")
            .statusCode(200)
            .extract().path("Table.TableArn");
    }

    private void deleteStack(String stack) {
        CfnRequests.cfn("DeleteStack", stack).header("Authorization", CFN_AUTH)
            .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack, CFN_AUTH);
    }

    private ValidatableResponse dynamoDb(String action, String body) {
        return given()
            .contentType("application/x-amz-json-1.0")
            .header("Authorization", DDB_AUTH)
            .header("X-Amz-Target", "DynamoDB_20120810." + action)
            .body(body)
        .when().post("/").then();
    }
}

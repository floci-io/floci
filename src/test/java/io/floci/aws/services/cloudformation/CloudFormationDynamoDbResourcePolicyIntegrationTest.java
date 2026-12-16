package io.floci.aws.services.cloudformation;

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
import static org.junit.jupiter.api.Assertions.assertEquals;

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

        cloudFormation(stack, "CreateStack", TEMPLATE.formatted(table, POLICY.formatted("First", table), ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        getResourcePolicy(table)
            .statusCode(200)
            .body("Policy", containsString("\"Sid\":\"First\""))
            .body("Policy", containsString("arn:aws:iam::000000000000:root"))
            .body("Policy", containsString("arn:aws:dynamodb:us-east-1:000000000000:table/" + table));

        cloudFormation(stack, "UpdateStack", TEMPLATE.formatted(table, POLICY.formatted("Second", table), ""));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        getResourcePolicy(table)
            .statusCode(200)
            .body("Policy", containsString("\"Sid\":\"Second\""))
            .body("Policy", not(containsString("\"Sid\":\"First\"")));

        deleteStack(stack);
    }

    @Test
    void removingTheResourcePolicyBlockDetachesThePolicy() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-policy-rm-" + suffix;
        String table = "policy-rm-table-" + suffix;

        cloudFormation(stack, "CreateStack", TEMPLATE.formatted(table, POLICY.formatted("First", table), ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        getResourcePolicy(table).statusCode(200);

        cloudFormation(stack, "UpdateStack", TEMPLATE.formatted(table, "", ""));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        getResourcePolicy(table)
            .statusCode(400)
            .body("__type", equalTo("PolicyNotFoundException"));

        deleteStack(stack);
    }

    @Test
    void anUpdateThatFailsOnALaterResourcePutsThePreviousPolicyBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-policy-rb-" + suffix;
        String table = "policy-rb-table-" + suffix;

        cloudFormation(stack, "CreateStack", TEMPLATE.formatted(table, POLICY.formatted("First", table), ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());

        cloudFormation(stack, "UpdateStack", TEMPLATE.formatted(table, POLICY.formatted("Second", table),
                FAILING_RESOURCE.formatted(suffix)));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        getResourcePolicy(table)
            .statusCode(200)
            .body("Policy", containsString("\"Sid\":\"First\""));

        cloudFormation(stack, "UpdateStack", TEMPLATE.formatted(table, "", FAILING_RESOURCE.formatted(suffix)));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        getResourcePolicy(table)
            .statusCode(200)
            .body("Policy", containsString("\"Sid\":\"First\""));

        deleteStack(stack);
    }

    private ValidatableResponse getResourcePolicy(String table) {
        String arn = dynamoDb("DescribeTable", "{\"TableName\": \"" + table + "\"}")
            .statusCode(200)
            .extract().path("Table.TableArn");
        return dynamoDb("GetResourcePolicy", "{\"ResourceArn\": \"" + arn + "\"}");
    }

    private void cloudFormation(String stack, String action, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stack)
            .formParam("TemplateBody", template)
        .when().post("/").then().statusCode(200);
    }

    private void deleteStack(String stack) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stack)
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

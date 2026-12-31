package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.GetResourcePolicyResponse;
import software.amazon.awssdk.services.dynamodb.model.PolicyNotFoundException;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CloudFormation AWS::DynamoDB::Table ResourcePolicy")
class CloudFormationDynamoDbResourcePolicyTest {

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Inventory": {
                  "Type": "AWS::DynamoDB::Table",
                  "Properties": {
                    "TableName": "%s",
                    "BillingMode": "PAY_PER_REQUEST",
                    "AttributeDefinitions": [{"AttributeName": "sku", "AttributeType": "S"}],
                    "KeySchema": [{"AttributeName": "sku", "KeyType": "HASH"}]%s
                  }
                }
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

    private static CloudFormationClient cfn;
    private static DynamoDbClient dynamoDb;
    private static String stackName;
    private static String tableName;

    @BeforeAll
    static void setup() {
        cfn = TestFixtures.cloudFormationClient();
        dynamoDb = TestFixtures.dynamoDbClient();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        stackName = "compat-cfn-ddb-policy-" + suffix;
        tableName = "compat-cfn-ddb-policy-table-" + suffix;
    }

    @AfterAll
    static void cleanup() {
        try {
            if (cfn != null) {
                cfn.deleteStack(r -> r.stackName(stackName));
            }
        } finally {
            if (cfn != null) {
                cfn.close();
            }
            if (dynamoDb != null) {
                dynamoDb.close();
            }
        }
    }

    @Test
    @DisplayName("GetResourcePolicy returns the policy a stack attaches, replaces and removes")
    void policyFollowsTheTemplate() throws InterruptedException {
        cfn.createStack(r -> r.stackName(stackName)
                .templateBody(TEMPLATE.formatted(tableName, POLICY.formatted("First", tableName))));
        assertThat(TestFixtures.awaitStackTerminal(cfn, stackName, Duration.ofSeconds(120)))
                .isEqualTo("CREATE_COMPLETE");
        assertThat(policy().policy()).contains("\"Sid\":\"First\"").contains(":table/" + tableName);

        cfn.updateStack(r -> r.stackName(stackName)
                .templateBody(TEMPLATE.formatted(tableName, POLICY.formatted("Second", tableName))));
        assertThat(TestFixtures.awaitStackTerminal(cfn, stackName, Duration.ofSeconds(120)))
                .isEqualTo("UPDATE_COMPLETE");
        assertThat(policy().policy()).contains("\"Sid\":\"Second\"");

        cfn.updateStack(r -> r.stackName(stackName).templateBody(TEMPLATE.formatted(tableName, "")));
        assertThat(TestFixtures.awaitStackTerminal(cfn, stackName, Duration.ofSeconds(120)))
                .isEqualTo("UPDATE_COMPLETE");
        assertThatThrownBy(this::policy).isInstanceOf(PolicyNotFoundException.class);
    }

    private GetResourcePolicyResponse policy() {
        String arn = dynamoDb.describeTable(r -> r.tableName(tableName)).table().tableArn();
        return dynamoDb.getResourcePolicy(r -> r.resourceArn(arn));
    }
}

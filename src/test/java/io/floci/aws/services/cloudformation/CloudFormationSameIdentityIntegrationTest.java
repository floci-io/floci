package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class CloudFormationSameIdentityIntegrationTest {
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-same-identity");

    @ParameterizedTest
    @CsvSource(textBlock = """
            AWS::DynamoDB::Table | "TableName":{"Ref":"AWS::StackName"},"BillingMode":"PAY_PER_REQUEST",\
            "AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}],\
            "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}] | NONE | NONE
            AWS::S3::BucketPolicy | "Bucket":{"Ref":"Backing"},"PolicyDocument":{"Version":"2012-10-17",\
            "Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",\
            "Resource":{"Fn::Sub":"${Backing.Arn}/*"}}]} | AWS::S3::Bucket | BucketName
            AWS::Events::EventBusPolicy | "EventBusName":{"Ref":"Backing"},"StatementId":"AllowAccount",\
            "Statement":{"Effect":"Allow","Principal":{"AWS":"111122223333"},"Action":"events:PutEvents",\
            "Resource":"*"} | AWS::Events::EventBus | Name
            AWS::Events::EventBusPolicy | "StatementId":{"Ref":"AWS::StackName"},\
            "Statement":{"Effect":"Allow","Principal":{"AWS":"111122223333"},"Action":"events:PutEvents",\
            "Resource":"*"} | NONE | NONE
            AWS::DynamoDB::Table | "Fn::If":["IsA",{"TableName":{"Ref":"AWS::StackName"},"BillingMode":"PAY_PER_REQUEST",\
            "AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}],\
            "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}]},{"Ref":"AWS::NoValue"}] | NONE | NONE
            AWS::DynamoDB::Table>AWS::DynamoDB::GlobalTable | "TableName":{"Ref":"AWS::StackName"},\
            "BillingMode":"PAY_PER_REQUEST","AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}],\
            "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}],"Replicas":[{"Region":"us-east-1"}] | NONE | NONE
            """, delimiter = '|', nullValues = "NONE")
    void renamingTheLogicalIdRefusesASecondClaim(String types, String properties, String backingType, String nameProperty) {
        // "Old>New" renames the logical id and changes its type: both types name the same entity.
        String type = types.split(">")[0];
        String renamedType = types.substring(types.indexOf('>') + 1);
        boolean usesDefaultBus = "AWS::Events::EventBusPolicy".equals(type) && backingType == null;
        String backing = backingType == null ? "" : """
                "Backing":{"Type":"%s","Properties":{"%s":{"Ref":"AWS::StackName"}}},
                """.formatted(backingType, nameProperty);
        String template = "{\"Parameters\":{\"Pick\":{\"Type\":\"String\",\"Default\":\"a\"}},"
                + "\"Conditions\":{\"IsA\":{\"Fn::Equals\":[{\"Ref\":\"Pick\"},\"a\"]}},\"Resources\":{%1$s\"%2$s\":{\"Type\":\"%3$s\",\"Properties\":{%4$s}}},"
                + "\"Outputs\":{\"Holder\":{\"Value\":{\"Ref\":\"%2$s\"}}}}";
        Stack created = stack.create(template.formatted(backing, "Held", type, properties));
        String physicalId = CfnStackWaits.output(created, "Holder");
        String name = stack.name();
        Supplier<?> readEntity = switch (type) {
            case "AWS::DynamoDB::Table" -> {
                DynamoDbClient dynamo = stack.client(DynamoDbClient.builder());
                Map<String, AttributeValue> key = Map.of("id", AttributeValue.fromS("retained"));
                dynamo.putItem(r -> r.tableName(name).item(Map.of("id", key.get("id"), "data", AttributeValue.fromS("original"))));
                yield () -> dynamo.getItem(r -> r.tableName(name).key(key).consistentRead(true)).item().get("data");
            }
            case "AWS::S3::BucketPolicy" -> () -> stack.client(S3Client.builder().forcePathStyle(true))
                    .getBucketPolicy(r -> r.bucket(name)).policy();
            case "AWS::Events::EventBusPolicy" -> () -> {
                String policy = stack.client(EventBridgeClient.builder())
                        .describeEventBus(r -> r.name(usesDefaultBus ? "default" : name)).policy();
                if (usesDefaultBus) {
                    return JacksonConfig.jsonMapper().readTree(policy).path("Statement").valueStream()
                            .filter(statement -> name.equals(statement.path("Sid").asString()))
                            .findFirst().orElseThrow();
                }
                return policy;
            };
            default -> throw new IllegalArgumentException(type);
        };
        Object original = readEntity.get();
        assertNotNull(original);
        String renamedProperties = properties.replace("s3:GetObject", "s3:PutObject");
        if (usesDefaultBus) {
            renamedProperties = "\"EventBusName\":\"default\"," + properties.replace("111122223333", "444455556666");
        }
        String renamed = template.formatted(backing, "Renamed", renamedType, renamedProperties);
        stack.update(renamed, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(physicalId + " already exists in stack " + created.stackId(),
                CfnStackWaits.failedResourceReason(stack.name()));
        assertEquals(original, readEntity.get());
    }

    @Test
    void anUnresolvablePreviousNameDoesNotAllowTakingAHeldBucket() {
        String held = stack.name() + "-a";
        String own = stack.name() + "-b";
        String parameter = "/" + stack.name();
        SsmClient ssm = stack.client(SsmClient.builder());
        ssm.putParameter(r -> r.name(parameter).type("String").value(own));
        String template = """
                {"Resources":{"A":{"Type":"AWS::S3::Bucket","Properties":{"BucketName":"%s"}},
                  "B":{"Type":"AWS::S3::Bucket","Properties":{"BucketName":"%s"}}}}
                """;
        Stack created = stack.create(template.formatted(held, "{{resolve:ssm:" + parameter + "}}"));
        // The previous template's name of B can no longer be resolved.
        ssm.deleteParameter(r -> r.name(parameter));

        stack.update(template.formatted(held, held), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(held + " already exists in stack " + created.stackId(),
                CfnStackWaits.failedResourceReason(stack.name()));
        S3Client s3 = stack.client(S3Client.builder().forcePathStyle(true));
        s3.headBucket(r -> r.bucket(held));
        s3.headBucket(r -> r.bucket(own));
    }

    @Test
    void twoApisCanHaveAStageWithTheSameName() {
        String resources = """
                "Api%1$s":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"api-%1$s"}},
                "Method%1$s":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":{"Ref":"Api%1$s"},
                  "ResourceId":{"Fn::GetAtt":["Api%1$s","RootResourceId"]},"HttpMethod":"GET",
                  "AuthorizationType":"NONE","Integration":{"Type":"MOCK"}}},
                "Deployment%1$s":{"Type":"AWS::ApiGateway::Deployment","DependsOn":"Method%1$s",
                  "Properties":{"RestApiId":{"Ref":"Api%1$s"}}},
                "Stage%1$s":{"Type":"AWS::ApiGateway::Stage","Properties":{"RestApiId":{"Ref":"Api%1$s"},
                  "DeploymentId":{"Ref":"Deployment%1$s"},"StageName":"prod"}}
                """;
        String first = resources.formatted("One");
        stack.create("{\"Resources\":{" + first + "}}");
        stack.update("{\"Resources\":{" + first + "," + resources.formatted("Two") + "}}", "UPDATE_COMPLETE");
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        ApiGatewayClient gateway = stack.client(ApiGatewayClient.builder());
        for (String id : List.of("ApiOne", "ApiTwo")) {
            String api = cfn.describeStackResource(r -> r.stackName(stack.name()).logicalResourceId(id))
                    .stackResourceDetail().physicalResourceId();
            assertEquals("prod", gateway.getStage(r -> r.restApiId(api).stageName("prod")).stageName());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"-b", "-a"})
    void movingAParameterKeepsBothNamesClaimedUntilRollback(String addedSuffix) {
        String oldName = stack.name() + "-a";
        String newName = stack.name() + "-b";
        String addedName = stack.name() + addedSuffix;
        String holder = """
                Resources:
                  Holder:
                    Type: AWS::SSM::Parameter
                    Properties:
                      Name: %s
                      Type: String
                      Value: %s
                """;
        Stack created = stack.create(holder.formatted(oldName, "original"));
        stack.update(holder.formatted(newName, "moved") + """
                  Added:
                    Type: AWS::SSM::Parameter
                    DependsOn: Holder
                    Properties:
                      Name: %s
                      Type: String
                      Value: added
                """.formatted(addedName), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(addedName + " already exists in stack " + created.stackId(),
                CfnStackWaits.failedResourceReason(stack.name()));
        SsmClient ssm = stack.client(SsmClient.builder());
        assertEquals("original", ssm.getParameter(r -> r.name(oldName)).parameter().value());
        assertThrows(ParameterNotFoundException.class, () -> ssm.getParameter(r -> r.name(newName)));
    }
}

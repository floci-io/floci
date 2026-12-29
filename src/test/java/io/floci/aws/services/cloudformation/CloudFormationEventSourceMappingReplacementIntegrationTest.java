package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.EventSourceMappingConfiguration;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code EventSourceArn} of {@code AWS::Lambda::EventSourceMapping} is create-only: an update that changes it creates a
 * new mapping and deletes the old one once the stack commits, and a failed update keeps the old one.
 */
@QuarkusTest
class CloudFormationEventSourceMappingReplacementIntegrationTest {

    /** The stack's name, the table whose stream the mapping reads, its batch size, and more resources. */
    private static final String TEMPLATE = """
            {
              "Resources": {
                "First": {
                  "Type": "AWS::DynamoDB::Table",
                  "Properties": {
                    "TableName": "%1$s-first",
                    "BillingMode": "PAY_PER_REQUEST",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "StreamSpecification": {"StreamViewType": "NEW_IMAGE"}
                  }
                },
                "Second": {
                  "Type": "AWS::DynamoDB::Table",
                  "Properties": {
                    "TableName": "%1$s-second",
                    "BillingMode": "PAY_PER_REQUEST",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "StreamSpecification": {"StreamViewType": "NEW_IMAGE"}
                  }
                },
                "Handler": {
                  "Type": "AWS::Lambda::Function",
                  "Properties": {
                    "FunctionName": "%1$s",
                    "Runtime": "nodejs20.x",
                    "Handler": "index.handler",
                    "Role": "arn:aws:iam::000000000000:role/lambda-role",
                    "Code": {"ZipFile": "exports.handler = async () => {};"}
                  }
                },
                "Trigger": {
                  "Type": "AWS::Lambda::EventSourceMapping",
                  "Properties": {
                    "FunctionName": {"Ref": "Handler"},
                    "EventSourceArn": {"Fn::GetAtt": ["%2$s", "StreamArn"]},
                    "StartingPosition": "LATEST",
                    "BatchSize": %3$d,
                    "Enabled": false
                  }
                }%4$s
              }
            }
            """;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-esm-replace");

    @Test
    void anotherEventSourceArnReplacesTheMapping() {
        stack.create(template("First", 5, ""));
        EventSourceMappingConfiguration before = onlyMapping();

        stack.update(template("Second", 5, ""), "UPDATE_COMPLETE");

        EventSourceMappingConfiguration after = onlyMapping();
        assertNotEquals(before.uuid(), after.uuid());
        assertTrue(after.eventSourceArn().contains(":table/" + stack.name() + "-second/stream/"));

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(), mappings());
    }

    /** The mapping's own properties stay the same: only the ARN that its {@code Fn::GetAtt} gives changes. */
    @Test
    void aReplacedTableReplacesTheMappingThatReadsItsStream() {
        String template = template("First", 5, "");
        stack.create(template);
        EventSourceMappingConfiguration before = onlyMapping();

        stack.update(template.replace(stack.name() + "-first", stack.name() + "-renamed"), "UPDATE_COMPLETE");

        EventSourceMappingConfiguration after = onlyMapping();
        assertNotEquals(before.uuid(), after.uuid());
        assertTrue(after.eventSourceArn().contains(":table/" + stack.name() + "-renamed/stream/"));
    }

    @Test
    void anotherBatchSizeKeepsTheMapping() {
        stack.create(template("First", 5, ""));
        String uuid = onlyMapping().uuid();

        stack.update(template("First", 7, ""), "UPDATE_COMPLETE");

        assertEquals(uuid, onlyMapping().uuid());
        assertEquals(7, onlyMapping().batchSize());
    }

    @Test
    void aFailedUpdateKeepsTheOldMappingAndDeletesTheNewOne() {
        stack.create(template("First", 5, ""));
        EventSourceMappingConfiguration before = onlyMapping();

        stack.update(template("Second", 5, CfnStackWaits.failingResourceAfter("Trigger")), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(stack.client(CloudFormationClient.builder())
                .describeStackEvents(request -> request.stackName(stack.name())).stackEvents().stream()
                .anyMatch(event -> "Later".equals(event.logicalResourceId())
                        && "CREATE_FAILED".equals(event.resourceStatusAsString())), "the new mapping was created first");

        EventSourceMappingConfiguration after = onlyMapping();
        assertEquals(before.uuid(), after.uuid());
        assertEquals(before.eventSourceArn(), after.eventSourceArn());
    }

    private String template(String table, int batchSize, String moreResources) {
        return TEMPLATE.formatted(stack.name(), table, batchSize, moreResources);
    }

    private List<EventSourceMappingConfiguration> mappings() {
        return stack.client(LambdaClient.builder())
                .listEventSourceMappings(request -> request.functionName(stack.name())).eventSourceMappings();
    }

    private EventSourceMappingConfiguration onlyMapping() {
        List<EventSourceMappingConfiguration> found = mappings();
        assertEquals(1, found.size());
        return found.getFirst();
    }
}

package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class CloudFormationFunctionOwnershipIntegrationTest {

    private static final String ACCOUNT = "123456789012";
    private static final Region REGION = Region.EU_WEST_1;
    private static final String FUNCTION = """
              %s:
                Type: AWS::Lambda::Function
                Properties:
                  FunctionName: %s
                  Runtime: nodejs22.x
                  Handler: index.handler
                  Role: arn:aws:iam::123456789012:role/worker
                  Code: {ZipFile: 'exports.handler = async () => ({});'}
            """;

    @Test
    void conflictingStackCannotChangeOrDeleteTheOwnersFunction() {
        String name = "owned-" + UUID.randomUUID();
        String template = "Resources:\n" + FUNCTION.formatted("Worker", name);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION)) {
            cfn.createStack(r -> r.stackName(name).templateBody(template));
            try {
                CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");
                String updated = template + "      Description: updated\n";
                cfn.updateStack(r -> r.stackName(name).templateBody(updated));
                CfnStackWaits.awaitStatus(cfn, name, "UPDATE_COMPLETE");
                String revision = lambda.getFunctionConfiguration(r -> r.functionName(name)).revisionId();
                assertConflict(cfn, name + "-other", template,
                        event -> event.resourceStatusReason().contains("Function already exist"));
                assertEquals(revision, lambda.getFunctionConfiguration(r -> r.functionName(name)).revisionId());
                assertEquals("updated", lambda.getFunctionConfiguration(r -> r.functionName(name)).description());
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    @Test
    void duplicateNamesRollBackOnlyTheWinner() {
        String name = "duplicate-" + UUID.randomUUID();
        String template = "Resources:\n" + FUNCTION.formatted("First", name) + FUNCTION.formatted("Second", name);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION)) {
            List<StackEvent> events = assertConflict(cfn, name, template,
                    event -> (name + " already exists in stack " + event.stackId()).equals(event.resourceStatusReason()));
            assertEquals(1, events.stream().filter(event -> "DELETE_COMPLETE".equals(event.resourceStatusAsString())).count());
            assertThrows(ResourceNotFoundException.class, () -> lambda.getFunctionConfiguration(r -> r.functionName(name)));
        }
    }

    @Test
    void failedReservationAfterCreationDoesNotLeakTheFunction() {
        String name = "reservation-" + UUID.randomUUID();
        String template = "Resources:\n" + FUNCTION.formatted("Worker", name) + "      ReservedConcurrentExecutions: -1\n";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION)) {
            cfn.createStack(r -> r.stackName(name).templateBody(template));
            try {
                CfnStackWaits.awaitStatus(cfn, name, "ROLLBACK_COMPLETE");
                assertThrows(ResourceNotFoundException.class, () -> lambda.getFunctionConfiguration(r -> r.functionName(name)));
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    private List<StackEvent> assertConflict(CloudFormationClient cfn, String name, String template,
                                            Predicate<StackEvent> matchesReason) {
        cfn.createStack(r -> r.stackName(name).templateBody(template));
        try {
            CfnStackWaits.awaitStatus(cfn, name, "ROLLBACK_COMPLETE");
            List<StackEvent> events = cfn.describeStackEvents(r -> r.stackName(name)).stackEvents();
            assertEquals(1, events.stream().filter(event -> "CREATE_FAILED".equals(event.resourceStatusAsString()))
                    .filter(matchesReason).count());
            return events;
        } finally {
            CfnStackWaits.deleteStack(cfn, name);
        }
    }
}

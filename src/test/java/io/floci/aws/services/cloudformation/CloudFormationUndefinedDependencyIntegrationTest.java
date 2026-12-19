package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationUndefinedDependencyIntegrationTest {

    private final String name = "cfn-dependson-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private String stackId;

    @BeforeEach
    void openClient() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1);
    }

    @AfterEach
    void deleteStack() {
        try (CloudFormationClient client = cfn) {
            if (stackId != null) {
                client.deleteStack(request -> request.stackName(stackId));
                CfnStackWaits.awaitStatus(client, stackId, "DELETE_COMPLETE");
            }
        }
    }

    @Test
    void createRejectsAParameterUsedAsADependsOnTarget() {
        String template = """
                Parameters:
                  QueueLabel: {Type: String, Default: example}
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    DependsOn: QueueLabel
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertMissingDependencies(error, "QueueLabel");
        CloudFormationException absent = assertThrows(CloudFormationException.class,
                () -> cfn.describeStacks(request -> request.stackName(name)));
        assertTrue(absent.awsErrorDetails().errorMessage().contains("does not exist"));
    }

    @Test
    void aFalseConditionDoesNotDeclareAMissingTarget() {
        String template = """
                Conditions:
                  Disabled: {Fn::Equals: [one, two]}
                Resources:
                  Always: {Type: 'AWS::SQS::Queue'}
                  Conditional:
                    Type: AWS::SQS::Queue
                    Condition: Disabled
                    DependsOn: Missing
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertMissingDependencies(error, "Missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Transform: AWS::Serverless-2016-10-31\n"})
    void updateReportsOnlyUndefinedTargetsAndPreservesTheStack(String transform) {
        String original = transform + """
                Resources:
                  First: {Type: 'AWS::SQS::Queue'}
                  Second:
                    Type: AWS::SQS::Queue
                    DependsOn: [First]
                """;
        createStack(original);
        CfnStackWaits.awaitStatus(cfn, stackId, "CREATE_COMPLETE");
        String invalid = original.replace("[First]", "[First, MissingA, MissingB, MissingA]");
        CloudFormationException error = assertThrows(CloudFormationException.class,
                () -> cfn.updateStack(request -> request.stackName(stackId).templateBody(invalid)));

        assertMissingDependencies(error, "MissingA, MissingB");
        assertEquals(original, cfn.getTemplate(request -> request.stackName(stackId)).templateBody());
    }

    private void createStack(String template) {
        stackId = cfn.createStack(request -> request.stackName(name).templateBody(template)).stackId();
    }

    private static void assertMissingDependencies(CloudFormationException error, String targets) {
        assertEquals(400, error.statusCode());
        assertEquals("ValidationError", error.awsErrorDetails().errorCode());
        assertEquals("Template format error: Unresolved resource dependencies [" + targets
                + "] in the Resources block of the template", error.awsErrorDetails().errorMessage());
    }
}

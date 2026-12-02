package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.RecursiveLoop;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class CloudFormationLambdaRecursionConfigIntegrationTest {

    @Test
    void updatesInPlaceAndResetsOnlyASettingTheTemplateDeclared() {
        String stackName = "recursion-cfn-" + UUID.randomUUID();
        String account = "000000000000";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), account, Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stackName).templateBody(template("Allow", "created")));
            try {
                Stack created = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
                String function = created.outputs().getFirst().outputValue();
                assertSetting(lambda, function, RecursiveLoop.ALLOW);
                Stack updated = CfnStackWaits.updateStack(cfn, stackName,
                        template("Terminate", "updated"), "UPDATE_COMPLETE");
                assertEquals(function, updated.outputs().getFirst().outputValue());
                assertSetting(lambda, function, RecursiveLoop.TERMINATE);

                CfnStackWaits.updateStack(cfn, stackName, template("Allow", "before-removal"), "UPDATE_COMPLETE");
                CfnStackWaits.updateStack(cfn, stackName, template(null, "removed"), "UPDATE_COMPLETE");
                assertSetting(lambda, function, RecursiveLoop.TERMINATE);

                lambda.putFunctionRecursionConfig(r -> r.functionName(function).recursiveLoop(RecursiveLoop.ALLOW));
                CfnStackWaits.updateStack(cfn, stackName, template(null, "description-only"), "UPDATE_COMPLETE");
                assertSetting(lambda, function, RecursiveLoop.ALLOW);
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    private static void assertSetting(LambdaClient client, String function, RecursiveLoop expected) {
        assertEquals(expected, client.getFunctionRecursionConfig(r -> r.functionName(function)).recursiveLoop());
    }

    private static String template(String mode, String description) {
        String setting = mode == null ? "" : "RecursiveLoop: " + mode;
        return """
                Resources:
                  Function:
                    Type: AWS::Lambda::Function
                    Properties:
                      Runtime: nodejs22.x
                      Handler: index.handler
                      Role: arn:aws:iam::000000000000:role/recursion-cfn
                      Code:
                        ZipFile: exports.handler = async () => ({});
                      Description: %s
                      %s
                Outputs:
                  Name:
                    Value: !Ref Function
                """.formatted(description, setting);
    }
}

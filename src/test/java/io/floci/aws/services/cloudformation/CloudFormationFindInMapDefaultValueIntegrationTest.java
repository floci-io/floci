package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationFindInMapDefaultValueIntegrationTest {

    private final String stackName = "find-in-map-default-" + UUID.randomUUID();
    private final String queueName = "find-in-map-default-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private SqsClient sqs;

    @BeforeEach
    void clients() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
        sqs = AwsTestClients.create(SqsClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void cleanup() {
        try {
            CfnStackWaits.deleteStack(cfn, stackName);
        } finally {
            sqs.close();
            cfn.close();
        }
    }

    @Test
    void missingMappingKeysResolveToTheDefaultValue() {
        String template = """
                Parameters:
                  Env:
                    Type: String
                    Default: prod
                Mappings:
                  Sizes:
                    dev:
                      Instance: t3.small
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    Properties:
                      QueueName: !FindInMap [Sizes, !Ref Env, QueueName, {DefaultValue: %s}]
                Outputs:
                  MissingTopLevel:
                    Value: !FindInMap [Sizes, prod, Instance, {DefaultValue: t3.micro}]
                  MissingSecondLevel:
                    Value:
                      Fn::FindInMap: [Sizes, dev, Volume, {DefaultValue: !Sub 'gp3-${Env}'}]
                  Found:
                    Value: !FindInMap [Sizes, dev, Instance, {DefaultValue: t3.micro}]
                  ListDefault:
                    Value: !Join ['|', !FindInMap [Sizes, prod, Zones, {DefaultValue: [a, b]}]]
                """.formatted(queueName);

        Stack stack = CfnStackWaits.createStack(cfn, stackName, template, "CREATE_COMPLETE");

        Map<String, String> outputs = stack.outputs().stream()
                .collect(Collectors.toMap(Output::outputKey, Output::outputValue));
        assertEquals("t3.micro", outputs.get("MissingTopLevel"));
        assertEquals("gp3-prod", outputs.get("MissingSecondLevel"));
        assertEquals("t3.small", outputs.get("Found"));
        assertEquals("a|b", outputs.get("ListDefault"));
        String queueUrl = sqs.getQueueUrl(request -> request.queueName(queueName)).queueUrl();
        assertTrue(queueUrl.endsWith("/" + queueName), queueUrl);
    }
}

package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.SqsQueueAssertions;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.SqsRedrivePolicies.redriveNotAllowed;
import static io.floci.aws.testing.SqsRedrivePolicies.storedRedrivePolicy;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::SQS::Queue} properties end to end through the real SQS service: every mutable property
 * the template declares reaches the queue, and an update that drops one puts it back to its default,
 * because CloudFormation applies the whole template as the desired state.
 */
@QuarkusTest
class CloudFormationSqsQueuePropertiesIntegrationTest {

    @Inject
    SqsService queues;

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String STACK = "cfn-sqs-queue-properties";
    private static final String NO_VALUE_STACK = "cfn-sqs-queue-no-value";
    private static final String SSE_STACK = "cfn-sqs-queue-sse";
    private static final String FIFO_STACK = "cfn-sqs-queue-fifo";
    private static final String FIFO_FALSE_STACK = "cfn-sqs-queue-fifo-false";
    private static final String FIFO_NAME_STACK = "cfn-sqs-queue-fifo-name";
    private static final String FIFO_NO_VALUE_STACK = "cfn-sqs-queue-fifo-no-value";
    private static final String POLICY_STACK = "cfn-sqs-queue-policy-malformed";
    private static final String POLICY_ID_STACK = "cfn-sqs-queue-policy-id";
    private static final String POLICY_REF_STACK = "cfn-sqs-queue-policy-unresolved-ref";
    private static final String POLICY_ROLLBACK_STACK = "cfn-sqs-queue-policy-rollback";
    private static final String POLICY_PARTIAL_STACK = "cfn-sqs-queue-policy-partial";
    private static final String ALLOW_STACK = "cfn-sqs-queue-redrive-allow";
    private static final String ALLOW_ROLLBACK_STACK = "cfn-sqs-queue-redrive-allow-rollback";

    @Test
    void declaredPropertiesReachTheQueueAndDroppedOnesReturnToTheirDefaults() {
        String declared = """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {
                        "VisibilityTimeout": 60,
                        "DelaySeconds": 5,
                        "MessageRetentionPeriod": 86400,
                        "ReceiveMessageWaitTimeSeconds": 10,
                        "RedriveAllowPolicy": {"redrivePermission": "denyAll"}
                      }
                    }
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        cloudFormation(STACK, "CreateStack", declared);
        String queueUrl = XmlParser.extractPairs(describeStacks(STACK, "CREATE_COMPLETE"), "Outputs", "OutputKey",
                "OutputValue").get("QueueUrl");

        Map<String, String> created = queueAttributes(queueUrl);
        assertEquals("60", created.get("VisibilityTimeout"));
        assertEquals("5", created.get("DelaySeconds"));
        assertEquals("86400", created.get("MessageRetentionPeriod"));
        assertEquals("10", created.get("ReceiveMessageWaitTimeSeconds"));
        assertEquals("{\"redrivePermission\":\"denyAll\"}", created.get("RedriveAllowPolicy"));

        String dropped = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"VisibilityTimeout": 45}}
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            String messageId = sqs.sendMessage(request -> request.queueUrl(queueUrl)
                    .messageBody("sent before the stack update").delaySeconds(0)).messageId();

            cloudFormation(STACK, "UpdateStack", dropped);
            describeStacks(STACK, "UPDATE_COMPLETE");

            List<Message> messages = sqs.receiveMessage(request -> request.queueUrl(queueUrl)
                    .waitTimeSeconds(2)).messages();
            assertEquals(List.of(messageId), messages.stream().map(Message::messageId).toList(),
                    "the in-place update must preserve the queued message");
        }

        Map<String, String> updated = queueAttributes(queueUrl);
        assertEquals("45", updated.get("VisibilityTimeout"));
        assertEquals("0", updated.get("DelaySeconds"));
        assertEquals("345600", updated.get("MessageRetentionPeriod"));
        assertEquals("0", updated.get("ReceiveMessageWaitTimeSeconds"));
        assertFalse(updated.containsKey("RedriveAllowPolicy"), "a dropped RedriveAllowPolicy is removed");

        String queueName = queueUrl.substring(queueUrl.lastIndexOf('/') + 1);
        assertEquals(queueUrl, SqsQueueAssertions.queueUrl(queueName));

        CfnStackWaits.deleteStack(STACK, CFN_AUTH);

        SqsQueueAssertions.assertQueueAbsent(queueName);
    }

    @Test
    void deletingAStackAfterItsQueueWasRemovedCompletes() {
        String stackName = "cfn-sqs-removed-" + UUID.randomUUID();
        String template = """
                {
                  "Resources": {"Queue": {"Type": "AWS::SQS::Queue"}},
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            Stack stack = CfnStackWaits.createStack(cfn, stackName, template, "CREATE_COMPLETE");
            try {
                String queueUrl = CfnStackWaits.output(stack, "QueueUrl");
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack.stackId());
            }
        }
    }

    @Test
    void aPropertyAConditionDropsWithNoValueKeepsItsDefault() {
        String template = """
                {
                  "Parameters": {"LongRetention": {"Type": "String", "Default": "%s"}},
                  "Conditions": {"Long": {"Fn::Equals": [{"Ref": "LongRetention"}, "yes"]}},
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {
                        "MessageRetentionPeriod": {"Fn::If": ["Long", 1209600, {"Ref": "AWS::NoValue"}]},
                        "RedriveAllowPolicy": {"Fn::If": ["Long", {"redrivePermission": "denyAll"},
                                {"Ref": "AWS::NoValue"}]}
                      }
                    }
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        cloudFormation(NO_VALUE_STACK, "CreateStack", template.formatted("no"));
        String queueUrl = XmlParser.extractPairs(describeStacks(NO_VALUE_STACK, "CREATE_COMPLETE"), "Outputs",
                "OutputKey", "OutputValue").get("QueueUrl");
        assertEquals("345600", queueAttributes(queueUrl).get("MessageRetentionPeriod"));
        assertFalse(queueAttributes(queueUrl).containsKey("RedriveAllowPolicy"));

        cloudFormation(NO_VALUE_STACK, "UpdateStack", template.formatted("yes"));
        describeStacks(NO_VALUE_STACK, "UPDATE_COMPLETE");
        assertEquals("1209600", queueAttributes(queueUrl).get("MessageRetentionPeriod"));

        cloudFormation(NO_VALUE_STACK, "UpdateStack", template.formatted("no"));
        describeStacks(NO_VALUE_STACK, "UPDATE_COMPLETE");
        assertEquals("345600", queueAttributes(queueUrl).get("MessageRetentionPeriod"));
        assertFalse(queueAttributes(queueUrl).containsKey("RedriveAllowPolicy"));

        cloudFormation(NO_VALUE_STACK, "DeleteStack", null);
    }

    /**
     * Replays the AWS-recorded parity case behind the SqsManagedSseEnabled exception (LocalStack
     * {@code test_update_fifo_queue_remove_all_properties_except_queuename}): an in-place update
     * that drops {@code SqsManagedSseEnabled: false} and the KMS key resets the other properties,
     * clears the key, and leaves SSE-SQS reported as false.
     */
    @Test
    void droppingSqsManagedSseEnabledKeepsTheStoredValueAsAwsDoes() {
        String declared = """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {
                        "QueueName": "cfn-sqs-sse-%s",
                        "DelaySeconds": 13,
                        "SqsManagedSseEnabled": false,
                        "KmsMasterKeyId": "alias/aws/sqs"
                      }
                    }
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        String nameOnly = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "cfn-sqs-sse-%s"}}
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        String suffix = Long.toString(System.nanoTime(), 36);
        cloudFormation(SSE_STACK, "CreateStack", declared.formatted(suffix));
        String queueUrl = XmlParser.extractPairs(describeStacks(SSE_STACK, "CREATE_COMPLETE"), "Outputs",
                "OutputKey", "OutputValue").get("QueueUrl");
        assertEquals("false", queueAttributes(queueUrl).get("SqsManagedSseEnabled"));

        cloudFormation(SSE_STACK, "UpdateStack", nameOnly.formatted(suffix));
        describeStacks(SSE_STACK, "UPDATE_COMPLETE");

        Map<String, String> updated = queueAttributes(queueUrl);
        assertEquals("0", updated.get("DelaySeconds"));
        assertFalse(updated.containsKey("KmsMasterKeyId"), "the dropped KMS key is cleared");
        assertEquals("false", updated.get("SqsManagedSseEnabled"), "AWS keeps the stored value");

        cloudFormation(SSE_STACK, "DeleteStack", null);
    }

    /**
     * The FIFO half of the same AWS-recorded case: a name-only update resets ContentBasedDeduplication
     * to false and keeps DeduplicationScope and FifoThroughputLimit as they were.
     */
    @Test
    void aFifoNameOnlyUpdateKeepsTheThroughputSettingsAsAwsDoes() {
        String declared = """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {
                        "QueueName": "cfn-sqs-fifo-%s.fifo",
                        "FifoQueue": true,
                        "ContentBasedDeduplication": true,
                        "DeduplicationScope": "messageGroup",
                        "FifoThroughputLimit": "perMessageGroupId",
                        "DelaySeconds": 13
                      }
                    }
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        String nameOnly = """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "cfn-sqs-fifo-%s.fifo", "FifoQueue": true}
                    }
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        String suffix = Long.toString(System.nanoTime(), 36);
        cloudFormation(FIFO_STACK, "CreateStack", declared.formatted(suffix));
        String queueUrl = XmlParser.extractPairs(describeStacks(FIFO_STACK, "CREATE_COMPLETE"), "Outputs",
                "OutputKey", "OutputValue").get("QueueUrl");

        cloudFormation(FIFO_STACK, "UpdateStack", nameOnly.formatted(suffix));
        describeStacks(FIFO_STACK, "UPDATE_COMPLETE");

        Map<String, String> updated = queueAttributes(queueUrl);
        assertEquals("0", updated.get("DelaySeconds"));
        assertEquals("false", updated.get("ContentBasedDeduplication"));
        assertEquals("messageGroup", updated.get("DeduplicationScope"));
        assertEquals("perMessageGroupId", updated.get("FifoThroughputLimit"));

        cloudFormation(FIFO_STACK, "DeleteStack", null);
    }

    @Test
    void aStandardQueueDeclaringFifoQueueFalseFailsTheStackAsAwsDoes() {
        String template = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"FifoQueue": false}}
                  }
                }
                """;
        cloudFormation(FIFO_FALSE_STACK, "CreateStack", template);

        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(FIFO_FALSE_STACK, CFN_AUTH);
        assertEquals("ROLLBACK_COMPLETE", state.status(), state.reason());
        assertThat(CfnStackWaits.failedResourceReason(FIFO_FALSE_STACK, CFN_AUTH),
                containsString("Unknown Attribute FifoQueue."));
        cloudFormation(FIFO_FALSE_STACK, "DeleteStack", null);
    }

    @Test
    void aTagTheQueueRefusesMakesNoQueueAndUndoesTheUpdate() {
        String name = "cfn-sqs-tags-" + UUID.randomUUID();
        String template = """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "%s", "VisibilityTimeout": %d, "Tags": [{"Key": "%s", "Value": "%s"}]}
                    }
                  }
                }
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, name, template.formatted(name, 60, "team", "v".repeat(257)),
                    "ROLLBACK_COMPLETE");
            try {
                SqsQueueAssertions.assertQueueAbsent(name);
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }

            CfnStackWaits.createStack(cfn, name, template.formatted(name, 60, "team", "a"), "CREATE_COMPLETE");
            try {
                CfnStackWaits.updateStack(cfn, name, template.formatted(name, 45, "owner", "v".repeat(257)),
                        "UPDATE_ROLLBACK_COMPLETE");

                String queueUrl = SqsQueueAssertions.queueUrl(name);
                assertEquals("60", queueAttributes(queueUrl).get("VisibilityTimeout"));
                assertEquals(Map.of("team", "a"), sqs.listQueueTags(request -> request.queueUrl(queueUrl)).tags());
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    @Test
    void aStandardQueueSavedWithContentBasedDeduplicationTakesAnUpdateThatKeepsIt() {
        String name = "cfn-sqs-saved-" + UUID.randomUUID();
        String template = """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "%s", "VisibilityTimeout": %d%s}
                    }
                  }
                }
                """;
        String declared = ", \"ContentBasedDeduplication\": %b";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, name, template.formatted(name, 60, ""), "CREATE_COMPLETE");
            try {
                savedQueue(name).getAttributes().put("ContentBasedDeduplication", "false");
                String queueUrl = SqsQueueAssertions.queueUrl(name);

                CfnStackWaits.updateStack(cfn, name, template.formatted(name, 45, declared.formatted(false)),
                        "UPDATE_COMPLETE");
                assertEquals("45", queueAttributes(queueUrl).get("VisibilityTimeout"));

                CfnStackWaits.updateStack(cfn, name, template.formatted(name, 30, declared.formatted(true)),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals("45", queueAttributes(queueUrl).get("VisibilityTimeout"));
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    @Test
    void anUpdateThatFailsLaterGivesTheQueueBackTagsItCouldNoLongerGet() {
        String name = "cfn-sqs-saved-tags-" + UUID.randomUUID();
        String template = """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "%s", "Tags": [{"Key": "team", "Value": "%s"}]}
                    }%s
                  }
                }
                """;
        String failing = """
                ,
                    "Later": {
                      "Type": "AWS::SQS::Queue",
                      "DependsOn": "Queue",
                      "Properties": {"FifoQueue": false}
                    }""";
        Map<String, String> saved = Map.of("team", "v".repeat(300), "aws:owner", "me");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, name, template.formatted(name, "a", ""), "CREATE_COMPLETE");
            try {
                savedQueue(name).setTags(saved);

                CfnStackWaits.updateStack(cfn, name, template.formatted(name, "b", failing),
                        "UPDATE_ROLLBACK_COMPLETE");

                String queueUrl = SqsQueueAssertions.queueUrl(name);
                assertEquals(saved, sqs.listQueueTags(request -> request.queueUrl(queueUrl)).tags());
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    /** The queue as the store holds it, to give it what an earlier version could save. */
    private Queue savedQueue(String name) {
        return queues.listQueues(name, "us-east-1").getFirst();
    }

    @Test
    void aFifoQueueNameWithoutFifoQueueFailsTheStackAsAwsDoes() {
        String template = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "cfn-sqs-no-flag-%s.fifo"}}
                  }
                }
                """;
        cloudFormation(FIFO_NAME_STACK, "CreateStack", template.formatted(Long.toString(System.nanoTime(), 36)));
        try {
            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(FIFO_NAME_STACK, CFN_AUTH);
            assertEquals("ROLLBACK_COMPLETE", state.status(), state.reason());
            assertEquals("Can only include alphanumeric characters, hyphens, or underscores. 1 to 80 in length",
                    CfnStackWaits.failedResourceReason(FIFO_NAME_STACK, CFN_AUTH));
        } finally {
            cloudFormation(FIFO_NAME_STACK, "DeleteStack", null);
        }
    }

    @Test
    void aFifoQueueAConditionDropsWithNoValueLeavesAStandardQueue() {
        String template = """
                {
                  "Conditions": {"Fifo": {"Fn::Equals": ["yes", "no"]}},
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"FifoQueue": {"Fn::If": ["Fifo", true, {"Ref": "AWS::NoValue"}]}}
                    }
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        cloudFormation(FIFO_NO_VALUE_STACK, "CreateStack", template);
        String queueUrl = XmlParser.extractPairs(describeStacks(FIFO_NO_VALUE_STACK, "CREATE_COMPLETE"), "Outputs",
                "OutputKey", "OutputValue").get("QueueUrl");

        assertFalse(queueAttributes(queueUrl).containsKey("FifoQueue"));
        cloudFormation(FIFO_NO_VALUE_STACK, "DeleteStack", null);
    }

    @Test
    void aMalformedQueuePolicyDocumentRollsTheUpdateBackAndKeepsThePolicy() {
        String template = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue"},
                    "Policy": {
                      "Type": "AWS::SQS::QueuePolicy",
                      "Properties": {"Queues": [{"Ref": "Queue"}], "PolicyDocument": "%s"}
                    }
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        cloudFormation(POLICY_STACK, "CreateStack", template.formatted("{\\\"Statement\\\":[]}"));
        String queueUrl = XmlParser.extractPairs(describeStacks(POLICY_STACK, "CREATE_COMPLETE"), "Outputs",
                "OutputKey", "OutputValue").get("QueueUrl");

        cloudFormation(POLICY_STACK, "UpdateStack", template.formatted("{\\\"Statement\\\":["));
        describeStacks(POLICY_STACK, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("{\"Statement\":[]}", queueAttributes(queueUrl).get("Policy"));
        cloudFormation(POLICY_STACK, "DeleteStack", null);
    }

    @Test
    void aQueuePolicyDocumentWithAnUndeclaredRefFailsTheUpdateAndKeepsThePolicy() {
        String template = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue"},
                    "Policy": {
                      "Type": "AWS::SQS::QueuePolicy",
                      "Properties": {
                        "Queues": [{"Ref": "Queue"}],
                        "PolicyDocument": {"Id": {"Ref": "%s"}, "Statement": []}
                      }
                    }
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        cloudFormation(POLICY_REF_STACK, "CreateStack", template.formatted("Queue"));
        String queueUrl = XmlParser.extractPairs(describeStacks(POLICY_REF_STACK, "CREATE_COMPLETE"), "Outputs",
                "OutputKey", "OutputValue").get("QueueUrl");
        String resolvedPolicy = "{\"Id\":\"" + queueUrl + "\",\"Statement\":[]}";
        assertEquals(resolvedPolicy, queueAttributes(queueUrl).get("Policy"));

        CfnRequests.cfn("UpdateStack", POLICY_REF_STACK)
            .header("Authorization", CFN_AUTH)
            .formParam("TemplateBody", template.formatted("MissingResource"))
        .when().post("/").then().statusCode(400)
            .body(containsString("Template format error: Unresolved resource dependencies [MissingResource]"
                    + " in the Resources block of the template"));
        describeStacks(POLICY_REF_STACK, "CREATE_COMPLETE");

        assertEquals(resolvedPolicy, queueAttributes(queueUrl).get("Policy"));
        cloudFormation(POLICY_REF_STACK, "DeleteStack", null);
    }

    @Test
    void aQueuePolicyIdIsItsPhysicalIdAndSurvivesAnUpdate() {
        String template = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue"},
                    "Policy": {
                      "Type": "AWS::SQS::QueuePolicy",
                      "Properties": {"Queues": [{"Ref": "Queue"}], "PolicyDocument": {"Version": "%s"}}
                    }
                  },
                  "Outputs": {
                    "PolicyId": {"Value": {"Fn::GetAtt": ["Policy", "Id"]}},
                    "PolicyRef": {"Value": {"Ref": "Policy"}}
                  }
                }
                """;
        cloudFormation(POLICY_ID_STACK, "CreateStack", template.formatted("2008-10-17"));
        Map<String, String> created = XmlParser.extractPairs(describeStacks(POLICY_ID_STACK, "CREATE_COMPLETE"),
                "Outputs", "OutputKey", "OutputValue");

        cloudFormation(POLICY_ID_STACK, "UpdateStack", template.formatted("2012-10-17"));
        Map<String, String> updated = XmlParser.extractPairs(describeStacks(POLICY_ID_STACK, "UPDATE_COMPLETE"),
                "Outputs", "OutputKey", "OutputValue");

        assertTrue(created.get("PolicyId").startsWith("queue-policy-"), created.get("PolicyId"));
        assertEquals(created.get("PolicyRef"), created.get("PolicyId"));
        assertEquals(created.get("PolicyId"), updated.get("PolicyId"));
        assertEquals(updated.get("PolicyRef"), updated.get("PolicyId"));
        cloudFormation(POLICY_ID_STACK, "DeleteStack", null);
    }

    @Test
    void aCompletedQueuePolicyUpdateIsRolledBackWhenALaterResourceFails() {
        String template = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue"},
                    "Policy": {
                      "Type": "AWS::SQS::QueuePolicy",
                      "Properties": {"Queues": [{"Ref": "Queue"}], "PolicyDocument": {"Version": "%s"}}
                    }%s
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        String later = """
                ,
                    "Later": {
                      "Type": "AWS::SQS::Queue",
                      "DependsOn": "Policy",
                      "Properties": {"FifoQueue": false}
                    }""";
        cloudFormation(POLICY_ROLLBACK_STACK, "CreateStack", template.formatted("2008-10-17", ""));
        String queueUrl = XmlParser.extractPairs(describeStacks(POLICY_ROLLBACK_STACK, "CREATE_COMPLETE"), "Outputs",
                "OutputKey", "OutputValue").get("QueueUrl");

        cloudFormation(POLICY_ROLLBACK_STACK, "UpdateStack", template.formatted("2012-10-17", later));
        describeStacks(POLICY_ROLLBACK_STACK, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("{\"Version\":\"2008-10-17\"}", queueAttributes(queueUrl).get("Policy"));
        cloudFormation(POLICY_ROLLBACK_STACK, "DeleteStack", null);
    }

    @Test
    void aQueuePolicyUpdateThatFailsOnALaterQueueRestoresTheQueueItWrote() {
        String template = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue"},
                    "Policy": {
                      "Type": "AWS::SQS::QueuePolicy",
                      "Properties": {"Queues": [{"Ref": "Queue"}%s], "PolicyDocument": {"Version": "%s"}}
                    }
                  },
                  "Outputs": {"QueueUrl": {"Value": {"Ref": "Queue"}}}
                }
                """;
        cloudFormation(POLICY_PARTIAL_STACK, "CreateStack", template.formatted("", "2008-10-17"));
        String queueUrl = XmlParser.extractPairs(describeStacks(POLICY_PARTIAL_STACK, "CREATE_COMPLETE"), "Outputs",
                "OutputKey", "OutputValue").get("QueueUrl");

        cloudFormation(POLICY_PARTIAL_STACK, "UpdateStack", template.formatted(
                ", \"http://localhost:4566/000000000000/cfn-sqs-queue-policy-partial-missing\"", "2012-10-17"));
        describeStacks(POLICY_PARTIAL_STACK, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("{\"Version\":\"2008-10-17\"}", queueAttributes(queueUrl).get("Policy"));
        cloudFormation(POLICY_PARTIAL_STACK, "DeleteStack", null);
    }

    @Test
    void aSourceItsDeadLetterQueueDoesNotAllowFailsTheStack() {
        String template = """
                {
                  "Resources": {
                    "Dlq": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {
                        "QueueName": "cfn-sqs-allow-dlq",
                        "RedriveAllowPolicy": {
                          "redrivePermission": "byQueue",
                          "sourceQueueArns": [
                            {"Fn::Sub": "arn:${AWS::Partition}:sqs:${AWS::Region}:${AWS::AccountId}:%s"}
                          ]
                        }
                      }
                    },
                    "Source": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {
                        "QueueName": "cfn-sqs-allow-source",
                        "RedrivePolicy": {
                          "deadLetterTargetArn": {"Fn::GetAtt": ["Dlq", "Arn"]},
                          "maxReceiveCount": 2
                        }
                      }
                    }
                  }
                }
                """;
        String dlqArn = "arn:aws:sqs:us-east-1:000000000000:cfn-sqs-allow-dlq";

        cloudFormation(ALLOW_STACK, "CreateStack", template.formatted("another-queue"));
        try {
            CfnStackWaits.awaitStatus(ALLOW_STACK, "ROLLBACK_COMPLETE", CFN_AUTH);
            assertThat(CfnStackWaits.failedResourceReason(ALLOW_STACK, CFN_AUTH),
                    containsString(redriveNotAllowed(dlqArn, 2)));
            SqsQueueAssertions.assertQueueAbsent("cfn-sqs-allow-source");
        } finally {
            CfnStackWaits.deleteStack(ALLOW_STACK, CFN_AUTH);
        }

        cloudFormation(ALLOW_STACK, "CreateStack", template.formatted("cfn-sqs-allow-source"));
        try {
            CfnStackWaits.awaitStatus(ALLOW_STACK, "CREATE_COMPLETE", CFN_AUTH);
            assertEquals(storedRedrivePolicy(dlqArn, 2),
                    queueAttributes(SqsQueueAssertions.queueUrl("cfn-sqs-allow-source")).get("RedrivePolicy"));
        } finally {
            CfnStackWaits.deleteStack(ALLOW_STACK, CFN_AUTH);
        }
    }

    @Test
    void anUpdateThatClosedTheDeadLetterQueueIsRolledBackWithItsSource() {
        String template = """
                {
                  "Resources": {
                    "Dlq": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"RedriveAllowPolicy": {"redrivePermission": "%s"}}
                    },
                    "Source": {
                      "Type": "AWS::SQS::Queue",
                      "DependsOn": "Dlq",
                      "Properties": {%s}
                    }%s
                  },
                  "Outputs": {
                    "DlqArn": {"Value": {"Fn::GetAtt": ["Dlq", "Arn"]}},
                    "DlqUrl": {"Value": {"Ref": "Dlq"}},
                    "SourceUrl": {"Value": {"Ref": "Source"}}
                  }
                }
                """;
        String redrive = """
                "RedrivePolicy": {"deadLetterTargetArn": {"Fn::GetAtt": ["Dlq", "Arn"]}, "maxReceiveCount": 2}""";
        String failing = """
                ,
                    "Later": {
                      "Type": "AWS::SQS::Queue",
                      "DependsOn": "Source",
                      "Properties": {"FifoQueue": false}
                    }""";
        cloudFormation(ALLOW_ROLLBACK_STACK, "CreateStack", template.formatted("allowAll", redrive, ""));
        try {
            Map<String, String> outputs = XmlParser.extractPairs(
                    describeStacks(ALLOW_ROLLBACK_STACK, "CREATE_COMPLETE"), "Outputs", "OutputKey", "OutputValue");

            cloudFormation(ALLOW_ROLLBACK_STACK, "UpdateStack", template.formatted("denyAll", "", failing));
            describeStacks(ALLOW_ROLLBACK_STACK, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("{\"redrivePermission\":\"allowAll\"}",
                    queueAttributes(outputs.get("DlqUrl")).get("RedriveAllowPolicy"));
            assertEquals(storedRedrivePolicy(outputs.get("DlqArn"), 2),
                    queueAttributes(outputs.get("SourceUrl")).get("RedrivePolicy"));
        } finally {
            CfnStackWaits.deleteStack(ALLOW_ROLLBACK_STACK, CFN_AUTH);
        }
    }

    private static void cloudFormation(String stack, String action, String templateBody) {
        if (templateBody == null) {
            given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", stack)
            .when().post("/").then().statusCode(200);
            return;
        }
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stack)
            .formParam("TemplateBody", templateBody)
        .when().post("/").then().statusCode(200);
    }

    private static String describeStacks(String stack, String expectedStatus) {
        CfnStackWaits.awaitStatus(stack, expectedStatus, CFN_AUTH);
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stack)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
    }

    private static Map<String, String> queueAttributes(String queueUrl) {
        String xml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueAttributes")
            .formParam("QueueUrl", queueUrl)
            .formParam("AttributeName.1", "All")
        .when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(xml, "Attribute", "Name", "Value");
    }
}

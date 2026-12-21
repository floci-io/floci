package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishBatchRequestEntry;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SnsCrossAccountPublishIntegrationTest {

    private static final String OWNER = "730000000011";
    private static final String CALLER = "730000000012";

    @Test
    void publishAndPublishBatchToAnotherAccountsTopicReachTheOwnersSubscribers() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), OWNER, Region.US_EAST_1);
             SqsClient ownerSqs = AwsTestClients.create(SqsClient.builder(), OWNER, Region.US_EAST_1);
             SnsClient callerSns = AwsTestClients.create(SnsClient.builder(), CALLER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-" + suffix)).topicArn();
            String queueUrl = ownerSqs.createQueue(r -> r.queueName("xacct-" + suffix)).queueUrl();
            String queueArn = ownerSqs.getQueueAttributes(r -> r.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            ownerSns.subscribe(r -> r.topicArn(topicArn).protocol("sqs").endpoint(queueArn)
                    .attributes(Map.of("RawMessageDelivery", "true")));

            callerSns.publish(r -> r.topicArn(topicArn).message("single"));
            callerSns.publishBatch(r -> r.topicArn(topicArn).publishBatchRequestEntries(
                    PublishBatchRequestEntry.builder().id("1").message("batched").build()));

            List<String> bodies = ownerSqs.receiveMessage(r -> r.queueUrl(queueUrl).maxNumberOfMessages(10)
                    .waitTimeSeconds(2)).messages().stream().map(Message::body).sorted().toList();
            assertEquals(List.of("batched", "single"), bodies);
            assertTrue(ownerSns.listTopics().topics().stream().anyMatch(t -> t.topicArn().equals(topicArn)));
        }
    }
}

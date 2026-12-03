package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SnsCrossAccountSubscribeIntegrationTest {

    private static final String TOPIC_OWNER = "730000000021";
    private static final String SUBSCRIBER = "730000000022";

    @Test
    void anotherAccountCanSubscribeItsQueueToATopicAndReceiveWhatTheOwnerPublishes() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SqsClient subscriberSqs = AwsTestClients.create(SqsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-sub-" + suffix)).topicArn();
            String queueUrl = subscriberSqs.createQueue(r -> r.queueName("xacct-sub-" + suffix)).queueUrl();
            String queueArn = subscriberSqs.getQueueAttributes(r -> r.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);

            String subscriptionArn = subscriberSns.subscribe(r -> r.topicArn(topicArn).protocol("sqs")
                    .endpoint(queueArn).attributes(Map.of("RawMessageDelivery", "true"))).subscriptionArn();
            ownerSns.publish(r -> r.topicArn(topicArn).message("from-the-owner"));

            List<String> bodies = subscriberSqs.receiveMessage(r -> r.queueUrl(queueUrl).maxNumberOfMessages(10)
                    .waitTimeSeconds(2)).messages().stream().map(Message::body).toList();
            assertEquals(List.of("from-the-owner"), bodies);
            assertEquals(List.of(subscriptionArn), ownerSns.listSubscriptionsByTopic(r -> r.topicArn(topicArn))
                    .subscriptions().stream().map(s -> s.subscriptionArn()).toList());
        }
    }
}

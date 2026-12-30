package io.floci.aws.services.sns;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsSqsSubscriptionDlqIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BASE_URL = "http://localhost:4566";

    private SnsService snsService;
    private SqsService sqsService;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        sqsService = SqsServiceFactory.createInMemory(BASE_URL, regionResolver);
        snsService = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                regionResolver, sqsService, null);
    }

    @Test
    void publish_routesExhaustedDeliveryToSubscriptionDlq() throws Exception {
        String dlqName = "sns-subscription-dlq";
        String dlqArn = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + dlqName;
        String dlqUrl = BASE_URL + "/" + ACCOUNT + "/" + dlqName;
        sqsService.createQueue(dlqName, null, REGION);

        Topic topic = snsService.createTopic("sns-dlq-topic", null, null, REGION);
        String unavailableQueueArn = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":unavailable-queue";
        Subscription subscription = snsService.subscribe(
                topic.getTopicArn(), "sqs", unavailableQueueArn, REGION, Map.of());
        snsService.setSubscriptionAttribute(subscription.getSubscriptionArn(), "RedrivePolicy",
                "{\"deadLetterTargetArn\":\"" + dlqArn + "\"}", REGION);

        String publishMessageId = snsService.publish(topic.getTopicArn(), null,
                "synthetic-payload", "synthetic-subject", REGION);

        assertNotNull(publishMessageId);
        List<Message> deadLetterMessages = sqsService.receiveMessage(dlqUrl, 1, 30, 0, REGION);
        assertEquals(1, deadLetterMessages.size());
        assertNull(deadLetterMessages.getFirst().getDeadLetterQueueSourceArn());
        JsonNode envelope = JacksonConfig.jsonMapper().readTree(deadLetterMessages.getFirst().getBody());
        assertEquals("Notification", envelope.path("Type").asString());
        assertEquals(publishMessageId, envelope.path("MessageId").asString());
        assertEquals(topic.getTopicArn(), envelope.path("TopicArn").asString());
        assertEquals("synthetic-payload", envelope.path("Message").asString());
        assertEquals("synthetic-subject", envelope.path("Subject").asString());
        assertTrue(sqsService.receiveMessage(dlqUrl, 1, 30, 0, REGION).isEmpty(),
                "The notification should appear only once in the subscription DLQ");
    }

    @Test
    void publish_routesStandardTopicNotificationToFifoSubscriptionDlq() throws Exception {
        String dlqName = "sns-subscription-dlq.fifo";
        String dlqArn = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + dlqName;
        String dlqUrl = BASE_URL + "/" + ACCOUNT + "/" + dlqName;
        sqsService.createQueue(dlqName, Map.of("FifoQueue", "true"), REGION);

        Topic topic = snsService.createTopic("sns-standard-topic", null, null, REGION);
        Subscription subscription = snsService.subscribe(topic.getTopicArn(), "sqs",
                "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":unavailable-fifo-source.fifo", REGION, Map.of());
        snsService.setSubscriptionAttribute(subscription.getSubscriptionArn(), "RedrivePolicy",
                "{\"deadLetterTargetArn\":\"" + dlqArn + "\"}", REGION);

        String publishMessageId = snsService.publish(topic.getTopicArn(), null,
                "synthetic-payload", null, REGION);

        List<Message> deadLetterMessages = sqsService.receiveMessage(dlqUrl, 1, 30, 0, REGION);
        assertEquals(1, deadLetterMessages.size());
        Message deadLetter = deadLetterMessages.getFirst();
        JsonNode envelope = JacksonConfig.jsonMapper().readTree(deadLetter.getBody());
        assertEquals(publishMessageId, deadLetter.getMessageGroupId());
        assertNotNull(deadLetter.getMessageDeduplicationId());
        assertEquals(publishMessageId, envelope.path("MessageId").asString());
    }

    @Test
    void publish_keepsBothFailedSubscriptionsInSharedFifoDlq() throws Exception {
        String dlqName = "shared-subscription-dlq.fifo";
        String dlqArn = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + dlqName;
        String dlqUrl = BASE_URL + "/" + ACCOUNT + "/" + dlqName;
        sqsService.createQueue(dlqName, Map.of("FifoQueue", "true"), REGION);

        Topic topic = snsService.createTopic("shared-dlq-topic", null, null, REGION);
        for (String endpoint : List.of("missing-subscription-a", "missing-subscription-b")) {
            Subscription subscription = snsService.subscribe(topic.getTopicArn(), "sqs",
                    "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + endpoint, REGION, Map.of());
            snsService.setSubscriptionAttribute(subscription.getSubscriptionArn(), "RedrivePolicy",
                    "{\"deadLetterTargetArn\":\"" + dlqArn + "\"}", REGION);
        }

        String publishMessageId = snsService.publish(topic.getTopicArn(), null, "payload", null, REGION);

        List<Message> deadLetters = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION);
        assertEquals(2, deadLetters.size());
        assertEquals(publishMessageId, deadLetters.get(0).getMessageGroupId());
        assertEquals(publishMessageId, deadLetters.get(1).getMessageGroupId());
        assertNotEquals(deadLetters.get(0).getMessageDeduplicationId(),
                deadLetters.get(1).getMessageDeduplicationId());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        for (Message deadLetter : deadLetters) {
            assertEquals(publishMessageId, mapper.readTree(deadLetter.getBody()).path("MessageId").asString());
        }
    }
}

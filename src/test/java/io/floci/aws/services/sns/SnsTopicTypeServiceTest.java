package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SqsFifoQueues;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** SetTopicAttributes cannot turn a FIFO topic into a standard one, or the other way round. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsTopicTypeServiceTest {

    private static final String REGION = "us-east-1";

    private final RegionResolver regionResolver = new RegionResolver(REGION, "000000000000");
    private final SqsService sqs = SqsServiceFactory.createInMemory("http://localhost:4566", regionResolver);
    private final InMemoryStorage<String, Topic> topics = new InMemoryStorage<>();
    private final SnsService sns = openService();

    @ParameterizedTest
    @ValueSource(strings = {"false", "FALSE", "yes", ""})
    void aFifoTopicCannotBecomeStandard(String fifoTopic) {
        String topicArn = createTopic("orders.fifo", Map.of("FifoTopic", "true"));

        assertSetRefusedAndNothingStored(sns, topicArn, fifoTopic, SnsTopicTypeRefusals.TYPE_CHANGE);

        assertPublishesAsFifo(sns, topicArn);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false", ""})
    void aStandardTopicHasNoFifoTopicAttribute(String fifoTopic) {
        String topicArn = createTopic("orders", Map.of());

        assertSetRefusedAndNothingStored(sns, topicArn, fifoTopic, SnsTopicTypeRefusals.UNKNOWN_ATTRIBUTE);

        assertFalse(sns.getTopicAttributes(topicArn, REGION).containsKey("FifoTopic"));
        publish(sns, topicArn, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "TRUE"})
    void aFifoTopicTakesFifoTopicTrueAndStaysFifo(String fifoTopic) {
        String topicArn = createTopic("orders.fifo", Map.of("FifoTopic", "true"));

        sns.setTopicAttributes(topicArn, "FifoTopic", fifoTopic, REGION);

        assertPublishesAsFifo(sns, topicArn);
    }

    /** Earlier Floci versions stored the value, which made the topic publish as a standard one. */
    @Test
    void aFifoTopicStoredWithFifoTopicFalsePublishesAsStandardUntilFifoTopicIsSetToTrue() {
        String topicArn = createTopic("legacy.fifo", Map.of("FifoTopic", "true"));
        SnsService reopened = reopenWithStoredFifoTopic("false");

        assertEquals("false", reopened.getTopicAttributes(topicArn, REGION).get("FifoTopic"));
        publish(reopened, topicArn, null);

        reopened.setTopicAttributes(topicArn, "FifoTopic", "true", REGION);
        assertPublishesAsFifo(reopened, topicArn);
    }

    /** The other way round, the stored value makes the topic demand a group, and only a new topic is without it. */
    @Test
    void aStandardTopicStoredWithFifoTopicTrueKeepsDemandingAGroup() {
        String topicArn = createTopic("legacy", Map.of());
        SnsService reopened = reopenWithStoredFifoTopic("true");

        assertSetRefusedAndNothingStored(reopened, topicArn, "false", SnsTopicTypeRefusals.UNKNOWN_ATTRIBUTE);
        assertPublishesAsFifo(reopened, topicArn);
    }

    /** Edits the one stored topic, as an earlier version left it, and opens a new service on the store. */
    private SnsService reopenWithStoredFifoTopic(String fifoTopic) {
        topics.scan(key -> true).getFirst().getAttributes().put("FifoTopic", fifoTopic);
        return openService();
    }

    private SnsService openService() {
        return new SnsService(topics, new InMemoryStorage<>(), regionResolver, sqs, null);
    }

    private String createTopic(String name, Map<String, String> attributes) {
        return sns.createTopic(name, attributes, null, REGION).getTopicArn();
    }

    private static void assertSetRefusedAndNothingStored(SnsService service, String topicArn, String fifoTopic,
                                                         String message) {
        Map<String, String> before = service.getTopicAttributes(topicArn, REGION);

        assertInvalidParameter(message, () -> service.setTopicAttributes(topicArn, "FifoTopic", fifoTopic, REGION));

        assertEquals(before, service.getTopicAttributes(topicArn, REGION));
    }

    /** The topic reports FifoTopic=true, demands a MessageGroupId and delivers a grouped message to a FIFO queue. */
    private void assertPublishesAsFifo(SnsService service, String topicArn) {
        assertEquals("true", service.getTopicAttributes(topicArn, REGION).get("FifoTopic"));
        String queueUrl = SqsFifoQueues.create(sqs, "subscriber.fifo", REGION).getQueueUrl();
        String queueArn = sqs.getQueueAttributes(queueUrl, List.of("QueueArn"), REGION).get("QueueArn");
        service.subscribe(topicArn, "sqs", queueArn, REGION, Map.of("RawMessageDelivery", "true"));

        assertInvalidParameter(SnsTopicTypeRefusals.GROUP_REQUIRED, () -> publish(service, topicArn, null));
        publish(service, topicArn, "group");

        List<Message> delivered = sqs.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(List.of("body group"),
                delivered.stream().map(m -> m.getBody() + " " + m.getMessageGroupId()).toList());
    }

    private static void publish(SnsService service, String topicArn, String group) {
        service.publish(topicArn, null, null, "body", null, null, group, group == null ? null : "dedup", REGION);
    }

    private static void assertInvalidParameter(String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals("InvalidParameter", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        assertEquals(400, refused.getHttpStatus());
    }
}

package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.NotFoundException;
import software.amazon.awssdk.services.sns.model.Subscription;
import software.amazon.awssdk.services.sns.model.Tag;
import software.amazon.awssdk.services.sns.model.Topic;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request naming another account's topic by its ARN acts on that topic, in its owner's account, for each action the
 * Amazon SNS developer guide's "Valid Amazon SNS policy actions" table says a topic policy grants, as Publish and
 * Subscribe do, and for the tag calls, whose member is "The ARN of the topic" they tag: the caller's own topic of the
 * same name is not what it reads or changes.
 */
@QuarkusTest
class SnsCrossAccountTopicIntegrationTest {

    private static final String OWNER = "730000000021";
    private static final String CALLER = "730000000022";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aRequestNamingAnotherAccountsTopicActsOnThatTopic() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), OWNER, Region.US_EAST_1);
             SnsClient callerSns = AwsTestClients.create(SnsClient.builder(), CALLER, Region.US_EAST_1)) {
            String name = "xacct-manage-" + UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name(name).attributes(Map.of("DisplayName", "owner's"))
                    .tags(Tag.builder().key("team").value("owner").build())).topicArn();
            cleanup.register(() -> deleteTopic(OWNER, topicArn));
            String ownArn = callerSns.createTopic(r -> r.name(name).attributes(Map.of("DisplayName", "caller's")))
                    .topicArn();
            cleanup.register(() -> deleteTopic(CALLER, ownArn));
            ownerSns.subscribe(r -> r.topicArn(topicArn).protocol("email").endpoint("owner@example.com"));

            Map<String, String> read = callerSns.getTopicAttributes(r -> r.topicArn(topicArn)).attributes();
            assertEquals(OWNER, read.get("Owner"));
            assertEquals("owner's", read.get("DisplayName"));

            callerSns.setTopicAttributes(r -> r.topicArn(topicArn).attributeName("DisplayName")
                    .attributeValue("set by the caller"));
            assertEquals("set by the caller",
                    ownerSns.getTopicAttributes(r -> r.topicArn(topicArn)).attributes().get("DisplayName"));
            assertEquals("caller's",
                    callerSns.getTopicAttributes(r -> r.topicArn(ownArn)).attributes().get("DisplayName"));

            callerSns.addPermission(r -> r.topicArn(topicArn).label("from-the-caller").awsAccountIds(CALLER)
                    .actionNames("Publish"));
            assertTrue(ownerSns.getTopicAttributes(r -> r.topicArn(topicArn)).attributes().get("Policy")
                    .contains("from-the-caller"));
            assertFalse(callerSns.getTopicAttributes(r -> r.topicArn(ownArn)).attributes().get("Policy")
                    .contains("from-the-caller"));
            callerSns.removePermission(r -> r.topicArn(topicArn).label("from-the-caller"));
            assertFalse(ownerSns.getTopicAttributes(r -> r.topicArn(topicArn)).attributes().get("Policy")
                    .contains("from-the-caller"));

            assertEquals(List.of("owner@example.com"), callerSns.listSubscriptionsByTopic(r -> r.topicArn(topicArn))
                    .subscriptions().stream().map(Subscription::endpoint).toList());
            assertEquals(List.of(Tag.builder().key("team").value("owner").build()),
                    callerSns.listTagsForResource(r -> r.resourceArn(topicArn)).tags());

            Tag stage = Tag.builder().key("stage").value("tagged by the caller").build();
            callerSns.tagResource(r -> r.resourceArn(topicArn).tags(stage));
            assertTrue(ownerSns.listTagsForResource(r -> r.resourceArn(topicArn)).tags().contains(stage));
            assertEquals(List.of(), callerSns.listTagsForResource(r -> r.resourceArn(ownArn)).tags());
            callerSns.untagResource(r -> r.resourceArn(topicArn).tagKeys("stage"));
            assertEquals(List.of(Tag.builder().key("team").value("owner").build()),
                    ownerSns.listTagsForResource(r -> r.resourceArn(topicArn)).tags());

            callerSns.deleteTopic(r -> r.topicArn(topicArn));
            assertThrows(NotFoundException.class, () -> ownerSns.getTopicAttributes(r -> r.topicArn(topicArn)));
            assertTrue(callerSns.listTopics().topics().stream().map(Topic::topicArn).toList().contains(ownArn));
        }
    }

    /** Deletes the topic as {@code account}, with a client of its own, as the test's clients are closed by then. */
    private static void deleteTopic(String account, String topicArn) {
        try (SnsClient sns = AwsTestClients.create(SnsClient.builder(), account, Region.US_EAST_1)) {
            sns.deleteTopic(r -> r.topicArn(topicArn));
        }
    }
}

package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Tag;

import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.SnsTopicTemplates.topic;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code Tags} of an {@code AWS::SNS::Topic}. */
@QuarkusTest
class SnsTopicTagsCfnIntegrationTest {

    private static final String TEAM_AND_ENV = """
            "Tags": [{"Key": "team", "Value": "core"}, {"Key": "env", "Value": "dev"}]""";
    private static final String TEAM_CHANGED = """
            "Tags": [{"Key": "team", "Value": "platform"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("sns-tags");

    @Test
    void tagsAreCreatedChangedAndDroppedInPlaceKeepingTheOnesAddedOutside() {
        SnsClient sns = stack.client(SnsClient.builder());
        String arn = CfnStackWaits.output(stack.create(topic(TEAM_AND_ENV, false)), "Arn");
        assertEquals(Map.of("team", "core", "env", "dev"), tags(sns, arn));
        tagOutsideTheStack(sns, arn);

        assertEquals(arn, CfnStackWaits.output(stack.update(topic(TEAM_CHANGED, false), "UPDATE_COMPLETE"), "Arn"));
        assertEquals(Map.of("team", "platform", "owner", "ops"), tags(sns, arn));

        stack.update(topic("", false), "UPDATE_COMPLETE");
        assertEquals(Map.of("owner", "ops"), tags(sns, arn));
    }

    @Test
    void aRollbackRestoresTheTagsAndWhichOnesTheStackOwns() {
        SnsClient sns = stack.client(SnsClient.builder());
        String arn = CfnStackWaits.output(stack.create(topic(TEAM_AND_ENV, false)), "Arn");
        tagOutsideTheStack(sns, arn);

        String takesOverOwner = """
                "Tags": [{"Key": "team", "Value": "platform"}, {"Key": "owner", "Value": "stack"}]""";
        stack.update(topic(takesOverOwner, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("team", "core", "env", "dev", "owner", "ops"), tags(sns, arn));

        stack.update(topic("", false), "UPDATE_COMPLETE");
        assertEquals(Map.of("owner", "ops"), tags(sns, arn));
    }

    @Test
    void aReplacementCarriesTheTagsAndItsRollbackKeepsTheFirstTopics() {
        SnsClient sns = stack.client(SnsClient.builder());
        String first = CfnStackWaits.output(stack.create(topic(TEAM_AND_ENV, false)), "Arn");
        String renamed = "\"TopicName\": \"" + stack.name() + "-renamed\", " + TEAM_CHANGED;

        stack.update(topic(renamed, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("team", "core", "env", "dev"), tags(sns, first));

        String second = CfnStackWaits.output(stack.update(topic(renamed, false), "UPDATE_COMPLETE"), "Arn");
        assertNotEquals(first, second);
        assertEquals(Map.of("team", "platform"), tags(sns, second));
    }

    private static void tagOutsideTheStack(SnsClient sns, String arn) {
        sns.tagResource(r -> r.resourceArn(arn).tags(Tag.builder().key("owner").value("ops").build()));
    }

    private static Map<String, String> tags(SnsClient sns, String arn) {
        return sns.listTagsForResource(r -> r.resourceArn(arn)).tags().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }
}

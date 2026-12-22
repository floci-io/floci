package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class SnsTopicKmsKeyCfnIntegrationTest {

    private static final String ORDERS_KEY = "\"KmsMasterKeyId\": \"alias/orders\"";
    private static final String KEY = "KmsMasterKeyId";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("sns-key");

    @Test
    void topicKeyMatchesDirectCreationAndChangesInPlace() {
        SnsClient sns = stack.client(SnsClient.builder());
        String key = "alias/aws/sns";
        String direct = sns.createTopic(r -> r.name(stack.name()).attributes(Map.of(KEY, key))).topicArn();
        try {
            assertEquals(key, sns.getTopicAttributes(r -> r.topicArn(direct)).attributes().get(KEY));
            String arn = CfnStackWaits.output(stack.create(template("\"KmsMasterKeyId\": \"alias/aws/sns\"", false)), "Arn");
            assertEquals(key, sns.getTopicAttributes(r -> r.topicArn(arn)).attributes().get(KEY));

            assertEquals(arn, CfnStackWaits.output(stack.update(template(ORDERS_KEY, false), "UPDATE_COMPLETE"), "Arn"));
            assertEquals("alias/orders", sns.getTopicAttributes(r -> r.topicArn(arn)).attributes().get(KEY));

            stack.update(template("", false), "UPDATE_COMPLETE");
            assertFalse(sns.getTopicAttributes(r -> r.topicArn(arn)).attributes().containsKey(KEY));
        } finally {
            sns.deleteTopic(r -> r.topicArn(direct));
        }
    }

    @Test
    void rollbackRestoresThePreviousKeyOrItsAbsence() {
        SnsClient sns = stack.client(SnsClient.builder());
        String arn = CfnStackWaits.output(stack.create(template("", false)), "Arn");
        stack.update(template(ORDERS_KEY, true), "UPDATE_ROLLBACK_COMPLETE");
        assertFalse(sns.getTopicAttributes(r -> r.topicArn(arn)).attributes().containsKey(KEY));

        stack.update(template(ORDERS_KEY, false), "UPDATE_COMPLETE");
        stack.update(template("", true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("alias/orders", sns.getTopicAttributes(r -> r.topicArn(arn)).attributes().get(KEY));
    }

    @Test
    void updatingTheDisplayNameLeavesAnExternalKeyAlone() {
        SnsClient sns = stack.client(SnsClient.builder());
        String arn = CfnStackWaits.output(stack.create(template("", false)), "Arn");
        sns.setTopicAttributes(r -> r.topicArn(arn).attributeName(KEY).attributeValue("alias/external"));
        stack.update(template("\"DisplayName\": \"Alerts\"", false), "UPDATE_COMPLETE");
        Map<String, String> attributes = sns.getTopicAttributes(r -> r.topicArn(arn)).attributes();
        assertEquals("Alerts", attributes.get("DisplayName"));
        assertEquals("alias/external", attributes.get(KEY));
    }

    private static String template(String properties, boolean fail) {
        return """
                {
                  "Resources": {
                    "Alerts": {"Type": "AWS::SNS::Topic", "Properties": {%s}}%s
                  },
                  "Outputs": {"Arn": {"Value": {"Ref": "Alerts"}}}
                }
                """.formatted(properties, fail ? CfnStackWaits.failingResourceAfter("Alerts") : "");
    }
}

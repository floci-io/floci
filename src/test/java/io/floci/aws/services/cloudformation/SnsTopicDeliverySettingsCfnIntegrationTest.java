package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.SnsTopicTemplates.topic;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code SignatureVersion} and {@code TracingConfig} of an {@code AWS::SNS::Topic}. */
@QuarkusTest
class SnsTopicDeliverySettingsCfnIntegrationTest {

    private static final String SHA256_AND_ACTIVE = "\"SignatureVersion\": \"2\", \"TracingConfig\": \"Active\"";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("sns-delivery");

    @Test
    void theSettingsAreCreatedChangedAndResetInPlace() {
        SnsClient sns = stack.client(SnsClient.builder());
        String arn = CfnStackWaits.output(stack.create(topic(SHA256_AND_ACTIVE, false)), "Arn");
        assertEquals(Map.of("SignatureVersion", "2", "TracingConfig", "Active"), settings(sns, arn));

        String changed = "\"SignatureVersion\": \"1\", \"TracingConfig\": \"Active\"";
        assertEquals(arn, CfnStackWaits.output(stack.update(topic(changed, false), "UPDATE_COMPLETE"), "Arn"));
        assertEquals(Map.of("SignatureVersion", "1", "TracingConfig", "Active"), settings(sns, arn));

        stack.update(topic("", false), "UPDATE_COMPLETE");
        assertEquals(Map.of("SignatureVersion", "1", "TracingConfig", "PassThrough"), settings(sns, arn));
    }

    @Test
    void aRollbackRestoresTheSettingsOrTheirDefaults() {
        SnsClient sns = stack.client(SnsClient.builder());
        String arn = CfnStackWaits.output(stack.create(topic("", false)), "Arn");
        stack.update(topic(SHA256_AND_ACTIVE, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("SignatureVersion", "1", "TracingConfig", "PassThrough"), settings(sns, arn));

        stack.update(topic(SHA256_AND_ACTIVE, false), "UPDATE_COMPLETE");
        stack.update(topic("", true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("SignatureVersion", "2", "TracingConfig", "Active"), settings(sns, arn));
    }

    @Test
    void anUpdateToAValueSnsDoesNotSupportRollsBack() {
        SnsClient sns = stack.client(SnsClient.builder());
        String arn = CfnStackWaits.output(stack.create(topic(SHA256_AND_ACTIVE, false)), "Arn");

        stack.update(topic("\"SignatureVersion\": \"3\"", false), "UPDATE_ROLLBACK_COMPLETE");
        stack.update(topic("\"SignatureVersion\": \"\"", false), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of("SignatureVersion", "2", "TracingConfig", "Active"), settings(sns, arn));
    }

    @Test
    void anUpdateLeavesSettingsMadeOutsideTheStackAlone() {
        SnsClient sns = stack.client(SnsClient.builder());
        String arn = CfnStackWaits.output(stack.create(topic("", false)), "Arn");
        sns.setTopicAttributes(r -> r.topicArn(arn).attributeName("SignatureVersion").attributeValue("2"));

        stack.update(topic("\"DisplayName\": \"Alerts\"", false), "UPDATE_COMPLETE");

        assertEquals(Map.of("SignatureVersion", "2"), settings(sns, arn));
    }

    private static Map<String, String> settings(SnsClient sns, String arn) {
        Map<String, String> attributes = new HashMap<>(sns.getTopicAttributes(r -> r.topicArn(arn)).attributes());
        attributes.keySet().retainAll(Set.of("SignatureVersion", "TracingConfig"));
        return attributes;
    }
}

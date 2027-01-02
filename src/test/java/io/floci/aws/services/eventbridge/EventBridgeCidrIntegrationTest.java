package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.InvalidEventPatternException;
import software.amazon.awssdk.services.sqs.SqsClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EventBridgeCidrIntegrationTest {

    private static final String ACCOUNT = "725018800074";
    private static final String PATTERN = pattern("10.0.0.0/24");

    @Test
    void cidrRuleReceivesOnlyEventsFromTheBlockThroughSdk() {
        try (EventBridgeClient events = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
                SqsClient sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1);
                EventBridgeRuleQueue rule = new EventBridgeRuleQueue(events, sqs, "cidr")) {
            assertTrue(events.testEventPattern(request -> request
                    .eventPattern(PATTERN).event(event("10.0.0.5"))).result());
            assertFalse(events.testEventPattern(request -> request
                    .eventPattern(PATTERN).event(event("10.0.1.5"))).result());

            rule.putRule(PATTERN);
            InvalidEventPatternException refused = assertThrows(InvalidEventPatternException.class,
                    () -> rule.putRule(pattern("10.0.0.5/32")));
            assertEquals("Event pattern is not valid. Reason: IPv4 mask bits must be < 32",
                    refused.awsErrorDetails().errorMessage());
            assertEquals(PATTERN, rule.rulePattern());

            rule.putEvent(detail("10.0.1.5"));
            assertEquals(0, rule.receivedWithin(1));
            rule.putEvent(detail("10.0.0.5"));
            assertEquals(1, rule.receivedWithin(5));
        }
    }

    private static String pattern(String block) {
        return "{\"detail\":{\"sourceIPAddress\":[{\"cidr\":\"" + block + "\"}]}}";
    }

    private static String detail(String address) {
        return "{\"sourceIPAddress\":\"" + address + "\"}";
    }

    private static String event(String address) {
        return """
                {"version":"0","id":"cidr","detail-type":"Example","source":"example.test",
                 "account":"725018800074","time":"2026-12-28T00:00:00Z","region":"us-east-1",
                 "resources":[],"detail":%s}
                """.formatted(detail(address));
    }
}

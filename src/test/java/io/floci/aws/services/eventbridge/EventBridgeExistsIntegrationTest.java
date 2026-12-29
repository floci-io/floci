package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.sqs.SqsClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EventBridgeExistsIntegrationTest {

    private static final String ACCOUNT = "725018800073";
    private static final String PRESENT_PATTERN = "{\"detail\":{\"status\":[{\"exists\":true}]}}";
    private static final String ABSENT_PATTERN = "{\"detail\":{\"status\":[{\"exists\":false}]}}";
    private static final String OBJECT_EVENT = """
            {"version":"0","id":"exists-leaf","detail-type":"Example","source":"example.test",
             "account":"725018800073","time":"2026-11-24T00:00:00Z","region":"us-east-1",
             "resources":[],"detail":{"status":{"nested":"v"}}}
            """;

    @Test
    void objectFieldMatchesOnlyAbsentRuleThroughSdk() {
        try (EventBridgeClient events = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
                SqsClient sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1);
                EventBridgeRuleQueue rule = new EventBridgeRuleQueue(events, sqs, "exists-leaf")) {
            assertFalse(events.testEventPattern(request -> request
                    .eventPattern(PRESENT_PATTERN).event(OBJECT_EVENT)).result());
            assertTrue(events.testEventPattern(request -> request
                    .eventPattern(ABSENT_PATTERN).event(OBJECT_EVENT)).result());

            rule.putRule(PRESENT_PATTERN);
            rule.putEvent("{\"status\":{\"nested\":\"v\"}}");
            assertEquals(0, rule.receivedWithin(1));

            rule.putRule(ABSENT_PATTERN);
            rule.putEvent("{\"status\":{\"nested\":\"v\"}}");
            assertEquals(1, rule.receivedWithin(5));
        }
    }
}

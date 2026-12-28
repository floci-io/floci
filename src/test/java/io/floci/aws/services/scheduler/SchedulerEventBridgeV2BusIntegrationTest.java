package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.scheduler.model.EventBridgePutEventsV2Parameters;
import io.floci.aws.services.scheduler.model.EventBridgePutRawEventsParameters;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.TransformerType;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.createBus;
import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.rootClient;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.attribute;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.createRole;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.queueArn;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.trust;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SchedulerEventBridgeV2BusIntegrationTest extends SchedulerExecutionRoleTestSupport {

    private static EventBridgeV2Client events;

    @BeforeEach
    void openClient() {
        if (events == null) {
            events = rootClient();
        }
    }

    @AfterAll
    static void closeClient() {
        events.close();
    }

    @Test
    void anEventReachesTheBusSubscriber() {
        String queueUrl = harness.createQueue(uniqueName("sched-v2-events"));
        String busArn = busWithSubscriber(queueUrl);
        Target target = new Target(busArn, role("events:PutEvents", busArn), "{\"a\": 1}", null);
        target.setEventBridgePutEventsV2Parameters(new EventBridgePutEventsV2Parameters("run", "my.app"));

        String schedule = harness.fireOnce(target, null);

        JsonNode event = received(queueUrl);
        assertEquals("run", event.at("/Data/detail-type").asString());
        assertEquals("my.app", event.at("/Data/source").asString());
        assertEquals("{\"a\":1}", event.at("/Data/detail").toString());
        assertEquals(26, event.at("/SystemMetadata/EventGroupId").asString().length(), schedule);
    }

    @Test
    void aRawEventReachesTheBusSubscriber() {
        String queueUrl = harness.createQueue(uniqueName("sched-v2-events"));
        String busArn = busWithSubscriber(queueUrl);
        Target target = new Target(busArn, role("events:PutRawEvents", busArn), "{\"a\": \"\u00e9\"}", null);
        Map<String, String> metadata = new HashMap<>();
        metadata.put("app", "shop");
        metadata.put("none", null);
        target.setEventBridgePutRawEventsParameters(new EventBridgePutRawEventsParameters(metadata));

        harness.fireOnce(target, null);

        JsonNode event = received(queueUrl);
        assertEquals("{\"a\":\"\u00e9\"}", event.path("Data").toString());
        assertEquals("{\"app\":\"shop\"}", event.path("Metadata").toString());
        assertEquals("application/json", event.at("/SystemMetadata/ContentType").asString());
    }

    @ParameterizedTest
    @CsvSource({"events:PutEvents, false", "events:PutRawEvents, true"})
    void aMissingBusGoesToTheDeadLetterQueueWithoutARetry(String allowed, boolean raw) {
        Message message = deadLetterOfAMissingBus(allowed, raw);

        assertEquals("ResourceNotFoundException", attribute(message, "ERROR_CODE"));
    }

    @ParameterizedTest
    @CsvSource({"events:PutRawEvents, false", "events:PutEvents, true"})
    void aRefusedCallGoesToTheDeadLetterQueueWithoutARetry(String allowed, boolean raw) {
        Message message = deadLetterOfAMissingBus(allowed, raw);

        assertEquals("AccessDeniedException", attribute(message, "ERROR_CODE"));
        assertEquals("Access denied.", attribute(message, "ERROR_MESSAGE"));
    }

    private Message deadLetterOfAMissingBus(String allowed, boolean raw) {
        String busArn = "arn:aws:events:us-east-1:" + ACCOUNT + ":event-busv2/" + uniqueName("none")
                + "/a1b2c3d4e5f6g7h8i9j0k1l2m";
        String dlqName = uniqueName("sched-v2-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        Target target = new Target(busArn, role(allowed, busArn), "{}", null);
        if (raw) {
            target.setEventBridgePutRawEventsParameters(new EventBridgePutRawEventsParameters(null));
        } else {
            target.setEventBridgePutEventsV2Parameters(new EventBridgePutEventsV2Parameters("run", "my.app"));
        }

        harness.fireOnce(target, dlqName);

        Message message = harness.deadLetter(dlqUrl);
        assertEquals("0", attribute(message, "RETRY_ATTEMPTS"));
        assertEquals(busArn, json(message.getBody()).path("EventBusArn").asString());
        return message;
    }

    private String busWithSubscriber(String queueUrl) {
        String name = uniqueName("sched-v2");
        String busArn = createBus(cleanup, events, name);
        String roleArn = createRole(iam, cleanup, uniqueName("sched-v2-sub"), trust("events.amazonaws.com", null),
                SEND_MESSAGE);
        String queueArn = queueArn(queueUrl.substring(queueUrl.lastIndexOf('/') + 1));
        String subscriberArn = events.createSubscriber(r -> r.name(name).eventBusArn(busArn)
                .invokeConfiguration(i -> i.targetArn(queueArn).roleArn(roleArn))
                .transformer(t -> t.type(TransformerType.WITH_METADATA))).subscriberArn();
        cleanup.register(() -> events.deleteSubscriber(r -> r.subscriberArn(subscriberArn)));
        return busArn;
    }

    private String role(String action, String busArn) {
        return createRole(iam, cleanup, uniqueName("sched-v2-role"), trust(SCHEDULER, null),
                SEND_MESSAGE + "," + statement("Allow", action, busArn));
    }

    private JsonNode received(String queueUrl) {
        List<Message> messages = await().atMost(Duration.ofSeconds(10)).until(
                () -> sqsService.receiveMessage(queueUrl, 10, 30, 0, SchedulerTestHarness.REGION),
                found -> !found.isEmpty());
        assertEquals(1, messages.size());
        return json(messages.getFirst().getBody());
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}

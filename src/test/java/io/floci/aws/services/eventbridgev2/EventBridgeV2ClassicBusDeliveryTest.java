package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SdkActionCaller;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventBridgeV2ClassicBusDeliveryTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String CLASSIC = "arn:aws:events:us-east-1:000000000000:event-bus/classic";
    private static final String PUT_EVENTS = "events:PutEvents";

    private final List<Map<String, Object>> classicCalls = new CopyOnWriteArrayList<>();
    private final EventBridgeV2DeliveryRole role = EventBridgeV2DeliveryFixture.allowingRole();
    private final EventBridgeService classic = mock(EventBridgeService.class);

    private EventBridgeV2Service service;
    private EventBridgeV2Delivery delivery;
    private String bus;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = EventBridgeV2DeliveryFixture.config();
        ManualClock clock = new ManualClock(Instant.parse("2026-12-11T10:00:00.000Z"));
        SqsService sqsService = mock(SqsService.class);
        delivery = new EventBridgeV2Delivery(sqsService, mock(SdkActionCaller.class),
                mock(SnsService.class), mock(LambdaService.class), config, clock, new JsonataEvaluator(MAPPER), role, (duration, scope) -> {
                    clock.advance(duration);
                    return false;
                }, () -> service, () -> classic);
        service = EventBridgeV2DeliveryFixture.service(delivery, clock);
        bus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        when(classic.putEventsFromRequest(any(), eq(REGION))).thenAnswer(call -> {
            List<Map<String, Object>> entries = call.getArgument(0);
            classicCalls.addAll(entries);
            return new EventBridgeService.PutEventsResult(0, List.of(Map.of("EventId", "id")));
        });
    }

    @AfterEach
    void clear() {
        service.clear();
    }

    @Test
    void anEnvelopeEvent_arrivesAsAClassicEntryWithoutATime() {
        subscribe();

        service.putEvents(putRequest(entry("{\"n\":\"one\"}", "[\"arn:r1\",\"arn:r2\"]")), REGION);

        await().atMost(10, TimeUnit.SECONDS).until(() -> classicCalls.size() == 1);
        Map<String, Object> sent = classicCalls.get(0);
        assertEquals("src", sent.get("Source"));
        assertEquals("dt", sent.get("DetailType"));
        assertEquals(json("{\"n\":\"one\"}"), json((String) sent.get("Detail")));
        assertEquals(json("[\"arn:r1\",\"arn:r2\"]"), sent.get("Resources"));
        assertEquals(CLASSIC, sent.get("EventBusName"));
        assertNull(sent.get("Time"));
    }

    @Test
    void severalEnvelopeEvents_goInOneClassicCallEach() {
        subscribe();

        service.putEvents(putRequest(entry("{}", "[]"), entry("{}", "[]"), entry("{}", "[]")),
                REGION);

        await().atMost(10, TimeUnit.SECONDS).until(() -> classicCalls.size() == 3);
        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(classic, times(3)).putEventsFromRequest(captor.capture(), eq(REGION));
        captor.getAllValues().forEach(entries -> assertEquals(1, entries.size()));
    }

    @Test
    void aRawAndAnEnvelopeEventInOneBatch_deliverTheEnvelopeAndRefuseTheRawEvent() {
        SubscriberV2 subscriber = subscribe();
        PublishedEvent envelope = envelopeEvent("one");
        PublishedEvent raw = rawEvent();

        List<EventBridgeV2Delivery.Batch> batches = delivery.split(subscriber, List.of(raw, envelope));
        assertEquals(1, batches.size());
        EventBridgeV2Delivery.Failure failure = delivery.attempt(batches.get(0));

        assertEquals("PARTIAL_BATCH_FAILURE", failure.errorCode());
        assertEquals("The target rejected one or more batch entries. Target error codes: InvalidArgument.",
                failure.errorMessage());
        assertNull(failure.targetRequestId());
        assertEquals(1, classicCalls.size());
    }

    @Test
    void aRefusedEntryFromTheClassicService_isAnEntryErrorCode() {
        SubscriberV2 subscriber = subscribe();
        when(classic.putEventsFromRequest(any(), eq(REGION))).thenReturn(new EventBridgeService.PutEventsResult(1,
                List.of(Map.of("ErrorCode", "InternalFailure", "ErrorMessage", "x"))));

        EventBridgeV2Delivery.Failure failure = delivery.attempt(
                delivery.split(subscriber, List.of(envelopeEvent("one"))).get(0));

        assertEquals("The target rejected one or more batch entries. Target error codes: InternalFailure.",
                failure.errorMessage());
    }

    @Test
    void aRefusedRole_isAccessDeniedAndNothingIsSent() {
        SubscriberV2 subscriber = subscribe();
        when(role.mayForward(any(), eq(PUT_EVENTS), any(), eq(REGION))).thenReturn(false);

        EventBridgeV2Delivery.Failure failure = delivery.attempt(
                delivery.split(subscriber, List.of(envelopeEvent("one"))).get(0));

        assertEquals("ACCESS_DENIED", failure.errorCode());
        assertEquals(EventBridgeV2DeliveryFixture.accessDeniedMessage(CLASSIC), failure.errorMessage());
        assertNotNull(failure.targetRequestId());
        assertTrue(classicCalls.isEmpty());
    }

    @Test
    void eachEvent_isCheckedWithItsOwnEntry() {
        SubscriberV2 subscriber = subscribe();
        PublishedEvent raw = rawEvent();

        delivery.attempt(delivery.split(subscriber, List.of(envelopeEvent("one"), envelopeEvent("two"), raw))
                .get(0));

        ArgumentCaptor<Map<String, SentRequest>> forms = ArgumentCaptor.captor();
        verify(role, times(3)).mayForward(any(), eq(PUT_EVENTS), forms.capture(), eq(REGION));
        List<JsonNode> entries = forms.getAllValues().stream()
                .map(each -> each.get(PUT_EVENTS).body().path("Entries")).toList();
        for (JsonNode each : entries) {
            assertEquals(1, each.size());
            assertEquals(CLASSIC, each.get(0).path("EventBusName").asString());
        }
        assertEquals("src", entries.get(0).get(0).path("Source").asString());
        assertEquals("dt", entries.get(0).get(0).path("DetailType").asString());
        assertEquals("{\"n\":\"two\"}", entries.get(1).get(0).path("Detail").asString());
        assertEquals(1, entries.get(2).get(0).size());
        // Its raw form carries the content type of the event's system metadata.
        assertEquals("application/eventbridge+json", forms.getAllValues().getFirst().get("events:PutRawEvents")
                .body().at("/Entries/0/SystemMetadata/ContentType").asString());
    }

    @Test
    void oneRefusedEvent_isAccessDeniedForTheWholeBatch() {
        SubscriberV2 subscriber = subscribe();
        when(role.mayForward(any(), eq(PUT_EVENTS), argThat(forms -> forms != null
                && forms.get(PUT_EVENTS).body().at("/Entries/0/Detail").asString("").contains("two")), eq(REGION)))
                .thenReturn(false);

        EventBridgeV2Delivery.Failure failure = delivery.attempt(
                delivery.split(subscriber, List.of(envelopeEvent("one"), envelopeEvent("two"))).get(0));

        assertEquals("ACCESS_DENIED", failure.errorCode());
        assertTrue(classicCalls.isEmpty());
    }

    private static PublishedEvent rawEvent() {
        return new PublishedEvent(json("{\"x\":1}"), MAPPER.createObjectNode(),
                MAPPER.createObjectNode().put("ContentType", "application/json"), "{\"x\":1}");
    }

    private PublishedEvent envelopeEvent(String marker) {
        ObjectNode data = MAPPER.createObjectNode();
        data.put("source", "src");
        data.put("detail-type", "dt");
        data.set("detail", json("{\"n\":\"" + marker + "\"}"));
        data.set("resources", MAPPER.createArrayNode());
        return new PublishedEvent(data, MAPPER.createObjectNode(),
                MAPPER.createObjectNode().put("ContentType", "application/eventbridge+json"));
    }

    private SubscriberV2 subscribe() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", "classic");
        request.put("EventBusArn", bus);
        request.putObject("InvokeConfiguration").put("TargetArn", CLASSIC).put("RoleArn", ROLE);
        request.set("RetryPolicy", json("{\"MaxRetryAttempts\":0}"));
        return service.createSubscriber(request, REGION);
    }

    private ObjectNode putRequest(ObjectNode... entries) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        ArrayNode array = request.putArray("Entries");
        for (ObjectNode entry : entries) {
            array.add(entry);
        }
        return request;
    }

    private static ObjectNode entry(String detail, String resources) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("Source", "src");
        entry.put("DetailType", "dt");
        entry.put("Detail", detail);
        entry.set("Resources", json(resources));
        return entry;
    }

    private static JsonNode json(String value) {
        return MAPPER.readTree(value);
    }
}

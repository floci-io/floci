package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SentRequest;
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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.services.eventbridgev2.JsonataTransformers.jsonata;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventBridgeV2BusDeliveryTest {

    private static final String REGION = "us-east-1";
    private static final String REMOTE_REGION = "ap-northeast-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT_ARN_PART = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String UNKNOWN_ID = "abcdefghijklmnopqrstuvwxy";
    private static final String NO_RETRIES = "{\"MaxRetryAttempts\":0}";
    private static final String TWO_RETRIES = "{\"MaxRetryAttempts\":2}";
    private static final String ONE_BAD = "{% $events.Data.detail.n = 'bad' ? 'bad' : $events.Data.detail %}";
    private static final String CONTENT_BASED = "{\"DeduplicationConfiguration\":{\"DeduplicationType\":"
            + "\"CONTENT_BASED\"}}";
    private static final String BODY_ONLY = "{% {'s': $events.Data.detail.s} %}";
    private static final String PAD_METADATA = "{\"Metadata\":{\"pad\":\"{% $events.Data.detail.p %}\"}}";
    private static final String REQUEST_SUFFIX = " (Service: EventBridgeNexusInternal, Status Code: %d, Request ID: "
            + "%s) (SDK Attempt Count: 1)";

    private final List<String> downstream = new CopyOnWriteArrayList<>();
    private final List<String> downstreamRegions = new CopyOnWriteArrayList<>();
    private final List<String> deadLetters = new CopyOnWriteArrayList<>();
    private final List<String> forwarders = new CopyOnWriteArrayList<>();
    private final AtomicInteger subscribers = new AtomicInteger();
    private final EventBridgeV2DeliveryRole role = EventBridgeV2DeliveryFixture.allowingRole();

    private EventBridgeV2Service service;
    private EventBridgeV2Delivery delivery;
    private String busA;
    private String busB;
    private String busC;

    @BeforeEach
    void setUp() {
        SqsService sqsService = mock(SqsService.class);
        EmulatorConfig config = EventBridgeV2DeliveryFixture.config();
        ManualClock clock = new ManualClock(Instant.parse("2026-12-11T10:00:00.000Z"));
        delivery = new EventBridgeV2Delivery(sqsService, mock(SnsService.class),
                mock(LambdaService.class), config, clock, new JsonataEvaluator(MAPPER), role, (duration, scope) -> {
                    clock.advance(duration);
                    return false;
                }, () -> service);
        service = EventBridgeV2DeliveryFixture.service(delivery, clock);
        busA = createBus("orders", REGION);
        busB = createBus("target", REGION);
        busC = createBus("third", REGION);
        when(sqsService.sendMessage(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            String queueUrl = call.getArgument(0);
            if (queueUrl.endsWith("/dead")) {
                deadLetters.add(call.getArgument(1));
            } else {
                downstream.add(call.getArgument(1));
                downstreamRegions.add(call.getArgument(6));
            }
            return null;
        });
    }

    @AfterEach
    void clear() {
        service.clear();
    }

    @Test
    void rawForward_keepsTheEnvelopeAndStartsANewEvent() {
        forward(busA, busB, null, null);
        down(busB, REGION);

        String upstreamId = put(busA, entry("one")).get(0).eventId();

        awaitDownstream(1);
        JsonNode body = downstream(0);
        assertEquals(upstreamId, body.path("Data").path("id").asString());
        assertEquals("one", body.path("Data").path("detail").path("n").asString());
        assertEquals("src", body.path("SystemMetadata").path("aws:Source").asString());
        assertEquals("dt", body.path("SystemMetadata").path("aws:DetailType").asString());
        assertEquals("application/eventbridge+json", body.path("SystemMetadata").path("ContentType").asString());
        assertEquals("LIVE", body.path("SystemMetadata").path("aws:DeliveryType").asString());
        assertEquals("10000000000000003000", body.path("SystemMetadata").path("aws:SequenceNumber").asString());
        assertNotEquals(upstreamId, body.path("SystemMetadata").path("aws:EventId").asString());
        assertEquals(MAPPER.createObjectNode(), body.path("Metadata"));
    }

    @Test
    void anAvroEventForwardedByARawSubscriber_isJsonWithoutSchemaKeys() {
        forward(busA, busB, null, null);
        down(busB, REGION);

        putAvro(busA);

        awaitDownstream(1);
        JsonNode system = downstream(0).path("SystemMetadata");
        assertEquals("application/json", system.path("ContentType").asString());
        assertTrue(system.path("aws:SchemaId").isMissingNode());
        assertTrue(system.path("aws:RegistryType").isMissingNode());
    }

    @Test
    void anAvroEventForwardedByAWithMetadataSubscriber_isJsonWithoutSchemaKeys() {
        forward(busA, busB, "{\"Type\":\"WITH_METADATA\"}", null);
        down(busB, REGION);

        putAvro(busA);

        awaitDownstream(1);
        JsonNode system = downstream(0).path("SystemMetadata");
        assertEquals("application/json", system.path("ContentType").asString());
        assertTrue(system.path("aws:SchemaId").isMissingNode());
    }

    @Test
    void withMetadataForward_carriesTheWrappedEventWithoutASource() {
        forward(busA, busB, "{\"Type\":\"WITH_METADATA\"}", null);
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        JsonNode body = downstream(0);
        assertEquals("one", body.path("Data").path("Data").path("detail").path("n").asString());
        assertTrue(body.path("Data").has("SystemMetadata"));
        assertTrue(body.path("SystemMetadata").path("aws:Source").isMissingNode());
        assertTrue(body.path("SystemMetadata").path("aws:DetailType").isMissingNode());
    }

    @Test
    void jsonataForward_carriesTheResultWithoutASource() {
        forward(busA, busB, jsonata("{% {'x': $events.Data.detail.n} %}"), null);
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        JsonNode body = downstream(0);
        assertEquals(json("{\"x\":\"one\"}"), body.path("Data"));
        assertTrue(body.path("SystemMetadata").path("aws:Source").isMissingNode());
    }

    @Test
    void jsonataStringThatIsJsonText_arrivesAsTheValue() {
        forward(busA, busB, jsonata("{% '{\"a\": 1}' %}"), null);
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        assertEquals(json("{\"a\":1}"), downstream(0).path("Data"));
    }

    @Test
    void metadata_literalExpressionAndExpressionKey_replaceTheUpstreamMetadata() {
        forward(busA, busB, null, "{\"Metadata\":{\"lit\":\"v\",\"expr\":\"{% $events.Data.detail.n %}\","
                + "\"{% 'k' & $events.Data.detail.n %}\":\"c\"}}");
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        JsonNode body = downstream(0);
        assertEquals(json("{\"lit\":\"v\",\"expr\":\"one\",\"kone\":\"c\"}"), body.path("Metadata"));
    }

    @Test
    void noMetadataBlock_keepsTheUpstreamMetadata() {
        forward(busA, busB, null, null);
        down(busB, REGION);

        putRaw(busA, rawEntry("{\"x\":1}", "application/json", "a", "1", "b", "2"));

        awaitDownstream(1);
        JsonNode body = downstream(0);
        assertEquals(json("{\"a\":\"1\",\"b\":\"2\"}"), body.path("Metadata"));
        assertEquals(json("{\"x\":1}"), body.path("Data"));
        assertEquals("application/json", body.path("SystemMetadata").path("ContentType").asString());
    }

    @Test
    void systemMetadata_groupOnly_dedupIsNew() {
        forward(busA, busB, null, "{\"SystemMetadata\":{\"EventGroupId\":\"g\"}}");
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        JsonNode system = downstream(0).path("SystemMetadata");
        assertEquals("g", system.path("EventGroupId").asString());
        assertEquals(system.path("DeduplicationId").asString(), UUID.fromString(
                system.path("DeduplicationId").asString()).toString());
        assertNotEquals("g", system.path("DeduplicationId").asString());
    }

    @Test
    void systemMetadata_dedupOnly_isAlsoTheGroup() {
        forward(busA, busB, null, "{\"SystemMetadata\":{\"DeduplicationId\":\"d\"}}");
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        JsonNode system = downstream(0).path("SystemMetadata");
        assertEquals("d", system.path("DeduplicationId").asString());
        assertEquals("d", system.path("EventGroupId").asString());
    }

    @Test
    void systemMetadata_both_areKept() {
        forward(busA, busB, null, "{\"SystemMetadata\":{\"EventGroupId\":\"g\",\"DeduplicationId\":\"d\"}}");
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        JsonNode system = downstream(0).path("SystemMetadata");
        assertEquals("g", system.path("EventGroupId").asString());
        assertEquals("d", system.path("DeduplicationId").asString());
    }

    @Test
    void systemMetadata_noneOrAMissingPath_groupsByTheNewDedupId() {
        forward(busA, busB, null, null);
        forward(busA, busB, null, "{\"SystemMetadata\":{\"DeduplicationId\":\"{% $events.Data.detail.nope %}\"}}");
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(2);
        for (int i = 0; i < 2; i++) {
            JsonNode system = downstream(i).path("SystemMetadata");
            String dedup = system.path("DeduplicationId").asString();
            assertEquals(dedup, UUID.fromString(dedup).toString());
            assertEquals(dedup, system.path("EventGroupId").asString());
        }
    }

    @Test
    void contentBased_equalJsonataOutputs_areDeliveredOnce() {
        forward(busA, busB, jsonata("{% {'x': 1} %}"), CONTENT_BASED);
        down(busB, REGION);

        put(busA, entry("one"), entry("two"));

        awaitDownstream(1);
        settle();
        assertEquals(1, downstream.size());
    }

    @Test
    void contentBased_hashOverridesAGivenDedupId() {
        forward(busA, busB, jsonata("{% {'x': 1} %}"),
                "{\"DeduplicationConfiguration\":{\"DeduplicationType\":\"CONTENT_BASED\"},"
                        + "\"SystemMetadata\":{\"DeduplicationId\":\"given\"}}");
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        String hash = WebhookEvents.contentHash("{\"x\":1}".getBytes(StandardCharsets.UTF_8), new HashMap<>());
        JsonNode system = downstream(0).path("SystemMetadata");
        assertEquals(hash, system.path("DeduplicationId").asString());
        assertEquals(hash, system.path("EventGroupId").asString());
    }

    @Test
    void elevenEvents_goInOneBatchWithOneSequenceBlock() {
        forward(busA, busB, null, null);
        down(busB, REGION);
        List<ObjectNode> entries = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            entries.add(entry("e" + i));
        }

        put(busA, entries.toArray(new ObjectNode[0]));

        awaitDownstream(11);
        List<String> sequences = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            sequences.add(downstream(i).path("SystemMetadata").path("aws:SequenceNumber").asString());
        }
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            expected.add("1" + String.format("%019d", 3000 + i));
        }
        assertEquals(expected, sequences);
    }

    @Test
    void nullMetadataValue_isACustomerValidationRecord() {
        forward(busA, busB, null, "{\"Metadata\":{\"k\":\"{% $events.Data.detail.nope %}\"}}");

        put(busA, entry("one"));

        awaitDeadLetters(1);
        JsonNode record = deadLetter(0);
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertEquals("Metadata entry resolved to null: key=\"k\", value=\"{% $events.Data.detail.nope %}\"",
                record.path("errorMessage").asString());
        assertTrue(record.at("/failedMessages/0/targetRequestId").isMissingNode());
        assertEquals(0, downstream.size());
    }

    @Test
    void nonStringMetadataValue_isACustomerValidationRecord() {
        forward(busA, busB, null, "{\"Metadata\":{\"k\":\"{% 1 %}\"}}");

        put(busA, entry("one"));

        awaitDeadLetters(1);
        assertEquals("JSONata target parameter expression evaluation failed: expression must evaluate to a string, "
                + "got: Long", deadLetter(0).path("errorMessage").asString());
    }

    @Test
    void syntaxErrorInAParameter_isACustomerValidationRecord() {
        forward(busA, busB, null, "{\"Metadata\":{\"k\":\"{% ( %}\"}}");

        put(busA, entry("one"));

        awaitDeadLetters(1);
        JsonNode record = deadLetter(0);
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertEquals("JSONata target parameter expression evaluation failed: Invalid JSONata syntax: Expected \")\" "
                + "before end of expression", record.path("errorMessage").asString());
    }

    @Test
    void emptyMetadataValue_failsTheModelCheckWithARequestId() {
        forward(busA, busB, null, "{\"Metadata\":{\"via\":\"c-meta\",\"expr\":\"{% $events.Data.detail.n %}\","
                + "\"lit\":\"a{% x %}\",\"empty\":\"\"}}");

        put(busA, entry("t1"));

        awaitDeadLetters(1);
        JsonNode record = deadLetter(0);
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertEquals("1 validation error detected: Value '{expr=t1, lit=a{% x %}, via=c-meta, empty=}' at "
                + "'entries.1.member.metadata' failed to satisfy "
                + "constraint: Map value must satisfy constraint: [Member must have length greater than or equal to "
                + "1, Member must not be null]" + REQUEST_SUFFIX.formatted(400, requestId),
                record.path("errorMessage").asString());
        assertEquals(requestId, UUID.fromString(requestId).toString());
    }

    @Test
    void jsonataStringThatIsNotJson_isAPartialBatchFailure() {
        forward(busA, busB, jsonata("{% 'not json' %}"), null);
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDeadLetters(1);
        JsonNode record = deadLetter(0);
        assertEquals("PARTIAL_BATCH_FAILURE", record.path("errorCode").asString());
        assertEquals("The target rejected one or more batch entries. Target error codes: ValidationError.",
                record.path("errorMessage").asString());
        assertEquals(0, downstream.size());
    }

    @Test
    void partialFailure_retriesTheWholeBatchAndTheTargetGetsTheOthersAgainWithNewIds() {
        forward(busA, busB, jsonata(ONE_BAD), null, TWO_RETRIES);
        down(busB, REGION);

        put(busA, entry("one"), entry("bad"), entry("three"));

        awaitDeadLetters(1);
        assertEquals(2, deadLetter(0).path("retryAttempts").asInt());
        assertEquals(3, deadLetter(0).path("failedMessages").size());
        awaitDownstream(6);
        List<String> markers = new ArrayList<>();
        Set<String> deduplicationIds = new HashSet<>();
        for (int i = 0; i < downstream.size(); i++) {
            markers.add(downstream(i).at("/Data/n").asString());
            deduplicationIds.add(downstream(i).at("/SystemMetadata/DeduplicationId").asString());
        }
        markers.sort(null);
        assertEquals(List.of("one", "one", "one", "three", "three", "three"), markers);
        assertEquals(6, deduplicationIds.size());
    }

    @Test
    void partialFailure_contentBasedRetriesAreDroppedByTheTargetBus() {
        forward(busA, busB, jsonata(ONE_BAD), CONTENT_BASED, TWO_RETRIES);
        down(busB, REGION);

        put(busA, entry("one"), entry("bad"), entry("three"));

        awaitDeadLetters(1);
        assertEquals(2, deadLetter(0).path("retryAttempts").asInt());
        assertEquals(2, downstream.size());
    }

    @Test
    void missingBus_isResourceNotFound() {
        String ghost = "arn:aws:events:us-east-1:000000000000:event-busv2/ghost/" + UNKNOWN_ID;
        forward(busA, ghost, null, null);

        put(busA, entry("one"));

        awaitDeadLetters(1);
        assertNotFound(deadLetter(0), "Resource does not exist");
    }

    @Test
    void busWithAnotherId_isResourceNotFoundNamingTheBus() {
        String wrongId = busB.substring(0, busB.lastIndexOf('/') + 1) + UNKNOWN_ID;
        forward(busA, wrongId, null, null);

        put(busA, entry("one"));

        awaitDeadLetters(1);
        assertNotFound(deadLetter(0), "Event bus not found: target");
    }

    @Test
    void refusedRole_isAccessDeniedBeforeTheBusLookup() {
        String ghost = "arn:aws:events:us-east-1:000000000000:event-busv2/ghost/" + UNKNOWN_ID;
        refuse(ghost);
        SubscriberV2 subscriber = forward(busA, ghost, null, null);

        put(busA, entry("one"));

        awaitDeadLetters(1);
        EventBridgeV2DeliveryFixture.assertAccessDenied(deadLetter(0), subscriber, ghost);
    }

    @Test
    void parametersFail_beforeAccess() {
        refuse(busB);
        forward(busA, busB, null, "{\"Metadata\":{\"k\":\"{% $events.Data.detail.nope %}\"}}");

        put(busA, entry("one"));

        awaitDeadLetters(1);
        assertEquals("CUSTOMER_VALIDATION", deadLetter(0).path("errorCode").asString());
    }

    @Test
    void modelCheckFails_beforeAccess() {
        refuse(busB);
        forward(busA, busB, null, "{\"Metadata\":{\"e\":\"\"}}");

        put(busA, entry("one"));

        awaitDeadLetters(1);
        assertEquals("CUSTOMER_VALIDATION", deadLetter(0).path("errorCode").asString());
    }

    @Test
    void loopBackToTheFirstBus_isDroppedWithoutARecord() {
        forward(busA, busB, null, null);
        forward(busB, busA, null, null);
        down(busA, REGION);
        down(busB, REGION);

        put(busA, entry("one"));

        awaitDownstream(2);
        settle();
        assertEquals(2, downstream.size());
        assertEquals(0, deadLetters.size());
    }

    @Test
    void loopBackToAMiddleBus_isDroppedWithoutARecord() {
        forward(busA, busB, null, null);
        forward(busB, busC, null, null);
        forward(busC, busB, null, null);
        down(busB, REGION);
        down(busC, REGION);

        put(busA, entry("one"));

        awaitDownstream(2);
        settle();
        assertEquals(2, downstream.size());
        assertEquals(0, deadLetters.size());
    }

    @Test
    void busInAnotherRegion_receivesTheEvent() {
        String remote = createBus("remote", REMOTE_REGION);
        forward(busA, remote, null, null);
        down(remote, REMOTE_REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        assertEquals(List.of(REMOTE_REGION), downstreamRegions);
    }

    @Test
    void busInAnotherRegion_roleIsAskedInTheBusRegion() {
        String remote = createBus("remote", REMOTE_REGION);
        when(role.mayForward(any(), eq("events:PutRawEvents"), any(), eq(REGION))).thenReturn(false);
        forward(busA, remote, null, null);
        down(remote, REMOTE_REGION);

        put(busA, entry("one"));

        awaitDownstream(1);
        assertEquals(0, deadLetters.size());
    }

    @Test
    void bodiesWithinTheSplitSize_goInOneCallThatMetadataTakesOverTheLimit() {
        forward(busA, busB, jsonata(BODY_ONLY), PAD_METADATA);
        down(busB, REGION);

        put(busA, sized("a", 497_500, 30_000), sized("b", 497_500, 30_000));

        awaitDeadLetters(1);
        JsonNode record = deadLetter(0);
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertEquals("Total size of the entries in the request is over the limit."
                + REQUEST_SUFFIX.formatted(400, requestId), record.path("errorMessage").asString());
        assertEquals(2, record.path("failedMessages").size());
        assertEquals(0, downstream.size());
    }

    @Test
    void bodiesOverTheSplitSize_goInTwoCalls() {
        forward(busA, busB, jsonata(BODY_ONLY), PAD_METADATA);
        down(busB, REGION);

        put(busA, sized("a", 498_500, 30_000), sized("b", 498_500, 30_000));

        awaitDownstream(2);
        assertEquals(0, deadLetters.size());
    }

    @Test
    void oversizeEvent_refusedRoleComesFirst() {
        refuse(busB);
        SubscriberV2 subscriber = forward(busA, busB, jsonata(BODY_ONLY), PAD_METADATA);

        put(busA, sized("a", 600_000, 600_000));

        awaitDeadLetters(1);
        EventBridgeV2DeliveryFixture.assertAccessDenied(deadLetter(0), subscriber, busB);
    }

    @Test
    void oversizeEvent_failsBeforeTheBusLookup() {
        String ghost = "arn:aws:events:us-east-1:000000000000:event-busv2/ghost/" + UNKNOWN_ID;
        forward(busA, ghost, jsonata(BODY_ONLY), PAD_METADATA);

        put(busA, sized("a", 600_000, 600_000));

        awaitDeadLetters(1);
        assertEquals("CUSTOMER_VALIDATION", deadLetter(0).path("errorCode").asString());
        assertTrue(deadLetter(0).path("errorMessage").asString()
                .startsWith("Total size of the entries in the request is over the limit."));
    }

    @Test
    void octetStreamRawForward_keepsTheBytes() {
        forward(busA, busB, null, null);
        down(busB, REGION);
        byte[] bytes = {1, 2, 3, (byte) 0xff};

        putRaw(busA, RawEntries.of(bytes, "application/octet-stream"));

        awaitDownstream(1);
        JsonNode body = downstream(0);
        assertEquals("AQID/w==", body.path("Data").asString());
        assertEquals("application/octet-stream", body.path("SystemMetadata").path("ContentType").asString());
    }

    @Test
    void octetStreamRawForward_bytesWithinTheSplitSize_goInOneCall() {
        assertEquals(1, forwardCalls(490_000));
    }

    @Test
    void octetStreamRawForward_bytesOverTheSplitSize_goInTwoCalls() {
        assertEquals(2, forwardCalls(510_000));
    }

    @Test
    void serviceEventRawForward_needsPutEventsAndNotPutRawEvents() {
        refuse("events:PutRawEvents", busB);
        SubscriberV2 subscriber = forward(busA, busB, null, null);
        down(busB, REGION);

        assertNull(attempt(subscriber, serviceEvent()));

        awaitDownstream(1);
        assertEquals("aws.ssm", downstream(0).at("/SystemMetadata/aws:Source").asString());
    }

    @Test
    void serviceEventRawForward_refusedPutEvents_isAccessDenied() {
        refuse("events:PutEvents", busB);
        SubscriberV2 subscriber = forward(busA, busB, null, null);

        assertEquals("ACCESS_DENIED", attempt(subscriber, serviceEvent()).errorCode());
    }

    @Test
    void serviceEventJsonataForward_needsPutRawEvents() {
        refuse("events:PutRawEvents", busB);
        SubscriberV2 subscriber = forward(busA, busB, jsonata("{% $events.Data %}"), null);

        assertEquals("ACCESS_DENIED", attempt(subscriber, serviceEvent()).errorCode());
    }

    @Test
    void eachForwardedEvent_isCheckedOnceWithTheRequestsItIsReadAs() {
        SubscriberV2 subscriber = forward(busA, busB, null, null);

        delivery.attempt(delivery.split(subscriber, List.of(serviceEvent(), serviceEvent())).getFirst());

        ArgumentCaptor<Map<String, SentRequest>> forms = ArgumentCaptor.captor();
        verify(role, times(2)).mayForward(any(), eq("events:PutEvents"), forms.capture(), eq(REGION));
        assertEquals("eventsv2", forms.getValue().get("events:PutEvents").endpoint());
        JsonNode putEvents = forms.getValue().get("events:PutEvents").body();
        assertEquals(busB, putEvents.path("EventBusArn").asString());
        assertEquals("aws.ssm", putEvents.at("/Entries/0/Source").asString());
        assertEquals("Parameter Store Change", putEvents.at("/Entries/0/DetailType").asString());
        JsonNode raw = forms.getValue().get("events:PutRawEvents").body();
        assertEquals(1, raw.path("Entries").size());
        assertEquals("application/eventbridge+json", raw.at("/Entries/0/SystemMetadata/ContentType").asString());
    }

    @Test
    void aTransformedEvent_isReadWithNoSourceOrDetailType() {
        SubscriberV2 subscriber = forward(busA, busB, jsonata("{% $events.Data %}"), null);

        attempt(subscriber, serviceEvent());

        ArgumentCaptor<Map<String, SentRequest>> forms = ArgumentCaptor.captor();
        verify(role).mayForward(any(), eq("events:PutRawEvents"), forms.capture(), eq(REGION));
        assertTrue(forms.getValue().get("events:PutEvents").body().at("/Entries/0/Source").isNull());
        assertTrue(forms.getValue().get("events:PutEvents").body().at("/Entries/0/DetailType").isNull());
    }

    @Test
    void serviceEventRawForward_staysAServiceEventOnTheNextBus() {
        refuse("events:PutRawEvents", busC);
        SubscriberV2 subscriber = forward(busA, busB, null, null);
        forward(busB, busC, null, null);
        down(busC, REGION);

        assertNull(attempt(subscriber, serviceEvent()));

        awaitDownstream(1);
        settle();
        assertEquals(0, deadLetters.size());
    }

    private EventBridgeV2Delivery.Failure attempt(SubscriberV2 subscriber, PublishedEvent event) {
        return delivery.attempt(delivery.split(subscriber, List.of(event)).getFirst());
    }

    private static PublishedEvent serviceEvent() {
        ObjectNode data = MAPPER.createObjectNode().put("version", "0").put("id", UUID.randomUUID().toString())
                .put("detail-type", "Parameter Store Change").put("source", "aws.ssm");
        data.putObject("detail").put("name", "/p");
        ObjectNode system = MAPPER.createObjectNode();
        system.put("ContentType", "application/eventbridge+json");
        system.put("aws:Source", "aws.ssm");
        system.put("aws:DetailType", "Parameter Store Change");
        system.put("aws:SequenceNumber", "10000000000000003000");
        return new PublishedEvent(data, MAPPER.createObjectNode(), system, null, List.of(), true, false);
    }

    /** How many calls a RAW subscriber makes to forward two octet-stream events of {@code bytes} each. */
    private int forwardCalls(int bytes) {
        forward(busA, busB, null, null);
        down(busB, REGION);

        putRaw(busA, RawEntries.of(new byte[bytes], "application/octet-stream"),
                RawEntries.of(new byte[bytes], "application/octet-stream"));

        awaitDownstream(2);
        BigInteger first = new BigInteger(downstream(0).at("/SystemMetadata/aws:SequenceNumber").asString());
        BigInteger second = new BigInteger(downstream(1).at("/SystemMetadata/aws:SequenceNumber").asString());
        return second.subtract(first).abs().equals(BigInteger.ONE) ? 1 : 2;
    }

    private void refuse(String targetArn) {
        refuse("events:PutRawEvents", targetArn);
    }

    private void refuse(String action, String targetArn) {
        when(role.mayForward(any(), eq(action), argThat(forms -> forms != null
                && targetArn.equals(forms.get(action).body().path("EventBusArn").asString(""))), any()))
                .thenReturn(false);
    }

    private static void assertNotFound(JsonNode record, String message) {
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals("RESOURCE_NOT_FOUND", record.path("errorCode").asString());
        assertEquals(message + REQUEST_SUFFIX.formatted(404, requestId), record.path("errorMessage").asString());
        assertEquals(requestId, UUID.fromString(requestId).toString());
    }

    private String createBus(String name, String region) {
        return service.createEventBus(json("{\"Name\":\"" + name + "\"}"), region).getArn();
    }

    private SubscriberV2 forward(String fromBus, String toBus, String transformer, String busParameters) {
        return forward(fromBus, toBus, transformer, busParameters, NO_RETRIES);
    }

    private SubscriberV2 forward(String fromBus, String toBus, String transformer, String busParameters,
                                 String retryPolicy) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", "s" + subscribers.incrementAndGet());
        request.put("EventBusArn", fromBus);
        ObjectNode invoke = request.putObject("InvokeConfiguration");
        invoke.put("TargetArn", toBus);
        invoke.put("RoleArn", ROLE);
        if (busParameters != null) {
            invoke.set("EventBusV2Parameters", json(busParameters));
        }
        if (transformer != null) {
            request.set("Transformer", json(transformer));
        }
        request.set("RetryPolicy", json(retryPolicy));
        request.putObject("OnFailureConfiguration").put("Arn", "arn:aws:sqs:us-east-1:000000000000:dead");
        SubscriberV2 subscriber = service.createSubscriber(request, REGION);
        forwarders.add(subscriber.getArn());
        return subscriber;
    }

    private void down(String bus, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", "down" + subscribers.incrementAndGet());
        request.put("EventBusArn", bus);
        ObjectNode invoke = request.putObject("InvokeConfiguration");
        invoke.put("TargetArn", "arn:aws:sqs:" + region + ":" + ACCOUNT_ARN_PART + ":down");
        invoke.put("RoleArn", ROLE);
        request.set("Transformer", json("{\"Type\":\"WITH_METADATA\"}"));
        service.createSubscriber(request, region);
    }

    private List<EventBridgeV2Service.PutEventsResult> put(String bus, ObjectNode... entries) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        ArrayNode array = request.putArray("Entries");
        for (ObjectNode entry : entries) {
            array.add(entry);
        }
        List<EventBridgeV2Service.PutEventsResult> results = service.putEvents(request, REGION);
        settle();
        return results;
    }

    private void putRaw(String bus, ObjectNode... entries) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        ArrayNode array = request.putArray("Entries");
        for (ObjectNode entry : entries) {
            array.add(entry);
        }
        service.putRawEvents(request, REGION, RawEntries.OPEN_FORMAT);
        settle();
    }

    private void putAvro(String bus) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        request.putObject("SchemaRegistryConfiguration").put("RegistryUri", "arn:aws:glue:us-east-1:000000000000:registry/r");
        request.putArray("Entries").add(RawEntries.of(new byte[] {1}, "application/avro"));
        service.putRawEvents(request, REGION, RawEntries.OPEN_FORMAT);
        settle();
    }

    private static ObjectNode rawEntry(String data, String contentType, String... metadata) {
        ObjectNode entry = RawEntries.of(data.getBytes(StandardCharsets.UTF_8), contentType);
        if (metadata.length > 0) {
            ObjectNode copied = entry.putObject("Metadata");
            for (int i = 0; i < metadata.length; i += 2) {
                copied.put(metadata[i], metadata[i + 1]);
            }
        }
        return entry;
    }

    private void settle() {
        await().atMost(10, TimeUnit.SECONDS).until(() -> forwarders.stream().allMatch(arn -> {
            OrderedQueue<?> queue = service.waitingInvocations(arn);
            return queue == null || !queue.isBusy();
        }));
    }

    private void awaitDownstream(int count) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertTrue(downstream.size() >= count));
    }

    private void awaitDeadLetters(int count) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(count, deadLetters.size()));
    }

    private JsonNode downstream(int index) {
        assertFalse(downstream.size() <= index);
        return json(downstream.get(index));
    }

    private JsonNode deadLetter(int index) {
        return json(deadLetters.get(index));
    }

    private static ObjectNode entry(String marker) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("Source", "src");
        entry.put("DetailType", "dt");
        entry.put("Detail", "{\"n\":\"" + marker + "\"}");
        return entry;
    }

    private static ObjectNode sized(String marker, int bodyChars, int padChars) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("Source", "src");
        entry.put("DetailType", "dt");
        entry.put("Detail", MAPPER.createObjectNode().put("n", marker).put("s", "x".repeat(bodyChars))
                .put("p", "y".repeat(padChars)).toString());
        return entry;
    }

    private static JsonNode json(String value) {
        try {
            return MAPPER.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}

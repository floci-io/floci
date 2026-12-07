package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.sqs.SqsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventBridgeV2LambdaDeliveryTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:handler";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";

    private LambdaService lambdaService;
    private SqsService sqsService;
    private EventBridgeV2Delivery delivery;
    private EventBridgeV2Service service;
    private String bus;

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        sqsService = mock(SqsService.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.baseUrl()).thenReturn("http://floci.test:4566");
        Clock clock = Clock.fixed(Instant.parse("2026-11-29T12:00:00Z"), ZoneOffset.UTC);
        delivery = new EventBridgeV2Delivery(sqsService, lambdaService, config, clock, (duration, scope) -> false);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        EventBridgeV2EventSources eventSources = new EventBridgeV2EventSources(
                AccountAwareStorageBackend.inMemory(ACCOUNT), mock(SecretsManagerService.class), regionResolver, clock,
                "http://floci.test:4566", mock(TlsCertificateManager.class), mock(EventBridgeService.class),
                mock(KmsService.class));
        service = new EventBridgeV2Service(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), regionResolver, delivery, eventSources, clock, true);
        bus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        when(lambdaService.invoke(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new InvokeResult(200, null, new byte[0], null, "request"));
    }

    @Test
    void createSubscriber_lambdaTarget_isStoredAsGiven() {
        SubscriberV2 subscriber = service.createSubscriber(json(request("s", invoke(FUNCTION,
                ",\"LambdaParameters\":{\"InvocationType\":\"EVENT\",\"InvocationTimeoutSeconds\":\"30\"}"))), REGION);

        assertEquals(FUNCTION, subscriber.getInvokeConfiguration().path("TargetArn").asString());
        assertEquals("EVENT", subscriber.getInvokeConfiguration().path("LambdaParameters").path("InvocationType")
                .asString());
        assertNull(subscriber.getInvokeConfiguration().get("SqsParameters"));
    }

    @ParameterizedTest
    @CsvSource({
            "arn:aws:lambda:us-east-1:000000000000:function:handler:live",
            "arn:aws:lambda:us-east-1:000000000000:function:handler:$LATEST",
            "arn:aws:lambda:us-east-1:000000000000:function:my.handler",
    })
    void createSubscriber_qualifiedOrDottedFunction_accepted(String target) {
        service.createSubscriber(json(request("s", invoke(target, ""))), REGION);
    }

    @Test
    void createSubscriber_emptyLambdaParametersAndQualifierDifferentFromTheArn_accepted() {
        service.createSubscriber(json(request("a", invoke(FUNCTION, ",\"LambdaParameters\":{}"))), REGION);
        service.createSubscriber(json(request("b", invoke(FUNCTION + ":live",
                ",\"LambdaParameters\":{\"Qualifier\":\"other\",\"TenantId\":\"t\",\"DurableExecutionName\":\"d\"}"))),
                REGION);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "arn:aws:lambda:us-east-1:000000000000:function|InvokeConfiguration.TargetArn: TargetArn resource must be "
                    + "of the form function:{name}[:{qualifier}]",
            "arn:aws:lambda:us-east-1:000000000000:layer:l:1|InvokeConfiguration.TargetArn: TargetArn resource must be "
                    + "of the form function:{name}[:{qualifier}]",
            "arn:aws:lambda:eu-west-1:000000000000:function:f|InvokeConfiguration.TargetArn: TargetArn must be in "
                    + "region us-east-1",
            "arn:aws:sqs:eu-west-1:000000000000:q|InvokeConfiguration.TargetArn: TargetArn must be in region us-east-1",
            "arn:aws:lambda:us-east-1:123456789012:function:f|Target resource account (123456789012) must match the "
                    + "subscriber account (000000000000)",
            "arn:aws:sqs:us-east-1:123456789012:q|Target resource account (123456789012) must match the subscriber "
                    + "account (000000000000)",
            "arn:aws:sns:us-east-1:000000000000:t|Floci delivers EventBridge V2 events only to Amazon SQS queues and "
                    + "AWS Lambda functions; arn:aws:sns:us-east-1:000000000000:t is not one.",
    })
    void createSubscriber_refusedTarget_awsMessage(String target, String message) {
        AwsException e = assertThrows(AwsException.class,
                () -> service.createSubscriber(json(request("s", invoke(target, ""))), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(message, e.getMessage());
    }

    @Test
    void createSubscriber_theResourceFormComesBeforeTheRegionAndTheRegionBeforeTheAccount() {
        assertMessage("InvokeConfiguration.TargetArn: TargetArn resource must be of the form function:{name}[:{qualifier}]",
                "arn:aws:lambda:eu-west-1:123456789012:function", "");
        assertMessage("InvokeConfiguration.TargetArn: TargetArn must be in region us-east-1",
                "arn:aws:lambda:eu-west-1:123456789012:function:f", "");
    }

    @Test
    void createSubscriber_theAccountComesBeforeTheParameterBlock() {
        assertMessage("Target resource account (123456789012) must match the subscriber account (000000000000)",
                "arn:aws:lambda:us-east-1:123456789012:function:f", ",\"SqsParameters\":{}");
    }

    @Test
    void createSubscriber_deadLetterQueueOfAnotherRegionOrAccount_refusedRegionFirst() {
        assertDeadLetterRefused("OnFailureConfiguration.Arn region 'eu-west-1' must match the caller's region "
                + "'us-east-1'", "arn:aws:sqs:eu-west-1:000000000000:dead");
        assertDeadLetterRefused("OnFailureConfiguration.Arn account '123456789012' must match the caller's account "
                + "'000000000000'", "arn:aws:sqs:us-east-1:123456789012:dead");
        assertDeadLetterRefused("OnFailureConfiguration.Arn region 'eu-west-1' must match the caller's region "
                + "'us-east-1'", "arn:aws:sqs:eu-west-1:123456789012:dead");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:sqs:us-east-1:000000000000:x/123456789012/victim",
            "arn:aws:sns:us-east-1:000000000000:topic",
            "arn:aws:sqs:us-east-1:000000000000:",
            "dead",
    })
    void createSubscriber_deadLetterArnBreakingTheModelPattern_refusedWithThePatternAndNothingStored(String arn) {
        assertDeadLetterRefused(patternMessage(arn), arn);

        assertTrue(service.listSubscribers(json("{}"), REGION).items().isEmpty());
    }

    @Test
    void updateSubscriber_slashedDeadLetterArn_refusedWithThePatternAndNothingChanges() {
        SubscriberV2 created = service.createSubscriber(json(request("s", invoke(FUNCTION, ""),
                "arn:aws:sqs:us-east-1:000000000000:dead")), REGION);
        String slashed = "arn:aws:sqs:us-east-1:000000000000:x/123456789012/victim";

        AwsException e = assertThrows(AwsException.class, () -> service.updateSubscriber(json("{\"SubscriberArn\":\""
                + created.getArn() + "\",\"OnFailureConfiguration\":{\"Arn\":\"" + slashed + "\"}}"), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(patternMessage(slashed), e.getMessage());
        assertEquals("arn:aws:sqs:us-east-1:000000000000:dead",
                service.describeSubscriber(json("{\"SubscriberArn\":\"" + created.getArn() + "\"}"), REGION)
                        .getOnFailureConfiguration().path("Arn").asString());
    }

    @ParameterizedTest
    @ValueSource(ints = {81, 76})
    void createSubscriber_deadLetterQueueNameOverTheLimit_refused(int length) {
        String arn = "arn:aws:sqs:us-east-1:000000000000:" + "q".repeat(length) + (length == 76 ? ".fifo" : "");
        assertDeadLetterRefused(patternMessage(arn), arn);
    }

    @ParameterizedTest
    @ValueSource(ints = {80, 75})
    void createSubscriber_deadLetterQueueNameAtTheLimit_accepted(int length) {
        String arn = "arn:aws:sqs:us-east-1:000000000000:" + "q".repeat(length) + (length == 75 ? ".fifo" : "");
        SubscriberV2 subscriber = service.createSubscriber(json(request("s", invoke(FUNCTION, ""), arn)), REGION);
        assertEquals(arn, subscriber.getOnFailureConfiguration().path("Arn").asString());
    }

    @Test
    void createSubscriber_theTargetComesBeforeTheDeadLetterQueue() {
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(request("s",
                invoke("arn:aws:lambda:us-east-1:123456789012:function:f", ""),
                "arn:aws:sqs:us-east-1:123456789012:dead")), REGION));
        assertEquals("Target resource account (123456789012) must match the subscriber account (000000000000)",
                e.getMessage());
    }

    @Test
    void createSubscriber_fifoOrMissingDeadLetterQueueOfTheCallersAccount_accepted() {
        SubscriberV2 subscriber = service.createSubscriber(json(request("s", invoke(FUNCTION, ""),
                "arn:aws:sqs:us-east-1:000000000000:dead.fifo")), REGION);
        assertEquals("arn:aws:sqs:us-east-1:000000000000:dead.fifo",
                subscriber.getOnFailureConfiguration().path("Arn").asString());
    }

    @Test
    void updateSubscriber_deadLetterQueueOfAnotherAccount_refusedAndNothingChanges() {
        SubscriberV2 created = service.createSubscriber(json(request("s", invoke(FUNCTION, ""),
                "arn:aws:sqs:us-east-1:000000000000:dead")), REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.updateSubscriber(json("{\"SubscriberArn\":\""
                + created.getArn() + "\",\"OnFailureConfiguration\":{\"Arn\":"
                + "\"arn:aws:sqs:us-east-1:123456789012:dead\"}}"), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("OnFailureConfiguration.Arn account '123456789012' must match the caller's account "
                + "'000000000000'", e.getMessage());
        assertEquals("arn:aws:sqs:us-east-1:000000000000:dead",
                service.describeSubscriber(json("{\"SubscriberArn\":\"" + created.getArn() + "\"}"), REGION)
                        .getOnFailureConfiguration().path("Arn").asString());
    }

    @Test
    void createSubscriber_wrongParameterBlock_namesTheExpectedOne() {
        assertMessage("SqsParameters is not supported for target " + FUNCTION + ". Expected LambdaParameters", FUNCTION,
                ",\"SqsParameters\":{}");
        assertMessage("LambdaParameters is not supported for target " + QUEUE + ". Expected SqsParameters", QUEUE,
                ",\"LambdaParameters\":{}");
    }

    @Test
    void createSubscriber_severalWrongBlocks_namesTheFirstInTheModelOrder() {
        assertMessage("SqsParameters is not supported for target " + FUNCTION + ". Expected LambdaParameters", FUNCTION,
                ",\"SnsParameters\":{},\"SqsParameters\":{}");
    }

    @Test
    void createSubscriber_theParameterBlockComesBeforeItsValues() {
        assertMessage("SqsParameters is not supported for target " + FUNCTION + ". Expected LambdaParameters", FUNCTION,
                ",\"SqsParameters\":{},\"LambdaParameters\":{\"InvocationType\":\"x\"}");
    }

    @Test
    void createSubscriber_unknownInvocationType_validationError() {
        assertMessage("1 validation error detected: Value at 'invokeConfiguration.lambdaParameters.invocationType' "
                + "failed to satisfy constraint: Member must satisfy enum value set: [REQUEST_RESPONSE, EVENT]",
                FUNCTION, ",\"LambdaParameters\":{\"InvocationType\":\"Event\"}");
    }

    @ParameterizedTest
    @CsvSource({"0", "-1", "31", "901"})
    void createSubscriber_timeoutOutsideTheRange_refused(String timeout) {
        assertMessage("InvocationTimeoutSeconds must be between 1 and 30", FUNCTION,
                ",\"LambdaParameters\":{\"InvocationTimeoutSeconds\":\"" + timeout + "\"}");
    }

    @Test
    void createSubscriber_timeoutThatIsNeitherAnIntegerNorAnExpression_refused() {
        assertMessage("InvocationTimeoutSeconds must be a valid integer or a JSONata expression", FUNCTION,
                ",\"LambdaParameters\":{\"InvocationTimeoutSeconds\":\"abc\"}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"1", "30", "{% $events.Data.detail.t %}"})
    void createSubscriber_timeoutInRangeOrAPath_accepted(String timeout) {
        service.createSubscriber(json(request("s", invoke(FUNCTION,
                ",\"LambdaParameters\":{\"InvocationTimeoutSeconds\":\"" + timeout + "\"}"))), REGION);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"Qualifier", "TenantId", "DurableExecutionName", "InvocationTimeoutSeconds"})
    void createSubscriber_expressionFloci_doesNotEvaluate_refused(String member) {
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(request("s",
                invoke(FUNCTION, ",\"LambdaParameters\":{\"" + member + "\":\"{% $uppercase($events.Data.source) %}\"}"))),
                REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertTrue(e.getMessage().startsWith("LambdaParameters." + member), e.getMessage());
    }

    @Test
    void updateSubscriber_againstAStoredLambdaTarget_checksTheBlock() {
        SubscriberV2 created = service.createSubscriber(json(request("s", invoke(FUNCTION, ""))), REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.updateSubscriber(json("{\"SubscriberArn\":\""
                + created.getArn() + "\",\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE
                + "\",\"SqsParameters\":{\"MessageGroupId\":\"g\"}}}"), REGION));
        assertEquals("SqsParameters is not supported for target " + FUNCTION + ". Expected LambdaParameters",
                e.getMessage());

        SubscriberV2 updated = service.updateSubscriber(json("{\"SubscriberArn\":\"" + created.getArn()
                + "\",\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE
                + "\",\"LambdaParameters\":{\"InvocationType\":\"EVENT\"}}}"), REGION);
        assertEquals(FUNCTION, updated.getInvokeConfiguration().path("TargetArn").asString());
        assertEquals("EVENT", updated.getInvokeConfiguration().path("LambdaParameters").path("InvocationType").asString());
    }

    @Test
    void deliver_raw_batchesAnArrayOfTheEventData() {
        SubscriberV2 subscriber = lambdaSubscriber("", null);

        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(subscriber,
                List.of(event("1", "{\"detail\":{\"n\":1}}")));

        assertEquals(List.of("[{\"detail\":{\"n\":1}}]"), eventsOf(batches));
        verify(lambdaService, never()).invoke(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void deliver_withMetadata_batchesDataMetadataAndSystemMetadata() {
        SubscriberV2 subscriber = lambdaSubscriber("", "WITH_METADATA");

        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(subscriber,
                List.of(event("1", "{\"detail\":{\"n\":1}}")));

        assertEquals(List.of("[{\"Data\":{\"detail\":{\"n\":1}},\"Metadata\":{},\"SystemMetadata\":"
                + "{\"aws:SequenceNumber\":\"1\"}}]"), eventsOf(batches));
    }

    @Test
    void deliver_threeEventsOfOnePublish_oneBatchInSequenceOrder() {
        SubscriberV2 subscriber = lambdaSubscriber("", null);

        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(subscriber,
                List.of(event("1", "{\"n\":1}"), event("2", "{\"n\":2}"), event("3", "{\"n\":3}")));

        assertEquals(List.of("[{\"n\":1},{\"n\":2},{\"n\":3}]"), eventsOf(batches));
    }

    @Test
    void deliver_maxBatchSizeOfTwo_splitsFiveEventsTwoTwoOne() {
        SubscriberV2 subscriber = lambdaSubscriber("", null);
        subscriber.setBatchConfiguration(json("{\"MaxBatchSize\":2,\"MaxBatchWindowInSeconds\":5}"));

        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(subscriber,
                List.of(event("1", "{\"n\":1}"), event("2", "{\"n\":2}"), event("3", "{\"n\":3}"),
                        event("4", "{\"n\":4}"), event("5", "{\"n\":5}")));

        assertEquals(List.of("[{\"n\":1},{\"n\":2}]", "[{\"n\":3},{\"n\":4}]", "[{\"n\":5}]"), eventsOf(batches));
    }

    @Test
    void deliver_noBatchConfiguration_tenEventsToABatch() {
        SubscriberV2 subscriber = lambdaSubscriber("", null);
        List<PublishedEvent> events = new ArrayList<>();
        for (int i = 1; i <= 11; i++) {
            events.add(event(Integer.toString(i), "{\"n\":" + i + "}"));
        }

        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(subscriber, events);

        assertEquals(2, batches.size());
        assertEquals(10, batches.get(0).events().size());
        assertEquals(1, batches.get(1).events().size());
    }

    @Test
    void deliver_qualifierExpression_resolvedPerEventAndTheBatchSplitsWhereItChanges() {
        SubscriberV2 subscriber = lambdaSubscriber(
                ",\"LambdaParameters\":{\"Qualifier\":\"{% $events.Data.q %}\"}", null);

        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(subscriber,
                List.of(event("1", "{\"q\":\"a\"}"), event("2", "{\"q\":\"a\"}"), event("3", "{\"q\":\"b\"}"),
                        event("4", "{\"q\":\"a\"}")));

        assertEquals(List.of("a", "b", "a"), batches.stream().map(EventBridgeV2Delivery.LambdaBatch::qualifier).toList());
        assertEquals(List.of(2, 1, 1), batches.stream().map(batch -> batch.events().size()).toList());
    }

    @Test
    void deliver_eventWhoseQualifierExpressionHasNoValue_isDroppedAndTheRestBatched() {
        SubscriberV2 subscriber = lambdaSubscriber(
                ",\"LambdaParameters\":{\"Qualifier\":\"{% $events.Data.q %}\"}", null);

        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(subscriber,
                List.of(event("1", "{\"n\":1}"), event("2", "{\"q\":\"a\",\"n\":2}")));

        assertEquals(List.of("[{\"q\":\"a\",\"n\":2}]"), eventsOf(batches));
    }

    @Test
    void invoke_rawBatch_sendsTheArrayAsRequestResponse() {
        SubscriberV2 subscriber = lambdaSubscriber("", null);

        invokeAll(deliver(subscriber, List.of(event("1", "{\"detail\":{\"n\":1}}"))));

        assertEquals("[{\"detail\":{\"n\":1}}]", payloads(1).getFirst());
        verify(lambdaService).invoke(eq(REGION), eq(FUNCTION), any(), any(), eq(InvocationType.RequestResponse),
                any(), any());
    }

    @Test
    void invoke_maxBatchSizeOfOne_sendsEachEventAloneNotInAnArray() {
        SubscriberV2 subscriber = lambdaSubscriber("", null);
        subscriber.setBatchConfiguration(json("{\"MaxBatchSize\":1}"));

        invokeAll(deliver(subscriber, List.of(event("1", "{\"n\":1}"), event("2", "{\"n\":2}"))));

        assertEquals(List.of("{\"n\":1}", "{\"n\":2}"), payloads(2));
    }

    @Test
    void invoke_maxBatchSizeOfOneWithMetadata_sendsTheEventAlone() {
        SubscriberV2 subscriber = lambdaSubscriber("", "WITH_METADATA");
        subscriber.setBatchConfiguration(json("{\"MaxBatchSize\":1}"));

        invokeAll(deliver(subscriber, List.of(event("1", "{\"detail\":{\"n\":1}}"))));

        assertEquals("{\"Data\":{\"detail\":{\"n\":1}},\"Metadata\":{},\"SystemMetadata\":"
                + "{\"aws:SequenceNumber\":\"1\"}}", payloads(1).getFirst());
    }

    @Test
    void invoke_maxBatchSizeOfTwoAndOneEvent_sendsAnArrayOfOne() {
        SubscriberV2 subscriber = lambdaSubscriber("", null);
        subscriber.setBatchConfiguration(json("{\"MaxBatchSize\":2}"));

        invokeAll(deliver(subscriber, List.of(event("1", "{\"n\":1}"))));

        assertEquals("[{\"n\":1}]", payloads(1).getFirst());
    }

    @Test
    void invoke_maxBatchSizeChangedToOneAfterBatching_keepsTheArray() {
        SubscriberV2 subscriber = lambdaSubscriber("", null);
        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(subscriber,
                List.of(event("1", "{\"n\":1}"), event("2", "{\"n\":2}")));
        subscriber.setBatchConfiguration(json("{\"MaxBatchSize\":1}"));

        invokeAll(batches);

        assertEquals("[{\"n\":1},{\"n\":2}]", payloads(1).getFirst());
    }

    @Test
    void invoke_literalQualifier_isPassedToInvoke() {
        SubscriberV2 subscriber = lambdaSubscriber(",\"LambdaParameters\":{\"Qualifier\":\"live\"}", null);

        invokeAll(deliver(subscriber, List.of(event("1", "{\"n\":1}"))));

        ArgumentCaptor<String> qualifier = ArgumentCaptor.forClass(String.class);
        verify(lambdaService).invoke(any(), any(), qualifier.capture(), any(), any(), any(), any());
        assertEquals("live", qualifier.getValue());
    }

    @Test
    void invoke_qualifierExpression_passesEachBatchItsQualifier() {
        SubscriberV2 subscriber = lambdaSubscriber(
                ",\"LambdaParameters\":{\"Qualifier\":\"{% $events.Data.q %}\"}", null);

        invokeAll(deliver(subscriber, List.of(event("1", "{\"q\":\"a\"}"), event("2", "{\"q\":\"b\"}"))));

        ArgumentCaptor<String> qualifier = ArgumentCaptor.forClass(String.class);
        verify(lambdaService, times(2)).invoke(any(), any(), qualifier.capture(), any(), any(), any(), any());
        assertEquals(List.of("a", "b"), qualifier.getAllValues());
    }

    @Test
    void invoke_durableExecutionName_isPassedToInvoke() {
        SubscriberV2 subscriber = lambdaSubscriber(",\"LambdaParameters\":{\"DurableExecutionName\":\"run-1\"}", null);

        invokeAll(deliver(subscriber, List.of(event("1", "{\"n\":1}"))));

        verify(lambdaService).invoke(eq(REGION), eq(FUNCTION), any(), any(), any(), any(), eq("run-1"));
    }

    @Test
    void invoke_invocationType_eventIsAsynchronousAndTheDefaultAndRequestResponseAreSynchronous() {
        invokeAll(deliver(lambdaSubscriber(",\"LambdaParameters\":{\"InvocationType\":\"EVENT\"}", null),
                List.of(event("1", "{}"))));
        invokeAll(deliver(
                lambdaSubscriber(",\"LambdaParameters\":{\"InvocationType\":\"REQUEST_RESPONSE\"}", null),
                List.of(event("1", "{}"))));
        invokeAll(deliver(lambdaSubscriber("", null), List.of(event("1", "{}"))));

        verify(lambdaService, times(1)).invoke(any(), any(), any(), any(), eq(InvocationType.Event), any(), any());
        verify(lambdaService, times(2)).invoke(any(), any(), any(), any(), eq(InvocationType.RequestResponse), any(),
                any());
    }

    @Test
    void invoke_failedInvoke_isLoggedAndTheNextBatchStillSent() {
        SubscriberV2 subscriber = lambdaSubscriber("", null);
        subscriber.setBatchConfiguration(json("{\"MaxBatchSize\":1}"));
        subscriber.setRetryPolicy(json("{\"MaxRetryAttempts\":0}"));
        when(lambdaService.invoke(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("ResourceNotFoundException", "Function not found", 404))
                .thenReturn(new InvokeResult(200, "Unhandled", new byte[0], null, "request"));

        invokeAll(deliver(subscriber,
                List.of(event("1", "{\"n\":1}"), event("2", "{\"n\":2}"), event("3", "{\"n\":3}"))));

        assertEquals(List.of("{\"n\":1}", "{\"n\":2}", "{\"n\":3}"), payloads(3));
    }

    @Test
    void deliver_queueTarget_returnsOneBatchAndItsAttemptSendsOneMessagePerEvent() {
        SubscriberV2 subscriber = new SubscriberV2();
        subscriber.setArn("arn:aws:events:us-east-1:000000000000:subscriber/q/abc");
        subscriber.setInvokeConfiguration(json("{\"TargetArn\":\"" + QUEUE + "\",\"RoleArn\":\"" + ROLE + "\"}"));

        List<EventBridgeV2Delivery.Batch> batches = delivery.deliver(subscriber,
                List.of(event("1", "{\"n\":1}"), event("2", "{\"n\":2}")));

        assertEquals(1, batches.size());
        verify(sqsService, never()).sendMessage(any(), any(), any(), any(), any(), any(), any());
        assertNull(delivery.attempt(batches.get(0)));
        verify(sqsService, times(2)).sendMessage(any(), any(), any(), any(), any(), any(), any());
        verify(lambdaService, never()).invoke(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void putEvents_returnsBeforeASlowSynchronousInvokeFinishes() {
        service.createSubscriber(json(request("s", invoke(FUNCTION, ""))), REGION);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        when(lambdaService.invoke(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            entered.countDown();
            release.await(30, TimeUnit.SECONDS);
            return new InvokeResult(200, null, new byte[0], null, "request");
        });

        List<EventBridgeV2Service.PutEventsResult> results = service.putEvents(json("{\"EventBusArn\":\"" + bus
                + "\",\"Entries\":[{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"), REGION);
        List<EventBridgeV2Service.PutEventsResult> second = service.putEvents(json("{\"EventBusArn\":\"" + bus
                + "\",\"Entries\":[{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"), REGION);

        assertEquals(1, results.size());
        assertEquals(1, second.size());
        await().atMost(5, TimeUnit.SECONDS).until(() -> entered.getCount() == 0);
        verify(lambdaService, times(1)).invoke(any(), any(), any(), any(), any(), any(), any());
        release.countDown();
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> verify(lambdaService, times(2)).invoke(any(), any(),
                any(), any(), any(), any(), any()));
    }

    @Test
    void putEvents_oneCallWithThreeEvents_oneInvocation() {
        service.createSubscriber(json(request("s", invoke(FUNCTION, ""))), REGION);

        service.putEvents(json("{\"EventBusArn\":\"" + bus + "\",\"Entries\":["
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"},"
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"},"
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"), REGION);

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> verify(lambdaService).invoke(any(), any(), any(),
                payload.capture(), any(), any(), any()));
        assertEquals(3, size(payload.getValue()));
    }

    @Test
    void clear_whileASlowInvocationRuns_dropsTheWaitingInvocations() {
        SubscriberV2 subscriber = service.createSubscriber(json(request("s", invoke(FUNCTION, ""))), REGION);
        CountDownLatch release = blockInvocations();
        putOneEvent();
        awaitInvocations(1);
        putOneEvent();
        putOneEvent();
        OrderedQueue<EventBridgeV2Delivery.Batch> waiting = service.waitingInvocations(subscriber.getArn());
        assertEquals(2, waiting.size());

        service.clear();

        assertEquals(0, waiting.size());
        assertNull(service.waitingInvocations(subscriber.getArn()));
        release.countDown();
        verify(lambdaService, times(1)).invoke(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void deleteSubscriber_whileASlowInvocationRuns_dropsTheWaitingInvocations() {
        SubscriberV2 subscriber = service.createSubscriber(json(request("s", invoke(FUNCTION, ""))), REGION);
        CountDownLatch release = blockInvocations();
        putOneEvent();
        awaitInvocations(1);
        putOneEvent();
        putOneEvent();
        OrderedQueue<EventBridgeV2Delivery.Batch> waiting = service.waitingInvocations(subscriber.getArn());
        assertEquals(2, waiting.size());

        service.deleteSubscriber(subscriber.getArn(), REGION);

        assertEquals(0, waiting.size());
        assertNull(service.waitingInvocations(subscriber.getArn()));
        release.countDown();
        verify(lambdaService, times(1)).invoke(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void putEvents_manyPublishesBehindASlowFunction_neverRunTwoInvocationsAtOnce() {
        service.createSubscriber(json(request("s", invoke(FUNCTION, ""))), REGION);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger highest = new AtomicInteger();
        when(lambdaService.invoke(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            highest.accumulateAndGet(running.incrementAndGet(), Math::max);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
            running.decrementAndGet();
            return new InvokeResult(200, null, new byte[0], null, "request");
        });

        for (int i = 0; i < 40; i++) {
            putOneEvent();
        }

        awaitInvocations(40);
        assertEquals(1, highest.get());
    }

    @Test
    void deliver_raw_keepsTheTextOfARawJsonEventAsSent() {
        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(lambdaSubscriber("", null),
                List.of(rawEvent("{\"n\":1.50}", "application/json", "{\"n\":1.50}"),
                        rawEvent("[1.50 , 2]", "application/json", "[1.50 , 2]")));

        assertEquals(List.of("[{\"n\":1.50},[1.50 , 2]]"), eventsOf(batches));
    }

    @Test
    void deliver_raw_aSingleEventOfMaxBatchSizeOneIsSentAlone() {
        SubscriberV2 subscriber = lambdaSubscriber(",\"LambdaParameters\":{}", null);
        subscriber.setBatchConfiguration(json("{\"MaxBatchSize\":1}"));

        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(subscriber,
                List.of(rawEvent("{\"n\":1.50}", "application/json", "{\"n\":1.50}")));
        invokeAll(batches);

        assertEquals("{\"n\":1.50}", batches.getFirst().payload().toString());
        assertEquals(List.of("{\"n\":1.50}"), payloads(1));
    }

    @Test
    void deliver_raw_theRawTextReachesTheFunctionInTheArray() {
        invokeAll(deliver(lambdaSubscriber("", null), List.of(rawEvent("{\"n\":1.50}", "application/json",
                "{\"n\":1.50}"))));

        assertEquals(List.of("[{\"n\":1.50}]"), payloads(1));
    }

    @Test
    void deliver_raw_aWebhookEventKeepsTheTextOfItsBody() {
        PublishedEvent event = WebhookEvents.event(json("{\"e\":100.0}"), "{ \"e\" : 1e2 }".getBytes(
                StandardCharsets.UTF_8), Map.of(), "g", Instant.parse("2026-12-07T00:00:00Z"), "id", "1");

        assertEquals(List.of("[{ \"e\" : 1e2 }]"), eventsOf(deliver(lambdaSubscriber("", null), List.of(event))));
    }

    @Test
    void deliver_raw_bytesAreAJsonStringOfTheirBase64TextAndEmptyBytesAnEmptyString() {
        List<EventBridgeV2Delivery.LambdaBatch> batches = deliver(lambdaSubscriber("", null),
                List.of(rawEvent("", "application/octet-stream", "AQID"),
                        rawEvent("", "application/octet-stream", "")));

        assertEquals(List.of("[\"AQID\",\"\"]"), eventsOf(batches));
    }

    @Test
    void deliver_withMetadata_aRawJsonEventIsWrittenAsParsedAndBytesAsBase64OrNull() {
        SubscriberV2 subscriber = lambdaSubscriber("", "WITH_METADATA");
        PublishedEvent json = rawEvent("{\"n\":1.5}", "application/json", "{\"n\":1.50}");
        PublishedEvent bytes = rawEvent("", "application/octet-stream", "AQID");
        PublishedEvent empty = rawEvent("", "application/octet-stream", "");

        List<String> events = eventsOf(deliver(subscriber, List.of(json, bytes, empty)));

        assertEquals(1, events.size());
        assertTrue(events.getFirst().startsWith("[{\"Data\":{\"n\":1.5},"), events.getFirst());
        assertTrue(events.getFirst().contains("{\"Data\":\"AQID\","), events.getFirst());
        assertTrue(events.getFirst().contains("{\"Data\":null,"), events.getFirst());
    }

    private static PublishedEvent rawEvent(String data, String contentType, String rawData) {
        ObjectNode system = JsonNodeFactory.instance.objectNode();
        system.put("ContentType", contentType);
        system.put("aws:SequenceNumber", "1");
        JsonNode node = "application/json".equals(contentType) ? json(data)
                : rawData.isEmpty() ? NullNode.getInstance() : StringNode.valueOf(rawData);
        return new PublishedEvent(node, JsonNodeFactory.instance.objectNode(), system, rawData);
    }

    private CountDownLatch blockInvocations() {
        CountDownLatch release = new CountDownLatch(1);
        when(lambdaService.invoke(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            release.await(30, TimeUnit.SECONDS);
            return new InvokeResult(200, null, new byte[0], null, "request");
        });
        return release;
    }

    private void putOneEvent() {
        service.putEvents(json("{\"EventBusArn\":\"" + bus + "\",\"Entries\":["
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"),
                REGION);
    }

    private void awaitInvocations(int count) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> verify(lambdaService, atLeast(count)).invoke(any(),
                any(), any(), any(), any(), any(), any()));
    }

    private List<EventBridgeV2Delivery.LambdaBatch> deliver(SubscriberV2 subscriber, List<PublishedEvent> events) {
        return delivery.deliver(subscriber, events).stream().map(EventBridgeV2Delivery.LambdaBatch.class::cast).toList();
    }

    private void invokeAll(List<EventBridgeV2Delivery.LambdaBatch> batches) {
        batches.forEach(batch -> delivery.invoke(batch, new OrderedQueue<>()));
    }

    private static List<String> eventsOf(List<EventBridgeV2Delivery.LambdaBatch> batches) {
        return batches.stream().map(batch -> batch.events().toString()).toList();
    }

    private int size(byte[] payload) {
        try {
            return MAPPER.readTree(payload).size();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private List<String> payloads(int invocations) {
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> verify(lambdaService, times(invocations)).invoke(any(),
                any(), any(), payload.capture(), any(), any(), any()));
        return payload.getAllValues().stream().map(bytes -> new String(bytes, StandardCharsets.UTF_8)).toList();
    }

    private void assertMessage(String message, String target, String extra) {
        AwsException e = assertThrows(AwsException.class,
                () -> service.createSubscriber(json(request("s", invoke(target, extra))), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    private static String patternMessage(String arn) {
        return "1 validation error detected: Value '" + arn + "' at 'onFailureConfiguration.arn' failed to satisfy "
                + "constraint: Member must satisfy regular expression pattern: arn:aws(-[a-z0-9]+)*:sqs:"
                + "[a-z][a-z0-9]*(-[a-z0-9]+)*:[0-9]{12}:([A-Za-z0-9_-]{1,80}|[A-Za-z0-9_-]{1,75}\\.fifo)"
                + "(?![\\s\\S]).*";
    }

    private void assertDeadLetterRefused(String message, String queueArn) {
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(
                json(request("s", invoke(FUNCTION, ""), queueArn)), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(message, e.getMessage());
    }

    private String request(String name, String invokeConfiguration, String deadLetterQueueArn) {
        return request(name, invokeConfiguration).replaceFirst("}$", ",\"OnFailureConfiguration\":{\"Arn\":\""
                + deadLetterQueueArn + "\"}}");
    }

    private String request(String name, String invokeConfiguration) {
        return "{\"Name\":\"" + name + "\",\"EventBusArn\":\"" + bus + "\",\"InvokeConfiguration\":"
                + invokeConfiguration + "}";
    }

    private static String invoke(String target, String extra) {
        return "{\"TargetArn\":\"" + target + "\",\"RoleArn\":\"" + ROLE + "\"" + extra + "}";
    }

    private static SubscriberV2 lambdaSubscriber(String extra, String transformerType) {
        SubscriberV2 subscriber = new SubscriberV2();
        subscriber.setArn("arn:aws:events:us-east-1:000000000000:subscriber/f/" + System.nanoTime());
        subscriber.setInvokeConfiguration(json(invoke(FUNCTION, extra)));
        if (transformerType != null) {
            subscriber.setTransformer(json("{\"Type\":\"" + transformerType + "\"}"));
        }
        return subscriber;
    }

    private static PublishedEvent event(String sequenceNumber, String data) {
        ObjectNode system = JsonNodeFactory.instance.objectNode();
        system.put("aws:SequenceNumber", sequenceNumber);
        return new PublishedEvent(json(data), JsonNodeFactory.instance.objectNode(), system);
    }

    private static JsonNode json(String value) {
        try {
            return MAPPER.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}

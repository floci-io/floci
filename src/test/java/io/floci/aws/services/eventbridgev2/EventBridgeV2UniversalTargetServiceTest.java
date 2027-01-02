package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.pipes.FilterPatternCheck;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class EventBridgeV2UniversalTargetServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String SEND = "{\"QueueUrl\":\"u\",\"MessageBody\":\"b\"}";
    private static final String SQS_BLOCK_REFUSAL = "SqsParameters is not supported for target "
            + "arn:aws:events:::aws-sdk:sqs:sendMessage. Expected UniversalTargetParameters";
    private static final String REQUIRED_BLOCK = "UniversalTargetParameters is required when TargetArn is a USI "
            + "target";
    private static final String BATCH_REFUSAL = "BatchConfiguration must be provided with valid MaxBatchSize and "
            + "MaxBatchWindow values for USI targets";
    private static final String TRANSFORMER_REFUSAL = "Transformer can't be set for a Universal target. Specify "
            + "input transformation in UniversalTargetParameters.Input instead. JSONata expressions are supported "
            + "using {% ... %} syntax.";
    private static final String TIMEOUT_REFUSAL = "InvocationTimeoutSeconds must be between 1 and 30";
    private static final String UNKNOWN_API = "The api frobnicate is not valid for the service dynamodb";
    private static final String MISSING_ITEM = "UniversalTargetParameters.Input is missing required field(s): "
            + "Item, TableName";
    private static final String NOT_JSON = "UniversalTargetParameters.Input must be valid JSON when no JSONata "
            + "expressions are present";

    private EventBridgeV2Service service;
    private String bus;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-10-28T12:00:00.123Z"), ZoneOffset.UTC);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        EventBridgeV2EventSources eventSources = new EventBridgeV2EventSources(
                AccountAwareStorageBackend.inMemory(ACCOUNT), mock(SecretsManagerService.class), regionResolver, clock,
                "http://floci.test:4566", mock(TlsCertificateManager.class), mock(EventBridgeService.class),
                mock(KmsService.class));
        service = new EventBridgeV2Service(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                regionResolver, mock(EventBridgeV2Delivery.class), eventSources, clock, true);
        bus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
    }

    private static JsonNode json(String value) {
        return MAPPER.readTree(value);
    }

    private ObjectNode universal(String arnResource, String input) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", "s");
        request.put("EventBusArn", bus);
        ObjectNode invoke = request.putObject("InvokeConfiguration");
        invoke.put("TargetArn", "arn:aws:events:::" + arnResource);
        invoke.put("RoleArn", ROLE);
        if (input != null) {
            invoke.putObject("UniversalTargetParameters").put("Input", input);
        }
        request.putObject("BatchConfiguration").put("MaxBatchSize", 1).put("MaxBatchWindowInSeconds", 0);
        return request;
    }

    private ObjectNode sendMessage() {
        return universal("aws-sdk:sqs:sendMessage", SEND);
    }

    private ObjectNode putItem() {
        return universal("aws-sdk:dynamodb:putItem", "{\"TableName\":\"t\",\"Item\":{}}");
    }

    private ObjectNode startFlow() {
        return universal("aws-sdk:appflow:startFlow", "{\"FlowName\":\"f\"}");
    }

    private static ObjectNode invoke(ObjectNode request) {
        return (ObjectNode) request.get("InvokeConfiguration");
    }

    private static ObjectNode parameters(ObjectNode request) {
        return (ObjectNode) invoke(request).get("UniversalTargetParameters");
    }

    private static String badFilter() {
        return "{\"Filters\":[{\"Scope\":\"DATA\",\"Pattern\":\"{\\\"a\\\":[{\\\"wildcard\\\":\\\"x*\\\"}]}\"}]}";
    }

    private AwsException refusal(ObjectNode request) {
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(request, REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        return e;
    }

    private String message(ObjectNode request) {
        return refusal(request).getMessage();
    }

    private void assertRefused(String expected, ObjectNode request) {
        assertEquals(expected, message(request));
    }

    private void assertFirst(String winner, ObjectNode both, ObjectNode loserAlone) {
        assertEquals(winner, message(both));
        assertNotEquals(winner, message(loserAlone), "the two faults must differ");
    }

    @Test
    void createSubscriber_aUniversalTarget_isStoredAndDescribedAsGiven() {
        ObjectNode request = sendMessage();
        parameters(request).put("InvocationTimeoutSeconds", "5");

        SubscriberV2 created = service.createSubscriber(request, REGION);
        SubscriberV2 described = service.describeSubscriber(json("{\"SubscriberArn\":\"" + created.getArn() + "\"}"),
                REGION);

        assertEquals(invoke(request), described.getInvokeConfiguration());
        assertNull(described.getTransformer());
        assertEquals(request.get("BatchConfiguration"), described.getBatchConfiguration());
        assertEquals(TargetType.UNIVERSAL, TargetType.of(described));
    }

    @Test
    void createSubscriber_aUniversalTargetOfAnotherPartition_isRefusedAfterTheArnChecks() {
        ObjectNode request = sendMessage();
        invoke(request).put("TargetArn", "arn:aws-cn:events:::aws-sdk:sqs:sendMessage");

        assertRefused("InvokeConfiguration.TargetArn: TargetArn must be in partition aws", request);
    }

    @Test
    void createSubscriber_aUniversalTargetThatNamesARegionOrAnAccount_isNotASupportedSubscriberTarget() {
        ObjectNode request = sendMessage();
        invoke(request).put("TargetArn", "arn:aws:events:eu-west-1:000000000000:aws-sdk:sqs:sendMessage");
        assertRefused("InvokeConfiguration.TargetArn: TargetArn is not a supported subscriber target", request);

        invoke(request).put("TargetArn", "arn:aws:events::000000000000:aws-sdk:sqs:sendMessage");
        assertRefused("InvokeConfiguration.TargetArn: TargetArn is not a supported subscriber target", request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws-sdk:sqs", "aws-sdk:sqs:", "aws-sdkx:sqs:sendMessage", "aws-sdk"})
    void createSubscriber_aMalformedUniversalResource_isNotASupportedSubscriberTarget(String resource) {
        assertRefused("InvokeConfiguration.TargetArn: TargetArn is not a supported subscriber target",
                universal(resource, SEND));
    }

    @Test
    void createSubscriber_theArnComponents_areCheckedInOrder() {
        assertRefused("InvokeConfiguration.TargetArn: TargetArn is not a valid ARN",
                universal("aws-sdk::sendMessage", SEND));
        assertRefused("USI TargetArn service component must be lowercase alphanumeric with hyphens, got: SQS",
                universal("aws-sdk:SQS:sendMessage", SEND));
        assertRefused("USI TargetArn apiAction component must be alphanumeric camelCase, got: sendMessage:x",
                universal("aws-sdk:sqs:sendMessage:x", SEND));
        assertRefused("USI TargetArn apiAction component must be alphanumeric camelCase, got: send-message",
                universal("aws-sdk:sqs:send-message", SEND));
    }

    @Test
    void createSubscriber_theInputConstraintComesFirst() {
        String prefix = "1 validation error detected: Value at "
                + "'invokeConfiguration.universalTargetParameters.input' failed to satisfy constraint: ";
        ObjectNode longInput = universal("aws-sdk:frob:nothing", "a".repeat(262145));
        ObjectNode empty = universal("aws-sdk:frob:nothing", "");
        ObjectNode absent = universal("aws-sdk:frob:nothing", SEND);
        parameters(absent).removeAll();

        assertRefused(prefix + "Member must have length less than or equal to 262144", longInput);
        assertRefused(prefix + "Member must have length greater than or equal to 1", empty);
        assertRefused(prefix + "Member must not be null", absent);
    }

    @Test
    void createSubscriber_theBlockOfAnotherTarget_isRefusedWithTheExpectedBlock() {
        ObjectNode request = sendMessage();
        invoke(request).putObject("SqsParameters");
        assertRefused(SQS_BLOCK_REFUSAL, request);

        ObjectNode queue = MAPPER.createObjectNode();
        queue.put("Name", "s");
        queue.put("EventBusArn", bus);
        ObjectNode invoke = queue.putObject("InvokeConfiguration");
        invoke.put("TargetArn", "arn:aws:sqs:us-east-1:000000000000:q");
        invoke.put("RoleArn", ROLE);
        invoke.putObject("UniversalTargetParameters").put("Input", SEND);
        assertRefused("UniversalTargetParameters is not supported for target arn:aws:sqs:us-east-1:000000000000:q. "
                + "Expected SqsParameters", queue);
    }

    @Test
    void createSubscriber_aUniversalTargetWithoutTheBlock_isRefused() {
        assertRefused(REQUIRED_BLOCK, universal("aws-sdk:sqs:sendMessage", null));
    }

    @Test
    void createSubscriber_anUnknownApi_namesTheApiAndTheService() {
        assertRefused(UNKNOWN_API, universal("aws-sdk:dynamodb:frobnicate", "{}"));
        assertRefused("The api putItem is not valid for the service frob", universal("aws-sdk:frob:putItem", "{}"));
        assertRefused("The api PutItem is not valid for the service dynamodb",
                universal("aws-sdk:dynamodb:PutItem", "{}"));
    }

    @Test
    void createSubscriber_anInputThatIsNotOneJsonValue_isRefused() {
        assertRefused(NOT_JSON, universal("aws-sdk:sqs:sendMessage", SEND + " x"));
        assertRefused(NOT_JSON, universal("aws-sdk:sqs:sendMessage", "{\"QueueUrl\":\"a\",\"QueueUrl\":\"b\"}"));
        assertRefused(NOT_JSON, universal("aws-sdk:sqs:sendMessage", "a {% {} %}"));
        assertRefused(NOT_JSON, universal("aws-sdk:sqs:sendMessage", "{\"QueueUrl\": {% 1 %}}"));
    }

    @Test
    void createSubscriber_missingMembers_areListedAsAwsListsThem() {
        assertRefused(MISSING_ITEM, universal("aws-sdk:dynamodb:putItem", "{}"));
        assertRefused("UniversalTargetParameters.Input is missing required field(s): MessageBody, QueueUrl",
                universal("aws-sdk:sqs:sendMessage", "[]"));
    }

    @Test
    void createSubscriber_aBlockedAction_isRefused() {
        assertRefused("getItem API is not supported", universal("aws-sdk:dynamodb:getItem",
                "{\"TableName\":\"t\",\"Key\":{}}"));
        assertRefused("aws-sdk:eventbridge:putEvents API is not supported",
                universal("aws-sdk:eventbridge:putEvents", "{% {} %}"));
    }

    @Test
    void createSubscriber_anExpressionInput_isCheckedForSpacesAndSyntax() {
        assertRefused("Expression must start with '{%' with no leading spaces",
                universal("aws-sdk:sqs:sendMessage", " {% {} %}"));
        assertRefused("Expression must end with '%}' with no trailing spaces",
                universal("aws-sdk:sqs:sendMessage", "{% {} %} "));
        assertTrue(message(universal("aws-sdk:sqs:sendMessage", "{% 1 + %}")).startsWith("Invalid JSONata syntax: "));
        service.createSubscriber(universal("aws-sdk:sqs:sendMessage", "{% {} %}"), REGION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Type\":\"RAW\"}", "{\"Type\":\"JSONATA\"}", "{}",
            "{\"Type\":\"RAW\",\"JsonataConfiguration\":{\"Expression\":\"{% $ %}\"}}",
            "{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":\"{% $$( %}\"}}"})
    void createSubscriber_anyTransformer_isRefusedBeforeItsOwnChecks(String transformer) {
        ObjectNode request = sendMessage();
        request.set("Transformer", MAPPER.readTree(transformer));

        assertRefused(TRANSFORMER_REFUSAL, request);
    }

    @Test
    void createSubscriber_theBatchConfiguration_needsBothMembers() {
        ObjectNode absent = sendMessage();
        absent.remove("BatchConfiguration");
        ObjectNode noWindow = sendMessage();
        ((ObjectNode) noWindow.get("BatchConfiguration")).remove("MaxBatchWindowInSeconds");
        ObjectNode noSize = sendMessage();
        ((ObjectNode) noSize.get("BatchConfiguration")).remove("MaxBatchSize");

        assertRefused(BATCH_REFUSAL, absent);
        assertRefused(BATCH_REFUSAL, noWindow);
        assertRefused(BATCH_REFUSAL, noSize);
    }

    @Test
    void createSubscriber_anInvocationTimeout_isCheckedLikeALambdaOne() {
        ObjectNode request = sendMessage();
        parameters(request).put("InvocationTimeoutSeconds", "31");
        assertRefused(TIMEOUT_REFUSAL, request);

        parameters(request).put("InvocationTimeoutSeconds", "{% 1 + %}");
        assertTrue(message(request).startsWith("Invalid JSONata syntax: "));
    }

    @Test
    void createSubscriber_anotherBlockBeatsAnUnknownApi_andNoBlockBeatsItToo() {
        ObjectNode other = universal("aws-sdk:dynamodb:frobnicate", "{}");
        invoke(other).putObject("SqsParameters");
        invoke(other).put("TargetArn", "arn:aws:events:::aws-sdk:sqs:sendMessage");
        ObjectNode unknown = universal("aws-sdk:dynamodb:frobnicate", "{}");

        assertFirst(SQS_BLOCK_REFUSAL, other, unknown);
        assertFirst(REQUIRED_BLOCK, universal("aws-sdk:dynamodb:frobnicate", null), unknown);
    }

    @Test
    void createSubscriber_theApiChecksComeBeforeTheBatchCheck() {
        ObjectNode unknown = universal("aws-sdk:dynamodb:frobnicate", "{}");
        unknown.remove("BatchConfiguration");
        ObjectNode missing = universal("aws-sdk:dynamodb:putItem", "{}");
        missing.remove("BatchConfiguration");
        ObjectNode blocked = universal("aws-sdk:dynamodb:getItem", "{\"TableName\":\"t\",\"Key\":{}}");
        blocked.remove("BatchConfiguration");
        ObjectNode notJson = universal("aws-sdk:sqs:sendMessage", "nope");
        notJson.remove("BatchConfiguration");

        assertRefused(UNKNOWN_API, unknown);
        assertRefused(MISSING_ITEM, missing);
        assertRefused("getItem API is not supported", blocked);
        assertRefused("UniversalTargetParameters.Input must be valid JSON when no JSONata expressions are present",
                notJson);
    }

    @Test
    void createSubscriber_aBadJsonataMemberInJson_isNotCheckedAndMissingMembersWin() {
        assertRefused(MISSING_ITEM, universal("aws-sdk:dynamodb:putItem", "{\"Bogus\":\"{% 1 + %}\"}"));
    }

    @Test
    void createSubscriber_theTransformerCheckComesAfterTheInputChecksAndBeforeTheBatchAndTheTimeout() {
        ObjectNode missing = universal("aws-sdk:dynamodb:putItem", "{}");
        missing.putObject("Transformer").put("Type", "RAW");
        ObjectNode blocked = universal("aws-sdk:dynamodb:getItem", "{\"TableName\":\"t\",\"Key\":{}}");
        blocked.putObject("Transformer").put("Type", "RAW");
        ObjectNode noBatch = sendMessage();
        noBatch.putObject("Transformer").put("Type", "RAW");
        noBatch.remove("BatchConfiguration");
        ObjectNode badTimeout = sendMessage();
        badTimeout.putObject("Transformer").put("Type", "RAW");
        parameters(badTimeout).put("InvocationTimeoutSeconds", "31");

        assertRefused(MISSING_ITEM, missing);
        assertRefused("getItem API is not supported", blocked);
        assertRefused(TRANSFORMER_REFUSAL, noBatch);
        assertRefused(TRANSFORMER_REFUSAL, badTimeout);
    }

    @Test
    void createSubscriber_theBatchCheckComesBeforeTheTimeoutAndTheTimeoutBeforeTheDeadLetterQueue() {
        ObjectNode noBatch = sendMessage();
        noBatch.remove("BatchConfiguration");
        parameters(noBatch).put("InvocationTimeoutSeconds", "31");
        ObjectNode timeoutAndQueue = sendMessage();
        parameters(timeoutAndQueue).put("InvocationTimeoutSeconds", "31");
        timeoutAndQueue.putObject("OnFailureConfiguration").put("Arn", "arn:aws:sqs:eu-west-1:000000000000:dlq");
        ObjectNode queueAlone = sendMessage();
        queueAlone.putObject("OnFailureConfiguration").put("Arn", "arn:aws:sqs:eu-west-1:000000000000:dlq");

        assertRefused(BATCH_REFUSAL, noBatch);
        assertFirst(TIMEOUT_REFUSAL, timeoutAndQueue, queueAlone);
    }

    @Test
    void createSubscriber_theFilterIsCheckedAfterTheTargetTheBatchAndTheTimeout() {
        ObjectNode unknownApi = universal("aws-sdk:dynamodb:frobnicate", "{}");
        unknownApi.set("FilterConfiguration", json(badFilter()));
        ObjectNode noBatch = sendMessage();
        noBatch.set("FilterConfiguration", json(badFilter()));
        noBatch.remove("BatchConfiguration");
        ObjectNode badTimeout = sendMessage();
        badTimeout.set("FilterConfiguration", json(badFilter()));
        parameters(badTimeout).put("InvocationTimeoutSeconds", "31");
        ObjectNode filterAlone = sendMessage();
        filterAlone.set("FilterConfiguration", json(badFilter()));

        assertRefused(UNKNOWN_API, unknownApi);
        assertRefused(BATCH_REFUSAL, noBatch);
        assertRefused(TIMEOUT_REFUSAL, badTimeout);
        assertEquals(FilterPatternCheck.WILDCARD_MESSAGE, message(filterAlone));
    }

    private ObjectNode queueTarget() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", "s");
        request.put("EventBusArn", bus);
        ObjectNode invoke = request.putObject("InvokeConfiguration");
        invoke.put("TargetArn", "arn:aws:sqs:us-east-1:000000000000:q");
        invoke.put("RoleArn", ROLE);
        request.set("FilterConfiguration", json(badFilter()));
        return request;
    }

    @Test
    void createSubscriber_onAQueueTheFilterIsCheckedAfterTheBlockTheParametersTheTransformerAndTheQueue() {
        ObjectNode block = queueTarget();
        invoke(block).putObject("LambdaParameters");
        ObjectNode delay = queueTarget();
        invoke(delay).putObject("SqsParameters").put("DelaySeconds", "{% 1 + %}");
        ObjectNode transformer = queueTarget();
        transformer.putObject("Transformer").put("Type", "JSONATA");
        ObjectNode deadLetter = queueTarget();
        deadLetter.putObject("OnFailureConfiguration").put("Arn", "arn:aws:sqs:eu-west-1:000000000000:dlq");
        ObjectNode pointInTime = queueTarget();
        pointInTime.put("StartingPosition", "POINT_IN_TIME");

        assertRefused("LambdaParameters is not supported for target arn:aws:sqs:us-east-1:000000000000:q. "
                + "Expected SqsParameters", block);
        assertRefused("SqsParameters.DelaySeconds is not a valid JSONata expression. It must be wrapped in {% %} "
                + "delimiters with no surrounding whitespace and parse as JSONata.", delay);
        assertRefused("JsonataConfiguration is required when Transformer.Type is JSONATA", transformer);
        assertFalse(message(deadLetter).equals(FilterPatternCheck.WILDCARD_MESSAGE), message(deadLetter));
        assertEquals(FilterPatternCheck.WILDCARD_MESSAGE, message(pointInTime));
    }

    @Test
    void createSubscriber_anActionOfAServiceFlociDoesNotServe_isRefusedByFlociLast() {
        assertRefused("Floci delivers EventBridge V2 events to a universal target only when it serves the target's "
                + "service. It does not serve that of arn:aws:events:::aws-sdk:appflow:startFlow.", startFlow());

        ObjectNode pointInTime = startFlow();
        pointInTime.put("StartingPosition", "POINT_IN_TIME");
        assertRefused("PointInTimeConfiguration is required when StartingPosition is POINT_IN_TIME", pointInTime);
    }

    @Test
    void updateSubscriber_aUniversalTarget_isCheckedLikeCreate() {
        SubscriberV2 created = service.createSubscriber(sendMessage(), REGION);
        String arn = created.getArn();

        assertEquals(BATCH_REFUSAL, updateMessage("{\"SubscriberArn\":\"" + arn
                + "\",\"BatchConfiguration\":{\"MaxBatchSize\":2}}"));
        assertEquals(TRANSFORMER_REFUSAL, updateMessage("{\"SubscriberArn\":\"" + arn
                + "\",\"Transformer\":{\"Type\":\"RAW\"}}"));
        assertEquals("UniversalTargetParameters.Input is missing required field(s): MessageBody, QueueUrl",
                updateMessage("{\"SubscriberArn\":\"" + arn + "\",\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE
                        + "\",\"UniversalTargetParameters\":{\"Input\":\"{}\"}}}"));
        assertEquals(SQS_BLOCK_REFUSAL, updateMessage("{\"SubscriberArn\":\"" + arn
                + "\",\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE + "\",\"SqsParameters\":{}}}"));
        assertEquals(REQUIRED_BLOCK, updateMessage("{\"SubscriberArn\":\"" + arn
                + "\",\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE + "\"}}"));
    }

    @Test
    void updateSubscriber_aUniversalTargetBatch_replacesTheStoredOne() {
        SubscriberV2 created = service.createSubscriber(sendMessage(), REGION);

        SubscriberV2 updated = service.updateSubscriber(json("{\"SubscriberArn\":\"" + created.getArn()
                + "\",\"BatchConfiguration\":{\"MaxBatchSize\":500,\"MaxBatchWindowInSeconds\":300}}"), REGION);

        assertEquals(500, updated.getBatchConfiguration().path("MaxBatchSize").asInt());
        assertEquals(invoke(sendMessage()), updated.getInvokeConfiguration());
    }

    private String updateMessage(String request) {
        AwsException e = assertThrows(AwsException.class, () -> service.updateSubscriber(json(request), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        return e.getMessage();
    }
}

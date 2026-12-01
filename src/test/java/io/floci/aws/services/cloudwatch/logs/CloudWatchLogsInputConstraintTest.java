package io.floci.aws.services.cloudwatch.logs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * Enforcement of the input constraints the 2014-03-28 model pins on the
 * pre-existing operations: logEvents list 1-10000 on PutLogEvents,
 * logStreamNames list 1-100 on FilterLogEvents, and the Random/ByLogStream
 * distribution enum on PutSubscriptionFilter. All were previously accepted
 * verbatim. Also FilterLogEvents' rule that a request names its log group,
 * by logGroupName or by logGroupIdentifier, and PutLogEvents' rule that a
 * batch is in chronological order.
 */
class CloudWatchLogsInputConstraintTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP = "constraint-group";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CloudWatchLogsService service;
    private CloudWatchLogsHandler handler;

    @BeforeEach
    void setUp() {
        service = new CloudWatchLogsService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                10_000,
                new RegionResolver(REGION, ACCOUNT)
        );
        handler = new CloudWatchLogsHandler(
                service,
                new CloudWatchLogsCrossAccountService(
                        new InMemoryStorage<>(), new InMemoryStorage<>(),
                        new RegionResolver(REGION, ACCOUNT), MAPPER),
                new CloudWatchLogsMetricFilterService(service,
                        mock(CloudWatchMetricsService.class), new RegionResolver(REGION, ACCOUNT)),
                MAPPER);
        service.createLogGroup(GROUP, null, null, REGION);
        service.createLogStream(GROUP, "s1", REGION);
    }

    private static AwsException expect400(Runnable call) {
        AwsException e = assertThrows(AwsException.class, call::run);
        assertEquals(400, e.getHttpStatus());
        assertEquals("InvalidParameterException", e.getErrorCode());
        return e;
    }

    @Test
    void putLogEvents_emptyList_isRejected() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("logGroupName", GROUP).put("logStreamName", "s1");
        request.putArray("logEvents");
        expect400(() -> handler.handle("PutLogEvents", request, REGION));
    }

    @Test
    void putLogEvents_outOfOrderBatch_isRejectedAndStoresNothing() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("logGroupName", GROUP).put("logStreamName", "s1");
        ArrayNode events = request.putArray("logEvents");
        events.addObject().put("timestamp", 2_000L).put("message", "newer");
        events.addObject().put("timestamp", 1_000L).put("message", "older");

        AwsException e = expect400(() -> handler.handle("PutLogEvents", request, REGION));
        assertEquals("Log events in a single PutLogEvents request must be in chronological order.",
                e.getMessage());
        assertEquals(0, service.getLogEvents(GROUP, "s1", null, null, 0, true, null, REGION)
                .events().size());
    }

    @Test
    void putLogEvents_equalTimestamps_areAccepted() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("logGroupName", GROUP).put("logStreamName", "s1");
        ArrayNode events = request.putArray("logEvents");
        events.addObject().put("timestamp", 1_000L).put("message", "first");
        events.addObject().put("timestamp", 1_000L).put("message", "second");
        events.addObject().put("timestamp", 1_001L).put("message", "third");

        assertEquals(200, handler.handle("PutLogEvents", request, REGION).getStatus());
        assertEquals(3, service.getLogEvents(GROUP, "s1", null, null, 0, true, null, REGION)
                .events().size());
    }

    @Test
    void filterLogEvents_tooManyStreamNames_isRejected() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("logGroupName", GROUP);
        ArrayNode names = request.putArray("logStreamNames");
        for (int i = 0; i <= 100; i++) {
            names.add("s" + i);
        }
        expect400(() -> handler.handle("FilterLogEvents", request, REGION));
    }

    @Test
    void filterLogEvents_explicitNullStreamNames_isTreatedAsAbsent() {
        // request.has("logStreamNames") is true for an explicit JSON null, and mapping
        // NullNode to size 0 trips the min-1 bound below. AWS treats an explicit null on
        // an optional member as absent, so this must succeed, not 400.
        ObjectNode request = MAPPER.createObjectNode();
        request.put("logGroupName", GROUP);
        request.putNull("logStreamNames");
        assertEquals(200, handler.handle("FilterLogEvents", request, REGION).getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"logGroupName\":\"\"}", "{\"logGroupIdentifier\":\"\"}",
            "{\"logGroupName\":null,\"logGroupIdentifier\":null}"})
    void filterLogEvents_noLogGroup_isRejected(String body) throws Exception {
        JsonNode request = MAPPER.readTree(body);
        AwsException e = expect400(() -> handler.handle("FilterLogEvents", request, REGION));
        assertEquals("logGroupName or logGroupIdentifier is required.", e.getMessage());
    }

    @Test
    void filterLogEvents_noLogGroup_isRejectedWhenAGroupIsNamedNull() {
        // "null" is a valid log group name, and the one a missing name is keyed under.
        handler.handle("CreateLogGroup", MAPPER.createObjectNode().put("logGroupName", "null"), REGION);
        AwsException e = expect400(() -> handler.handle("FilterLogEvents", MAPPER.createObjectNode(), REGION));
        assertEquals("logGroupName or logGroupIdentifier is required.", e.getMessage());
    }

    @Test
    void filterLogEvents_noLogGroupAndTooManyStreamNames_reportsTheStreamNames() {
        ObjectNode request = MAPPER.createObjectNode();
        ArrayNode names = request.putArray("logStreamNames");
        for (int i = 0; i <= 100; i++) {
            names.add("s" + i);
        }
        AwsException e = expect400(() -> handler.handle("FilterLogEvents", request, REGION));
        assertEquals("logStreamNames must contain between 1 and 100 entries.", e.getMessage());
    }

    @Test
    void putSubscriptionFilter_unknownDistribution_isRejected() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("logGroupName", GROUP).put("filterName", "f")
                .put("filterPattern", "").put("destinationArn",
                        "arn:aws:lambda:us-east-1:000000000000:function:fn")
                .put("distribution", "RoundRobin");
        expect400(() -> handler.handle("PutSubscriptionFilter", request, REGION));
    }
}

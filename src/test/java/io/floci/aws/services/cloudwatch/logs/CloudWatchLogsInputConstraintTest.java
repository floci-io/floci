package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Enforcement of the input constraints the 2014-03-28 model pins on the
 * pre-existing operations: logEvents list 1-10000 and chronological order by
 * timestamp on PutLogEvents, logStreamNames list 1-100 on FilterLogEvents, and
 * the Random/ByLogStream distribution enum on PutSubscriptionFilter. All were
 * previously accepted verbatim. Also FilterLogEvents' rule that a request names
 * its log group, by logGroupName or by logGroupIdentifier.
 */
class CloudWatchLogsInputConstraintTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP = "constraint-group";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private CloudWatchLogsHandler handler;

    @BeforeEach
    void setUp() {
        CloudWatchLogsService service = new CloudWatchLogsService(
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
    void putLogEvents_ascendingTimestamps_areAccepted() {
        long now = System.currentTimeMillis();
        assertEquals(200, handler.handle("PutLogEvents", putLogEvents(now, now + 1_000), REGION).getStatus());
    }

    @Test
    void putLogEvents_equalTimestamps_areAccepted() {
        // A repeated timestamp is what the reference sample batch posts, not a failure.
        long now = System.currentTimeMillis();
        assertEquals(200, handler.handle("PutLogEvents", putLogEvents(now, now, now + 1_000), REGION).getStatus());
    }

    @Test
    void putLogEvents_outOfOrderTimestamps_isRejected() {
        long now = System.currentTimeMillis();
        AwsException e = expect400(() -> handler.handle("PutLogEvents", putLogEvents(now + 1_000, now), REGION));
        assertEquals("Log events in a single PutLogEvents request must be in chronological order.",
                e.getMessage());
    }

    @Test
    void describeLogGroups_emptyIdentifiers_isRejected() {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("logGroupIdentifiers");
        AwsException e = expect400(() -> handler.handle("DescribeLogGroups", request, REGION));
        assertEquals("1 validation error detected: Value at 'logGroupIdentifiers' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", e.getMessage());
    }

    @Test
    void describeLogGroups_malformedIdentifiers_areRefusedNotIgnored() {
        ObjectNode scalar = MAPPER.createObjectNode();
        scalar.put("logGroupIdentifiers", GROUP);
        ObjectNode nonString = MAPPER.createObjectNode();
        nonString.putArray("logGroupIdentifiers").addNull();
        for (ObjectNode request : List.of(scalar, nonString)) {
            AwsException e = assertThrows(AwsException.class,
                    () -> handler.handle("DescribeLogGroups", request, REGION));
            assertEquals("SerializationException", e.getErrorCode());
        }
    }

    @Test
    void describeLogGroups_arnOfAnotherAccountOrRegion_selectsNoLocalGroup() {
        for (String arn : List.of("arn:aws:logs:" + REGION + ":111111111111:log-group:" + GROUP,
                "arn:aws:logs:eu-west-1:" + ACCOUNT + ":log-group:" + GROUP)) {
            ObjectNode request = MAPPER.createObjectNode();
            request.putArray("logGroupIdentifiers").add(arn);
            ObjectNode body = (ObjectNode) handler.handle("DescribeLogGroups", request, REGION).getEntity();
            assertEquals(0, body.get("logGroups").size());
        }
        ObjectNode local = MAPPER.createObjectNode();
        local.putArray("logGroupIdentifiers").add("arn:aws:logs:" + REGION + ":" + ACCOUNT + ":log-group:" + GROUP);
        assertEquals(1, ((ObjectNode) handler.handle("DescribeLogGroups", local, REGION).getEntity())
                .get("logGroups").size());
    }

    /** A PutLogEvents request for the test stream, one event per timestamp given. */
    private static ObjectNode putLogEvents(long... timestamps) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("logGroupName", GROUP).put("logStreamName", "s1");
        ArrayNode events = request.putArray("logEvents");
        for (long timestamp : timestamps) {
            events.addObject().put("timestamp", timestamp).put("message", "x");
        }
        return request;
    }

    @ParameterizedTest
    @CsvSource({"GetLogEvents, -1", "GetLogEvents, 0", "GetLogEvents, 10001",
            "FilterLogEvents, -1", "FilterLogEvents, 0", "FilterLogEvents, 10001"})
    void eventRetrievalLimitOutsideModeledRangeIsRejected(String action, int limit) {
        ObjectNode request = eventRetrievalRequest().put("limit", limit);
        expect400(() -> handler.handle(action, request, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetLogEvents", "FilterLogEvents"})
    void eventRetrievalLimitRejectsMalformedOrUnrepresentableValues(String action) {
        expect400(() -> handler.handle(action, eventRetrievalRequest().put("limit", "10"), REGION));
        expect400(() -> handler.handle(action, eventRetrievalRequest().put("limit", 1.5), REGION));
        AwsException overflow = expect400(() -> handler.handle(action,
                eventRetrievalRequest().put("limit", 2_147_483_648L), REGION));
        // Exact AWS wording is unverified; assert the modeled bound and value instead.
        assertEquals(10_000, CloudWatchLogsRequestShapes.limitBounds(action).max());
        assertTrue(overflow.getMessage().contains("2147483648"));
        assertTrue(overflow.getMessage().contains("10000"));
    }

    @ParameterizedTest
    @CsvSource({"GetLogEvents, 1", "GetLogEvents, 10000",
            "FilterLogEvents, 1", "FilterLogEvents, 10000"})
    void eventRetrievalLimitAtModeledBoundsIsAccepted(String action, int limit) {
        assertEquals(200, handler.handle(action, eventRetrievalRequest().put("limit", limit), REGION).getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetLogEvents", "FilterLogEvents"})
    void eventRetrievalOmittedOrNullLimitUsesDefault(String action) {
        assertEquals(200, handler.handle(action, eventRetrievalRequest(), REGION).getStatus());
        assertEquals(200, handler.handle(action, eventRetrievalRequest().putNull("limit"), REGION).getStatus());
    }

    private static ObjectNode eventRetrievalRequest() {
        return MAPPER.createObjectNode().put("logGroupName", GROUP).put("logStreamName", "s1");
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 100_001})
    void startQueryLimitOutsideModeledRangeIsRejected(int limit) {
        ObjectNode request = startQueryRequest().put("limit", limit);
        expect400(() -> handler.handle("StartQuery", request, REGION));
    }

    @Test
    void startQueryLimitRejectsMalformedOrUnrepresentableValues() {
        expect400(() -> handler.handle("StartQuery", startQueryRequest().put("limit", "10"), REGION));
        expect400(() -> handler.handle("StartQuery", startQueryRequest().put("limit", 1.5), REGION));
        expect400(() -> handler.handle("StartQuery", startQueryRequest().put("limit", 2_147_483_648L), REGION));
        expect400(() -> handler.handle("StartQuery", startQueryRequest().put("limit", true), REGION));
    }

    @Test
    void startQueryLimitIntegralOverflowReportsModeledRange() {
        AwsException e = expect400(() -> handler.handle("StartQuery",
                startQueryRequest().put("limit", 3_000_000_000L), REGION));
        assertEquals("1 validation error detected: Value '3000000000' at 'limit' failed to satisfy constraint: "
                + "Member must have value less than or equal to 100000", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 100_000})
    void startQueryLimitAtModeledBoundsIsAccepted(int limit) {
        assertEquals(200, handler.handle("StartQuery", startQueryRequest().put("limit", limit), REGION).getStatus());
    }

    @Test
    void startQueryOmittedOrNullLimitUsesDefault() {
        assertEquals(200, handler.handle("StartQuery", startQueryRequest(), REGION).getStatus());
        assertEquals(200, handler.handle("StartQuery", startQueryRequest().putNull("limit"), REGION).getStatus());
    }

    private static ObjectNode startQueryRequest() {
        return MAPPER.createObjectNode().put("logGroupName", GROUP)
                .put("startTime", 0).put("endTime", 1)
                .put("queryString", "fields @message");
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

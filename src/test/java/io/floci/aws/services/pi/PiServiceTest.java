package io.floci.aws.services.pi;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.telemetry.PostgresLoadHistory;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Session;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PiServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String RESOURCE = "db-PI-TEST";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant END = START.plusSeconds(120);
    private static final Map<String, String> SQL_A = Map.of("db.sql.statement", "SELECT 1");
    private static final Map<String, String> SQL_B = Map.of("db.sql.statement", "SELECT 2");

    private final ObjectMapper mapper = new ObjectMapper();
    private final PostgresLoadHistory history = mock(PostgresLoadHistory.class);
    private final RegionResolver regionResolver = mock(RegionResolver.class);
    private final PiService service = new PiService(mock(RdsService.class), history, regionResolver);
    private final DbInstance instance = new DbInstance();

    @BeforeEach
    void setUp() {
        instance.setDbiResourceId(RESOURCE);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
    }

    @Test
    void averagesAllSamplesInEachBucketIncludingZeroLoad() {
        setSamples(new PostgresLoadSample(START, 4, List.of()), sample(15),
                new PostgresLoadSample(START.plusSeconds(60), 3, List.of()));

        ObjectNode request = window();
        request.putArray("MetricQueries").addObject().put("Metric", "db.load.avg");
        Map<String, Object> response = service.metrics(instance, REGION, request);

        assertEquals(List.of(series(Map.of("Metric", "db.load.avg"), 2.0, 3.0)), response.get("MetricList"));
    }

    @Test
    void returnsZeroForAWindowOfIdleSamples() {
        setSamples(sample(0), sample(61));
        ObjectNode request = window();
        request.putArray("MetricQueries").addObject().put("Metric", "db.sampledload.avg");

        assertEquals(List.of(series(Map.of("Metric", "db.sampledload.avg"), 0.0, 0.0)),
                service.metrics(instance, REGION, request).get("MetricList"));
    }

    @Test
    void groupsLoadBySqlAndIncludesSamplesWithNoMatchingSession() {
        setSamples(sample(0, "SELECT 1", "SELECT 1"), sample(15, "SELECT 2"), sample(61));
        ObjectNode request = window();
        ObjectNode query = request.putArray("MetricQueries").addObject().put("Metric", "db.load.avg");
        sqlGroup(query);

        assertEquals(List.of(series(Map.of("Metric", "db.load.avg", "Dimensions", SQL_A), 1.0, 0.0),
                        series(Map.of("Metric", "db.load.avg", "Dimensions", SQL_B), 0.5, 0.0)),
                service.metrics(instance, REGION, request).get("MetricList"));
    }

    @Test
    void describeKeepsOriginalRankedRowsWhenSamplesExpire() {
        ObjectNode request = window().put("Metric", "db.load.avg").put("MaxResults", 1);
        sqlGroup(request).put("Limit", 2);

        expireAndCheckNextPage(request, "Keys", () -> service.describe(instance, REGION, request),
                Map.of("Dimensions", SQL_A, "Total", 1.0),
                Map.of("Dimensions", SQL_B, "Total", 0.5));
    }

    @Test
    void metricsKeepsOriginalRankedSeriesWhenSamplesExpire() {
        ObjectNode request = window().put("MaxResults", 1);
        ObjectNode query = request.putArray("MetricQueries").addObject().put("Metric", "db.load.avg");
        sqlGroup(query).put("Limit", 2);

        expireAndCheckNextPage(request, "MetricList", () -> service.metrics(instance, REGION, request),
                series(Map.of("Metric", "db.load.avg", "Dimensions", SQL_A), 1.5, 0.0),
                series(Map.of("Metric", "db.load.avg", "Dimensions", SQL_B), 1.0, 0.0));
    }

    @Test
    void purgingAnAccountInvalidatesItsPaginationTokensAcrossRegions() {
        String otherRegion = "us-west-2";
        String otherAccount = "111111111111";
        PostgresLoadSample load = sample(0, "SELECT 1", "SELECT 1", "SELECT 2");
        setSamples(load);
        when(history.read(ACCOUNT, otherRegion, RESOURCE, START, END)).thenReturn(List.of(load));
        when(history.read(otherAccount, REGION, RESOURCE, START, END)).thenReturn(List.of(load));

        ObjectNode request = window().put("Metric", "db.load.avg").put("MaxResults", 1);
        sqlGroup(request).put("Limit", 2);
        ObjectNode firstRegionPage = describeNextPage(request, REGION);
        ObjectNode otherRegionPage = describeNextPage(request, otherRegion);
        when(regionResolver.getAccountId()).thenReturn(otherAccount);
        ObjectNode otherAccountPage = describeNextPage(request, REGION);

        service.purgeAccount(ACCOUNT);

        assertEquals(List.of(Map.of("Dimensions", SQL_B, "Total", 1.0)),
                service.describe(instance, REGION, otherAccountPage).get("Keys"));
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
        assertThrows(AwsException.class, () -> service.describe(instance, REGION, firstRegionPage));
        assertThrows(AwsException.class, () -> service.describe(instance, otherRegion, otherRegionPage));
    }

    private ObjectNode describeNextPage(ObjectNode request, String region) {
        return request.deepCopy().put("NextToken", (String) service.describe(instance, region, request).get("NextToken"));
    }

    private void expireAndCheckNextPage(ObjectNode request, String field,
                                       Supplier<Map<String, Object>> read,
                                       Map<String, Object> firstRow, Map<String, Object> secondRow) {
        PostgresLoadSample busy = sample(0, "SELECT 1", "SELECT 1", "SELECT 2");
        PostgresLoadSample retained = sample(15, "SELECT 1", "SELECT 2");
        PostgresLoadSample idle = sample(61);
        setSamples(busy, retained, idle);
        Map<String, Object> first = read.get();
        assertEquals(List.of(firstRow), first.get(field));

        request.put("NextToken", (String) first.get("NextToken"));
        setSamples(retained, idle);
        Map<String, Object> second = read.get();
        assertEquals(List.of(secondRow), second.get(field));
        assertFalse(second.containsKey("NextToken"));
    }

    private ObjectNode window() {
        return mapper.createObjectNode().put("StartTime", START.getEpochSecond())
                .put("EndTime", END.getEpochSecond()).put("PeriodInSeconds", 60);
    }

    private static ObjectNode sqlGroup(ObjectNode request) {
        ObjectNode group = request.putObject("GroupBy").put("Group", "db.sql");
        group.putArray("Dimensions").add("db.sql.statement");
        return group;
    }

    private void setSamples(PostgresLoadSample... samples) {
        when(history.read(ACCOUNT, REGION, RESOURCE, START, END)).thenReturn(List.of(samples));
    }

    private static PostgresLoadSample sample(int seconds, String... statements) {
        List<Session> sessions = IntStream.range(0, statements.length)
                .mapToObj(index -> new Session(index, "postgres", "test", null, null, null,
                        null, statements[index], false))
                .toList();
        return new PostgresLoadSample(START.plusSeconds(seconds), sessions.size(), sessions);
    }

    private static Map<String, Object> series(Map<String, Object> key, double first, double second) {
        return Map.of("Key", key, "DataPoints", List.of(Map.of("Timestamp", START.plusSeconds(60).getEpochSecond(),
                "Value", first), Map.of("Timestamp", END.getEpochSecond(), "Value", second)));
    }
}

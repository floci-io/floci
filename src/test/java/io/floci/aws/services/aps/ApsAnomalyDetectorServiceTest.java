package io.floci.aws.services.aps;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.AnomalyDetectorScoring.QueryReply;
import io.floci.aws.services.aps.RcfSidecarClient.Expected;
import io.floci.aws.services.aps.RcfSidecarClient.ScoredPoint;
import io.floci.aws.services.aps.model.AnomalyDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatcher;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.floci.aws.services.aps.ApsValidationAssertions.assertInvalidField;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApsAnomalyDetectorServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final long NOW = 1_735_695_000_000L;
    private static final String CORTEX = "http://cortex.test:9009";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private final List<Scheduled> scheduled = new ArrayList<>();
    private final AnomalyDetectorScoring scoring = Mockito.mock(AnomalyDetectorScoring.class);
    private final AnomalyDetectorActivity activity = new AnomalyDetectorActivity(true);
    private long now = NOW;
    private ApsAnomalyDetectorStore store;
    private ApsAnomalyDetectorService service;
    private ApsService aps;
    private String workspaceId;

    /** An evaluation scheduled: what it runs, how often, and whether it was cancelled. */
    private record Scheduled(Runnable evaluation, long periodSeconds, CompletableFuture<Void> future) {
        void run() {
            evaluation.run();
        }
    }

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        store = new ApsAnomalyDetectorStore(storageFactory);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        aps = new ApsService(storageFactory, regionResolver,
                new ApsEndpointFormatter(false, null, "http://floci.test:4566"),
                Mockito.mock(TlsCertificateManager.class), Mockito.mock(CortexAdminClient.class),
                () -> "http://floci.test:4566", new ApsLoggingStore(storageFactory), (name, region) -> false,
                new ApsScraperStore(storageFactory), store);
        service = new ApsAnomalyDetectorService(store, aps, regionResolver, scoring, () -> CORTEX,
                new ApsAnomalyDetectorService.Evaluations() {
                    @Override
                    public Future<?> every(Runnable evaluation, long periodSeconds) {
                        Scheduled schedule = new Scheduled(evaluation, periodSeconds, new CompletableFuture<>());
                        scheduled.add(schedule);
                        return schedule.future();
                    }

                    @Override
                    public void shutdown() {
                    }
                }, () -> now, activity, true);
        workspaceId = aps.createWorkspace(REGION, "detectors", Map.of(), null).getWorkspaceId();
        answerQuery(matrix(points(NOW, 3)));
        when(scoring.score(anyList(), any())).thenAnswer(invocation -> {
            List<AnomalyDetectorScoring.Series> series = invocation.getArgument(0);
            return series.stream().map(one -> List.of(new ScoredPoint(NOW, 5.0, 0.75,
                    new Expected(4.0, 3.0, 4.5)))).toList();
        });
    }

    @Test
    void aCreatedDetectorIsCreatingThenActiveOnceItsFirstEvaluationWritesWhatTheForestFound() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));

        assertEquals("CREATING", created.getStatus());
        assertTrue(created.getAnomalyDetectorId().matches("ad-[0-9a-f-]{36}"), created.getAnomalyDetectorId());
        assertEquals("arn:aws:aps:us-east-1:000000000000:anomalydetector/" + workspaceId + "/"
                + created.getAnomalyDetectorId(), created.getArn());
        assertEquals(1, scheduled.size());
        assertEquals(60, scheduled.get(0).periodSeconds());

        scheduled.get(0).run();

        AnomalyDetector described = service.describeAnomalyDetector(REGION, workspaceId,
                created.getAnomalyDetectorId());
        assertEquals("ACTIVE", described.getStatus());
        assertNull(described.getStatusReason());
        List<PrometheusRemoteWrite.Sample> written = written();
        assertEquals(List.of(AnomalyDetectorScoring.SCORE, AnomalyDetectorScoring.UPPER_BAND,
                AnomalyDetectorScoring.LOWER_BAND, AnomalyDetectorScoring.VALUE),
                written.stream().map(sample -> sample.labels().get("__name__")).toList());
        assertEquals("latency", written.get(0).labels().get("alias"));
        assertEquals(0.75, written.get(0).value());
        assertEquals(NOW, written.get(0).timestampMillis());
    }

    @Test
    void anEvaluationTrainsOnTenSampleSizesOfHistoryAtItsIntervalAsTheWorkspacesTenant() {
        service.createAnomalyDetector(REGION, workspaceId, request("latency", "avg(latency_seconds)"));

        scheduled.get(0).run();

        verify(scoring).rangeQuery(any(), eq(ACCOUNT + "_" + workspaceId), eq("avg(latency_seconds)"),
                eq("1735541460.000"), eq("1735695000.000"), eq("60"));
    }

    @Test
    void theHistoryIsCutToWhatOneRangeQueryOfTheWorkspaceMayCover() {
        ObjectNode request = request("daily", "sum(requests_total)");
        request.put("evaluationIntervalInSeconds", 86400);
        ((ObjectNode) request.path("configuration").path("randomCutForest")).put("sampleSize", 1024);
        service.createAnomalyDetector(REGION, workspaceId, request);

        scheduled.get(0).run();

        long ninetyFiveDays = 95L * 86400 * 1000;
        verify(scoring).rangeQuery(any(), anyString(), anyString(),
                eq(seconds(NOW - ninetyFiveDays)),
                eq(seconds(NOW)), eq("86400"));
    }

    @Test
    void aQueryCortexRefusesFailsTheCreationWithItsErrorAndStopsEvaluating() {
        ObjectNode error = JSON.createObjectNode().put("status", "error").put("errorType", "bad_data")
                .put("error", "1:5: parse error: unknown function with name \"nosuch\"");
        when(scoring.rangeQuery(any(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new QueryReply(400, error));
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("broken", "sum(nosuch(x))"));

        scheduled.get(0).run();

        AnomalyDetector described = service.describeAnomalyDetector(REGION, workspaceId,
                created.getAnomalyDetectorId());
        assertEquals("CREATION_FAILED", described.getStatus());
        assertEquals("The query failed: 1:5: parse error: unknown function with name \"nosuch\"",
                described.getStatusReason());
        assertTrue(scheduled.get(0).future().isCancelled());
    }

    @Test
    void anActiveDetectorThatFailsLaterStaysActiveAndEvaluatesAgain() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));
        scheduled.get(0).run();
        when(scoring.rangeQuery(any(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new AwsException("InternalServerException", "Cortex did not answer", 500));

        scheduled.get(0).run();

        assertEquals("ACTIVE", service.describeAnomalyDetector(REGION, workspaceId,
                created.getAnomalyDetectorId()).getStatus());
        assertFalse(scheduled.get(0).future().isCancelled());
    }

    @Test
    void eachEvaluationIsCountedWithItsFailureAndSecondsAndCountedAgainFromNothingOnceRead() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));
        when(scoring.rangeQuery(any(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    now += 1_500;
                    return new QueryReply(200, matrix(points(NOW, 3)));
                })
                .thenAnswer(invocation -> {
                    now += 500;
                    throw new AwsException("InternalServerException", "Cortex did not answer", 500);
                });

        scheduled.get(0).run();
        now += 60_000;
        scheduled.get(0).run();

        ApsAnomalyDetectorService.DetectorActivity read = onlyActivity();
        assertEquals(created.getArn(), read.detector().getArn());
        assertEquals(ACCOUNT, read.accountId());
        assertEquals(REGION, read.region());
        assertEquals(new AnomalyDetectorActivity.Snapshot(2, 1, 0, 2, 2.0, 0.5, 1.5), read.activity());
        assertEquals(new AnomalyDetectorActivity.Snapshot(0, 0, 0, 0, 0, 0, 0), onlyActivity().activity());
    }

    @Test
    void anIntervalThatPassesWithoutAnEvaluationStartingIsMissedAndAPutStartsTheCountAgain() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));
        scheduled.get(0).run();
        now += 3 * 60_000 + 59_000;
        scheduled.get(0).run();
        assertEquals(2, onlyActivity().activity().missed());

        ObjectNode put = configurationOnly("avg(latency_seconds)");
        put.put("evaluationIntervalInSeconds", 60);
        now += 10 * 60_000;
        service.putAnomalyDetector(REGION, workspaceId, created.getAnomalyDetectorId(), put);
        scheduled.get(1).run();

        assertEquals(0, onlyActivity().activity().missed());
    }

    // Catches: a detector queued behind another's evaluation reporting no misses until it first starts, and that
    // start forgetting the wait.
    @Test
    void theIntervalsADetectorWaitsForItsFirstStartAreMissed() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));
        now += 3 * 60_000 + 30_000;
        assertEquals(3, onlyActivity().activity().missed());
        scheduled.get(0).run();
        assertEquals(0, onlyActivity().activity().missed());

        ObjectNode put = configurationOnly("avg(latency_seconds)");
        put.put("evaluationIntervalInSeconds", 60);
        service.putAnomalyDetector(REGION, workspaceId, created.getAnomalyDetectorId(), put);
        now += 2 * 60_000 + 5_000;
        scheduled.get(1).run();
        assertEquals(2, onlyActivity().activity().missed());
    }

    @Test
    void theCountsOfADeletedDetectorAreDroppedAndAFlociWithoutMetricsCountsNothing() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));
        scheduled.get(0).run();
        service.deleteAnomalyDetector(REGION, workspaceId, created.getAnomalyDetectorId(), null);

        assertEquals(List.of(), service.collectActivity());
        assertEquals(Map.of(), activity.drain(Set.of(ApsAnomalyDetectorService.scheduleId(ACCOUNT,
                ApsAnomalyDetectorStore.key(REGION, workspaceId, created.getAnomalyDetectorId()))), Map.of(), now));
        AnomalyDetectorActivity off = new AnomalyDetectorActivity(false);
        off.started("detector", "1", NOW, 60);
        off.ended("detector", true, 1_000);
        assertEquals(Map.of(), off.drain(Set.of("detector"), Map.of("detector", "1"), NOW + 600_000));
    }

    // Catches: the intervals an evaluation that never ends keeps others from starting reported only once one starts,
    // so a thread stuck for good reports none, or counted again when the next evaluation starts.
    @Test
    void theIntervalsMissedWhileNoEvaluationStartsAreCountedAtEachReadAndOnlyOnce() {
        service.createAnomalyDetector(REGION, workspaceId, request("latency", "avg(latency_seconds)"));
        scheduled.get(0).run();
        assertEquals(0, onlyActivity().activity().missed());

        now += 2 * 60_000 + 30_000;
        assertEquals(1, onlyActivity().activity().missed());
        now += 2 * 60_000;
        assertEquals(2, onlyActivity().activity().missed());

        now += 10_000;
        scheduled.get(0).run();
        assertEquals(0, onlyActivity().activity().missed());
    }

    @Test
    void aQueryNotWrappedByAnAggregationOperatorIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> service.createAnomalyDetector(REGION,
                workspaceId, request("raw", "rate(requests_total[5m])")));

        assertTrue(refused.getMessage().contains("aggregation operator"), refused.getMessage());
        assertInvalidField("configuration.randomCutForest.query", refused);
        assertTrue(scheduled.isEmpty());
    }

    @Test
    void putOnADetectorThatDoesNotExistCreatesItNamedWithItsId() {
        AnomalyDetector put = service.putAnomalyDetector(REGION, workspaceId, "ad-mine",
                configurationOnly("avg(latency_seconds)"));

        assertEquals("CREATING", put.getStatus());
        AnomalyDetector described = service.describeAnomalyDetector(REGION, workspaceId, "ad-mine");
        assertEquals("ad-mine", described.getAlias());
        assertEquals(Map.of(), described.getTags());
        scheduled.get(0).run();
        assertEquals("ACTIVE", service.describeAnomalyDetector(REGION, workspaceId, "ad-mine").getStatus());
    }

    @Test
    void putReplacesTheWholeDetectorAndRetrainsItUnderANewSchedule() {
        ObjectNode create = request("latency", "avg(latency_seconds)");
        create.put("evaluationIntervalInSeconds", 300);
        create.putObject("missingDataAction").put("markAsAnomaly", true);
        create.putObject("labels").put("team", "payments");
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId, create);
        scheduled.get(0).run();

        ObjectNode put = configurationOnly("max(latency_seconds)");
        put.put("evaluationIntervalInSeconds", 120);
        AnomalyDetector updated = service.putAnomalyDetector(REGION, workspaceId, created.getAnomalyDetectorId(), put);

        assertEquals("UPDATING", updated.getStatus());
        assertTrue(scheduled.get(0).future().isCancelled());
        assertEquals(120, scheduled.get(1).periodSeconds());
        AnomalyDetector described = service.describeAnomalyDetector(REGION, workspaceId,
                created.getAnomalyDetectorId());
        assertEquals("latency", described.getAlias());
        assertNull(described.getMissingDataAction());
        assertEquals(Map.of(), described.getLabels());
        assertTrue(described.getConfiguration().contains("max(latency_seconds)"));

        scheduled.get(0).run();
        assertEquals("UPDATING", service.describeAnomalyDetector(REGION, workspaceId,
                created.getAnomalyDetectorId()).getStatus(), "the old schedule settles nothing");
        assertFalse(scheduled.get(1).future().isCancelled());

        scheduled.get(1).run();
        assertEquals("ACTIVE", service.describeAnomalyDetector(REGION, workspaceId,
                created.getAnomalyDetectorId()).getStatus());
    }

    @Test
    void aDetectorStillSettlingTakesNoPut() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));

        AwsException conflict = assertThrows(AwsException.class, () -> service.putAnomalyDetector(REGION,
                workspaceId, created.getAnomalyDetectorId(), configurationOnly("avg(latency_seconds)")));

        assertEquals("ConflictException", conflict.getErrorCode());
        assertEquals(409, conflict.getHttpStatus());
    }

    @Test
    void aPutRetriedWithItsTokenAnswersWhatItAnsweredThenWhateverChangedSince() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));
        scheduled.get(0).run();
        ObjectNode put = configurationOnly("max(latency_seconds)");
        put.put("clientToken", "put-1");
        AnomalyDetector updated = service.putAnomalyDetector(REGION, workspaceId, created.getAnomalyDetectorId(), put);
        scheduled.get(1).run();
        aps.tagResource(REGION, created.getArn(), Map.of("team", "payments"));

        AnomalyDetector retried = service.putAnomalyDetector(REGION, workspaceId, created.getAnomalyDetectorId(), put);

        assertEquals("UPDATING", retried.getStatus());
        assertEquals(Map.of("env", "test"), retried.getTags());
        assertEquals(updated.getArn(), retried.getArn());
        assertEquals(2, scheduled.size(), "a retry schedules nothing");
    }

    @Test
    void aPutRetriedAfterItsDetectorWasDeletedPutsNothing() {
        ObjectNode put = configurationOnly("max(latency_seconds)");
        put.put("clientToken", "put-1");
        AnomalyDetector created = service.putAnomalyDetector(REGION, workspaceId, "ad-retried", put);
        scheduled.get(0).run();
        service.deleteAnomalyDetector(REGION, workspaceId, "ad-retried", null);

        AnomalyDetector retried = service.putAnomalyDetector(REGION, workspaceId, "ad-retried", put);

        assertEquals("CREATING", retried.getStatus());
        assertEquals(created.getArn(), retried.getArn());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.describeAnomalyDetector(REGION, workspaceId, "ad-retried")).getErrorCode());
        assertEquals(1, scheduled.size(), "a retry schedules nothing");
    }

    @Test
    void aCreateRetriedWithItsTokenAnswersTheSameDetectorAndTheTokenWithAnotherRequestIsAConflict() {
        ObjectNode request = request("latency", "avg(latency_seconds)");
        request.put("clientToken", "token-1");
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId, request);
        scheduled.get(0).run();

        AnomalyDetector retried = service.createAnomalyDetector(REGION, workspaceId, request);

        assertEquals(created.getAnomalyDetectorId(), retried.getAnomalyDetectorId());
        assertEquals("CREATING", retried.getStatus());
        assertEquals(1, service.listAnomalyDetectors(REGION, workspaceId, null, null, null).items().size());
        ObjectNode other = request("other", "avg(latency_seconds)");
        other.put("clientToken", "token-1");
        assertEquals("ConflictException", assertThrows(AwsException.class,
                () -> service.createAnomalyDetector(REGION, workspaceId, other)).getErrorCode());
    }

    @Test
    void theListKeepsTheAliasAskedForAndPagesInTheOrderOfTheIds() {
        String first = service.createAnomalyDetector(REGION, workspaceId, request("a", "avg(x)"))
                .getAnomalyDetectorId();
        service.createAnomalyDetector(REGION, workspaceId, request("b", "avg(x)"));
        String third = service.createAnomalyDetector(REGION, workspaceId, request("a", "avg(x)"))
                .getAnomalyDetectorId();
        List<String> aliasA = Stream.of(first, third).sorted().toList();

        PaginatedResult<AnomalyDetector> page = service.listAnomalyDetectors(REGION, workspaceId, "a", 1, null);
        assertEquals(aliasA.subList(0, 1), page.items().stream().map(AnomalyDetector::getAnomalyDetectorId).toList());
        PaginatedResult<AnomalyDetector> next = service.listAnomalyDetectors(REGION, workspaceId, "a", 1,
                page.nextToken());
        assertEquals(aliasA.subList(1, 2), next.items().stream().map(AnomalyDetector::getAnomalyDetectorId).toList());
        assertNull(next.nextToken());
        assertEquals(3, service.listAnomalyDetectors(REGION, workspaceId, null, null, null).items().size());
    }

    @Test
    void aDeletedDetectorIsGoneEvaluatesNoMoreAndItsRetriedDeleteAnswersAgain() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));
        String detectorId = created.getAnomalyDetectorId();

        service.deleteAnomalyDetector(REGION, workspaceId, detectorId, "delete-1");

        assertTrue(scheduled.get(0).future().isCancelled());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.describeAnomalyDetector(REGION, workspaceId, detectorId)).getErrorCode());
        service.deleteAnomalyDetector(REGION, workspaceId, detectorId, "delete-1");
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.deleteAnomalyDetector(REGION, workspaceId, detectorId, null)).getErrorCode());
        scheduled.get(0).run();
        verify(scoring, never()).rangeQuery(any(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void anEvaluationOfADetectorDeletedAndPutAgainMeanwhileLeavesTheNewDetectorToItsOwn() {
        String detectorId = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)")).getAnomalyDetectorId();
        when(scoring.rangeQuery(any(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    service.deleteAnomalyDetector(REGION, workspaceId, detectorId, null);
                    service.putAnomalyDetector(REGION, workspaceId, detectorId, configurationOnly("max(x)"));
                    return new QueryReply(200, matrix(points(NOW, 3)));
                });

        scheduled.get(0).run();

        assertEquals("CREATING", service.describeAnomalyDetector(REGION, workspaceId, detectorId).getStatus(),
                "the first detector's evaluation does not settle the detector put in its place");
        verify(scoring, never()).write(any(), anyString(), anyList());
        assertTrue(scheduled.get(0).future().isCancelled());
        assertFalse(scheduled.get(1).future().isCancelled());
    }

    @Test
    void anEvaluationOfADetectorDeletedWhileItQueriesWritesNothing() {
        String detectorId = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)")).getAnomalyDetectorId();
        when(scoring.rangeQuery(any(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    service.deleteAnomalyDetector(REGION, workspaceId, detectorId, null);
                    return new QueryReply(200, matrix(points(NOW, 3)));
                });

        scheduled.get(0).run();

        verify(scoring, never()).write(any(), anyString(), anyList());
    }

    @Test
    void anEvaluationQueriesAndWritesToTheCortexHandedTheWorkspaces() {
        service.createAnomalyDetector(REGION, workspaceId, request("latency", "avg(latency_seconds)"));

        scheduled.get(0).run();

        ArgumentMatcher<Supplier<String>> theSyncedCortex = url -> CORTEX.equals(url.get());
        verify(scoring).rangeQuery(argThat(theSyncedCortex), anyString(), anyString(), anyString(), anyString(),
                anyString());
        verify(scoring).write(argThat(theSyncedCortex), anyString(), anyList());
    }

    @Test
    void aWorkspaceThatDoesNotExistIsNotFound() {
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.createAnomalyDetector(REGION, "ws-missing", request("a", "avg(x)"))).getErrorCode());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.listAnomalyDetectors(REGION, "ws-missing", null, null, null)).getErrorCode());
    }

    @Test
    void deletingTheWorkspaceDeletesItsDetectorsWhoseEvaluationsThenStop() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));

        aps.deleteWorkspace(REGION, workspaceId);

        assertTrue(store.detectors().scan(key -> true).isEmpty());
        scheduled.get(0).run();
        assertTrue(scheduled.get(0).future().isCancelled());
        verify(scoring, never()).rangeQuery(any(), anyString(), anyString(), anyString(), anyString(), anyString());
        assertFalse(created.getArn().isEmpty());
    }

    @Test
    void aDetectorIsTaggedThroughTheServiceThatTagsEveryAmpResource() {
        AnomalyDetector created = service.createAnomalyDetector(REGION, workspaceId,
                request("latency", "avg(latency_seconds)"));

        aps.tagResource(REGION, created.getArn(), Map.of("team", "payments"));

        assertEquals(Map.of("env", "test", "team", "payments"), aps.listTags(REGION, created.getArn()));
        aps.untagResource(REGION, created.getArn(), List.of("env"));
        assertEquals(Map.of("team", "payments"), service.describeAnomalyDetector(REGION, workspaceId,
                created.getAnomalyDetectorId()).getTags());
        // The tags an aws:ResourceTag condition reads, of this detector only.
        assertEquals(Map.of("team", "payments"), aps.storedTags(created.getArn()));
        for (String arn : List.of(created.getArn().replace(":" + ACCOUNT + ":", ":111122223333:"),
                created.getArn().replace(":us-east-1:", ":eu-west-1:"), created.getArn() + "0",
                created.getArn().replace("/" + workspaceId + "/", "/ws-other/"), created.getArn() + "/extra")) {
            assertEquals(Map.of(), aps.storedTags(arn), arn);
        }
    }

    @Test
    void aRestartSchedulesEveryDetectorThatEvaluatesAndNoFailedOne() {
        service.createAnomalyDetector(REGION, workspaceId, request("good", "avg(x)"));
        scheduled.get(0).run();
        when(scoring.rangeQuery(any(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new QueryReply(422, JSON.createObjectNode().put("status", "error")
                        .put("error", "execution failed")));
        service.createAnomalyDetector(REGION, workspaceId, request("bad", "avg(y)"));
        scheduled.get(1).run();
        scheduled.clear();

        service.onStart(null);

        assertEquals(1, scheduled.size());
    }

    // ── Helpers ──

    /** Milliseconds as the seconds a range query is sent. */
    private static String seconds(long millis) {
        return BigDecimal.valueOf(millis, 3).toPlainString();
    }

    private List<PrometheusRemoteWrite.Sample> written() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PrometheusRemoteWrite.Sample>> samples = ArgumentCaptor.forClass(List.class);
        verify(scoring).write(any(), anyString(), samples.capture());
        return samples.getValue();
    }

    private ApsAnomalyDetectorService.DetectorActivity onlyActivity() {
        List<ApsAnomalyDetectorService.DetectorActivity> activities = service.collectActivity();
        assertEquals(1, activities.size());
        return activities.get(0);
    }

    private void answerQuery(ObjectNode body) {
        when(scoring.rangeQuery(any(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new QueryReply(200, body));
    }

    private static ObjectNode matrix(List<long[]> points) {
        ObjectNode body = JSON.createObjectNode().put("status", "success");
        ObjectNode data = body.putObject("data").put("resultType", "matrix");
        ObjectNode series = data.putArray("result").addObject();
        series.putObject("metric");
        for (long[] point : points) {
            series.withArray("values").addArray().add(point[0] / 1000).add(Long.toString(point[1]));
        }
        return body;
    }

    /** {@code count} points a minute apart, the last at {@code endMillis}, each worth its index. */
    private static List<long[]> points(long endMillis, int count) {
        List<long[]> points = new ArrayList<>();
        for (int i = count - 1; i >= 0; i--) {
            points.add(new long[] {endMillis - i * 60_000L, count - i});
        }
        return points;
    }

    private static ObjectNode request(String alias, String query) {
        ObjectNode request = configurationOnly(query);
        request.put("alias", alias);
        request.putObject("tags").put("env", "test");
        return request;
    }

    private static ObjectNode configurationOnly(String query) {
        ObjectNode request = JSON.createObjectNode();
        request.putObject("configuration").putObject("randomCutForest").put("query", query);
        return request;
    }
}

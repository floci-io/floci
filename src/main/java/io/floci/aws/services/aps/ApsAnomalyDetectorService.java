package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.services.aps.AnomalyDetectorScoring.QueryReply;
import io.floci.aws.services.aps.AnomalyDetectorScoring.Series;
import io.floci.aws.services.aps.RcfSidecarClient.ScoredPoint;
import io.floci.aws.services.aps.model.AnomalyDetector;
import io.floci.aws.services.aps.model.RequestReceipt;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * AMP's anomaly detectors: a PromQL query a Random Cut Forest scores every {@code evaluationIntervalInSeconds}, writing
 * what it finds back to the workspace as the {@code anomaly_detector:score}, {@code :upper_band}, {@code :lower_band}
 * and {@code :value} series, each with the detector's {@code alias} label (see {@link AnomalyDetectorScoring}).
 *
 * <p>A detector is answered CREATING or UPDATING, as AMP answers 202, and evaluates at once: its first evaluation, the
 * training PutAnomalyDetector's documentation calls "querying the minimum required samples and backfilling the
 * detector with historical data", settles it ACTIVE, or CREATION_FAILED or UPDATE_FAILED with the reason when the query
 * or the forest fails. An ACTIVE detector's later failures leave it ACTIVE, and it evaluates again next time; a failed
 * one evaluates no more until a Put.
 *
 * <p>Every evaluation trains a forest on the history the query answers, as many points as ten times the sample size,
 * or what one range query of the workspace may cover when that is fewer: the forest AMP keeps between evaluations gives
 * a point that old a weight of about nothing, its time decay being a tenth of a point per sample.
 *
 * <p>Evaluations run on one thread, as Floci's other schedulers do: every detector queries the same Cortex and asks the
 * same sidecar. A detector's writes, the scheduling of its evaluations and the samples an evaluation writes all hold
 * {@link ApsAnomalyDetectorStore}'s lock, so once a Create, Put or Delete has answered, the schedule is the stored
 * detector's and no evaluation of an earlier one writes. Creating a detector also holds {@link ApsService}'s lock, which
 * DeleteWorkspace holds while it deletes the workspace's detectors, always taken first.
 */
@ApplicationScoped
public class ApsAnomalyDetectorService {

    static final String CREATING = "CREATING";
    static final String ACTIVE = "ACTIVE";
    static final String UPDATING = "UPDATING";
    static final String CREATION_FAILED = "CREATION_FAILED";
    static final String UPDATE_FAILED = "UPDATE_FAILED";
    /** The model's default evaluationIntervalInSeconds ("The default value is 60 seconds"). */
    static final int DEFAULT_EVALUATION_INTERVAL = 60;
    /** The history an evaluation trains on, in sample sizes. */
    static final int HISTORY_SAMPLE_SIZES = 10;
    // The model bounds ListAnomalyDetectors' maxResults to 1..1000 and documents no default, so a page is the most.
    private static final int MAX_PAGE = 1000;
    private static final String DETECTOR_PREFIX = "ad-";

    private static final Logger LOG = Logger.getLogger(ApsAnomalyDetectorService.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private final ApsAnomalyDetectorStore store;
    private final ApsService workspaces;
    private final RegionResolver regionResolver;
    private final AnomalyDetectorScoring scoring;
    /**
     * The URL of the Cortex handed every workspace's contents. Asked before the store's lock is taken: handing Cortex
     * the contents takes {@link ApsService}'s lock, which DeleteWorkspace holds while it takes the store's.
     */
    private final Supplier<String> cortexUrl;
    private final Evaluations evaluations;
    private final LongSupplier clock;
    /** What each detector's evaluations came to, for its CloudWatch metrics. */
    private final AnomalyDetectorActivity activity;
    private final boolean enabled;
    private final long maxQuerySeconds;
    /** The evaluations scheduled, by account and detector key, each for the revision it evaluates. */
    private final Map<String, Schedule> schedules = new ConcurrentHashMap<>();

    /** Runs a detector's evaluations: now, then every {@code periodSeconds} after each ends. */
    interface Evaluations {
        Future<?> every(Runnable evaluation, long periodSeconds);

        void shutdown();
    }

    private record Schedule(String revision, Future<?> future) {
    }

    /** A detector of {@code accountId} in {@code region}, and what its evaluations came to since last asked. */
    record DetectorActivity(String accountId, String region, AnomalyDetector detector,
                            AnomalyDetectorActivity.Snapshot activity) {
    }

    @Inject
    public ApsAnomalyDetectorService(ApsAnomalyDetectorStore store, ApsService workspaces,
                                     RegionResolver regionResolver, AnomalyDetectorScoring scoring,
                                     EmulatorConfig config) {
        this(store, workspaces, regionResolver, scoring, workspaces::syncedCortex, evaluationThread(),
                System::currentTimeMillis, new AnomalyDetectorActivity(ApsAnomalyDetectorMetrics.enabled(config)),
                config.services().aps().enabled());
    }

    /**
     * With {@code cortexUrl} giving the Cortex an evaluation queries and writes to, {@code evaluations} running the
     * evaluations, {@code clock} telling the time in milliseconds and {@code activity} counting what the evaluations
     * come to.
     */
    ApsAnomalyDetectorService(ApsAnomalyDetectorStore store, ApsService workspaces, RegionResolver regionResolver,
                              AnomalyDetectorScoring scoring, Supplier<String> cortexUrl, Evaluations evaluations,
                              LongSupplier clock, AnomalyDetectorActivity activity, boolean enabled) {
        this.store = store;
        this.workspaces = workspaces;
        this.regionResolver = regionResolver;
        this.scoring = scoring;
        this.cortexUrl = cortexUrl;
        this.evaluations = evaluations;
        this.clock = clock;
        this.activity = activity;
        this.enabled = enabled;
        this.maxQuerySeconds = TimeUnit.DAYS.toSeconds(ApsQuotas.table().value("Query time range in days"));
    }

    private static Evaluations evaluationThread() {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "aps-anomaly-detectors");
            thread.setDaemon(true);
            return thread;
        });
        return new Evaluations() {
            @Override
            public Future<?> every(Runnable evaluation, long periodSeconds) {
                return executor.scheduleWithFixedDelay(evaluation, 0, periodSeconds, TimeUnit.SECONDS);
            }

            @Override
            public void shutdown() {
                executor.shutdownNow();
            }
        };
    }

    /** Schedules the evaluations of every detector that evaluates, as after a restart of Floci. */
    void onStart(@Observes StartupEvent event) {
        if (!enabled) {
            return;
        }
        synchronized (store.lock()) {
            for (AccountEntry<AnomalyDetector> entry : store.everyDetector(regionResolver.getDefaultAccountId())) {
                if (evaluates(entry.value().getStatus())) {
                    schedule(entry.accountId(), entry.key(), entry.value());
                }
            }
        }
    }

    void onStop(@Observes ShutdownEvent event) {
        evaluations.shutdown();
    }

    // ── Detectors ──

    /**
     * Creates a detector from {@code request}, the members of a CreateAnomalyDetector request that meet the model's
     * constraints, and starts evaluating it. A retry of a create, by its {@code clientToken}, answers the detector that
     * create made; the token with another request is a ConflictException.
     */
    public AnomalyDetector createAnomalyDetector(String region, String workspaceId, JsonNode request) {
        String clientToken = text(request, "clientToken");
        String fingerprint = ApsRequestShapes.fingerprint(request);
        String receiptKey = ApsAnomalyDetectorStore.workspacePrefix(region, workspaceId) + ":CreateAnomalyDetector::"
                + clientToken;
        return workspaces.whileWorkspaceExists(region, workspaceId, () -> {
            requireQuery(request);
            synchronized (store.lock()) {
                if (clientToken != null) {
                    Optional<RequestReceipt> receipt = store.receipts().get(receiptKey);
                    if (receipt.isPresent()) {
                        requireSameRequest(receipt.get(), fingerprint);
                        return answered(region, workspaceId, receipt.get());
                    }
                }
                String detectorId = DETECTOR_PREFIX + UUID.randomUUID();
                AnomalyDetector detector = new AnomalyDetector();
                detector.setAnomalyDetectorId(detectorId);
                detector.setWorkspaceId(workspaceId);
                detector.setArn(arn(region, workspaceId, detectorId));
                detector.setAlias(text(request, "alias"));
                detector.setCreatedAt(Instant.ofEpochMilli(clock.getAsLong()));
                detector.setTags(tagsOf(request));
                configure(detector, request, CREATING);
                String key = ApsAnomalyDetectorStore.key(region, workspaceId, detectorId);
                store.detectors().put(key, detector);
                if (clientToken != null) {
                    store.receipts().put(receiptKey, receipt(detector, fingerprint));
                }
                schedule(regionResolver.getAccountId(), key, detector);
                LOG.infov("Created AMP anomaly detector {0} in workspace {1}", detectorId, workspaceId);
                return copy(detector);
            }
        });
    }

    /**
     * Replaces the detector's configuration, evaluation interval, missing data action and labels with the request's,
     * each left out taking its default, and retrains it; a detector that does not exist is created under the ID, as
     * PutAnomalyDetector's documentation says. The model gives Put no alias, and AWS documents none for a detector it
     * creates: Floci names one with its ID. A detector still settling is a ConflictException. A retry of a Put, by its
     * {@code clientToken}, answers what that Put did and changes nothing.
     */
    public AnomalyDetector putAnomalyDetector(String region, String workspaceId, String detectorId, JsonNode request) {
        String clientToken = text(request, "clientToken");
        String fingerprint = ApsRequestShapes.fingerprint(request);
        String key = ApsAnomalyDetectorStore.key(region, workspaceId, detectorId);
        String receiptKey = key + "::PutAnomalyDetector::" + clientToken;
        return workspaces.whileWorkspaceExists(region, workspaceId, () -> {
            requireQuery(request);
            synchronized (store.lock()) {
                if (clientToken != null) {
                    Optional<RequestReceipt> receipt = store.receipts().get(receiptKey);
                    if (receipt.isPresent()) {
                        requireSameRequest(receipt.get(), fingerprint);
                        return answered(region, workspaceId, receipt.get());
                    }
                }
                Optional<AnomalyDetector> existing = store.detectors().get(key);
                AnomalyDetector detector;
                String status;
                if (existing.isPresent()) {
                    detector = copy(existing.get());
                    requireSettled(detector);
                    status = UPDATING;
                } else {
                    detector = new AnomalyDetector();
                    detector.setAnomalyDetectorId(detectorId);
                    detector.setWorkspaceId(workspaceId);
                    detector.setArn(arn(region, workspaceId, detectorId));
                    detector.setAlias(detectorId);
                    detector.setCreatedAt(Instant.ofEpochMilli(clock.getAsLong()));
                    detector.setTags(Map.of());
                    status = CREATING;
                }
                configure(detector, request, status);
                store.detectors().put(key, detector);
                if (clientToken != null) {
                    store.receipts().put(receiptKey, receipt(detector, fingerprint));
                }
                schedule(regionResolver.getAccountId(), key, detector);
                return copy(detector);
            }
        });
    }

    public AnomalyDetector describeAnomalyDetector(String region, String workspaceId, String detectorId) {
        workspaces.describeWorkspace(region, workspaceId);
        return store.detectors().get(ApsAnomalyDetectorStore.key(region, workspaceId, detectorId))
                .map(ApsAnomalyDetectorService::copy)
                .orElseThrow(() -> detectorNotFound(detectorId));
    }

    /** The workspace's detectors, those of the alias given when one is, paged in the order of their IDs. */
    public PaginatedResult<AnomalyDetector> listAnomalyDetectors(String region, String workspaceId, String alias,
                                                                 Integer maxResults, String nextToken) {
        workspaces.describeWorkspace(region, workspaceId);
        String prefix = ApsAnomalyDetectorStore.workspacePrefix(region, workspaceId);
        List<AnomalyDetector> kept = store.detectors().scan(key -> key.startsWith(prefix)).stream()
                .filter(detector -> alias == null || alias.equals(detector.getAlias()))
                .map(ApsAnomalyDetectorService::copy)
                .toList();
        return ApsRequestShapes.page(kept, AnomalyDetector::getAnomalyDetectorId, maxResults, nextToken, MAX_PAGE,
                MAX_PAGE);
    }

    /**
     * Deletes the detector, which stops evaluating it; what it wrote stays in the workspace. A retry of a delete, by its
     * {@code clientToken}, answers again however late it comes; the token with another detector is a
     * ConflictException.
     */
    public void deleteAnomalyDetector(String region, String workspaceId, String detectorId, String clientToken) {
        workspaces.describeWorkspace(region, workspaceId);
        String key = ApsAnomalyDetectorStore.key(region, workspaceId, detectorId);
        String receiptKey = ApsAnomalyDetectorStore.workspacePrefix(region, workspaceId) + ":DeleteAnomalyDetector::"
                + clientToken;
        synchronized (store.lock()) {
            if (clientToken != null) {
                Optional<RequestReceipt> receipt = store.receipts().get(receiptKey);
                if (receipt.isPresent()) {
                    requireSameRequest(receipt.get(), detectorId);
                    return;
                }
            }
            AnomalyDetector deleted = store.detectors().get(key).orElseThrow(() -> detectorNotFound(detectorId));
            // The receipts of the detector's Puts stay, so a retry of one answers what it did and puts nothing.
            store.detectors().delete(key);
            if (clientToken != null) {
                RequestReceipt receipt = new RequestReceipt("DELETING", null, null);
                receipt.setRequest(detectorId);
                store.receipts().put(receiptKey, receipt);
            }
            unschedule(scheduleId(regionResolver.getAccountId(), key), deleted.getRevision());
        }
        LOG.infov("Deleted AMP anomaly detector {0} in workspace {1}", detectorId, workspaceId);
    }

    // ── Evaluation ──

    /** Schedules the evaluations of {@code detector}'s revision in place of any earlier; called under the store's lock. */
    private void schedule(String accountId, String key, AnomalyDetector detector) {
        String id = scheduleId(accountId, key);
        String revision = detector.getRevision();
        // The first evaluation is due now: the executor runs it without delay.
        activity.scheduled(id, revision, clock.getAsLong(), detector.getEvaluationIntervalInSeconds());
        Future<?> future = evaluations.every(() -> evaluate(accountId, key, revision),
                detector.getEvaluationIntervalInSeconds());
        Schedule previous = schedules.put(id, new Schedule(revision, future));
        if (previous != null) {
            previous.future().cancel(false);
        }
    }

    /** Stops the evaluations scheduled under {@code id}, those of {@code revision} only when one is given. */
    private void unschedule(String id, String revision) {
        schedules.computeIfPresent(id, (ignored, schedule) -> {
            if (revision != null && !revision.equals(schedule.revision())) {
                return schedule;
            }
            schedule.future().cancel(false);
            return null;
        });
    }

    /**
     * Evaluates the detector under {@code key} for {@code revision}, and stores what came of a first evaluation. A
     * detector gone, failed or put again meanwhile is evaluated no more by this schedule. Nothing an evaluation throws
     * escapes, which would end the schedule unseen.
     */
    void evaluate(String accountId, String key, String revision) {
        try {
            RequestScopes.runAs(accountId, ApsAnomalyDetectorStore.regionOf(key),
                    () -> evaluateInAccount(accountId, key, revision));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not evaluate AMP anomaly detector {0}", key);
        }
    }

    private void evaluateInAccount(String accountId, String key, String revision) {
        String id = scheduleId(accountId, key);
        AnomalyDetector detector;
        long started = 0;
        synchronized (store.lock()) {
            detector = store.detectorIn(accountId, key).map(ApsAnomalyDetectorService::copy)
                    .filter(found -> revision.equals(found.getRevision()) && evaluates(found.getStatus()))
                    .orElse(null);
            if (detector != null) {
                // Under the lock a Put reschedules under, so this start never lands on a later revision's schedule.
                started = clock.getAsLong();
                activity.started(id, revision, started, detector.getEvaluationIntervalInSeconds());
            }
        }
        if (detector == null) {
            unschedule(id, revision);
            return;
        }
        String failure = null;
        try {
            evaluateOnce(accountId, key, detector);
        } catch (RuntimeException e) {
            failure = e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName()
                    : e.getMessage();
            if (e instanceof AwsException || e instanceof EvaluationException) {
                LOG.warnv("AMP anomaly detector {0} could not evaluate: {1}", detector.getAnomalyDetectorId(),
                        failure);
            } else {
                // Not a failure of Cortex, the sidecar or the query: kept whole, to be told from those.
                LOG.warnv(e, "AMP anomaly detector {0} could not evaluate", detector.getAnomalyDetectorId());
            }
        }
        activity.ended(id, failure != null, clock.getAsLong() - started);
        if (!ACTIVE.equals(detector.getStatus())) {
            settle(accountId, key, revision, failure);
        }
    }

    /** Stores what the first evaluation of {@code revision} came to: ACTIVE, or failed with the reason. */
    private void settle(String accountId, String key, String revision, String failure) {
        String status;
        synchronized (store.lock()) {
            AnomalyDetector current = store.detectorIn(accountId, key).map(ApsAnomalyDetectorService::copy)
                    .orElse(null);
            if (current == null || !revision.equals(current.getRevision())
                    || !(CREATING.equals(current.getStatus()) || UPDATING.equals(current.getStatus()))) {
                return;
            }
            status = failure == null ? ACTIVE : CREATING.equals(current.getStatus()) ? CREATION_FAILED : UPDATE_FAILED;
            current.setStatus(status);
            current.setStatusReason(failure);
            store.detectors().put(key, current);
        }
        if (failure != null) {
            unschedule(scheduleId(accountId, key), revision);
            LOG.infov("AMP anomaly detector {0} is {1}", key, status);
        }
    }

    /**
     * One evaluation, at the clock's time: the query over the history, the forest over each series, and what it finds
     * written to the workspace, under the store's lock and only while {@code detector} is still the stored revision, so
     * nothing is written for a detector a Put or a Delete has answered for meanwhile.
     */
    private void evaluateOnce(String accountId, String key, AnomalyDetector detector) {
        RandomCutForestQuery query = RandomCutForestQuery.fromConfiguration(JSON.readTree(detector.getConfiguration()));
        String tenant = ApsService.tenant(accountId, detector.getWorkspaceId());
        long interval = detector.getEvaluationIntervalInSeconds();
        long points = Math.min((long) HISTORY_SAMPLE_SIZES * query.settings().sampleSize(),
                maxQuerySeconds / interval + 1);
        long end = clock.getAsLong();
        long start = end - (points - 1) * interval * 1000;
        String cortex = cortexUrl.get();
        QueryReply reply = scoring.rangeQuery(() -> cortex, tenant, query.query(), seconds(start), seconds(end),
                Long.toString(interval));
        if (!reply.succeeded()) {
            throw new EvaluationException("The query failed: "
                    + JsonNodes.asText(reply.body().path("error"), "HTTP " + reply.status()));
        }
        List<Series> series = AnomalyDetectorScoring.matrix(reply.body());
        List<List<ScoredPoint>> scored = scoring.score(series, query.settings());
        List<PrometheusRemoteWrite.Sample> samples = AnomalyDetectorScoring.evaluation(series, scored, end,
                detector.getAlias(), detector.getLabels(), marksMissingAsAnomaly(detector));
        synchronized (store.lock()) {
            boolean stored = store.detectorIn(accountId, key)
                    .filter(current -> detector.getRevision().equals(current.getRevision())).isPresent();
            if (stored) {
                scoring.write(() -> cortex, tenant, samples);
            }
        }
    }

    /**
     * Every detector of every account, each with what its evaluations came to since this was last asked, which is
     * counted again from nothing; the counts of a detector deleted meanwhile are dropped.
     */
    List<DetectorActivity> collectActivity() {
        synchronized (store.lock()) {
            List<AccountEntry<AnomalyDetector>> detectors = store.everyDetector(regionResolver.getDefaultAccountId());
            Map<String, String> evaluating = new HashMap<>();
            detectors.stream().filter(entry -> evaluates(entry.value().getStatus())).forEach(entry ->
                    evaluating.put(scheduleId(entry.accountId(), entry.key()), entry.value().getRevision()));
            Map<String, AnomalyDetectorActivity.Snapshot> drained = activity.drain(detectors.stream()
                    .map(entry -> scheduleId(entry.accountId(), entry.key())).collect(Collectors.toSet()), evaluating,
                    clock.getAsLong());
            return detectors.stream().map(entry -> new DetectorActivity(entry.accountId(),
                    ApsAnomalyDetectorStore.regionOf(entry.key()), copy(entry.value()),
                    drained.getOrDefault(scheduleId(entry.accountId(), entry.key()),
                            AnomalyDetectorActivity.Snapshot.NONE))).toList();
        }
    }

    /** An evaluation that failed on what Cortex answered its query. */
    private static final class EvaluationException extends RuntimeException {

        EvaluationException(String message) {
            super(message);
        }
    }

    // ── Helpers ──

    /** Sets the members a Create or a Put gives, each left out taking its default, under a new revision. */
    private void configure(AnomalyDetector detector, JsonNode request, String status) {
        detector.setEvaluationIntervalInSeconds(JsonNodes.asInt(request.path("evaluationIntervalInSeconds"),
                DEFAULT_EVALUATION_INTERVAL));
        detector.setMissingDataAction(jsonOrNull(request.get("missingDataAction")));
        detector.setConfiguration(JSON.writeValueAsString(request.path("configuration")));
        Map<String, String> labels = new LinkedHashMap<>();
        request.path("labels").properties().forEach(label -> labels.put(label.getKey(),
                JsonNodes.asText(label.getValue())));
        detector.setLabels(labels);
        detector.setStatus(status);
        detector.setStatusReason(null);
        detector.setModifiedAt(Instant.ofEpochMilli(clock.getAsLong()));
        detector.setRevision(UUID.randomUUID().toString());
    }

    /** Refuses a query the forest cannot score: one not wrapped by an aggregation operator. */
    private static void requireQuery(JsonNode request) {
        try {
            RandomCutForestQuery.fromConfiguration(request.path("configuration"));
        } catch (RandomCutForestQuery.InvalidException e) {
            throw ApsRequestShapes.invalidField("configuration.randomCutForest.query", e.getMessage());
        }
    }

    /** A detector that is still settling takes no Put: it is CREATING or UPDATING. */
    private static void requireSettled(AnomalyDetector detector) {
        String status = detector.getStatus();
        if (CREATING.equals(status) || UPDATING.equals(status)) {
            throw new AwsException("ConflictException", "Anomaly detector " + detector.getAnomalyDetectorId() + " is "
                    + status + "; put it once it settles.", 409);
        }
    }

    private static boolean evaluates(String status) {
        return CREATING.equals(status) || UPDATING.equals(status) || ACTIVE.equals(status);
    }

    /** Whether the detector's missing data action marks missing data as an anomaly; one that sets none skips it. */
    private static boolean marksMissingAsAnomaly(AnomalyDetector detector) {
        return detector.getMissingDataAction() != null
                && JsonNodes.asBoolean(JSON.readTree(detector.getMissingDataAction()).path("markAsAnomaly"), false);
    }

    private static void requireSameRequest(RequestReceipt receipt, String request) {
        if (!request.equals(receipt.getRequest())) {
            throw new AwsException("ConflictException", "clientToken has already been used with a different request.",
                    409);
        }
    }

    /** What a request stored as {@code receipt} answered: the detector's ID, ARN, status and tags then. */
    private AnomalyDetector answered(String region, String workspaceId, RequestReceipt receipt) {
        AnomalyDetector answered = new AnomalyDetector();
        answered.setAnomalyDetectorId(receipt.getResourceId());
        answered.setArn(arn(region, workspaceId, receipt.getResourceId()));
        answered.setStatus(receipt.getStatus());
        answered.setTags(receipt.getTags() == null ? Map.of() : receipt.getTags());
        return answered;
    }

    /** The receipt of a Create or Put that left {@code detector} as it is, made by {@code fingerprint}'s request. */
    private static RequestReceipt receipt(AnomalyDetector detector, String fingerprint) {
        RequestReceipt receipt = new RequestReceipt(detector.getStatus(), null, null);
        receipt.setResourceId(detector.getAnomalyDetectorId());
        receipt.setRequest(fingerprint);
        receipt.setTags(detector.getTags() == null ? Map.of() : Map.copyOf(detector.getTags()));
        return receipt;
    }

    private String arn(String region, String workspaceId, String detectorId) {
        return regionResolver.buildArn("aps", region, ApsAnomalyDetectorStore.DETECTOR_TYPE + "/" + workspaceId + "/"
                + detectorId);
    }

    static AwsException detectorNotFound(String detectorId) {
        return new AwsException("ResourceNotFoundException", "Anomaly detector not found: " + detectorId, 404);
    }

    static AnomalyDetector copy(AnomalyDetector source) {
        AnomalyDetector copy = new AnomalyDetector();
        copy.setAnomalyDetectorId(source.getAnomalyDetectorId());
        copy.setWorkspaceId(source.getWorkspaceId());
        copy.setArn(source.getArn());
        copy.setAlias(source.getAlias());
        copy.setEvaluationIntervalInSeconds(source.getEvaluationIntervalInSeconds());
        copy.setMissingDataAction(source.getMissingDataAction());
        copy.setConfiguration(source.getConfiguration());
        copy.setLabels(source.getLabels() == null ? null : new LinkedHashMap<>(source.getLabels()));
        copy.setStatus(source.getStatus());
        copy.setStatusReason(source.getStatusReason());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setModifiedAt(source.getModifiedAt());
        copy.setTags(source.getTags() == null ? null : Map.copyOf(source.getTags()));
        copy.setRevision(source.getRevision());
        return copy;
    }

    private static Map<String, String> tagsOf(JsonNode request) {
        Map<String, String> tags = new HashMap<>();
        request.path("tags").properties().forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        return tags;
    }

    private static String jsonOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : JSON.writeValueAsString(node);
    }

    private static String text(JsonNode node, String member) {
        JsonNode value = node.get(member);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    /** Milliseconds as the seconds a Prometheus range query takes. */
    private static String seconds(long millis) {
        return BigDecimal.valueOf(millis, 3).toPlainString();
    }

    static String scheduleId(String accountId, String key) {
        return accountId + "|" + key;
    }
}

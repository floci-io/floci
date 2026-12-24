package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.aps.ApsAnomalyDetectorService.DetectorActivity;
import io.floci.aws.services.aps.model.AnomalyDetector;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;

/**
 * The CloudWatch metrics AMP's anomaly detectors send to {@code AWS/Prometheus}, once a minute, as the AMP user guide's
 * CloudWatch metrics page lists them: a workspace's {@code AnomalyDetectors}, and each detector's
 * {@code AnomalyDetectorEvaluations}, {@code AnomalyDetectorEvaluationFailures},
 * {@code AnomalyDetectorMissedEvaluations} and {@code AnomalyDetectorLastEvaluationDuration} in the minute, each in
 * the unit and with the dimensions {@link ApsCloudWatchMetrics} reads. The page notes that "a metric not existing or
 * missing is the same as the value of that metric being 0", so a minute with nothing to count sends nothing: a
 * workspace without detectors, a detector that did not evaluate.
 */
@ApplicationScoped
public class ApsAnomalyDetectorMetrics {

    static final String DETECTORS = "AnomalyDetectors";
    static final String EVALUATIONS = "AnomalyDetectorEvaluations";
    static final String FAILURES = "AnomalyDetectorEvaluationFailures";
    static final String MISSED = "AnomalyDetectorMissedEvaluations";
    static final String DURATION = "AnomalyDetectorLastEvaluationDuration";
    /**
     * A detector and a workspace, as the CloudWatch user guide's "Supported resources and metrics" page for OTel
     * enrichment names them.
     */
    static final String DETECTOR_TYPE = "AWS::APS::AnomalyDetector";
    static final String WORKSPACE_TYPE = "AWS::APS::Workspace";
    /** The dimensions the metrics take, as the table names them: the workspace's ID and the detector's. */
    private static final String WORKSPACE = "Workspace";
    private static final String DETECTOR_ID = "AnomalyDetectorId";

    private final ApsAnomalyDetectorService detectors;
    private final ApsService workspaces;
    private final Map<String, ApsCloudWatchMetrics.Metric> metrics;
    private final MinuteMetricsPublisher<Target> publisher;

    /** What one resource sends in a minute: its datums, stamped with the minute's start in seconds. */
    record Target(String accountId, String region, String name, VendedResource resource,
                  LongFunction<List<MetricDatum>> datums) {
    }

    private record WorkspaceKey(String accountId, String region, String workspaceId) {
    }

    @Inject
    public ApsAnomalyDetectorMetrics(ApsAnomalyDetectorService detectors, ApsService workspaces,
                                     CloudWatchMetricsService metricsService, EmulatorConfig config) {
        this(detectors, workspaces, metricsService, enabled(config),
                config.services().cloudwatchmetrics().maxStoredDatapoints(), ApsCloudWatchMetrics.table());
    }

    ApsAnomalyDetectorMetrics(ApsAnomalyDetectorService detectors, ApsService workspaces,
                              CloudWatchMetricsService metricsService, boolean enabled, int maxStoredDatapoints,
                              ApsCloudWatchMetrics table) {
        this.detectors = detectors;
        this.workspaces = workspaces;
        this.metrics = new LinkedHashMap<>();
        for (String name : List.of(DETECTORS, EVALUATIONS, FAILURES, MISSED, DURATION)) {
            ApsCloudWatchMetrics.Metric metric = table.metric(name);
            List<String> known = DETECTORS.equals(name) ? List.of(WORKSPACE) : List.of(WORKSPACE, DETECTOR_ID);
            List<String> unknown = metric.dimensions().stream().filter(dimension -> !known.contains(dimension))
                    .toList();
            if (!unknown.isEmpty()) {
                throw new IllegalStateException(ApsCloudWatchMetrics.RESOURCE_NAME + " gives the metric " + name
                        + " the dimensions " + unknown + ", which Floci has no value for");
            }
            metrics.put(name, metric);
        }
        this.publisher = new MinuteMetricsPublisher<>(metricsService, ApsCloudWatchMetrics.NAMESPACE, enabled,
                maxStoredDatapoints) {
            @Override
            protected List<Target> collectTargets(Instant now) {
                return targets();
            }

            @Override
            protected List<MetricDatum> collectDatums(Target target, long timestampSeconds) {
                return target.datums().apply(timestampSeconds);
            }

            @Override
            protected String accountId(Target target) {
                return target.accountId();
            }

            @Override
            protected String region(Target target) {
                return target.region();
            }

            @Override
            protected String targetName(Target target) {
                return target.name();
            }

            @Override
            protected VendedResource resource(Target target) {
                return target.resource();
            }
        };
    }

    /** Whether the detectors' metrics are sent: AMP's and CloudWatch's metrics are both on. */
    static boolean enabled(EmulatorConfig config) {
        return config.services().aps().enabled() && config.services().aps().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
    }

    void onStart(@Observes StartupEvent ignored) {
        publisher.start();
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        publisher.stop();
    }

    void publish(Instant now) {
        publisher.publish(now);
    }

    /** Each workspace that has detectors, and each detector that evaluated or missed an evaluation. */
    List<Target> targets() {
        Map<WorkspaceKey, Integer> counted = new LinkedHashMap<>();
        List<Target> targets = new ArrayList<>();
        for (DetectorActivity activity : detectors.collectActivity()) {
            AnomalyDetector detector = activity.detector();
            counted.merge(new WorkspaceKey(activity.accountId(), activity.region(), detector.getWorkspaceId()), 1,
                    Integer::sum);
            AnomalyDetectorActivity.Snapshot counts = activity.activity();
            if (counts.evaluations() > 0 || counts.missed() > 0) {
                Map<String, String> values = Map.of(WORKSPACE, detector.getWorkspaceId(),
                        DETECTOR_ID, detector.getAnomalyDetectorId());
                targets.add(new Target(activity.accountId(), activity.region(), detector.getAnomalyDetectorId(),
                        new VendedResource(DETECTOR_TYPE, detector.getArn(), detector.getTags()),
                        minute -> detectorDatums(counts, values, minute)));
            }
        }
        ApsCloudWatchMetrics.Metric metric = metrics.get(DETECTORS);
        counted.forEach((key, count) -> workspaces.workspaceIn(key.accountId(), key.region(), key.workspaceId())
                .ifPresent(workspace -> targets.add(new Target(key.accountId(), key.region(), key.workspaceId(),
                        new VendedResource(WORKSPACE_TYPE, workspace.getArn(), workspace.getTags()),
                        minute -> List.of(MetricDatum.of(metric.name(), metric.unit(), count,
                                dimensions(metric, Map.of(WORKSPACE, key.workspaceId())), minute))))));
        return targets;
    }

    private List<MetricDatum> detectorDatums(AnomalyDetectorActivity.Snapshot counts, Map<String, String> values,
                                             long minute) {
        List<MetricDatum> datums = new ArrayList<>();
        count(datums, EVALUATIONS, counts.evaluations(), values, minute);
        count(datums, FAILURES, counts.failures(), values, minute);
        count(datums, MISSED, counts.missed(), values, minute);
        if (counts.durations() > 0) {
            ApsCloudWatchMetrics.Metric metric = metrics.get(DURATION);
            MetricDatum datum = MetricDatum.of(metric.name(), metric.unit(), counts.durationSum(),
                    dimensions(metric, values), minute);
            datum.setSampleCount(counts.durations());
            datum.setSum(counts.durationSum());
            datum.setMinimum(counts.durationMinimum());
            datum.setMaximum(counts.durationMaximum());
            datums.add(datum);
        }
        return datums;
    }

    private void count(List<MetricDatum> datums, String name, long value, Map<String, String> values, long minute) {
        if (value > 0) {
            ApsCloudWatchMetrics.Metric metric = metrics.get(name);
            datums.add(MetricDatum.of(metric.name(), metric.unit(), value, dimensions(metric, values), minute));
        }
    }

    private static List<Dimension> dimensions(ApsCloudWatchMetrics.Metric metric, Map<String, String> values) {
        return metric.dimensions().stream().map(name -> new Dimension(name, values.get(name))).toList();
    }
}

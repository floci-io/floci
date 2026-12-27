package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.aps.ApsAnomalyDetectorService.DetectorActivity;
import io.floci.aws.services.aps.CortexVendedMetrics.Reading;
import io.floci.aws.services.aps.model.AnomalyDetector;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.aps.model.RuleGroupsNamespace;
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
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongFunction;

/**
 * The CloudWatch metrics AMP sends to {@code AWS/Prometheus}, once a minute, as the AMP user guide's CloudWatch
 * metrics page lists them, each in the unit and with the dimensions {@link ApsCloudWatchMetrics} reads. Its anomaly
 * detectors give a workspace's {@code AnomalyDetectors}, and each detector's {@code AnomalyDetectorEvaluations},
 * {@code AnomalyDetectorEvaluationFailures}, {@code AnomalyDetectorMissedEvaluations} and
 * {@code AnomalyDetectorLastEvaluationDuration} in the minute. Cortex gives the workspace's rule groups',
 * Alertmanager's, discarded samples', label sets' and queries' metrics, which {@link CortexVendedMetrics} reads. The
 * page notes that "a metric not existing or missing is the same as the value of that metric being 0", so a minute
 * with nothing to count sends nothing: a workspace without detectors, a detector that did not evaluate, a rule group
 * that did not run.
 */
@ApplicationScoped
public class ApsVendedMetrics {

    private static final Logger LOG = Logger.getLogger(ApsVendedMetrics.class);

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
    /** A rule groups namespace, as the same page names it for the rule groups' metrics. */
    static final String NAMESPACE_TYPE = "AWS::APS::RuleGroupsNamespace";
    /** The dimensions the metrics take, as the table names them: the workspace's ID and the detector's. */
    private static final String WORKSPACE = "Workspace";
    private static final String DETECTOR_ID = "AnomalyDetectorId";

    private final ApsAnomalyDetectorService detectors;
    private final ApsService workspaces;
    private final CortexVendedMetrics cortex;
    private final Map<String, ApsCloudWatchMetrics.Metric> metrics;
    private final MinuteMetricsPublisher<Target> publisher;

    /** What one resource sends in a minute: its datums, stamped with the minute's start in seconds. */
    record Target(String accountId, String region, String name, VendedResource resource,
                  LongFunction<List<MetricDatum>> datums) {
    }

    private record WorkspaceKey(String accountId, String region, String workspaceId) {
    }

    private record CortexKey(String tenant, String namespace) {
    }

    @Inject
    public ApsVendedMetrics(ApsAnomalyDetectorService detectors, ApsService workspaces, CortexVendedMetrics cortex,
                            CloudWatchMetricsService metricsService, EmulatorConfig config) {
        this(detectors, workspaces, cortex, metricsService, enabled(config),
                config.services().cloudwatchmetrics().maxStoredDatapoints(), ApsCloudWatchMetrics.table());
    }

    ApsVendedMetrics(ApsAnomalyDetectorService detectors, ApsService workspaces, CortexVendedMetrics cortex,
                     CloudWatchMetricsService metricsService, boolean enabled, int maxStoredDatapoints,
                     ApsCloudWatchMetrics table) {
        this.detectors = detectors;
        this.workspaces = workspaces;
        this.cortex = cortex;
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
        for (CortexVendedMetrics.Source source : CortexVendedMetrics.SOURCES) {
            ApsCloudWatchMetrics.Metric metric = table.metric(source.metric());
            Set<String> known = new HashSet<>(Set.of(WORKSPACE));
            source.labels().forEach(label -> known.add(CortexVendedMetrics.DIMENSIONS.get(label)));
            if (!Set.copyOf(metric.dimensions()).equals(known)) {
                throw new IllegalStateException(ApsCloudWatchMetrics.RESOURCE_NAME + " gives the metric "
                        + source.metric() + " the dimensions " + metric.dimensions() + ", where Floci has values for "
                        + known);
            }
            metrics.put(source.metric(), metric);
        }
        this.publisher = new MinuteMetricsPublisher<>(metricsService, ApsCloudWatchMetrics.NAMESPACE, enabled,
                maxStoredDatapoints) {
            @Override
            protected List<Target> collectTargets(Instant now) {
                return targets(now);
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

    /** Whether AMP's metrics are sent: AMP, its CloudWatch metrics and CloudWatch's metrics are all on. */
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

    /**
     * Each workspace that has detectors, each detector that evaluated or missed an evaluation, and each workspace and
     * rule groups namespace Cortex counted something for.
     */
    List<Target> targets(Instant now) {
        List<Target> targets = detectorTargets();
        try {
            targets.addAll(cortexTargets(now.toEpochMilli()));
        } catch (RuntimeException e) {
            // The detectors' activity is taken already, so Cortex's failure drops its readings alone, not the minute.
            LOG.warnv(e, "Reading AMP''s metrics from Cortex failed; this minute''s Cortex readings are dropped");
        }
        return targets;
    }

    private List<Target> detectorTargets() {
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

    // A workspace's own readings go with the workspace, a rule group's with its namespace, for the tags OTel enrichment
    // adds. A tenant no workspace is stored for, or a namespace Floci no longer holds, sends nothing.
    private List<Target> cortexTargets(long nowMillis) {
        List<Reading> readings = cortex.read(nowMillis);
        if (readings.isEmpty()) {
            return List.of();
        }
        Map<CortexKey, List<Reading>> grouped = new LinkedHashMap<>();
        for (Reading reading : readings) {
            grouped.computeIfAbsent(new CortexKey(reading.tenant(), reading.namespace()), key -> new ArrayList<>())
                    .add(reading);
        }
        Map<String, PrometheusWorkspace> byTenant = workspaces.workspacesByTenant();
        List<Target> targets = new ArrayList<>();
        grouped.forEach((key, group) -> {
            PrometheusWorkspace workspace = byTenant.get(key.tenant());
            if (workspace == null) {
                return;
            }
            AwsArnUtils.Arn arn = AwsArnUtils.parse(workspace.getArn());
            String workspaceId = workspace.getWorkspaceId();
            VendedResource resource;
            String name;
            if (key.namespace() == null) {
                resource = new VendedResource(WORKSPACE_TYPE, workspace.getArn(), workspace.getTags());
                name = workspaceId;
            } else {
                Optional<RuleGroupsNamespace> namespace = workspaces.namespaceIn(arn.accountId(), arn.region(),
                        workspaceId, key.namespace());
                if (namespace.isEmpty()) {
                    return;
                }
                resource = new VendedResource(NAMESPACE_TYPE, namespace.get().getArn(), namespace.get().getTags());
                name = workspaceId + "/" + key.namespace();
            }
            targets.add(new Target(arn.accountId(), arn.region(), name, resource,
                    minute -> cortexDatums(group, workspaceId, minute)));
        });
        return targets;
    }

    private List<MetricDatum> cortexDatums(List<Reading> readings, String workspaceId, long minute) {
        List<MetricDatum> datums = new ArrayList<>();
        for (Reading reading : readings) {
            ApsCloudWatchMetrics.Metric metric = metrics.get(reading.metric());
            Map<String, String> values = new HashMap<>(reading.dimensions());
            values.put(WORKSPACE, workspaceId);
            datums.add(MetricDatum.of(metric.name(), metric.unit(), reading.value(), dimensions(metric, values),
                    minute));
        }
        return datums;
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

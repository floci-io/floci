package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.List;

/**
 * Publishes EMR's CloudWatch metrics of every running or waiting cluster ({@link EmrClusterMetrics}) at the end of each
 * five minutes, as EMR does: "Metrics are updated every five minutes". Each datapoint is stamped with the start of the
 * five minutes it stands for, the period a five-minute statistic puts it in, and what is counted over a period is
 * counted over those five minutes. A cluster whose primary node is not up, or does not answer, has none for them: "If a
 * cluster becomes unreachable, no metrics are reported until the cluster becomes available again."
 *
 * <p>A tick that comes late, even into the next minute, still publishes the five minutes that ended before it, once.
 * Floci's reading where ticks stop for longer, as while the machine sleeps: only the last five minutes that ended are
 * published, as what a cluster stood at in the ones before is no longer known, and the first tick after Floci starts
 * publishes only five minutes that ended in its minute, as those before may have been published before a restart.
 */
@ApplicationScoped
public class EmrMetricsPublisher {

    /** A cluster, as the user guide's "Supported resources and metrics" page for OTel enrichment names it. */
    static final String RESOURCE_TYPE = "AWS::EMR::Cluster";

    private static final long PERIOD_SECONDS = EmrClusterMetrics.PERIOD.toSeconds();

    private final MinuteMetricsPublisher<EmrService.MetricTarget> publisher;

    @Inject
    public EmrMetricsPublisher(EmrService emrService, CloudWatchMetricsService metricsService,
                               EmulatorConfig config) {
        this(emrService, metricsService, isEnabled(config),
                config.services().cloudwatchmetrics().maxStoredDatapoints());
    }

    EmrMetricsPublisher(EmrService emrService, CloudWatchMetricsService metricsService, boolean enabled,
                        int maxStoredDatapoints) {
        this.publisher = new MinuteMetricsPublisher<>(metricsService, EmrClusterMetrics.NAMESPACE, enabled,
                maxStoredDatapoints) {
            // The start of the last five minutes published; none yet before the first tick.
            private long lastPeriod = Long.MIN_VALUE;

            // Due once five minutes have ended since the last published.
            @Override
            protected boolean due(long minuteSeconds) {
                long period = periodStart(minuteSeconds);
                if (period <= lastPeriod) {
                    return false;
                }
                boolean first = lastPeriod == Long.MIN_VALUE;
                lastPeriod = period;
                return !first || period + PERIOD_SECONDS == minuteSeconds + 60;
            }

            @Override
            protected List<EmrService.MetricTarget> collectTargets(Instant now) {
                return emrService.metricTargets();
            }

            @Override
            protected List<MetricDatum> collectDatums(EmrService.MetricTarget target, long timestampSeconds) {
                long periodStart = periodStart(timestampSeconds);
                ClusterStorage.OnClusterMetrics onCluster = emrService.onClusterMetrics(target,
                        Instant.ofEpochSecond(periodStart), Instant.ofEpochSecond(periodStart + PERIOD_SECONDS));
                if (onCluster == null) {
                    return List.of();
                }
                return EmrClusterMetrics.datums(target.cluster(), target.working(), onCluster, periodStart);
            }

            @Override
            protected String accountId(EmrService.MetricTarget target) {
                return target.accountId();
            }

            @Override
            protected String region(EmrService.MetricTarget target) {
                return target.region();
            }

            @Override
            protected String targetName(EmrService.MetricTarget target) {
                return target.cluster().getId();
            }

            @Override
            protected VendedResource resource(EmrService.MetricTarget target) {
                return new VendedResource(RESOURCE_TYPE, target.cluster().getClusterArn(),
                        target.cluster().getTags());
            }
        };
    }

    // The start of the last five minutes, from a multiple of five minutes, that ended by the end of the minute starting
    // at minuteSeconds.
    private static long periodStart(long minuteSeconds) {
        return Math.floorDiv(minuteSeconds + 60, PERIOD_SECONDS) * PERIOD_SECONDS - PERIOD_SECONDS;
    }

    static boolean isEnabled(EmulatorConfig config) {
        return config.services().emr().enabled() && config.services().emr().cloudwatchMetricsEnabled()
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
}

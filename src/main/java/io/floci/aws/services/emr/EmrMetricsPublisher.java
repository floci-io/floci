package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.emr.model.EmrCluster;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Publishes EMR's CloudWatch metrics of every running or waiting cluster ({@link EmrClusterMetrics}) at the end of each
 * five minutes, as EMR does: "Metrics are updated every five minutes". Each datapoint is stamped with the start of the
 * five minutes it stands for, the period a five-minute statistic puts it in, and what is counted over a period is
 * counted over those five minutes. A cluster whose primary node is not up, or does not answer, has none for them: "If a
 * cluster becomes unreachable, no metrics are reported until the cluster becomes available again." Those of a cluster
 * whose AutoTerminationPolicy ends it once idle at a one-minute granularity are published at the end of each minute,
 * from what auto-termination counts, which its own look at the node each minute finds. The five-minute read of each
 * cluster's node runs apart from the minute's tick, which a node slow to answer would otherwise hold up past the next
 * minute, and its metrics are published once it answers.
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

    private static final Logger LOG = Logger.getLogger(EmrMetricsPublisher.class);
    private static final long PERIOD_SECONDS = EmrClusterMetrics.PERIOD.toSeconds();

    private final MinuteMetricsPublisher<EmrService.MetricTarget> publisher;
    private final Executor nodeReads;

    @Inject
    public EmrMetricsPublisher(EmrService emrService, CloudWatchMetricsService metricsService,
                               Ec2InstanceTypeCatalog instanceTypes, EmulatorConfig config) {
        this(emrService, metricsService, instanceTypes::defaultVcpus, Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, EmrClusterMetrics.NAMESPACE + "-node-reads");
            thread.setDaemon(true);
            return thread;
        }), isEnabled(config), config.services().cloudwatchmetrics().maxStoredDatapoints());
    }

    /**
     * {@code vcpus} counts an instance type's vCPUs, for the capacity metrics in vCPUs, and {@code nodeReads} runs the
     * five-minute reads of the clusters' primary nodes.
     */
    EmrMetricsPublisher(EmrService emrService, CloudWatchMetricsService metricsService,
                        Function<String, Optional<Integer>> vcpus, Executor nodeReads, boolean enabled,
                        int maxStoredDatapoints) {
        this.nodeReads = nodeReads;
        this.publisher = new MinuteMetricsPublisher<>(metricsService, EmrClusterMetrics.NAMESPACE, enabled,
                maxStoredDatapoints) {
            // The start of the last five minutes published, none yet before the first tick, and of those due at this
            // tick, null where none are.
            private long lastPeriod = Long.MIN_VALUE;
            private Long periodDue;

            // Every minute is due, for the one-minute metrics; five minutes are due once they have ended since the last
            // published.
            @Override
            protected boolean due(long minuteSeconds) {
                long period = periodStart(minuteSeconds);
                periodDue = null;
                if (period > lastPeriod) {
                    boolean first = lastPeriod == Long.MIN_VALUE;
                    lastPeriod = period;
                    if (!first || period + PERIOD_SECONDS == minuteSeconds + 60) {
                        periodDue = period;
                    }
                }
                return true;
            }

            // Every running or waiting cluster where five minutes are due, and otherwise those with one-minute ones.
            @Override
            protected List<EmrService.MetricTarget> collectTargets(Instant now) {
                return emrService.metricTargets(periodDue != null);
            }

            // The one-minute metrics, the five minutes due being read from the cluster's node apart.
            @Override
            protected List<MetricDatum> collectDatums(EmrService.MetricTarget target, long timestampSeconds) {
                if (periodDue != null) {
                    long period = periodDue;
                    nodeReads.execute(() -> publishPeriod(target, period));
                }
                return EmrClusterMetrics.autoTermination(target.cluster(), target.region(), target.inUse(),
                        target.notebookExecutions(), timestampSeconds);
            }

            // The cluster's metrics for the five minutes from period, its node's and its capacity; none where its node
            // is not up or does not answer.
            private void publishPeriod(EmrService.MetricTarget target, long period) {
                EmrCluster cluster = target.cluster();
                try {
                    ClusterStorage.OnClusterMetrics onCluster = emrService.onClusterMetrics(target,
                            Instant.ofEpochSecond(period), Instant.ofEpochSecond(period + PERIOD_SECONDS));
                    if (onCluster == null) {
                        return;
                    }
                    List<MetricDatum> datums = new ArrayList<>(EmrClusterMetrics.datums(cluster, target.working(),
                            onCluster, period));
                    datums.addAll(EmrClusterMetrics.capacity(cluster, target.region(), vcpus, period));
                    metricsService.putVendedMetricData(target.accountId(), EmrClusterMetrics.NAMESPACE, datums,
                            target.region(), resource(target));
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Publishing the metrics of cluster {0} of account {1} for the five minutes from {2} "
                            + "failed; it has none for them", cluster.getId(), target.accountId(),
                            Instant.ofEpochSecond(period));
                }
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

    // Node reads not yet started are dropped, as a tick not yet started is, before EmulatorLifecycle shuts down
    // storage.
    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        publisher.stop();
        if (nodeReads instanceof ExecutorService reads) {
            reads.shutdownNow();
            try {
                if (!reads.awaitTermination(5, TimeUnit.SECONDS)) {
                    LOG.warnv("The {0} node reads did not finish within 5 seconds", EmrClusterMetrics.NAMESPACE);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.warnv(e, "Interrupted while stopping the {0} node reads", EmrClusterMetrics.NAMESPACE);
            }
        }
    }

    void publish(Instant now) {
        publisher.publish(now);
    }
}

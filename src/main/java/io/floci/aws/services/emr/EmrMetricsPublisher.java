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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Publishes EMR's CloudWatch metrics of every running or waiting cluster ({@link EmrClusterMetrics}) at the end of each
 * five minutes, as EMR does: "Metrics are updated every five minutes". Each datapoint is stamped with the start of the
 * five minutes it stands for, the period a five-minute statistic puts it in, and what is counted over a period is
 * counted over those five minutes. A cluster whose primary node is not up, or does not answer, has none for them: "If a
 * cluster becomes unreachable, no metrics are reported until the cluster becomes available again." Those of a cluster
 * whose AutoTerminationPolicy ends it once idle at a one-minute granularity are published at the end of each minute,
 * from what auto-termination counts, which its own look at the node each minute finds. Those of a cluster whose
 * ManagedScalingPolicy enables managed scaling ({@link EmrClusterMetrics#managedScaling}), "published at one-minute
 * intervals", are read from its node for each minute, without the MapReduce jobs' counters they do not count, with
 * the resources of its YARN containers and nodes over the minute ({@link EmrClusterMetrics#yarnSeconds}), and left out
 * of its five minutes; a minute whose read would wait on the last minute's, still not done, has none, so a
 * node slow to answer is not asked again and again. The reads of each cluster's node run apart from the minute's tick,
 * which a node slow to answer would otherwise hold up past the next minute, and their metrics are published once it
 * answers; the minute reads run apart from the five-minute ones, a few at once, so neither a five-minute read nor
 * another cluster's slow node holds a minute's up.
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
    // The minute reads that run side by side, of different clusters, so a node slow to answer holds up only its own.
    private static final int MINUTE_READS_AT_ONCE = 4;

    private final MinuteMetricsPublisher<EmrService.MetricTarget> publisher;
    private final List<Executor> reads;

    @Inject
    public EmrMetricsPublisher(EmrService emrService, CloudWatchMetricsService metricsService,
                               Ec2InstanceTypeCatalog instanceTypes, EmulatorConfig config) {
        this(emrService, metricsService, instanceTypes::defaultVcpus,
                Executors.newSingleThreadExecutor(readThreads("node-reads")),
                Executors.newFixedThreadPool(MINUTE_READS_AT_ONCE, readThreads("minute-reads")), isEnabled(config),
                config.services().cloudwatchmetrics().maxStoredDatapoints());
    }

    /**
     * {@code vcpus} counts an instance type's vCPUs, for the capacity metrics in vCPUs, {@code nodeReads} runs the
     * five-minute reads of the clusters' primary nodes, and {@code minuteReads} the minute ones, apart, so five-minute
     * reads, which may each take up to a minute, do not hold them up past their minute.
     */
    EmrMetricsPublisher(EmrService emrService, CloudWatchMetricsService metricsService,
                        Function<String, Optional<Integer>> vcpus, Executor nodeReads, Executor minuteReads,
                        boolean enabled, int maxStoredDatapoints) {
        this.reads = List.of(nodeReads, minuteReads);
        this.publisher = new MinuteMetricsPublisher<>(metricsService, EmrClusterMetrics.NAMESPACE, enabled,
                maxStoredDatapoints) {
            // The start of the last five minutes published, none yet before the first tick, and of those due at this
            // tick, null where none are.
            private long lastPeriod = Long.MIN_VALUE;
            private Long periodDue;
            // The clusters, by account and id, whose minute's read is waiting or running.
            private final Set<String> minuteReading = ConcurrentHashMap.newKeySet();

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

            // Auto-termination's one-minute metrics, the five minutes due, and the minute where managed scaling
            // resizes the cluster, being read from the cluster's node apart.
            @Override
            protected List<MetricDatum> collectDatums(EmrService.MetricTarget target, long timestampSeconds) {
                if (periodDue != null) {
                    long period = periodDue;
                    nodeReads.execute(() -> publishRead(target, period, PERIOD_SECONDS, false));
                }
                String key = target.accountId() + "/" + target.cluster().getId();
                if (target.managedScaling() && minuteReading.add(key)) {
                    try {
                        minuteReads.execute(() -> {
                            try {
                                publishRead(target, timestampSeconds, 60, true);
                            } finally {
                                minuteReading.remove(key);
                            }
                        });
                    } catch (RuntimeException e) {
                        minuteReading.remove(key);
                        throw e;
                    }
                }
                return EmrClusterMetrics.autoTermination(target.cluster(), target.region(), target.inUse(),
                        target.notebookExecutions(), timestampSeconds);
            }

            // The cluster's metrics, its node's and its capacity, for the seconds from start: the minute's those its
            // managed scaling publishes each minute where everyMinute, and otherwise the five minutes' others. None
            // where its node is not up or does not answer.
            private void publishRead(EmrService.MetricTarget target, long start, long seconds, boolean everyMinute) {
                EmrCluster cluster = target.cluster();
                try {
                    // The minute's metrics count no MapReduce job's bytes, so its read asks for no job counters.
                    ClusterStorage.OnClusterMetrics onCluster = emrService.onClusterMetrics(target,
                            Instant.ofEpochSecond(start), Instant.ofEpochSecond(start + seconds), !everyMinute);
                    if (onCluster == null) {
                        return;
                    }
                    List<MetricDatum> datums = EmrClusterMetrics.datums(cluster, target.working(), onCluster, start);
                    List<MetricDatum> capacity = EmrClusterMetrics.capacity(cluster, target.region(), vcpus, start);
                    List<MetricDatum> published = new ArrayList<>(datums);
                    if (target.managedScaling()) {
                        published = EmrClusterMetrics.managedScaling(datums, capacity, everyMinute);
                        if (everyMinute) {
                            published.addAll(EmrClusterMetrics.yarnSeconds(cluster, onCluster.yarn(),
                                    () -> yarnNodes(target, start), start, seconds));
                        }
                    } else {
                        published.addAll(capacity);
                    }
                    metricsService.putVendedMetricData(target.accountId(), EmrClusterMetrics.NAMESPACE, published,
                            target.region(), resource(target));
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Publishing the metrics of cluster {0} of account {1} for the {2} from {3} failed; it "
                            + "has none for that time", cluster.getId(), target.accountId(),
                            everyMinute ? "minute" : "five minutes", Instant.ofEpochSecond(start));
                }
            }

            // What the nodes running the target's NodeManagers use, null where sampling them failed, which leaves the
            // minute's other metrics as they are.
            private EmrService.YarnNodes yarnNodes(EmrService.MetricTarget target, long start) {
                try {
                    return emrService.yarnNodes(target);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Sampling the nodes of cluster {0} of account {1} for the minute from {2} failed; it "
                            + "has no YarnNodes metrics", target.cluster().getId(), target.accountId(),
                            Instant.ofEpochSecond(start));
                    return null;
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

    // Daemon threads for the node reads, named for what they read.
    private static ThreadFactory readThreads(String name) {
        return task -> {
            Thread thread = new Thread(task, EmrClusterMetrics.NAMESPACE + "-" + name);
            thread.setDaemon(true);
            return thread;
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
        for (Executor executor : reads) {
            if (executor instanceof ExecutorService service) {
                service.shutdownNow();
            }
        }
        for (Executor executor : reads) {
            if (!(executor instanceof ExecutorService service)) {
                continue;
            }
            try {
                if (!service.awaitTermination(5, TimeUnit.SECONDS)) {
                    LOG.warnv("The {0} node reads did not finish within 5 seconds", EmrClusterMetrics.NAMESPACE);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.warnv(e, "Interrupted while stopping the {0} node reads", EmrClusterMetrics.NAMESPACE);
                return;
            }
        }
    }

    void publish(Instant now) {
        publisher.publish(now);
    }
}

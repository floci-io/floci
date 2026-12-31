package io.floci.aws.services.mwaa;

import com.github.dockerjava.api.model.StatisticNetworksConfig;
import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.DockerStatsNetworks;
import io.floci.aws.core.common.docker.DockerStatsUsage;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.mwaa.model.Environment;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;

/**
 * An environment's CloudWatch metrics, once a minute: Airflow's own in {@code AmazonMWAA}, and its containers', its
 * task queue's and its database's in {@code AWS/MWAA}, with the dimensions AWS's sample dashboards read them by.
 */
@ApplicationScoped
public class MwaaMetricsPublisher {

    static final String NAMESPACE = "AWS/MWAA";
    /** An environment, as the user guide's "Supported resources and metrics" page for OTel enrichment names it. */
    static final String RESOURCE_TYPE = "AWS::MWAA::Environment";
    /** What Floci's one Airflow container runs. It adds no workers or web servers, so the additional ones have none. */
    private static final List<String> CLUSTERS = List.of("Scheduler", "BaseWorker", "WebServer");

    private static final int READS_AT_ONCE = 8;
    /** Leaves the rest of the minute for storing what was read. */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(45);

    private static final Logger LOG = Logger.getLogger(MwaaMetricsPublisher.class);

    private final MwaaEnvironmentManager environmentManager;
    private final List<MinuteMetricsPublisher<Reading>> publishers;
    /** Reads environments side by side, so one that is slow to answer does not cost the others their minute. */
    private final ExecutorService reads = Executors.newFixedThreadPool(READS_AT_ONCE, task -> {
        Thread thread = new Thread(task, "mwaa-metrics-reads");
        thread.setDaemon(true);
        return thread;
    });

    /** An environment, and its minute's datums, being read. */
    private record Reading(MwaaService.MetricTarget target, Future<List<MetricDatum>> datums, long deadlineNanos) {

        private List<MetricDatum> await() {
            try {
                return datums.get(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while reading the metrics", e);
            } catch (TimeoutException e) {
                datums.cancel(true);
                throw new IllegalStateException("The environment's containers did not answer in time", e);
            } catch (ExecutionException e) {
                throw new IllegalStateException("The environment's containers could not be read", e.getCause());
            }
        }
    }

    @Inject
    public MwaaMetricsPublisher(MwaaService mwaaService, MwaaEnvironmentManager environmentManager,
                                CloudWatchMetricsService metricsService, EmulatorConfig config) {
        this(mwaaService, environmentManager, metricsService, isEnabled(config),
                config.services().cloudwatchmetrics().maxStoredDatapoints());
    }

    MwaaMetricsPublisher(MwaaService mwaaService, MwaaEnvironmentManager environmentManager,
                         CloudWatchMetricsService metricsService, boolean enabled, int maxStoredDatapoints) {
        this.environmentManager = environmentManager;
        this.publishers = List.of(
                publisher(mwaaService, metricsService, MwaaAirflowMetrics.NAMESPACE, enabled, maxStoredDatapoints,
                        (target, minute) -> airflowDatums(target.environment())),
                publisher(mwaaService, metricsService, NAMESPACE, enabled, maxStoredDatapoints,
                        (target, minute) -> environmentDatums(target.environment(), minute)));
    }

    private MinuteMetricsPublisher<Reading> publisher(
            MwaaService mwaaService, CloudWatchMetricsService metricsService, String namespace, boolean enabled,
            int maxStoredDatapoints, BiFunction<MwaaService.MetricTarget, Long, List<MetricDatum>> datums) {
        return new MinuteMetricsPublisher<>(metricsService, namespace, enabled, maxStoredDatapoints) {
            @Override
            protected List<Reading> collectTargets(Instant now) {
                long minute = endedMinute(now);
                long deadline = System.nanoTime() + READ_TIMEOUT.toNanos();
                return mwaaService.metricTargets().stream()
                        .map(target -> new Reading(target, reads.submit(() -> datums.apply(target, minute)), deadline))
                        .toList();
            }

            @Override
            protected List<MetricDatum> collectDatums(Reading reading, long timestampSeconds) {
                return reading.await();
            }

            @Override
            protected String accountId(Reading reading) {
                return reading.target().accountId();
            }

            @Override
            protected String region(Reading reading) {
                return reading.target().region();
            }

            @Override
            protected String targetName(Reading reading) {
                return reading.target().environment().getName();
            }

            @Override
            protected VendedResource resource(Reading reading) {
                Environment environment = reading.target().environment();
                return new VendedResource(RESOURCE_TYPE, environment.getArn(), environment.getTags());
            }
        };
    }

    /** Each in the minute Airflow sent it, which can be an earlier one after Floci was away. */
    private List<MetricDatum> airflowDatums(Environment environment) {
        Map<String, String> options = environment.getAirflowConfigurationOptions();
        List<MetricDatum> datums = new ArrayList<>();
        for (MwaaStatsdCollector.Sample sample : environmentManager.readAirflowMetrics(environment)) {
            if (MwaaAirflowMetrics.allowed(sample.name(), options)) {
                MwaaAirflowMetrics.datum(sample, environment).ifPresent(datums::add);
            }
        }
        return datums;
    }

    private List<MetricDatum> environmentDatums(Environment environment, long minute) {
        Map<String, List<Statistics>> samples = environmentManager.sampleContainers(environment);
        List<MetricDatum> datums = new ArrayList<>();
        List<Statistics> airflow = samples.getOrDefault(environment.getAirflowContainerId(), List.of());
        for (String cluster : CLUSTERS) {
            List<Dimension> dimensions = List.of(new Dimension("Cluster", cluster), environmentDimension(environment));
            add(datums, "CPUUtilization", "Percent", cpuPercent(airflow), dimensions, minute);
            add(datums, "MemoryUtilization", "Percent", memoryPercent(airflow), dimensions, minute);
            add(datums, "NetworkRxBytes", "Bytes/Second", networkRate(airflow, true), dimensions, minute);
            add(datums, "NetworkTxBytes", "Bytes/Second", networkRate(airflow, false), dimensions, minute);
        }
        List<Statistics> database = samples.getOrDefault(environment.getDbContainerId(), List.of());
        List<Dimension> writer = List.of(new Dimension("DatabaseRole", "WRITER"), environmentDimension(environment));
        add(datums, "CPUUtilization", "Percent", cpuPercent(database), writer, minute);
        add(datums, "FreeableMemory", "Bytes", freeMemory(database), writer, minute);
        add(datums, "NetworkReceiveThroughput", "Bytes/Second", networkRate(database, true), writer, minute);
        add(datums, "NetworkTransmitThroughput", "Bytes/Second", networkRate(database, false), writer, minute);
        try {
            MwaaEnvironmentManager.DatabaseActivity activity = environmentManager.readDatabaseActivity(environment);
            List<Dimension> queue = List.of(environmentDimension(environment));
            add(datums, "DatabaseConnections", "Count", (double) activity.connections(), writer, minute);
            add(datums, "RunningTasks", "Count", (double) activity.running(), queue, minute);
            add(datums, "QueuedTasks", "Count", (double) activity.queued(), queue, minute);
            add(datums, "ApproximateAgeOfOldestTask", "Seconds", activity.oldestQueuedSeconds(), queue, minute);
        } catch (RuntimeException e) {
            LOG.warnv(e, "MWAA environment {0} has no connection and task queue metrics for this minute",
                    environment.getName());
        }
        return datums;
    }

    private static Dimension environmentDimension(Environment environment) {
        return new Dimension("Environment", environment.getName());
    }

    private static void add(List<MetricDatum> datums, String metric, String unit, Double value,
                            List<Dimension> dimensions, long minute) {
        if (value != null) {
            datums.add(MetricDatum.of(metric, unit, value, dimensions, minute));
        }
    }

    private static Double cpuPercent(List<Statistics> samples) {
        return samples.size() < 2 ? null : DockerStatsUsage.cpuPercent(samples.getFirst(), samples.getLast());
    }

    private static Double memoryPercent(List<Statistics> samples) {
        return hasMemory(samples) ? 100.0 * DockerStatsUsage.memoryInUse(samples.getLast().getMemoryStats())
                / samples.getLast().getMemoryStats().getLimit() : null;
    }

    private static Double freeMemory(List<Statistics> samples) {
        return hasMemory(samples) ? (double) samples.getLast().getMemoryStats().getLimit()
                - DockerStatsUsage.memoryInUse(samples.getLast().getMemoryStats()) : null;
    }

    private static boolean hasMemory(List<Statistics> samples) {
        return !samples.isEmpty() && samples.getLast().getMemoryStats() != null
                && samples.getLast().getMemoryStats().getUsage() != null
                && samples.getLast().getMemoryStats().getLimit() != null
                && samples.getLast().getMemoryStats().getLimit() > 0;
    }

    private static Double networkRate(List<Statistics> samples, boolean received) {
        if (samples.size() < 2) {
            return null;
        }
        Long bytes = DockerStatsNetworks.delta(samples.getFirst(), samples.getLast(),
                received ? StatisticNetworksConfig::getRxBytes : StatisticNetworksConfig::getTxBytes);
        double seconds = DockerStatsNetworks.secondsBetween(samples.getFirst().getRead(), samples.getLast().getRead());
        return bytes == null || seconds <= 0 ? null : bytes / seconds;
    }

    static boolean isEnabled(EmulatorConfig config) {
        return config.services().mwaa().enabled() && !config.services().mwaa().mock()
                && config.services().mwaa().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
    }

    void onStart(@Observes StartupEvent ignored) {
        publishers.forEach(MinuteMetricsPublisher::start);
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        publishers.forEach(MinuteMetricsPublisher::stop);
        reads.shutdownNow();
    }

    void publish(Instant now) {
        publishers.forEach(publisher -> publisher.publish(now));
    }
}

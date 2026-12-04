package io.floci.aws.services.elasticache.metrics;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.metrics.ResourceMetricsConfigurationService;
import io.floci.aws.services.cloudwatch.metrics.VendedOtlpMetrics;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration.ResourceMetricSelection;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.ElastiCacheService.EngineNode;
import io.floci.aws.services.elasticache.ElastiCacheService.RunningGroup;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.container.ValkeyClusterFormation.RespError;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetricsTable.Row;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetricsTable.Table;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Emits the OpenTelemetry metrics of node-based Valkey replication groups to CloudWatch, as the ElastiCache user
 * guide's "Monitoring ElastiCache with OpenTelemetry metrics" describes: "Vended metrics are emitted automatically, at
 * 60-second granularity, as soon as the replication group is running", and "Detailed metrics are emitted only while
 * you select them", at 15-second granularity, through the group's resource metrics configuration. "If you omit
 * --metric-selections, all available metrics are selected. This includes every vended metric".
 *
 * <p>"All node-based Valkey replication groups can emit OpenTelemetry metrics, on any Valkey version", and "Serverless
 * caches, Redis OSS, and Memcached do not emit OpenTelemetry metrics." A tick runs every 15 seconds, on the quarter
 * minute, and reads each node whose metrics are due, as {@link ElastiCacheService#runningGroups} lists them: every
 * node of a cluster-mode group, and the primary of a group without cluster mode, whose replicas share its engine in
 * Floci. A node is read straight from its server, signed in as the backend's administrator once its proxy has turned
 * the default user off. A node that cannot be read misses that tick. When a metric read from the kernel's files is due,
 * those files are read in the node's container ({@link NodeHost}); a node whose host cannot be read, as in an image with no
 * {@code cat}, emits its other metrics. Every running node's network is sampled once a second between ticks, through
 * its container's Docker stats stream ({@link NodeNetworkRates}), and a rate metric's data point drains the rates
 * sampled since its previous one; a node that misses a tick leaves them to its next data point.
 *
 * <p>Off unless {@code floci.services.elasticache.otel-metrics-enabled} is true, with CloudWatch's metrics service on.
 */
@ApplicationScoped
public class ElastiCacheOTelMetricsPublisher {

    private static final Logger LOG = Logger.getLogger(ElastiCacheOTelMetricsPublisher.class);
    private static final long TICK_MILLIS = 15_000;
    private static final long TICK_OFFSET_MILLIS = 100;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final String ENGINE = "valkey";

    private final ElastiCacheService elastiCache;
    private final ElastiCacheProxyManager proxies;
    private final ResourceMetricsConfigurationService configurations;
    private final VendedOtlpMetrics otlpMetrics;
    private final boolean enabled;
    private final NodeReader reader;
    private final HostReader hostReader;
    private final NodeNetworkRates networkRates;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;
    private long lastTick = Long.MIN_VALUE;

    /** Reads a node's server: its INFO, and the class of each command it reports. */
    interface NodeReader {
        ValkeyNodeReader.Reading read(EngineNode node, List<String> credentials) throws IOException;
    }

    /** Reads what the operating system reports of a node whose server runs as {@code processId}. */
    interface HostReader {
        NodeHost read(EngineNode node, long processId) throws IOException;
    }

    @Inject
    public ElastiCacheOTelMetricsPublisher(ElastiCacheService elastiCache, ElastiCacheProxyManager proxies,
                                           ResourceMetricsConfigurationService configurations,
                                           VendedOtlpMetrics otlpMetrics, ElastiCacheContainerManager containers,
                                           EmulatorConfig config) {
        this(elastiCache, proxies, configurations, otlpMetrics,
                config.services().elasticache().enabled() && config.services().elasticache().otelMetricsEnabled()
                        && config.services().cloudwatchmetrics().enabled(),
                readerOf(new ValkeyNodeReader()),
                (node, processId) -> NodeHost.parse(containers.readFiles(node.containerId(), NodeHost.files(processId))),
                new NodeNetworkRates(containers::streamStats),
                Clock.systemUTC(),
                Executors.newSingleThreadScheduledExecutor(task -> {
                    Thread thread = new Thread(task, "elasticache-otel-metrics-publisher");
                    thread.setDaemon(true);
                    return thread;
                }));
    }

    ElastiCacheOTelMetricsPublisher(ElastiCacheService elastiCache, ElastiCacheProxyManager proxies,
                                    ResourceMetricsConfigurationService configurations, VendedOtlpMetrics otlpMetrics,
                                    boolean enabled, NodeReader reader, HostReader hostReader,
                                    NodeNetworkRates networkRates, Clock clock, ScheduledExecutorService scheduler) {
        this.elastiCache = elastiCache;
        this.proxies = proxies;
        this.configurations = configurations;
        this.otlpMetrics = otlpMetrics;
        this.enabled = enabled;
        this.reader = reader;
        this.hostReader = hostReader;
        this.networkRates = networkRates;
        this.clock = clock;
        this.scheduler = scheduler;
    }

    private static NodeReader readerOf(ValkeyNodeReader reader) {
        return (node, credentials) -> reader.read(node.host(), node.port(), credentials);
    }

    void onStart(@Observes StartupEvent ignored) {
        if (enabled) {
            long untilNextTick = TICK_MILLIS - clock.millis() % TICK_MILLIS;
            scheduler.scheduleAtFixedRate(() -> publish(clock.instant()), untilNextTick + TICK_OFFSET_MILLIS,
                    TICK_MILLIS, TimeUnit.MILLISECONDS);
        }
    }

    /** Finishes a running tick before EmulatorLifecycle shuts down storage, then closes the network streams. */
    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("The ElastiCache OpenTelemetry metrics publisher did not finish its tick within 5 seconds");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while stopping the ElastiCache OpenTelemetry metrics publisher", e);
        }
        networkRates.close();
    }

    /**
     * Emits the metrics due at the quarter minute {@code now} falls in, once: the vended ones on the minute, the
     * selected ones on every quarter. Nothing may escape, or the scheduler stops for good.
     */
    public synchronized void publish(Instant now) {
        long tick = now.toEpochMilli() - Math.floorMod(now.toEpochMilli(), TICK_MILLIS);
        if (tick <= lastTick) {
            return;
        }
        lastTick = tick;
        boolean vendedDue = Math.floorMod(tick, 60_000L) == 0;
        List<RunningGroup> groups;
        try {
            groups = elastiCache.runningGroups();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Listing the running replication groups failed; this tick''s metrics are dropped");
            return;
        }
        try {
            networkRates.track(containerIds(groups), tick * NANOS_PER_MILLI);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Sampling the running nodes' networks failed");
        }
        Table table = ElastiCacheOTelMetricsTable.table();
        for (RunningGroup running : groups) {
            ReplicationGroup group = running.group();
            if (!ENGINE.equals(group.getEngine())) {
                continue;
            }
            try {
                Set<String> selected = configurations.find(running.accountId(), group.getRegion(), group.getArn())
                        .map(configuration -> selected(table, configuration)).orElse(Set.of());
                if (vendedDue || !selected.isEmpty()) {
                    publish(table, running, selected, vendedDue, tick * NANOS_PER_MILLI);
                }
            } catch (RuntimeException e) {
                LOG.warnv(e, "Emitting the OpenTelemetry metrics of replication group {0} of account {1} failed",
                        group.getReplicationGroupId(), running.accountId());
            }
        }
    }

    private void publish(Table table, RunningGroup running, Set<String> selected, boolean vendedDue,
                         long timeUnixNano) {
        ReplicationGroup group = running.group();
        boolean hostFilesDue = ElastiCacheOTelMetrics.hostFilesDue(table, selected, vendedDue);
        Set<String> ratesDue = ElastiCacheOTelMetrics.due(table, NodeNetworkRates.METRICS, selected, vendedDue);
        List<OtlpResourceMetrics> resources = new ArrayList<>();
        for (EngineNode node : running.nodes()) {
            ValkeyNodeReader.Reading reading;
            try {
                reading = read(node);
            } catch (IOException e) {
                LOG.debugv("Could not read node {0} of replication group {1}; it misses this tick: {2}",
                        node.nodeId(), group.getReplicationGroupId(), e.getMessage());
                continue;
            }
            OtlpResourceMetrics metrics = ElastiCacheOTelMetrics.metrics(table, new ElastiCacheOTelMetrics.Node(
                            running.accountId(), group.getRegion(), group.getArn(), group.getReplicationGroupId(),
                            node.shardId(), node.nodeId(), group.getEngine(), group.getEngineVersion(),
                            group.getCacheNodeType()),
                    reading.info(), reading.commands(), hostFilesDue ? readHost(node, reading.info(), group) : null,
                    drainRates(node, ratesDue, timeUnixNano), selected, vendedDue, timeUnixNano);
            if (metrics != null) {
                resources.add(metrics);
            }
        }
        otlpMetrics.publish(running.accountId(), group.getRegion(), resources);
    }

    /** The containers of the running Valkey groups' nodes, whose networks are sampled. */
    private static Set<String> containerIds(List<RunningGroup> groups) {
        Set<String> containerIds = new HashSet<>();
        for (RunningGroup running : groups) {
            if (ENGINE.equals(running.group().getEngine())) {
                running.nodes().stream().map(EngineNode::containerId).filter(Objects::nonNull)
                        .forEach(containerIds::add);
            }
        }
        return containerIds;
    }

    /** The network rates of each of {@code ratesDue} sampled from {@code node} since its previous data point. */
    private Map<String, NodeNetworkRates.Rates> drainRates(EngineNode node, Set<String> ratesDue, long timeUnixNano) {
        Map<String, NodeNetworkRates.Rates> rates = new HashMap<>();
        for (String metric : ratesDue) {
            NodeNetworkRates.Rates drained = networkRates.drain(node.containerId(), metric, timeUnixNano);
            if (drained != null) {
                rates.put(metric, drained);
            }
        }
        return rates;
    }

    /**
     * Reads {@code node}, signed in as its administrator once its proxy has turned the default user off. The proxy
     * can do that between the credentials being read and the reading, so a refusal for want of them is retried with
     * the credentials read again.
     */
    private ValkeyNodeReader.Reading read(EngineNode node) throws IOException {
        List<String> credentials = proxies.backendAdministrator(node.proxyKey());
        try {
            return reader.read(node, credentials);
        } catch (RespError e) {
            List<String> current = proxies.backendAdministrator(node.proxyKey());
            if (!credentials.isEmpty() || current.isEmpty() || e.getMessage() == null
                    || !e.getMessage().startsWith("NOAUTH")) {
                throw e;
            }
            return reader.read(node, current);
        }
    }

    /**
     * What the operating system reports of {@code node}, whose server gives its process id in {@code info}; null when
     * it cannot be read, so the node emits its other metrics.
     */
    private NodeHost readHost(EngineNode node, ValkeyInfo info, ReplicationGroup group) {
        String processId = info.field("process_id");
        if (node.containerId() == null || processId == null) {
            return null;
        }
        try {
            return hostReader.read(node, Long.parseLong(processId));
        } catch (IOException | RuntimeException e) {
            LOG.debugv("Could not read the host of node {0} of replication group {1}; its host metrics miss this "
                    + "tick: {2}", node.nodeId(), group.getReplicationGroupId(), e.getMessage());
            return null;
        }
    }

    /**
     * The metrics a configuration selects: every metric when it names none ("If you omit --metric-selections, all
     * available metrics are selected"), and otherwise those it includes.
     */
    static Set<String> selected(Table table, ResourceMetricsConfiguration configuration) {
        List<ResourceMetricSelection> selections = configuration.metricSelections();
        Set<String> selected = new HashSet<>();
        if (selections == null) {
            table.rows().stream().map(Row::metric).forEach(selected::add);
            return selected;
        }
        for (ResourceMetricSelection selection : selections) {
            if (selection.includeMetrics() != null) {
                selected.addAll(selection.includeMetrics());
            }
        }
        return selected;
    }
}

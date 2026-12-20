package io.floci.aws.services.elasticache.metrics;

import com.github.dockerjava.api.model.StatisticNetworksConfig;
import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.core.common.docker.DockerStatsNetworks;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The per-second rates of each running node's network traffic, for {@code system.network.io.rate} and
 * {@code system.network.packet.rate}, of which the ElastiCache user guide says "The interface is sampled once a second,
 * and each datapoint is the distribution of those per-second rates". A node is sampled through its container's Docker
 * stats stream, which sends a sample about once a second: each sample and the one before it give a rate in each
 * direction, the movement of the counter summed over the container's interfaces divided by the time between them,
 * stamped with the later sample's read time. A metric's data point drains the rates read up to its own time, a rate
 * read after it left to the next one; at most {@value #MAX_RATES} of each are kept, the oldest giving way.
 */
final class NodeNetworkRates {

    private static final Logger LOG = Logger.getLogger(NodeNetworkRates.class);

    static final String BYTE_RATE = "system.network.io.rate";
    static final String PACKET_RATE = "system.network.packet.rate";
    static final Set<String> METRICS = Set.of(BYTE_RATE, PACKET_RATE);
    /** Two minutes of samples, twice the longest interval a data point covers. */
    static final int MAX_RATES = 120;

    /** Streams a container's Docker stats until the returned stream is closed; {@code onEnd} runs if Docker ends it. */
    interface StatsSource {
        Closeable stream(String containerId, Consumer<Statistics> onSample, Runnable onEnd) throws IOException;
    }

    /** The rates sampled over the interval from {@code startUnixNano}, received and transmitted, oldest first. */
    record Rates(long startUnixNano, List<Double> received, List<Double> transmitted) {

        Rates {
            received = List.copyOf(received);
            transmitted = List.copyOf(transmitted);
        }
    }

    private final StatsSource source;
    private final Map<String, Node> nodes = new HashMap<>();

    NodeNetworkRates(StatsSource source) {
        this.source = source;
    }

    /**
     * Samples the containers {@code containerIds} name, the running nodes at {@code timeUnixNano}: a stream is opened
     * for a container not sampled yet or whose stream Docker ended, and closed for one no longer named.
     */
    synchronized void track(Collection<String> containerIds, long timeUnixNano) {
        Iterator<Map.Entry<String, Node>> sampled = nodes.entrySet().iterator();
        while (sampled.hasNext()) {
            Map.Entry<String, Node> entry = sampled.next();
            if (!containerIds.contains(entry.getKey())) {
                entry.getValue().close();
                sampled.remove();
            }
        }
        for (String containerId : containerIds) {
            if (containerId == null) {
                continue;
            }
            Node node = nodes.computeIfAbsent(containerId, ignored -> new Node(containerId, timeUnixNano));
            if (node.ended()) {
                node.open(source);
            }
        }
    }

    /**
     * The rates of {@code metric} read from the container {@code containerId} up to {@code timeUnixNano}, since its
     * previous data point or since it was first sampled, which a data point at that time takes; null when it is not
     * sampled.
     */
    synchronized Rates drain(String containerId, String metric, long timeUnixNano) {
        Node node = containerId == null ? null : nodes.get(containerId);
        return node == null ? null : node.drain(metric, timeUnixNano);
    }

    /** Closes every stream. */
    synchronized void close() {
        nodes.values().forEach(Node::close);
        nodes.clear();
    }

    /** A container's stream and the rates its samples gave, each sample read on Docker's own thread. */
    private static final class Node {

        private final String containerId;
        private final Map<String, Series> series;
        private Closeable stream;
        private boolean ended = true;
        private int generation;
        private Statistics previous;

        Node(String containerId, long timeUnixNano) {
            this.containerId = containerId;
            this.series = Map.of(BYTE_RATE, new Series(timeUnixNano), PACKET_RATE, new Series(timeUnixNano));
        }

        synchronized boolean ended() {
            return ended;
        }

        /**
         * Opens a stream in place of the one before it, the first sample after it taken only as the start of the next
         * rate. A sample or end from a stream it replaced is ignored.
         */
        void open(StatsSource source) {
            Closeable replaced;
            int opening;
            synchronized (this) {
                replaced = stream;
                stream = null;
                previous = null;
                ended = false;
                opening = ++generation;
            }
            closeQuietly(replaced);
            try {
                Closeable opened = source.stream(containerId, latest -> sample(opening, latest), () -> end(opening));
                synchronized (this) {
                    if (generation == opening) {
                        stream = opened;
                        return;
                    }
                }
                closeQuietly(opened);
            } catch (IOException | RuntimeException e) {
                end(opening);
                LOG.debugv("Could not sample the network of container {0}: {1}", containerId, e.getMessage());
            }
        }

        private synchronized void end(int ending) {
            if (generation == ending) {
                ended = true;
            }
        }

        private synchronized void sample(int sampling, Statistics latest) {
            if (generation != sampling) {
                return;
            }
            Statistics earlier = previous;
            previous = latest;
            if (earlier == null) {
                return;
            }
            double seconds = DockerStatsNetworks.secondsBetween(earlier.getRead(), latest.getRead());
            if (seconds <= 0) {
                return;
            }
            long readUnixNano = unixNano(Instant.parse(latest.getRead()));
            series.get(BYTE_RATE).add(readUnixNano, rate(earlier, latest, StatisticNetworksConfig::getRxBytes, seconds),
                    rate(earlier, latest, StatisticNetworksConfig::getTxBytes, seconds));
            series.get(PACKET_RATE).add(readUnixNano,
                    rate(earlier, latest, StatisticNetworksConfig::getRxPackets, seconds),
                    rate(earlier, latest, StatisticNetworksConfig::getTxPackets, seconds));
        }

        private static long unixNano(Instant instant) {
            return instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
        }

        private static Double rate(Statistics earlier, Statistics latest,
                                   Function<StatisticNetworksConfig, Long> counter, double seconds) {
            Long delta = DockerStatsNetworks.delta(earlier, latest, counter);
            return delta == null ? null : delta / seconds;
        }

        synchronized Rates drain(String metric, long timeUnixNano) {
            Series drained = series.get(metric);
            return drained == null ? null : drained.drain(timeUnixNano);
        }

        /** Closes the stream, any sample or end it still sends then ignored. */
        void close() {
            Closeable closing;
            synchronized (this) {
                closing = stream;
                stream = null;
                ended = true;
                generation++;
            }
            closeQuietly(closing);
        }

        private void closeQuietly(Closeable closing) {
            if (closing == null) {
                return;
            }
            try {
                closing.close();
            } catch (IOException | RuntimeException e) {
                LOG.debugv("Could not close the stats stream of container {0}: {1}", containerId, e.getMessage());
            }
        }
    }

    /** A rate and the read time of the sample that ended it. */
    private record Rate(long readUnixNano, double value) {
    }

    /** One metric's rates in each direction since its previous data point, oldest first. */
    private static final class Series {

        private final ArrayDeque<Rate> received = new ArrayDeque<>();
        private final ArrayDeque<Rate> transmitted = new ArrayDeque<>();
        private long startUnixNano;

        Series(long startUnixNano) {
            this.startUnixNano = startUnixNano;
        }

        void add(long readUnixNano, Double receivedRate, Double transmittedRate) {
            keep(received, readUnixNano, receivedRate);
            keep(transmitted, readUnixNano, transmittedRate);
        }

        private static void keep(ArrayDeque<Rate> rates, long readUnixNano, Double rate) {
            if (rate == null) {
                return;
            }
            if (rates.size() == MAX_RATES) {
                rates.removeFirst();
            }
            rates.addLast(new Rate(readUnixNano, rate));
        }

        Rates drain(long timeUnixNano) {
            Rates drained = new Rates(startUnixNano, upTo(received, timeUnixNano), upTo(transmitted, timeUnixNano));
            startUnixNano = timeUnixNano;
            return drained;
        }

        /** The rates read up to {@code timeUnixNano}, taken out; those read after it stay. */
        private static List<Double> upTo(ArrayDeque<Rate> rates, long timeUnixNano) {
            List<Double> taken = new ArrayList<>();
            while (!rates.isEmpty() && rates.peekFirst().readUnixNano() <= timeUnixNano) {
                taken.add(rates.removeFirst().value());
            }
            return taken;
        }
    }
}

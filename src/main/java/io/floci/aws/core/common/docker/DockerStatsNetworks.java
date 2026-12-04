package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.StatisticNetworksConfig;
import com.github.dockerjava.api.model.Statistics;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.function.Function;

/**
 * The network traffic in Docker stats samples, for a container manager that turns two samples into a rate: a counter
 * summed over every interface of the container, its movement from one sample to the next, and the time between them.
 */
public final class DockerStatsNetworks {

    private static final Logger LOG = Logger.getLogger(DockerStatsNetworks.class);

    private DockerStatsNetworks() {
    }

    /**
     * How far {@code counter}, summed over every interface, moved from {@code earlier} to {@code latest}, never below
     * 0; null when either sample reports no interface.
     */
    public static Long delta(Statistics earlier, Statistics latest, Function<StatisticNetworksConfig, Long> counter) {
        Long earlierTotal = total(earlier, counter);
        Long latestTotal = total(latest, counter);
        if (earlierTotal == null || latestTotal == null) {
            return null;
        }
        return Math.max(0, latestTotal - earlierTotal);
    }

    /**
     * {@code counter} summed over every interface {@code statistics} reports, an interface without it counting 0;
     * null when it reports no interface.
     */
    public static Long total(Statistics statistics, Function<StatisticNetworksConfig, Long> counter) {
        Map<String, StatisticNetworksConfig> networks = statistics.getNetworks();
        if (networks == null || networks.isEmpty()) {
            return null;
        }
        long total = 0;
        for (StatisticNetworksConfig network : networks.values()) {
            Long value = counter.apply(network);
            total += value != null ? value : 0;
        }
        return total;
    }

    /** The seconds between two samples' read timestamps, or 0 when either cannot be read. */
    public static double secondsBetween(String earlier, String latest) {
        if (earlier == null || latest == null) {
            return 0;
        }
        try {
            return Duration.between(Instant.parse(earlier), Instant.parse(latest)).toNanos() / 1_000_000_000.0;
        } catch (DateTimeParseException e) {
            LOG.debugv("Docker stats carried an unreadable read timestamp: {0}", e.getMessage());
            return 0;
        }
    }
}

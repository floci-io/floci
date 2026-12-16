package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.StatisticNetworksConfig;
import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The network traffic in Docker stats samples: totals over every interface, their movement, and the time between. */
class DockerStatsNetworksTest {

    @Test
    void aCounterIsSummedOverEveryInterfaceAnInterfaceWithoutItCountingNothing() {
        Statistics sample = sample("""
                {"eth0": {"rx_bytes": 100, "rx_packets": 4}, "eth1": {"rx_bytes": 20}}""");

        assertEquals(120L, DockerStatsNetworks.total(sample, StatisticNetworksConfig::getRxBytes));
        assertEquals(4L, DockerStatsNetworks.total(sample, StatisticNetworksConfig::getRxPackets));
    }

    @Test
    void aSampleWithoutInterfacesHasNoTotalAndNoMovement() {
        Statistics none = sample("{}");
        Statistics some = sample("""
                {"eth0": {"rx_bytes": 100}}""");

        assertNull(DockerStatsNetworks.total(none, StatisticNetworksConfig::getRxBytes));
        assertNull(DockerStatsNetworks.delta(none, some, StatisticNetworksConfig::getRxBytes));
        assertNull(DockerStatsNetworks.delta(some, none, StatisticNetworksConfig::getRxBytes));
    }

    @Test
    void theMovementIsTheLaterTotalLessTheEarlierNeverBelowNothing() {
        Statistics earlier = sample("""
                {"eth0": {"tx_bytes": 300}}""");
        Statistics latest = sample("""
                {"eth0": {"tx_bytes": 500}}""");

        assertEquals(200L, DockerStatsNetworks.delta(earlier, latest, StatisticNetworksConfig::getTxBytes));
        assertEquals(0L, DockerStatsNetworks.delta(latest, earlier, StatisticNetworksConfig::getTxBytes),
                "a counter reset by a restarted interface");
    }

    @Test
    void theTimeBetweenTwoReadTimestampsIsInSecondsAndNothingWhenOneCannotBeRead() {
        assertEquals(1.5, DockerStatsNetworks.secondsBetween("2026-12-04T10:00:00.000000000Z",
                "2026-12-04T10:00:01.500000000Z"));
        assertEquals(0, DockerStatsNetworks.secondsBetween(null, "2026-12-04T10:00:01Z"));
        assertEquals(0, DockerStatsNetworks.secondsBetween("yesterday", "2026-12-04T10:00:01Z"));
    }

    private static Statistics sample(String networks) {
        return JacksonConfig.jsonMapperBuilder().build().readValue("""
                {"read": "2026-12-04T10:00:00Z", "networks": %s}""".formatted(networks), Statistics.class);
    }
}

package io.floci.aws.services.elasticache.metrics;

import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.elasticache.metrics.NodeNetworkRates.Rates;
import org.junit.jupiter.api.Test;

import java.io.Closeable;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A running node's network, sampled once a second from its container's Docker stats into per-second rates. */
class NodeNetworkRatesTest {

    private static final Instant READ = Instant.parse("2026-12-04T10:00:00Z");
    private static final long SECOND = 1_000_000_000L;
    private static final long T0 = READ.getEpochSecond() * SECOND;
    private static final long T1 = T0 + 10 * SECOND;
    private static final long T2 = T0 + 20 * SECOND;

    private final FakeSource source = new FakeSource();
    private final NodeNetworkRates rates = new NodeNetworkRates(source);

    @Test
    void eachSampleAndTheOneBeforeItGiveARateInEachDirection() {
        rates.track(Set.of("c1"), T0);
        Stream stream = source.only();
        stream.send(sample(0, 1_000, 0, 10, 0));
        stream.send(sample(1_000, 3_000, 500, 30, 5));
        stream.send(sample(3_000, 7_000, 1_500, 40, 9));

        assertEquals(new Rates(T0, List.of(2_000.0, 2_000.0), List.of(500.0, 500.0)),
                rates.drain("c1", NodeNetworkRates.BYTE_RATE, T1));
        assertEquals(new Rates(T0, List.of(20.0, 5.0), List.of(5.0, 2.0)),
                rates.drain("c1", NodeNetworkRates.PACKET_RATE, T1));
        assertEquals(new Rates(T1, List.of(), List.of()), rates.drain("c1", NodeNetworkRates.BYTE_RATE, T2),
                "the next data point starts where this one ended");
    }

    @Test
    void eachMetricDrainsOverItsOwnInterval() {
        rates.track(Set.of("c1"), T0);
        Stream stream = source.only();
        stream.send(sample(0, 0, 0, 0, 0));
        stream.send(sample(1_000, 100, 0, 1, 0));
        rates.drain("c1", NodeNetworkRates.BYTE_RATE, T1);
        stream.send(sample(11_000, 300, 0, 11, 0));

        assertEquals(new Rates(T1, List.of(20.0), List.of(0.0)), rates.drain("c1", NodeNetworkRates.BYTE_RATE, T2));
        assertEquals(new Rates(T0, List.of(1.0, 1.0), List.of(0.0, 0.0)),
                rates.drain("c1", NodeNetworkRates.PACKET_RATE, T2));
    }

    @Test
    void aRateReadAfterADataPointsTimeIsLeftToTheNextOne() {
        rates.track(Set.of("c1"), T0);
        Stream stream = source.only();
        stream.send(sample(0, 0, 0, 0, 0));
        stream.send(sample(1_000, 100, 0, 0, 0));
        stream.send(sample(15_000, 1_500, 0, 0, 0));

        assertEquals(List.of(100.0), rates.drain("c1", NodeNetworkRates.BYTE_RATE, T1).received(),
                "the rate read at 15 seconds is after the data point at 10");
        assertEquals(new Rates(T1, List.of(100.0), List.of(0.0)), rates.drain("c1", NodeNetworkRates.BYTE_RATE, T2));
    }

    @Test
    void aStreamDockerEndsIsOpenedAgainItsFirstSampleOnlyStartingTheNextRate() {
        rates.track(Set.of("c1"), T0);
        Stream first = source.only();
        first.send(sample(0, 0, 0, 0, 0));
        first.end();
        rates.track(Set.of("c1"), T1);
        Stream second = source.opened.get(1);
        first.send(sample(1_000, 999_999, 0, 0, 0));
        second.send(sample(5_000, 0, 0, 0, 0));
        second.send(sample(6_000, 50, 0, 0, 0));

        assertEquals(2, source.opened.size());
        assertEquals(List.of(50.0), rates.drain("c1", NodeNetworkRates.BYTE_RATE, T2).received(),
                "neither the ended stream's late sample nor the gap before the new stream gives a rate");
    }

    @Test
    void aStreamStillOpenIsNotOpenedAgain() {
        rates.track(Set.of("c1"), T0);
        rates.track(Set.of("c1"), T1);

        assertEquals(1, source.opened.size());
    }

    @Test
    void aContainerNoLongerRunningIsClosedAndForgotten() {
        rates.track(List.of("c1", "c2"), T0);
        rates.track(Set.of("c2"), T1);

        assertTrue(source.opened.getFirst().closed);
        assertFalse(source.opened.get(1).closed);
        assertNull(rates.drain("c1", NodeNetworkRates.BYTE_RATE, T2));
    }

    @Test
    void aContainerDockerRefusesIsTriedAgainOnTheNextTrack() {
        source.refusals = 1;
        rates.track(Set.of("c1"), T0);
        rates.track(Set.of("c1"), T1);

        assertEquals(1, source.opened.size());
        assertEquals(T0, rates.drain("c1", NodeNetworkRates.BYTE_RATE, T2).startUnixNano(),
                "its first data point covers the time since it was first tracked");
    }

    @Test
    void theOldestRatesGiveWayPastTheLimit() {
        rates.track(Set.of("c1"), T0);
        Stream stream = source.only();
        for (int second = 0; second <= NodeNetworkRates.MAX_RATES + 2; second++) {
            stream.send(sample(second * 1_000L, (long) second * second, 0, 0, 0));
        }

        List<Double> received = rates.drain("c1", NodeNetworkRates.BYTE_RATE, T0 + 200 * SECOND).received();
        assertEquals(NodeNetworkRates.MAX_RATES, received.size());
        assertEquals(5.0, received.getFirst(), "the rate from second 2 to 3; the first two gave way");
    }

    @Test
    void aSampleWithoutInterfacesGivesNoRate() {
        rates.track(Set.of("c1"), T0);
        Stream stream = source.only();
        stream.send(sample(0, 0, 0, 0, 0));
        stream.send(statistics(READ.plusSeconds(1), "{}"));

        assertEquals(List.of(), rates.drain("c1", NodeNetworkRates.BYTE_RATE, T1).received());
    }

    @Test
    void closingClosesEveryStream() {
        rates.track(Set.of("c1", "c2"), T0);
        rates.close();

        assertTrue(source.opened.stream().allMatch(stream -> stream.closed));
        assertNull(rates.drain("c1", NodeNetworkRates.BYTE_RATE, T1));
    }

    private static Statistics sample(long millis, long rxBytes, long txBytes, long rxPackets, long txPackets) {
        return statistics(READ.plusMillis(millis), """
                {"eth0": {"rx_bytes": %d, "tx_bytes": %d, "rx_packets": %d, "tx_packets": %d}}"""
                .formatted(rxBytes, txBytes, rxPackets, txPackets));
    }

    private static Statistics statistics(Instant read, String networks) {
        return JacksonConfig.jsonMapperBuilder().build().readValue("""
                {"read": "%s", "networks": %s}""".formatted(read, networks), Statistics.class);
    }

    private static final class FakeSource implements NodeNetworkRates.StatsSource {

        private final List<Stream> opened = new ArrayList<>();
        private int refusals;

        @Override
        public Closeable stream(String containerId, Consumer<Statistics> onSample, Runnable onEnd)
                throws IOException {
            if (refusals > 0) {
                refusals--;
                throw new IOException("no such container: " + containerId);
            }
            Stream stream = new Stream(onSample, onEnd);
            opened.add(stream);
            return stream;
        }

        Stream only() {
            assertEquals(1, opened.size());
            return opened.getFirst();
        }
    }

    private static final class Stream implements Closeable {

        private final Consumer<Statistics> onSample;
        private final Runnable onEnd;
        private boolean closed;

        Stream(Consumer<Statistics> onSample, Runnable onEnd) {
            this.onSample = onSample;
            this.onEnd = onEnd;
        }

        void send(Statistics statistics) {
            onSample.accept(statistics);
        }

        void end() {
            onEnd.run();
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}

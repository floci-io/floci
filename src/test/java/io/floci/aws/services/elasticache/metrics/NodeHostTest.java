package io.floci.aws.services.elasticache.metrics;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What the kernel's files say of a node's server process, its host's memory and its network. */
class NodeHostTest {

    /** The server's status, the memory and the network, laid out as the kernel writes them. */
    private static final String STATUS = "1 (valkey-server) S 0 1 1 0 -1 4194560 1203 0 7 0 120 45 0 0 20 0 6 0 "
            + "4521 160407552 2563 18446744073709551615 1 1 0 0 0 0 0 4097 17987 0 0 0 17 3 0 0 0 0 0\n";
    private static final String MEMORY = """
            MemTotal:       16303424 kB
            MemFree:         1210360 kB
            MemAvailable:    9876544 kB
            Buffers:          402100 kB
            SwapCached:        11520 kB
            SwapTotal:       4194300 kB
            SwapFree:        4190204 kB
            Hugepagesize:       2048 kB
            """;
    private static final String NETWORK = """
            Inter-|   Receive                                                |  Transmit
             face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls \
            carrier compressed
                lo:    1960      28    0    0    0     0          0         0     1960      28    0    0    0     0 \
                  0          0
              eth0:  112840     911    0    0    0     0          0         0    48802     604    0    0    0     0 \
                  0          0
              eth1:     160       2    0    0    0     0          0         0       90       1    0    0    0     0 \
                  0          0
            """;

    @Test
    void theFilesAreTheProcessesStatusTheMemoryAndTheNetwork() {
        assertEquals(List.of("/proc/42/stat", "/proc/meminfo", "/proc/net/dev"), NodeHost.files(42));
    }

    @Test
    void eachValueIsTheKernelsOwn() {
        assertEquals(new NodeHost(7, 9_876_544L * 1024, (4_194_300L - 4_190_204L) * 1024, 113_000, 913, 48_892, 605),
                NodeHost.parse(STATUS + MEMORY + NETWORK));
    }

    @Test
    void aCommandNameWithSpacesAndParensStillCountsItsFieldsFromTheLastParen() {
        String status = STATUS.replace("(valkey-server)", "(valkey (main) x)");

        assertEquals(7, NodeHost.parse(status + MEMORY + NETWORK).majorFaults());
    }

    @Test
    void aMissingFileOrValueIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> NodeHost.parse(""));
        assertThrows(IllegalArgumentException.class, () -> NodeHost.parse(STATUS + MEMORY));
        assertThrows(IllegalArgumentException.class,
                () -> NodeHost.parse(STATUS + MEMORY.replace("MemAvailable", "MemAvail") + NETWORK));
        assertThrows(IllegalArgumentException.class, () -> NodeHost.parse("1 (valkey-server) S 0 1\n" + MEMORY
                + NETWORK));
    }
}

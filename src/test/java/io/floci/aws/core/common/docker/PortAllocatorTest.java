package io.floci.aws.core.common.docker;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.StartGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(ParallelLocks.PORTS)
class PortAllocatorTest {

    @Test
    void allocatesPortInRange() {
        PortAllocator allocator = new PortAllocator();
        // Use a high ephemeral range unlikely to conflict with real services
        int port = allocator.allocate(19900, 19999);
        assertTrue(port >= 19900 && port <= 19999, "Port should be within range");
        allocator.release(port);
    }

    @Test
    void reservedPortIsSkippedByNextCaller() {
        PortAllocator allocator = new PortAllocator();
        int first = allocator.allocate(19900, 19999);
        int second = allocator.allocate(19900, 19999);
        assertNotEquals(first, second, "Two sequential allocations must return different ports");
        allocator.release(first);
        allocator.release(second);
    }

    @Test
    void releasedPortBecomesAvailableAgain() {
        PortAllocator allocator = new PortAllocator();
        int port = allocator.allocate(19900, 19999);
        allocator.release(port);
        // After release the same port can be re-allocated
        int reused = allocator.allocate(19900, 19999);
        assertEquals(port, reused, "Released port should be the first candidate again");
        allocator.release(reused);
    }

    @Test
    void concurrentAllocationsAreUnique() throws Exception {
        PortAllocator allocator = new PortAllocator();
        int threads = 20;
        int base = 19900;
        int max = base + threads - 1;
        Set<Integer> ports = ConcurrentHashMap.newKeySet();
        CyclicBarrier ready = new CyclicBarrier(threads);
        try {
            StartGate.Results<Boolean> results = StartGate.runConcurrently(threads, index -> {
                try {
                    ready.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Allocation worker interrupted before all workers were ready", e);
                } catch (BrokenBarrierException | TimeoutException e) {
                    throw new AssertionError("Allocation workers did not all reach the readiness barrier", e);
                }
                return ports.add(allocator.allocate(base, max));
            });
            assertTrue(results.errors().isEmpty(), () -> "Allocation workers failed: " + results.errors());
            assertEquals(threads, ports.size(),
                    "Concurrent allocations must all return unique ports; got duplicates: " + ports);
        } finally {
            ports.forEach(allocator::release);
        }
    }

    @Test
    void allocateIfFreeHandsOutThatPortOnlyWhileNothingHoldsIt() throws Exception {
        PortAllocator allocator = new PortAllocator();
        int port = allocator.allocate(19900, 19999);
        allocator.release(port);

        assertEquals(OptionalInt.of(port), allocator.allocateIfFree(port));
        // Reserved now, as allocate leaves a port it hands out.
        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(port));
        allocator.release(port);
        try (ServerSocket bound = new ServerSocket(port)) {
            assertEquals(OptionalInt.empty(), allocator.allocateIfFree(port));
        }
        assertEquals(OptionalInt.of(port), allocator.allocateIfFree(port));
        allocator.release(port);
    }

    /**
     * A port the caller holds is kept while nothing else holds it, and stays reserved meanwhile; one something binds
     * is released, so it is free to allocate again once that goes.
     */
    @Test
    void keepIfFreeKeepsAHeldPortReservedOnlyWhileNothingElseHoldsIt() throws Exception {
        PortAllocator allocator = new PortAllocator();
        int port = allocator.allocate(19900, 19999);

        assertEquals(OptionalInt.of(port), allocator.keepIfFree(port));
        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(port));
        try (ServerSocket bound = new ServerSocket(port)) {
            assertEquals(OptionalInt.empty(), allocator.keepIfFree(port));
        }
        assertEquals(OptionalInt.of(port), allocator.allocateIfFree(port));
        allocator.release(port);
    }

    @Test
    void throwsWhenRangeExhausted() {
        PortAllocator allocator = new PortAllocator();
        // Allocate the only port in a single-port range
        int port = allocator.allocate(19900, 19900);
        // Now the range is full — next call must throw
        assertThrows(RuntimeException.class, () -> allocator.allocate(19900, 19900));
        allocator.release(port);
    }

    @Test
    void allocateAndStartMovesPastPortsDockerReportsInUseAndReleasesThem() {
        PortAllocator allocator = new HostBlindPortAllocator();
        List<Integer> tried = new ArrayList<>();

        int started = allocator.allocateAndStart(19900, 19902, port -> {
            tried.add(port);
            if (port < 19902) {
                throw new RuntimeException("Bind for 127.0.0.1:" + port + " failed: port is already allocated");
            }
            return port;
        });

        assertEquals(19902, started);
        assertEquals(List.of(19900, 19901, 19902), tried);
        assertEquals(19900, allocator.allocate(19900, 19902), "refused ports must be released");
        assertEquals(19901, allocator.allocate(19900, 19902), "refused ports must be released");
        assertThrows(RuntimeException.class, () -> allocator.allocate(19902, 19902),
                "the port the start succeeded on must stay reserved");
    }

    @Test
    void allocateAndStartNamesTheRefusedPortsWhenTheRangeRunsOut() {
        PortAllocator allocator = new HostBlindPortAllocator();

        RuntimeException e = assertThrows(RuntimeException.class, () -> allocator.allocateAndStart(19900, 19901,
                port -> {
                    throw new RuntimeException(new IOException("listen tcp4 0.0.0.0:" + port
                            + ": bind: address already in use"));
                }));

        assertEquals("Docker reports host ports [19900, 19901] already in use and no other port in 19900-19901"
                + " is free", e.getMessage());
        assertEquals(19900, allocator.allocate(19900, 19901), "refused ports must be released");
        assertEquals(19901, allocator.allocate(19900, 19901), "refused ports must be released");
    }

    @Test
    void allocateAndStartReleasesThePortAndRethrowsAnyOtherFailure() {
        PortAllocator allocator = new HostBlindPortAllocator();
        RuntimeException failure = new RuntimeException("Cannot connect to the Docker daemon");
        List<Integer> tried = new ArrayList<>();

        RuntimeException e = assertThrows(RuntimeException.class, () -> allocator.allocateAndStart(19900, 19901,
                port -> {
                    tried.add(port);
                    throw failure;
                }));

        assertSame(failure, e);
        assertEquals(List.of(19900), tried);
        assertEquals(19900, allocator.allocate(19900, 19901), "the chosen port must be released");
    }

}

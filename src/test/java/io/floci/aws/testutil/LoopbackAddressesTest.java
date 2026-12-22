package io.floci.aws.testutil;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.InetAddress;
import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(ParallelLocks.PORTS)
class LoopbackAddressesTest {

    @Test
    void bothLoopbacksCanListenIndependentlyOnTheSamePort() throws Exception {
        InetAddress first = InetAddress.getByName("127.0.0.1");
        InetAddress second = InetAddress.getByName(LoopbackAddresses.secondary());
        try (ServerSocket primary = new ServerSocket(0, 1, first);
             ServerSocket secondary = new ServerSocket(primary.getLocalPort(), 1, second)) {
            assertNotEquals(primary.getInetAddress(), secondary.getInetAddress());
            assertTrue(primary.getInetAddress().isLoopbackAddress());
            assertTrue(secondary.getInetAddress().isLoopbackAddress());
        }
    }
}

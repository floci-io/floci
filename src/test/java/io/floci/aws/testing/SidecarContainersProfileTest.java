package io.floci.aws.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.MockMakers;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.withSettings;

@ResourceLock(ParallelLocks.PORTS)
class SidecarContainersProfileTest {

    @Test
    void interruptedDaemonCheckFailsSetupAndPreservesTheInterrupt() {
        InterruptedException interrupted = new InterruptedException("cancelled");
        try (MockedStatic<DockerAvailability> probe =
                     mockStatic(DockerAvailability.class, withSettings().mockMaker(MockMakers.INLINE))) {
            probe.when(DockerAvailability::isAvailable).thenThrow(interrupted);

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    SidecarContainersProfile::requireDocker);
            assertSame(interrupted, failure.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted(); // Return the JUnit worker to the pool with its interrupt flag clear.
        }
    }
}

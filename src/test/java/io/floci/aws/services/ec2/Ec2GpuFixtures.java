package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * Makes a mocked {@link Ec2ContainerManager} leave an instance as the real one does, for the tests
 * that run a real {@link Ec2Service} over it. What the real manager does with a container is
 * pinned by {@link Ec2ContainerManagerTest}.
 */
final class Ec2GpuFixtures {
    private Ec2GpuFixtures() {
    }

    /**
     * Makes a mocked container manager remove a leftover container as the real one does when
     * Docker lets it: the terminated instance holds no GPU device any more.
     */
    static void leftoverContainerIsRemoved(Ec2ContainerManager manager) {
        doAnswer(invocation -> {
            Instance terminated = invocation.getArgument(0);
            synchronized (terminated) {
                terminated.setGpuDevices(null);
                terminated.setGpuDevicesUnidentified(false);
            }
            return true;
        }).when(manager).releaseGpuDevicesOfLeftover(any());
    }

    /**
     * Makes a mocked container manager end a termination as the real one does once the container
     * is removed: the instance is terminated and holds no GPU device any more. Without it a
     * terminated instance of a test keeps its devices, and the launches after it are refused.
     */
    static void terminateFreesGpuDevices(Ec2ContainerManager manager) {
        doAnswer(invocation -> {
            Instance terminated = invocation.getArgument(0);
            synchronized (terminated) {
                terminated.setGpuDevices(null);
                terminated.setGpuDevicesUnidentified(false);
                terminated.markTerminated(Instant.now().toEpochMilli());
            }
            return null;
        }).when(manager).terminate(any(), any());
    }
}

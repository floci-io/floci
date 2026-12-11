package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.GpuRequestMode;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.model.Instance;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Shared setup for the GPU tests of EC2 and SageMaker, which read the same settings group under
 * their own service's prefix.
 */
public final class GpuFixtures {
    private GpuFixtures() {
    }

    /** GPU settings that are switched on. */
    public static EmulatorConfig.GpuConfig gpu(GpuRequestMode mode, List<String> devices) {
        return gpu(true, mode, devices);
    }

    /**
     * @param devices the allowlist, or null for a settings group that names none
     */
    public static EmulatorConfig.GpuConfig gpu(boolean enabled, GpuRequestMode mode, List<String> devices) {
        EmulatorConfig.GpuConfig gpu = mock(EmulatorConfig.GpuConfig.class);
        when(gpu.enabled()).thenReturn(enabled);
        when(gpu.mode()).thenReturn(mode);
        when(gpu.devices()).thenReturn(Optional.ofNullable(devices));
        return gpu;
    }

    /**
     * Makes a mocked container manager end a termination as the real one does once the container
     * is removed: the instance is terminated and holds no GPU device any more. Without it a
     * terminated instance of a test keeps its devices, and the launches after it are refused.
     */
    public static void terminateFreesGpuDevices(Ec2ContainerManager manager) {
        doAnswer(invocation -> {
            Instance terminated = invocation.getArgument(0);
            synchronized (terminated) {
                terminated.setGpuDevices(null);
                terminated.markTerminated(Instant.now().toEpochMilli());
            }
            return null;
        }).when(manager).terminate(any(), any());
    }
}

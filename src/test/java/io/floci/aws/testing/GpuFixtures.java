package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.GpuRequestMode;

import java.util.List;
import java.util.Optional;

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
}

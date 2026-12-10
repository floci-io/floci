package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig.GpuConfig;
import io.floci.aws.config.EmulatorConfig.GpuRequestMode;

import java.util.List;

/**
 * Which of this host's GPUs a container gets, chosen under a service's {@link GpuConfig}.
 *
 * <p>Every service that lends GPUs to its containers decides how many an instance type needs
 * and how a refusal reaches its caller; this class decides which devices satisfy the request,
 * or why none can, so the allowlist rules and their messages are the same for each.
 */
public final class GpuDeviceSelection {

    private final GpuRequestMode mode;
    private final List<String> devices;
    private final int count;

    private GpuDeviceSelection(GpuRequestMode mode, List<String> devices, int count) {
        this.mode = mode;
        this.devices = devices;
        this.count = count;
    }

    /**
     * Raised when the configured devices cannot satisfy the request. The message names the
     * setting to change, so callers pass it on as their own failure reason.
     */
    public static class UnavailableException extends RuntimeException {
        public UnavailableException(String message) {
            super(message);
        }
    }

    /**
     * Chooses the devices for a request of {@code requested} GPUs.
     *
     * @param gpu the service's GPU settings; only {@code mode} and {@code devices} are read
     * @param requested how many GPUs the instance type has; at least one
     * @param instanceType the requested type, named in the refusal
     * @param settingsPrefix the service's settings key, such as {@code floci.services.ec2.gpu},
     *                       named in the refusal
     * @throws UnavailableException when the allowed devices cannot satisfy the request
     */
    public static GpuDeviceSelection select(GpuConfig gpu, int requested, String instanceType,
                                            String settingsPrefix) {
        List<String> devices = gpu.devices().orElse(List.of());
        GpuRequestMode mode = gpu.mode();
        if (mode != GpuRequestMode.COUNT && !devices.isEmpty() && devices.size() < requested) {
            throw new UnavailableException(
                    "Instance type " + instanceType + " needs " + requested + " GPUs but only "
                            + devices.size() + " device(s) are allowed by "
                            + settingsPrefix + ".devices.");
        }

        return switch (mode) {
            case CDI -> {
                requireDevicesConfigured(devices, "cdi", instanceType, settingsPrefix);
                yield new GpuDeviceSelection(mode, List.copyOf(devices.subList(0, requested)), requested);
            }
            case DEVICE_IDS -> {
                requireDevicesConfigured(devices, "device-ids", instanceType, settingsPrefix);
                yield new GpuDeviceSelection(mode, List.copyOf(devices.subList(0, requested)), requested);
            }
            // The daemon picks the devices, so no allowlist applies.
            case COUNT -> new GpuDeviceSelection(mode, List.of(), requested);
        };
    }

    /** Adds the chosen devices to {@code builder} as its device request. */
    public void applyTo(ContainerBuilder.Builder builder) {
        switch (mode) {
            case CDI -> builder.withCdiDevices(devices);
            case DEVICE_IDS -> builder.withGpuDeviceIds(devices);
            case COUNT -> builder.withGpuCount(count);
        }
    }

    /**
     * Both explicit-device modes need to be told which devices exist. Defaulting to "all
     * of them" would quietly hand Floci every GPU on a machine that is usually sharing
     * them with something else.
     */
    private static void requireDevicesConfigured(List<String> devices, String mode, String instanceType,
                                                 String settingsPrefix) {
        if (devices.isEmpty()) {
            throw new UnavailableException(
                    "GPU support is enabled in " + mode + " mode but "
                            + settingsPrefix + ".devices is empty, so there is no device to "
                            + "give " + instanceType + ". List the devices Floci may use, or switch to "
                            + "count mode to let the daemon choose.");
        }
    }
}

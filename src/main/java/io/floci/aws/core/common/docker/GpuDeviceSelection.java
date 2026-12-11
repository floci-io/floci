package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig.GpuConfig;
import io.floci.aws.config.EmulatorConfig.GpuRequestMode;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
        return select(gpu, requested, Set.of(), instanceType, settingsPrefix);
    }

    /**
     * Chooses the devices for a request of {@code requested} GPUs from those no one else holds:
     * the first allowed devices not in {@code inUse}, in the order they are listed. A service that
     * keeps track of which devices its running containers hold passes them here, so two
     * containers are not given the same device. {@code count} mode names no devices, so it
     * ignores {@code inUse}.
     *
     * @param inUse the devices other containers hold
     * @throws UnavailableException when the allowed devices cannot satisfy the request, or too few
     *                              of them are free
     * @see #select(GpuConfig, int, String, String)
     */
    public static GpuDeviceSelection select(GpuConfig gpu, int requested, Collection<String> inUse,
                                            String instanceType, String settingsPrefix) {
        // A device listed twice is still one device, so it must not count towards a request twice.
        List<String> devices = new ArrayList<>(new LinkedHashSet<>(gpu.devices().orElse(List.of())));
        GpuRequestMode mode = gpu.mode();
        if (mode != GpuRequestMode.COUNT) {
            requireSingleDevices(devices, settingsPrefix);
            requireOneNaming(devices, settingsPrefix);
        }
        if (mode != GpuRequestMode.COUNT && !devices.isEmpty() && devices.size() < requested) {
            throw new UnavailableException(
                    "Instance type " + instanceType + " needs " + requested + " GPUs but only "
                            + devices.size() + " device(s) are allowed by "
                            + settingsPrefix + ".devices.");
        }

        return switch (mode) {
            case CDI -> {
                requireDevicesConfigured(devices, "cdi", instanceType, settingsPrefix);
                yield new GpuDeviceSelection(mode,
                        firstFree(devices, inUse, requested, instanceType, settingsPrefix), requested);
            }
            case DEVICE_IDS -> {
                requireDevicesConfigured(devices, "device-ids", instanceType, settingsPrefix);
                yield new GpuDeviceSelection(mode,
                        firstFree(devices, inUse, requested, instanceType, settingsPrefix), requested);
            }
            // The daemon picks the devices, so no allowlist applies.
            case COUNT -> new GpuDeviceSelection(mode, List.of(), requested);
        };
    }

    /**
     * The devices given to a container earlier in {@code cdi} or {@code device-ids} mode, to
     * request them again exactly, rather than choose afresh from the devices free now.
     */
    public static GpuDeviceSelection of(GpuRequestMode mode, List<String> devices) {
        if (mode == GpuRequestMode.COUNT) {
            throw new IllegalArgumentException("count mode names no devices");
        }
        return new GpuDeviceSelection(mode, List.copyOf(devices), devices.size());
    }

    /** How many GPUs the container is given. */
    public int count() {
        return count;
    }

    /** The devices chosen, in {@code cdi} and {@code device-ids} modes; none in {@code count} mode. */
    public List<String> devices() {
        return devices;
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
     * The first {@code requested} devices not in {@code inUse}. The caller has already checked
     * that the allowlist as a whole is large enough, so a shortfall here means other containers
     * hold the rest.
     */
    private static List<String> firstFree(List<String> devices, Collection<String> inUse, int requested,
                                          String instanceType, String settingsPrefix) {
        List<String> free = devices.stream().filter(device -> !inUse.contains(device)).toList();
        if (free.size() < requested) {
            throw new UnavailableException(
                    "Instance type " + instanceType + " needs " + requested + " GPU(s) but only " + free.size()
                            + " of the " + devices.size() + " device(s) allowed by " + settingsPrefix
                            + ".devices are free: other instances hold the rest. Terminate an instance that "
                            + "holds one, or add devices to " + settingsPrefix + ".devices.");
        }
        return List.copyOf(free.subList(0, requested));
    }

    /**
     * An allowlist entry that selects every device ({@code all}, or a CDI name ending
     * {@code =all}) is not one device: counting it as one would hand a one-GPU type every GPU on
     * the host, which is what the allowlist exists to prevent.
     */
    private static void requireSingleDevices(List<String> devices, String settingsPrefix) {
        for (String device : devices) {
            if ("all".equals(device) || device.endsWith("=all")) {
                throw new UnavailableException(
                        settingsPrefix + ".devices lists " + device + ", which selects every device "
                                + "rather than one. List each device Floci may use, or switch to count mode "
                                + "to let the daemon choose.");
            }
        }
    }

    /**
     * A card can be named by its index or by its UUID, and Floci cannot ask the host which index
     * goes with which UUID. A list that uses both could name one card twice, which would count it
     * as two devices and give it to two containers, so the list has to keep to one way of naming.
     */
    private static void requireOneNaming(List<String> devices, String settingsPrefix) {
        String first = null;
        Map<String, String> byIndex = new HashMap<>();
        for (String device : devices) {
            if (first != null && naming(first) != naming(device)) {
                throw new UnavailableException(
                        settingsPrefix + ".devices lists " + first + " " + naming(first).described + " and "
                                + device + " " + naming(device).described + ", which can be the same card "
                                + "named twice. Name every device the same way.");
            }
            first = first == null ? device : first;
            if (naming(device) == Naming.INDEX) {
                // 0 and 00 are one index, whatever the text says.
                int cut = device.lastIndexOf('=') + 1;
                String index = device.substring(0, cut) + new BigInteger(device.substring(cut));
                String same = byIndex.putIfAbsent(index, device);
                if (same != null) {
                    throw new UnavailableException(
                            settingsPrefix + ".devices lists " + same + " and " + device
                                    + ", which are the same index. List each device once.");
                }
            }
        }
    }

    private enum Naming {
        INDEX("by index"), UUID("by UUID"), SLICE_UUID("by the UUID of a slice of a card"), OTHER("by name");

        private final String described;

        Naming(String described) {
            this.described = described;
        }
    }

    /** How an allowlist entry names its device; for a CDI name, the part after {@code =}. */
    private static Naming naming(String device) {
        String name = device.substring(device.lastIndexOf('=') + 1);
        if (!name.isEmpty() && name.chars().allMatch(Character::isDigit)) {
            return Naming.INDEX;
        }
        if (name.startsWith("MIG-")) {
            // A slice of a card, which a list of whole cards could name the card of.
            return Naming.SLICE_UUID;
        }
        return name.startsWith("GPU-") ? Naming.UUID : Naming.OTHER;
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

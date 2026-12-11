package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.GpuDeviceSelection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Turns an EC2 instance type into a GPU device request on its container, or into a refusal.
 *
 * <p>The design rule is SageMaker's: never answer a GPU request with a CPU container. An
 * instance launched as {@code g5.xlarge} that runs without its GPU looks like it worked until
 * the workload quietly falls back to CPU, so every request that cannot be honoured is refused
 * by RunInstances, before any instance exists.
 *
 * <p>Only the accelerator is mapped here. CPU and memory limits stay with
 * {@code instance-resource-limits} and the full instance type catalog, as before.
 */
final class Ec2GpuResolver {

    private static final String SETTINGS_PREFIX = "floci.services.ec2.gpu";

    private final EmulatorConfig config;
    private final Ec2InstanceTypeCatalog catalog;

    Ec2GpuResolver(EmulatorConfig config, Ec2InstanceTypeCatalog catalog) {
        this.config = config;
        this.catalog = catalog;
    }

    /**
     * Whether a launch of this type gets GPUs, refusing one whose GPUs this host will not give.
     *
     * @throws AwsException {@code Unsupported} for an accelerated type Floci has no count for,
     *                      {@code InsufficientInstanceCapacity} when the allowed devices fall short
     */
    boolean requestsGpu(String instanceType) {
        return select(instanceType).isPresent();
    }

    /**
     * Refuses a type change the instance's container cannot follow. Its device request was fixed
     * when the container was created, and Docker keeps it across a stop and start, so a change
     * that would give the instance a different number of GPUs is refused rather than reported
     * and not applied. A change between sizes with the same GPU count, or between CPU types, is
     * allowed, as CPU and memory limits are not resized either.
     *
     * @throws AwsException {@code UnsupportedOperation} when the GPU count would change, or
     *                      {@code Unsupported} when the new type is an accelerated type Floci has
     *                      no count for
     */
    void validateTypeChange(String instanceId, String currentType, String newType) {
        if (!enabled()) {
            return;
        }
        // Compared on what the types carry, not on what the allowlist could supply: the change
        // is refused either way, and the reason should not depend on the configured devices.
        int wanted = gpusOf(newType);
        int current = catalog.gpuCount(currentType).orElse(0);
        if (wanted != current) {
            throw new AwsException("UnsupportedOperation",
                    "Instance " + instanceId + " is a " + currentType + " with " + current + " GPU(s), and "
                            + "Floci cannot change the GPUs of an instance's container, so it cannot become a "
                            + newType + " with " + wanted + ". Launch a new " + newType + " instance instead.",
                    400);
        }
    }

    /**
     * The devices each instance of a launch is given: one entry per instance that can launch, at
     * most {@code maximum}, each with devices that neither a live instance ({@code inUse}) nor
     * another instance of this launch holds, taken in allowlist order. An entry is empty when
     * Floci does not choose the devices: the feature is off, the type has no GPU, or the mode is
     * {@code count}, where the daemon picks them and Floci cannot know which.
     *
     * <p>Fewer than {@code maximum} entries are returned when the free devices run out, as AWS
     * launches fewer than MaxCount when capacity runs short, but never fewer than
     * {@code minimum}. The caller must hold a lock across this call and the store of the instances,
     * or two launches could be given the same free device.
     *
     * <p>An instance whose devices cannot be matched to the allowlist is not guessed at: every GPU
     * it holds is taken to be one of the free devices, and a launch that would need one of those
     * is refused. That is an instance whose container was given GPUs by count, so the daemon chose
     * them, and one recorded with a device the allowlist no longer names.
     *
     * @param inUse what the other instances hold, read only when this launch takes devices
     * @throws AwsException {@code InsufficientInstanceCapacity} when fewer than {@code minimum}
     *                      instances can be given their devices
     */
    List<List<String>> reserve(String instanceType, int minimum, int maximum,
                               Supplier<Ec2GpuDeviceHolds.Held> inUse) {
        if (!choosesDevices(instanceType)) {
            return Collections.nCopies(maximum, List.of());
        }
        int requested = gpusOf(instanceType);
        EmulatorConfig.GpuConfig gpu = config.services().ec2().gpu();
        Set<String> allowed = new LinkedHashSet<>(gpu.devices().orElse(List.of()));
        Ec2GpuDeviceHolds.Held others = inUse.get();
        Set<String> held = new HashSet<>();
        Map<String, Integer> unidentified = new LinkedHashMap<>(others.unidentified());
        others.devices().forEach((instanceId, devices) -> {
            held.addAll(devices);
            int outside = (int) devices.stream().filter(device -> !allowed.contains(device)).count();
            if (outside > 0) {
                unidentified.merge(instanceId, outside, Integer::sum);
            }
        });
        int unidentifiedGpus = unidentified.values().stream().mapToInt(Integer::intValue).sum();
        List<List<String>> given = new ArrayList<>();
        while (given.size() < maximum) {
            try {
                long free = allowed.stream().filter(device -> !held.contains(device)).count();
                if (unidentifiedGpus > 0 && free >= requested && free - unidentifiedGpus < requested) {
                    throw new GpuDeviceSelection.UnavailableException(
                            unidentifiedRefusal(instanceType, requested, free, unidentified));
                }
                List<String> devices = GpuDeviceSelection.select(gpu, requested, held, instanceType, SETTINGS_PREFIX)
                        .devices();
                held.addAll(devices);
                given.add(devices);
            } catch (GpuDeviceSelection.UnavailableException e) {
                if (given.size() >= minimum) {
                    break;
                }
                String message = given.isEmpty() ? e.getMessage()
                        : "Only " + given.size() + " of the " + minimum + " " + instanceType + " instances MinCount "
                                + "asks for can be given GPUs. " + e.getMessage();
                throw new AwsException("InsufficientInstanceCapacity", message, 400);
            }
        }
        return given;
    }

    /**
     * Whether Floci chooses the devices of this type's instances, and so shares them out: the
     * feature is on, the type has GPUs and the mode names devices. In {@code count} mode the daemon
     * chooses, and Floci cannot know which.
     *
     * @throws AwsException {@code Unsupported} for an accelerated type the table does not list
     */
    boolean choosesDevices(String instanceType) {
        return enabled() && gpusOf(instanceType) > 0
                && config.services().ec2().gpu().mode() != EmulatorConfig.GpuRequestMode.COUNT;
    }

    private static String unidentifiedRefusal(String instanceType, int requested, long free,
                                              Map<String, Integer> unidentified) {
        int gpus = unidentified.values().stream().mapToInt(Integer::intValue).sum();
        String instances = String.join(", ", unidentified.keySet());
        return "Instance type " + instanceType + " needs " + requested + " GPU(s), but Floci cannot tell which of "
                + "the devices allowed by " + SETTINGS_PREFIX + ".devices " + instances + " holds: " + gpus
                + " GPU(s) given by count, where the daemon chose them, or under a name the list no longer has. "
                + "Any of the " + free + " device(s) that look free may be among them, so none is given out. "
                + "Terminate " + instances + " to free them.";
    }

    /**
     * Adds the instance type's GPUs to {@code builder}, when it has any and the feature is on: in
     * {@code cdi} and {@code device-ids} modes exactly the {@code devices} the instance was given
     * at launch by {@link #reserve}, so the container cannot get devices another instance holds.
     * Docker keeps the request with the container, so the instance keeps them across a stop and
     * start.
     *
     * @throws IllegalStateException when the instance was not given the devices its type needs
     */
    void applyTo(ContainerBuilder.Builder builder, String instanceType, List<String> devices) {
        Optional<GpuDeviceSelection> selection = select(instanceType);
        if (selection.isEmpty()) {
            return;
        }
        EmulatorConfig.GpuRequestMode mode = config.services().ec2().gpu().mode();
        if (mode == EmulatorConfig.GpuRequestMode.COUNT) {
            selection.get().applyTo(builder);
            return;
        }
        List<String> given = devices == null ? List.of() : devices;
        if (given.size() != selection.get().count()) {
            throw new IllegalStateException("Instance type " + instanceType + " needs " + selection.get().count()
                    + " GPU(s), but its instance was given " + given.size() + " device(s) at launch");
        }
        GpuDeviceSelection.of(mode, given).applyTo(builder);
    }

    private Optional<GpuDeviceSelection> select(String instanceType) {
        if (!enabled()) {
            // Feature off, or no containers at all in mock mode: every type launches as before.
            return Optional.empty();
        }
        int requested = gpusOf(instanceType);
        if (requested == 0) {
            return Optional.empty();
        }
        EmulatorConfig.GpuConfig gpu = config.services().ec2().gpu();
        try {
            return Optional.of(GpuDeviceSelection.select(gpu, requested, instanceType, SETTINGS_PREFIX));
        } catch (GpuDeviceSelection.UnavailableException e) {
            throw new AwsException("InsufficientInstanceCapacity", e.getMessage(), 400);
        }
    }

    /**
     * How many GPUs the type carries: zero for a CPU type.
     *
     * @throws AwsException {@code Unsupported} for an accelerated type the table does not list
     */
    private int gpusOf(String instanceType) {
        Optional<Integer> listed = catalog.gpuCount(instanceType);
        if (listed.isPresent()) {
            return listed.get();
        }
        if (Ec2InstanceTypeCatalog.isAcceleratorFamily(instanceType)) {
            throw new AwsException("Unsupported",
                    "Instance type " + instanceType + " is an accelerated instance type but is not in "
                            + "Floci's EC2 GPU table (ec2/instance-type-gpus.yaml), so Floci has no GPU count "
                            + "to give it and will not run it without its accelerator. Choose a listed type.",
                    400);
        }
        return 0;
    }

    private boolean enabled() {
        EmulatorConfig.GpuConfig gpu = config.services().ec2().gpu();
        return gpu != null && gpu.enabled() && !config.services().ec2().mock();
    }
}

package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.GpuDeviceSelection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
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
     * @param inUse the devices live instances hold, read only when this launch takes devices
     * @throws AwsException {@code InsufficientInstanceCapacity} when fewer than {@code minimum}
     *                      instances can be given their devices
     */
    List<List<String>> reserve(String instanceType, int minimum, int maximum,
                               Supplier<? extends Collection<String>> inUse) {
        int requested = enabled() ? gpusOf(instanceType) : 0;
        EmulatorConfig.GpuConfig gpu = config.services().ec2().gpu();
        if (requested == 0 || gpu.mode() == EmulatorConfig.GpuRequestMode.COUNT) {
            return Collections.nCopies(maximum, List.of());
        }
        Set<String> held = new HashSet<>(inUse.get());
        List<List<String>> given = new ArrayList<>();
        while (given.size() < maximum) {
            try {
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
     * The devices a live instance holds when none were recorded on it: those of a GPU instance
     * launched before Floci recorded them, which was given the first devices of the allowlist.
     * Empty for a type with no GPU. Only meaningful in {@code cdi} and {@code device-ids} modes.
     */
    List<String> devicesHeldWithoutRecord(String instanceType) {
        int count = enabled() ? catalog.gpuCount(instanceType).orElse(0) : 0;
        if (count == 0) {
            return List.of();
        }
        EmulatorConfig.GpuConfig gpu = config.services().ec2().gpu();
        try {
            return GpuDeviceSelection.select(gpu, count, instanceType, SETTINGS_PREFIX).devices();
        } catch (GpuDeviceSelection.UnavailableException e) {
            // The allowlist has changed since and no longer covers the type.
            return List.of();
        }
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

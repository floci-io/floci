package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.GpuDeviceSelection;

import java.util.Optional;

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

    /** Adds the instance type's GPUs to {@code builder}, when it has any and the feature is on. */
    void applyTo(ContainerBuilder.Builder builder, String instanceType) {
        select(instanceType).ifPresent(selection -> selection.applyTo(builder));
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

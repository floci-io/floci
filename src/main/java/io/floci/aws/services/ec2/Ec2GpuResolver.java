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
     * Refuses a launch whose instance type needs GPUs this host will not give.
     *
     * @throws AwsException {@code Unsupported} for a GPU family size Floci has no count for,
     *                      {@code InsufficientInstanceCapacity} when the allowed devices fall short
     */
    void validate(String instanceType) {
        select(instanceType);
    }

    /** Adds the instance type's GPUs to {@code builder}, when it has any and the feature is on. */
    void applyTo(ContainerBuilder.Builder builder, String instanceType) {
        select(instanceType).ifPresent(selection -> selection.applyTo(builder));
    }

    private Optional<GpuDeviceSelection> select(String instanceType) {
        EmulatorConfig.GpuConfig gpu = config.services().ec2().gpu();
        if (gpu == null || !gpu.enabled()) {
            // Feature off: every instance type launches exactly as before.
            return Optional.empty();
        }
        Optional<Integer> listed = catalog.gpuCount(instanceType);
        if (listed.isEmpty()) {
            if (Ec2InstanceTypeCatalog.isGpuFamily(instanceType)) {
                throw new AwsException("Unsupported",
                        "Instance type " + instanceType + " is a GPU instance type but is not in Floci's "
                                + "EC2 GPU table (ec2/instance-type-gpus.yaml), so the number of GPUs it "
                                + "should receive is unknown. Add it to the table or choose a listed type.",
                        400);
            }
            return Optional.empty();
        }
        try {
            return Optional.of(GpuDeviceSelection.select(gpu, listed.get(), instanceType, SETTINGS_PREFIX));
        } catch (GpuDeviceSelection.UnavailableException e) {
            throw new AwsException("InsufficientInstanceCapacity", e.getMessage(), 400);
        }
    }
}

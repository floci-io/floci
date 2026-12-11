package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.model.DeviceRequest;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.GpuRequestMode;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SageMakerGpuResolverTest {

    private static final String UUID_A = "nvidia.com/gpu=GPU-aaaaaaaa";
    private static final String UUID_B = "nvidia.com/gpu=GPU-bbbbbbbb";
    private static final String UUID_C = "nvidia.com/gpu=GPU-cccccccc";
    private static final String UUID_D = "nvidia.com/gpu=GPU-dddddddd";

    @Test
    void disabledByDefaultLeavesEvenGpuInstanceTypesAlone() {
        Fixture fixture = new Fixture(false, GpuRequestMode.CDI, List.of(UUID_A));

        ContainerSpec spec = fixture.resolve("ml.g5.xlarge", 1);

        // The guard on every existing deployment: opting out means nothing changes,
        // including for instance types that would otherwise ask for hardware.
        assertEquals(List.of(), spec.deviceRequests());
    }

    @Test
    void cpuInstanceTypeGetsNoDevice() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A));

        assertEquals(List.of(), fixture.resolve("ml.m5.large", 1).deviceRequests());
    }

    @Test
    void unknownNonAcceleratorTypeIsTreatedAsCpu() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A));

        // Not in the catalog and not a GPU family: a CPU job Floci simply does not
        // have metadata for, which is no reason to fail it.
        assertEquals(List.of(), fixture.resolve("ml.c7i.12xlarge", 1).deviceRequests());
    }

    @Test
    void gpuInstanceTypeRequestsItsCataloguedDeviceCount() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B));

        ContainerSpec spec = fixture.resolve("ml.g5.xlarge", 1);

        DeviceRequest request = spec.deviceRequests().get(0);
        assertEquals("cdi", request.getDriver());
        assertEquals(List.of(UUID_A), request.getDeviceIds());
    }

    @Test
    void multiGpuTypeTakesAsManyDevicesAsTheCatalogSays() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI,
                List.of(UUID_A, UUID_B, UUID_C, UUID_D));

        // ml.g5.12xlarge is four devices on AWS, so a host offering four gets all four
        // in one container. Counts come from the catalog rather than from matching
        // ml.g*, because they vary within a family.
        ContainerSpec spec = fixture.resolve("ml.g5.12xlarge", 1);

        assertEquals(List.of(UUID_A, UUID_B, UUID_C, UUID_D),
                spec.deviceRequests().get(0).getDeviceIds());
    }

    @Test
    void devicesAreTakenInOrderSoASmallerTypeDoesNotClaimEverything() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI,
                List.of(UUID_A, UUID_B, UUID_C, UUID_D));

        // A one-GPU type on a four-GPU host takes one device, not the whole allowlist.
        assertEquals(List.of(UUID_A), fixture.resolve("ml.g5.xlarge", 1)
                .deviceRequests().get(0).getDeviceIds());
    }

    @Test
    void multiGpuTypeIsRefusedWhenTheHostAllowsFewerDevices() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B));

        SageMakerGpuResolver.UnsupportedResourceException thrown = assertThrows(
                SageMakerGpuResolver.UnsupportedResourceException.class,
                () -> fixture.resolve("ml.g5.12xlarge", 1));
        assertTrue(thrown.getMessage().contains("needs 4 GPUs"), thrown.getMessage());
    }

    @Test
    void deviceIdsModeUsesTheDaemonIdForm() {
        Fixture fixture = new Fixture(true, GpuRequestMode.DEVICE_IDS, List.of("0", "1"));

        DeviceRequest request = fixture.resolve("ml.g5.xlarge", 1).deviceRequests().get(0);

        assertEquals(List.of("0"), request.getDeviceIds());
        assertEquals(List.of(List.of("gpu")), request.getCapabilities());
    }

    @Test
    void countModeLetsTheDaemonChooseAndIgnoresTheAllowlist() {
        Fixture fixture = new Fixture(true, GpuRequestMode.COUNT, List.of());

        DeviceRequest request = fixture.resolve("ml.g5.xlarge", 1).deviceRequests().get(0);

        assertEquals(1, request.getCount());
    }

    @Test
    void acceleratorTypeMissingFromTheCatalogIsRefused() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A));

        // The case this whole class exists to prevent: the caller asked for a GPU, so
        // running on CPU and reporting Completed would hand back an artifact that looks
        // legitimate.
        SageMakerGpuResolver.UnsupportedResourceException thrown = assertThrows(
                SageMakerGpuResolver.UnsupportedResourceException.class,
                () -> fixture.resolve("ml.p5.48xlarge", 1));
        assertTrue(thrown.getMessage().contains("not in Floci's"), thrown.getMessage());
    }

    @Test
    void multipleInstancesAreRefusedRatherThanPretended() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B));

        SageMakerGpuResolver.UnsupportedResourceException thrown = assertThrows(
                SageMakerGpuResolver.UnsupportedResourceException.class,
                () -> fixture.resolve("ml.g5.xlarge", 2));
        assertTrue(thrown.getMessage().contains("InstanceCount 2"), thrown.getMessage());
    }

    @Test
    void explicitModeWithNoDevicesConfiguredIsRefused() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of());

        SageMakerGpuResolver.UnsupportedResourceException thrown = assertThrows(
                SageMakerGpuResolver.UnsupportedResourceException.class,
                () -> fixture.resolve("ml.g5.xlarge", 1));
        assertTrue(thrown.getMessage().contains("devices is empty"), thrown.getMessage());
    }

    @Test
    void geospatialNotebookTypeIsNotAGpuFamily() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A));

        // Starts with ml.g but is the geospatial notebook type, not a g family, so it is an
        // unlisted CPU type rather than a GPU type to refuse.
        assertFalse(SageMakerInstanceTypeCatalog.isAcceleratorFamily("ml.geospatial.interactive"));
        assertEquals(List.of(), fixture.resolve("ml.geospatial.interactive", 1).deviceRequests());
    }

    @Test
    void acceleratorFamilyNeedsTheMlPrefixAndExactSpelling() {
        assertTrue(SageMakerInstanceTypeCatalog.isAcceleratorFamily(" ml.g5.xlarge "));
        assertFalse(SageMakerInstanceTypeCatalog.isAcceleratorFamily("g5.xlarge"));
        assertFalse(SageMakerInstanceTypeCatalog.isAcceleratorFamily("ML.G5.XLARGE"));
        assertFalse(SageMakerInstanceTypeCatalog.isAcceleratorFamily("ml."));
        assertFalse(SageMakerInstanceTypeCatalog.isAcceleratorFamily(" "));
        assertFalse(SageMakerInstanceTypeCatalog.isAcceleratorFamily(null));
    }

    @ParameterizedTest
    @CsvSource({
            "g4dn.xlarge, true", "g5.xlarge, true", "g6e.2xlarge, true", "gr6.4xlarge, true",
            "p3dn.24xlarge, true", "p5en.48xlarge, true", "p6-b200.48xlarge, true",
            "inf2.xlarge, true", "trn1n.32xlarge, true",
            "m5.large, false", "t3.medium, false", "c7i.12xlarge, false", "i3.large, false"})
    void sageMakerAndEc2AgreeOnTheAcceleratorFamilies(String ec2Type, boolean accelerated) {
        assertEquals(accelerated, Ec2InstanceTypeCatalog.isAcceleratorFamily(ec2Type), ec2Type);
        assertEquals(accelerated, SageMakerInstanceTypeCatalog.isAcceleratorFamily("ml." + ec2Type), "ml." + ec2Type);
    }

    /** Wires a real ContainerBuilder so the assertions see the request actually built. */
    private static final class Fixture {
        private final SageMakerGpuResolver resolver;
        private final ContainerBuilder containerBuilder;

        private Fixture(boolean enabled, GpuRequestMode mode, List<String> devices) {
            EmulatorConfig config = mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.SageMakerServiceConfig sagemaker =
                    mock(EmulatorConfig.SageMakerServiceConfig.class);
            EmulatorConfig.GpuConfig gpu = mock(EmulatorConfig.GpuConfig.class);
            EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);

            when(config.services()).thenReturn(services);
            when(services.sagemaker()).thenReturn(sagemaker);
            when(sagemaker.gpu()).thenReturn(gpu);
            when(gpu.enabled()).thenReturn(enabled);
            when(gpu.mode()).thenReturn(mode);
            when(gpu.devices()).thenReturn(Optional.of(devices));
            when(config.docker()).thenReturn(docker);
            when(docker.imageRegistryBase()).thenReturn(Optional.empty());

            this.containerBuilder = new ContainerBuilder(config, mock(DockerHostResolver.class),
                    mock(EmbeddedDnsServer.class), mock(CurrentContainerNetworkResolver.class));
            this.resolver = new SageMakerGpuResolver(config, new SageMakerInstanceTypeCatalog());
        }

        private ContainerSpec resolve(String instanceType, int instanceCount) {
            ContainerBuilder.Builder builder = containerBuilder.newContainer("alpine");
            resolver.applyTo(builder, instanceType, instanceCount);
            return builder.build();
        }
    }
}

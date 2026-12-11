package io.floci.aws.services.ec2;

import com.github.dockerjava.api.model.DeviceRequest;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.GpuRequestMode;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.testing.GpuFixtures;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Ec2GpuResolverTest {

    private static final String UUID_A = "nvidia.com/gpu=GPU-aaaaaaaa";
    private static final String UUID_B = "nvidia.com/gpu=GPU-bbbbbbbb";
    private static final String UUID_C = "nvidia.com/gpu=GPU-cccccccc";
    private static final String UUID_D = "nvidia.com/gpu=GPU-dddddddd";

    @Test
    void disabledByDefaultLeavesEvenGpuInstanceTypesAlone() {
        Fixture fixture = new Fixture(false, GpuRequestMode.CDI, List.of());

        // The guard on every existing deployment: with the feature off, a GPU type launches as it
        // always has, and even a GPU type Floci has no count for is not refused.
        assertEquals(List.of(), fixture.resolve("g5.xlarge").deviceRequests());
        assertFalse(fixture.resolver.requestsGpu("g7e.2xlarge"));
    }

    @Test
    void unsetSettingsAreTreatedAsDisabled() {
        Fixture fixture = new Fixture(null);

        assertEquals(List.of(), fixture.resolve("g5.xlarge").deviceRequests());
    }

    @Test
    void cpuInstanceTypeGetsNoDevice() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A));

        assertEquals(List.of(), fixture.resolve("t3.micro").deviceRequests());
    }

    @Test
    void inferentiaAndTrainiumTypesAreRefusedAsSageMakerRefusesThem() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A));

        // Floci has no device to attach for them, and running them on CPU would break the rule.
        for (String instanceType : List.of("inf2.xlarge", "trn1.2xlarge")) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> fixture.resolver.requestsGpu(instanceType));
            assertEquals("Unsupported", refused.getErrorCode());
        }
    }

    @Test
    void inferentiaAndTrainiumTypesLaunchAsBeforeWhileTheFeatureIsOff() {
        Fixture fixture = new Fixture(false, GpuRequestMode.CDI, List.of(UUID_A));

        assertEquals(List.of(), fixture.resolve("inf2.xlarge").deviceRequests());
        assertEquals(List.of(), fixture.resolve("trn1.2xlarge").deviceRequests());
    }

    @Test
    void gpuInstanceTypeRequestsItsListedDeviceCount() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B));

        DeviceRequest request = fixture.resolve("g5.xlarge").deviceRequests().get(0);

        assertEquals("cdi", request.getDriver());
        assertEquals(List.of(UUID_A), request.getDeviceIds());
    }

    @Test
    void multiGpuTypeTakesAsManyDevicesAsTheTableSays() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B, UUID_C, UUID_D));

        // g4dn.12xlarge has four GPUs on AWS while the larger g4dn.16xlarge has one, which is why
        // counts come from a table rather than from the size.
        assertEquals(List.of(UUID_A, UUID_B, UUID_C, UUID_D),
                fixture.resolve("g4dn.12xlarge").deviceRequests().get(0).getDeviceIds());
        assertEquals(List.of(UUID_A),
                fixture.resolve("g4dn.16xlarge").deviceRequests().get(0).getDeviceIds());
    }

    @Test
    void multiGpuTypeIsRefusedWhenTheHostAllowsFewerDevices() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B));

        AwsException thrown = assertThrows(AwsException.class, () -> fixture.resolver.requestsGpu("p3.8xlarge"));

        assertEquals("InsufficientInstanceCapacity", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("needs 4 GPUs"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("floci.services.ec2.gpu.devices"), thrown.getMessage());
    }

    @Test
    void deviceIdsModeUsesTheDaemonIdForm() {
        Fixture fixture = new Fixture(true, GpuRequestMode.DEVICE_IDS, List.of("0", "1"));

        DeviceRequest request = fixture.resolve("g6.xlarge").deviceRequests().get(0);

        assertEquals(List.of("0"), request.getDeviceIds());
        assertEquals(List.of(List.of("gpu")), request.getCapabilities());
    }

    @Test
    void countModeLetsTheDaemonChooseAndIgnoresTheAllowlist() {
        Fixture fixture = new Fixture(true, GpuRequestMode.COUNT, List.of());

        assertEquals(8, fixture.resolve("p4d.24xlarge").deviceRequests().get(0).getCount());
    }

    @Test
    void gpuFamilyTypeMissingFromTheTableIsRefused() {
        Fixture fixture = new Fixture(true, GpuRequestMode.COUNT, List.of());

        // The caller asked for a GPU, and running the instance without one would look like a
        // working launch until the workload quietly ran on CPU.
        AwsException thrown = assertThrows(AwsException.class, () -> fixture.resolver.requestsGpu("g6f.large"));

        assertEquals("Unsupported", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("g6f.large"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("ec2/instance-type-gpus.yaml"), thrown.getMessage());
    }

    @Test
    void explicitModeWithNoDevicesConfiguredIsRefused() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of());

        AwsException thrown = assertThrows(AwsException.class, () -> fixture.resolver.requestsGpu("g5.xlarge"));

        assertEquals("InsufficientInstanceCapacity", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("floci.services.ec2.gpu.devices is empty"), thrown.getMessage());
    }

    @Test
    void mockModeHasNoContainerSoTheSettingsAreNotConsulted() {
        Fixture fixture = new Fixture(GpuFixtures.gpu(true, GpuRequestMode.CDI, List.of()), true);

        assertFalse(fixture.resolver.requestsGpu("g5.xlarge"));
        assertFalse(fixture.resolver.requestsGpu("g7e.2xlarge"));
        assertDoesNotThrow(() -> fixture.resolver.validateTypeChange("i-1", "t3.micro", "g5.xlarge"));
    }

    @Test
    void armGpuTypesAreRefusedBecauseTheirArchitectureCannotBeChecked() {
        Fixture fixture = new Fixture(true, GpuRequestMode.COUNT, List.of());

        AwsException thrown = assertThrows(AwsException.class, () -> fixture.resolver.requestsGpu("g5g.xlarge"));

        assertEquals("Unsupported", thrown.getErrorCode());
    }

    @Test
    void typeChangeKeepingTheGpuCountIsAllowed() {
        Fixture fixture = new Fixture(true, GpuRequestMode.COUNT, List.of());

        assertDoesNotThrow(() -> fixture.resolver.validateTypeChange("i-1", "g5.xlarge", "g5.2xlarge"));
        assertDoesNotThrow(() -> fixture.resolver.validateTypeChange("i-1", "t3.micro", "m5.large"));
    }

    @Test
    void typeChangeThatWouldChangeTheGpuCountIsRefused() {
        Fixture fixture = new Fixture(true, GpuRequestMode.COUNT, List.of());

        // The container's device request was fixed at launch, so each of these would be reported
        // and not applied.
        for (String[] change : List.of(new String[]{"t3.micro", "g5.xlarge"}, new String[]{"g5.xlarge", "t3.micro"},
                new String[]{"g5.xlarge", "g5.12xlarge"})) {
            AwsException thrown = assertThrows(AwsException.class,
                    () -> fixture.resolver.validateTypeChange("i-1", change[0], change[1]));
            assertEquals("UnsupportedOperation", thrown.getErrorCode());
            assertTrue(thrown.getMessage().contains("Launch a new " + change[1]), thrown.getMessage());
        }
    }

    @Test
    void typeChangeToAnUnlistedGpuTypeIsRefusedAsALaunchWouldBe() {
        Fixture fixture = new Fixture(true, GpuRequestMode.COUNT, List.of());

        AwsException thrown = assertThrows(AwsException.class,
                () -> fixture.resolver.validateTypeChange("i-1", "g5.xlarge", "g6f.large"));

        assertEquals("Unsupported", thrown.getErrorCode());
    }

    @Test
    void typeChangesAreUnrestrictedWhileTheFeatureIsOff() {
        Fixture fixture = new Fixture(false, GpuRequestMode.CDI, List.of());

        assertDoesNotThrow(() -> fixture.resolver.validateTypeChange("i-1", "t3.micro", "g5.12xlarge"));
    }

    @Test
    void acceleratedFamiliesAreMatchedOnTheLettersBeforeTheGeneration() {
        assertTrue(Ec2InstanceTypeCatalog.isAcceleratorFamily("g4dn.xlarge"));
        assertTrue(Ec2InstanceTypeCatalog.isAcceleratorFamily("g5g.metal"));
        assertTrue(Ec2InstanceTypeCatalog.isAcceleratorFamily("gr6.4xlarge"));
        assertTrue(Ec2InstanceTypeCatalog.isAcceleratorFamily("p6-b200.48xlarge"));
        assertFalse(Ec2InstanceTypeCatalog.isAcceleratorFamily("t3.micro"));
        assertTrue(Ec2InstanceTypeCatalog.isAcceleratorFamily("inf2.xlarge"));
        assertTrue(Ec2InstanceTypeCatalog.isAcceleratorFamily("trn1.2xlarge"));
        assertFalse(Ec2InstanceTypeCatalog.isAcceleratorFamily("i3.large"));
        assertFalse(Ec2InstanceTypeCatalog.isAcceleratorFamily("gp3"));
        assertFalse(Ec2InstanceTypeCatalog.isAcceleratorFamily(null));
    }

    @Test
    void eachInstanceOfALaunchGetsItsOwnDevices() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B, UUID_C));

        assertEquals(List.of(List.of(UUID_A), List.of(UUID_B), List.of(UUID_C)),
                fixture.resolver.reserve("g4dn.xlarge", 3, 3, Ec2GpuDeviceHolds.Held::none));
    }

    @Test
    void aLaunchSkipsTheDevicesOtherInstancesHold() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B, UUID_C, UUID_D));

        // g3.8xlarge has two GPUs: the first two free ones, in allowlist order.
        assertEquals(List.of(List.of(UUID_A, UUID_C)),
                fixture.resolver.reserve("g3.8xlarge", 1, 1, held(UUID_B)));
    }

    @Test
    void aLaunchIsRefusedWhenTheDevicesItNeedsAreHeldNamingWhatIsFree() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B));

        AwsException thrown = assertThrows(AwsException.class,
                () -> fixture.resolver.reserve("g4dn.xlarge", 1, 1, held(UUID_A, UUID_B)));

        assertEquals("InsufficientInstanceCapacity", thrown.getErrorCode());
        assertEquals(400, thrown.getHttpStatus());
        assertEquals("Instance type g4dn.xlarge needs 1 GPU(s) but only 0 of the 2 device(s) allowed by "
                + "floci.services.ec2.gpu.devices are free: other instances hold the rest. Terminate an "
                + "instance that holds one, or add devices to floci.services.ec2.gpu.devices.",
                thrown.getMessage());
    }

    @Test
    void aLaunchTakesAsManyInstancesAsHaveDevicesDownToItsMinimum() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B, UUID_C));

        // As AWS does with MinCount and MaxCount: launch what fits, as long as MinCount does.
        assertEquals(List.of(List.of(UUID_B), List.of(UUID_C)),
                fixture.resolver.reserve("g4dn.xlarge", 1, 5, held(UUID_A)));

        AwsException thrown = assertThrows(AwsException.class,
                () -> fixture.resolver.reserve("g4dn.xlarge", 3, 5, held(UUID_A)));
        assertEquals("InsufficientInstanceCapacity", thrown.getErrorCode());
        assertTrue(thrown.getMessage().startsWith("Only 2 of the 3 g4dn.xlarge instances MinCount asks for "
                + "can be given GPUs. Instance type g4dn.xlarge needs 1 GPU(s) but only 0 of the 3 device(s)"),
                thrown.getMessage());
    }

    @Test
    void aRequestLargerThanTheAllowlistKeepsItsMessage() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B));

        AwsException thrown = assertThrows(AwsException.class,
                () -> fixture.resolver.reserve("p3.8xlarge", 1, 1, held(UUID_A)));

        assertEquals("InsufficientInstanceCapacity", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("needs 4 GPUs but only 2 device(s) are allowed"), thrown.getMessage());
    }

    @Test
    void aLaunchIsRefusedRatherThanGivenADeviceAnInstanceWithUnknownDevicesMayHold() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B, UUID_C));
        // i-old holds one GPU the daemon chose, so any of the three may be its.
        Ec2GpuDeviceHolds.Held others = new Ec2GpuDeviceHolds.Held(Map.of(), Map.of("i-old", 1));

        // Two of the three are free whichever it holds.
        assertEquals(List.of(List.of(UUID_A), List.of(UUID_B)),
                fixture.resolver.reserve("g4dn.xlarge", 1, 3, () -> others));

        AwsException thrown = assertThrows(AwsException.class,
                () -> fixture.resolver.reserve("g4dn.xlarge", 3, 3, () -> others));
        assertEquals("InsufficientInstanceCapacity", thrown.getErrorCode());
        assertEquals(400, thrown.getHttpStatus());
        assertEquals("Only 2 of the 3 g4dn.xlarge instances MinCount asks for can be given GPUs. Instance type "
                + "g4dn.xlarge needs 1 GPU(s), but Floci cannot tell which of the devices allowed by "
                + "floci.services.ec2.gpu.devices i-old holds: 1 GPU(s) given by count, where the daemon chose "
                + "them, or under a name the list no longer has. Any of the 1 device(s) that look free may be "
                + "among them, so none is given out. Terminate i-old to free them.", thrown.getMessage());
    }

    @Test
    void aDeviceRecordedUnderANameTheAllowlistNoLongerHasCountsAsOneOfTheFreeOnes() {
        // The list named the card by index when i-old was launched, and names it by UUID now.
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A));
        Ec2GpuDeviceHolds.Held others = new Ec2GpuDeviceHolds.Held(
                Map.of("i-old", List.of("nvidia.com/gpu=0")), Map.of());

        AwsException thrown = assertThrows(AwsException.class,
                () -> fixture.resolver.reserve("g4dn.xlarge", 1, 1, () -> others));

        assertEquals("InsufficientInstanceCapacity", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("i-old holds: 1 GPU(s)"), thrown.getMessage());
    }

    @Test
    void onlyATypeWhoseDevicesFlociChoosesIsSharedOut() {
        assertTrue(new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A)).resolver.choosesDevices("g4dn.xlarge"));
        assertFalse(new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A)).resolver.choosesDevices("t3.micro"));
        assertFalse(new Fixture(true, GpuRequestMode.COUNT, List.of()).resolver.choosesDevices("g4dn.xlarge"));
        assertFalse(new Fixture(false, GpuRequestMode.CDI, List.of(UUID_A)).resolver.choosesDevices("g4dn.xlarge"));
    }

    @Test
    void countModeReservesNothingSoHeldDevicesDoNotLimitALaunch() {
        Fixture fixture = new Fixture(true, GpuRequestMode.COUNT, List.of(UUID_A));

        // The daemon picks the devices, so Floci cannot know which an instance holds.
        assertEquals(List.of(List.of(), List.of()),
                fixture.resolver.reserve("g4dn.xlarge", 2, 2, held(UUID_A)));
        assertEquals(1, fixture.resolve("g4dn.xlarge", List.of()).deviceRequests().get(0).getCount());
    }

    @Test
    void nothingIsReservedWhileTheFeatureIsOffOrForACpuType() {
        Fixture off = new Fixture(false, GpuRequestMode.CDI, List.of(UUID_A));
        Fixture on = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A));

        assertEquals(List.of(List.of(), List.of()), off.resolver.reserve("g4dn.xlarge", 2, 2, held(UUID_A)));
        assertEquals(List.of(List.of()), on.resolver.reserve("t3.micro", 1, 1, held(UUID_A)));
        assertEquals(List.of(), off.resolve("g4dn.xlarge", List.of(UUID_A)).deviceRequests());
    }

    @Test
    void theContainerGetsExactlyTheDevicesTheInstanceWasGiven() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A, UUID_B));

        // Not the first device of the allowlist: the one reserved for this instance at launch.
        assertEquals(List.of(UUID_B),
                fixture.resolve("g4dn.xlarge", List.of(UUID_B)).deviceRequests().get(0).getDeviceIds());
    }

    @Test
    void aContainerWhoseInstanceWasGivenNoDevicesIsNotCreated() {
        Fixture fixture = new Fixture(true, GpuRequestMode.CDI, List.of(UUID_A));

        // Picking devices here could pick ones another instance holds, so the launch fails instead.
        assertThrows(IllegalStateException.class, () -> fixture.resolve("g4dn.xlarge", List.of()));
        assertThrows(IllegalStateException.class, () -> fixture.resolve("g4dn.xlarge", null));
    }

    @Test
    void tableListsTheDocumentedCountsAndNoUnknownSizes() {
        Ec2InstanceTypeCatalog catalog = new Ec2InstanceTypeCatalog();

        assertEquals(Optional.of(1), catalog.gpuCount("g4dn.xlarge"));
        assertEquals(Optional.of(8), catalog.gpuCount("g4dn.metal"));
        assertEquals(Optional.of(4), catalog.gpuCount("g5.12xlarge"));
        assertEquals(Optional.of(8), catalog.gpuCount("g6e.48xlarge"));
        assertEquals(Optional.of(1), catalog.gpuCount("p3.2xlarge"));
        assertEquals(Optional.of(8), catalog.gpuCount("p4d.24xlarge"));
        assertEquals(Optional.empty(), catalog.gpuCount("t3.micro"));
        assertEquals(Optional.empty(), catalog.gpuCount(null));
    }

    /** Another instance holding {@code devices}. */
    private static Supplier<Ec2GpuDeviceHolds.Held> held(String... devices) {
        return () -> new Ec2GpuDeviceHolds.Held(Map.of("i-other", List.of(devices)), Map.of());
    }

    /** Wires a real ContainerBuilder so the assertions see the request actually built. */
    private static final class Fixture {
        private final Ec2GpuResolver resolver;
        private final ContainerBuilder containerBuilder;

        private Fixture(boolean enabled, GpuRequestMode mode, List<String> devices) {
            this(GpuFixtures.gpu(enabled, mode, devices), false);
        }

        private Fixture(EmulatorConfig.GpuConfig gpu) {
            this(gpu, false);
        }

        private Fixture(EmulatorConfig.GpuConfig gpu, boolean mock) {
            EmulatorConfig config = mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
            EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);

            when(config.services()).thenReturn(services);
            when(services.ec2()).thenReturn(ec2);
            when(ec2.gpu()).thenReturn(gpu);
            when(ec2.mock()).thenReturn(mock);
            when(config.docker()).thenReturn(docker);
            when(docker.imageRegistryBase()).thenReturn(Optional.empty());

            this.containerBuilder = new ContainerBuilder(config, mock(DockerHostResolver.class),
                    mock(EmbeddedDnsServer.class), mock(CurrentContainerNetworkResolver.class));
            this.resolver = new Ec2GpuResolver(config, new Ec2InstanceTypeCatalog());
        }

        /** The container of the one instance a launch with no other instance holding a device would start. */
        private ContainerSpec resolve(String instanceType) {
            return resolve(instanceType, resolver.reserve(instanceType, 1, 1, Ec2GpuDeviceHolds.Held::none).getFirst());
        }

        private ContainerSpec resolve(String instanceType, List<String> devices) {
            ContainerBuilder.Builder builder = containerBuilder.newContainer("alpine");
            resolver.applyTo(builder, instanceType, devices);
            return builder.build();
        }
    }
}

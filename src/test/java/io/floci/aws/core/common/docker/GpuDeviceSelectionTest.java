package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.DeviceRequest;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.GpuRequestMode;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GpuDeviceSelectionTest {

    private static final String PREFIX = "floci.services.example.gpu";

    @Test
    void cdiModeTakesTheFirstDevicesItNeedsInOrder() {
        GpuDeviceSelection selection = GpuDeviceSelection.select(
                gpu(GpuRequestMode.CDI, List.of("vendor.com/gpu=0", "vendor.com/gpu=1", "vendor.com/gpu=2")),
                2, "x.large", PREFIX);

        DeviceRequest request = applied(selection);

        assertEquals("cdi", request.getDriver());
        assertEquals(List.of("vendor.com/gpu=0", "vendor.com/gpu=1"), request.getDeviceIds());
    }

    @Test
    void deviceIdsModeTakesTheFirstIdsItNeeds() {
        DeviceRequest request = applied(GpuDeviceSelection.select(
                gpu(GpuRequestMode.DEVICE_IDS, List.of("0", "1")), 1, "x.large", PREFIX));

        assertEquals(List.of("0"), request.getDeviceIds());
        assertEquals(List.of(List.of("gpu")), request.getCapabilities());
    }

    @Test
    void countModeAsksForTheNumberWhateverTheAllowlistSays() {
        DeviceRequest request = applied(GpuDeviceSelection.select(
                gpu(GpuRequestMode.COUNT, List.of("0")), 4, "x.large", PREFIX));

        assertEquals(4, request.getCount());
    }

    @Test
    void refusalsNameTheCallersSettings() {
        GpuDeviceSelection.UnavailableException tooFew = assertThrows(GpuDeviceSelection.UnavailableException.class,
                () -> GpuDeviceSelection.select(gpu(GpuRequestMode.CDI, List.of("vendor.com/gpu=0")), 2,
                        "x.large", PREFIX));
        GpuDeviceSelection.UnavailableException none = assertThrows(GpuDeviceSelection.UnavailableException.class,
                () -> GpuDeviceSelection.select(gpu(GpuRequestMode.DEVICE_IDS, List.of()), 1, "x.large", PREFIX));

        assertEquals("Instance type x.large needs 2 GPUs but only 1 device(s) are allowed by "
                + "floci.services.example.gpu.devices.", tooFew.getMessage());
        assertEquals("GPU support is enabled in device-ids mode but floci.services.example.gpu.devices is "
                + "empty, so there is no device to give x.large. List the devices Floci may use, or switch "
                + "to count mode to let the daemon choose.", none.getMessage());
    }

    @Test
    void aDeviceListedTwiceCountsOnce() {
        GpuDeviceSelection.UnavailableException thrown = assertThrows(GpuDeviceSelection.UnavailableException.class,
                () -> GpuDeviceSelection.select(gpu(GpuRequestMode.CDI,
                        List.of("vendor.com/gpu=0", "vendor.com/gpu=0")), 2, "x.large", PREFIX));

        assertEquals("Instance type x.large needs 2 GPUs but only 1 device(s) are allowed by "
                + "floci.services.example.gpu.devices.", thrown.getMessage());
    }

    @Test
    void anAllDevicesSelectorIsNotOneDevice() {
        for (GpuDeviceSelection.UnavailableException thrown : List.of(
                assertThrows(GpuDeviceSelection.UnavailableException.class,
                        () -> GpuDeviceSelection.select(gpu(GpuRequestMode.CDI, List.of("vendor.com/gpu=all")), 1,
                                "x.large", PREFIX)),
                assertThrows(GpuDeviceSelection.UnavailableException.class,
                        () -> GpuDeviceSelection.select(gpu(GpuRequestMode.DEVICE_IDS, List.of("0", "all")), 1,
                                "x.large", PREFIX)))) {
            assertTrue(thrown.getMessage().startsWith("floci.services.example.gpu.devices lists "),
                    thrown.getMessage());
            assertTrue(thrown.getMessage().contains("selects every device"), thrown.getMessage());
        }
    }

    @Test
    void devicesHeldElsewhereAreSkippedAndTheFirstFreeOnesTakenInOrder() {
        GpuDeviceSelection selection = GpuDeviceSelection.select(
                gpu(GpuRequestMode.CDI, List.of("vendor.com/gpu=0", "vendor.com/gpu=1", "vendor.com/gpu=2")),
                2, Set.of("vendor.com/gpu=1"), "x.large", PREFIX);

        assertEquals(List.of("vendor.com/gpu=0", "vendor.com/gpu=2"), selection.devices());
        assertEquals(List.of("vendor.com/gpu=0", "vendor.com/gpu=2"), applied(selection).getDeviceIds());
    }

    @Test
    void tooFewFreeDevicesIsRefusedNamingWhatIsFreeAndTheSetting() {
        GpuDeviceSelection.UnavailableException thrown = assertThrows(GpuDeviceSelection.UnavailableException.class,
                () -> GpuDeviceSelection.select(gpu(GpuRequestMode.DEVICE_IDS, List.of("0", "1", "0")), 1,
                        Set.of("0", "1"), "x.large", PREFIX));

        // The listed-twice device still counts once, so the allowlist holds two devices.
        assertEquals("Instance type x.large needs 1 GPU(s) but only 0 of the 2 device(s) allowed by "
                + "floci.services.example.gpu.devices are free: other instances hold the rest. Terminate "
                + "an instance that holds one, or add devices to floci.services.example.gpu.devices.",
                thrown.getMessage());
    }

    @Test
    void aRequestLargerThanTheAllowlistKeepsItsMessageWhateverIsHeld() {
        GpuDeviceSelection.UnavailableException thrown = assertThrows(GpuDeviceSelection.UnavailableException.class,
                () -> GpuDeviceSelection.select(gpu(GpuRequestMode.CDI, List.of("vendor.com/gpu=0")), 2,
                        Set.of("vendor.com/gpu=0"), "x.large", PREFIX));

        assertEquals("Instance type x.large needs 2 GPUs but only 1 device(s) are allowed by "
                + "floci.services.example.gpu.devices.", thrown.getMessage());
    }

    @Test
    void countModeHoldsNoDevicesAndIgnoresWhatOthersHold() {
        GpuDeviceSelection selection = GpuDeviceSelection.select(gpu(GpuRequestMode.COUNT, List.of("0")), 2,
                Set.of("0"), "x.large", PREFIX);

        assertEquals(List.of(), selection.devices());
        assertEquals(2, applied(selection).getCount());
    }

    @Test
    void devicesGivenEarlierAreRequestedAgainExactly() {
        DeviceRequest request = applied(GpuDeviceSelection.of(GpuRequestMode.CDI, List.of("vendor.com/gpu=3")));

        assertEquals("cdi", request.getDriver());
        assertEquals(List.of("vendor.com/gpu=3"), request.getDeviceIds());
    }

    @Test
    void countModeIgnoresAnAllDevicesSelector() {
        assertEquals(1, GpuDeviceSelection.select(gpu(GpuRequestMode.COUNT, List.of("all")), 1, "x.large", PREFIX)
                .count());
    }

    private static EmulatorConfig.GpuConfig gpu(GpuRequestMode mode, List<String> devices) {
        EmulatorConfig.GpuConfig gpu = mock(EmulatorConfig.GpuConfig.class);
        when(gpu.mode()).thenReturn(mode);
        when(gpu.devices()).thenReturn(Optional.of(devices));
        return gpu;
    }

    private static DeviceRequest applied(GpuDeviceSelection selection) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        when(config.docker()).thenReturn(docker);
        when(docker.imageRegistryBase()).thenReturn(Optional.empty());
        ContainerBuilder.Builder builder = new ContainerBuilder(config, mock(DockerHostResolver.class),
                mock(EmbeddedDnsServer.class), mock(CurrentContainerNetworkResolver.class)).newContainer("alpine");
        selection.applyTo(builder);
        List<DeviceRequest> requests = builder.build().deviceRequests();
        assertEquals(1, requests.size());
        return requests.get(0);
    }
}

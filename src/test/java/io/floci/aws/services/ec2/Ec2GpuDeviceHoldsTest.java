package io.floci.aws.services.ec2;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.testing.Ec2LifecycleFixtures;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pins that a launch reads only the instances that hold GPU devices once they are known, however
 * many instances are stored, and that the stored records stay what says who holds which.
 * {@link Ec2GpuReservationTest} covers the same list through RunInstances.
 */
class Ec2GpuDeviceHoldsTest {

    private static final String ACCOUNT = Ec2LifecycleFixtures.ACCOUNT;
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String DEVICE_A = "nvidia.com/gpu=GPU-aaaaaaaa";
    private static final String DEVICE_B = "nvidia.com/gpu=GPU-bbbbbbbb";

    private final AccountAwareStorageBackend<Instance> store = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
    private final Ec2ContainerManager manager = mock(Ec2ContainerManager.class);
    private final Ec2GpuDeviceHolds holds = new Ec2GpuDeviceHolds(store, ACCOUNT, manager,
            new Ec2InstanceTypeCatalog());

    @Test
    void theStoredInstancesAreReadThroughOnceAndThenOnlyThoseThatHoldDevices() {
        for (int i = 0; i < 20; i++) {
            put(ACCOUNT, instance("i-cpu" + i, "t3.micro", InstanceState.running(), null));
        }
        put(ACCOUNT, instance("i-a", "g4dn.xlarge", InstanceState.running(), List.of(DEVICE_A)));
        put(OTHER_ACCOUNT, instance("i-b", "g4dn.xlarge", InstanceState.stopped(), List.of(DEVICE_B)));

        assertEquals(Map.of("i-a", List.of(DEVICE_A), "i-b", List.of(DEVICE_B)), holds.held().devices());
        clearInvocations(store);
        assertEquals(Map.of("i-a", List.of(DEVICE_A), "i-b", List.of(DEVICE_B)), holds.held().devices());

        verify(store, never()).scanAllAccountEntries(any());
        verify(store, times(2)).getForAccount(anyString(), anyString());
    }

    @Test
    void anInstanceALaunchAddsIsReadAndOneThatHoldsNothingAnyMoreIsDropped() {
        assertEquals(Map.of(), holds.held().devices());
        Instance launched = instance("i-new", "g4dn.xlarge", InstanceState.pending(), List.of(DEVICE_A));
        put(ACCOUNT, launched);
        holds.add(key("i-new"));
        assertEquals(Map.of("i-new", List.of(DEVICE_A)), holds.held().devices());

        // As the container manager leaves it once its container is removed.
        launched.setGpuDevices(null);
        launched.setState(InstanceState.terminated());
        assertEquals(Map.of(), holds.held().devices());
        clearInvocations(store);
        holds.held();
        verify(store, never()).getForAccount(anyString(), anyString());
    }

    @Test
    void aTerminatedInstanceKeepsItsDevicesUntilItsContainerCouldBeRemoved() {
        Instance stuck = instance("i-stuck", "g4dn.xlarge", InstanceState.terminated(), List.of(DEVICE_A));
        put(ACCOUNT, stuck);
        when(manager.releaseGpuDevicesOfLeftover(stuck)).thenReturn(false, false, true);

        assertTrue(holds.keepsRecord(ACCOUNT, key("i-stuck"), stuck));
        assertEquals(Map.of("i-stuck", List.of(DEVICE_A)), holds.held().devices());
        assertEquals(Map.of(), holds.held().devices());
    }

    @Test
    void aLiveGpuInstanceWithNoDevicesRecordedIsAskedOfItsContainerAndTheAnswerStored() {
        Instance old = instance("i-old", "g4dn.xlarge", InstanceState.stopped(), null);
        Instance byCount = instance("i-bycount", "g3.8xlarge", InstanceState.running(), null);
        put(ACCOUNT, old);
        put(ACCOUNT, byCount);
        when(manager.gpuDevicesOfContainer(old)).thenReturn(Optional.of(List.of(DEVICE_B)));
        when(manager.gpuDevicesOfContainer(byCount)).thenReturn(Optional.empty());

        Ec2GpuDeviceHolds.Held held = holds.held();

        assertEquals(Map.of("i-old", List.of(DEVICE_B)), held.devices());
        // g3.8xlarge has two GPUs, and the daemon chose which.
        assertEquals(Map.of("i-bycount", 2), held.unidentified());
        assertEquals(List.of(DEVICE_B), store.getForAccount(ACCOUNT, key("i-old")).orElseThrow().getGpuDevices());
        holds.held();
        verify(manager, times(1)).gpuDevicesOfContainer(old);
        verify(manager, times(2)).gpuDevicesOfContainer(byCount);
    }

    /** It has no devices recorded to keep it listed, so only its container being gone frees them. */
    @Test
    void anInstanceWhoseContainerCouldNotSayStaysUnidentifiedPastItsTerminationUntilItsContainerIsGone() {
        Instance byCount = instance("i-bycount", "g4dn.xlarge", InstanceState.running(), null);
        put(ACCOUNT, byCount);
        when(manager.gpuDevicesOfContainer(byCount)).thenReturn(Optional.empty());
        assertEquals(Map.of("i-bycount", 1), holds.held().unidentified());

        // Terminated, but Docker refused to remove its container.
        byCount.setState(InstanceState.terminated());
        assertEquals(Map.of("i-bycount", 1), holds.held().unidentified());
        assertTrue(holds.keepsRecord(ACCOUNT, key("i-bycount"), byCount), "nor may the sweep remove its record");

        when(manager.gpuDevicesOfContainer(byCount)).thenReturn(Optional.of(List.of()));
        assertFalse(holds.keepsRecord(ACCOUNT, key("i-bycount"), byCount));
        assertEquals(Map.of(), holds.held().unidentified());
    }

    @Test
    void theListIsBuiltAgainAfterTheStoreIsWiped() {
        put(ACCOUNT, instance("i-a", "g4dn.xlarge", InstanceState.running(), List.of(DEVICE_A)));
        assertEquals(Map.of("i-a", List.of(DEVICE_A)), holds.held().devices());

        store.deleteForAccount(ACCOUNT, key("i-a"));
        put(ACCOUNT, instance("i-b", "g4dn.xlarge", InstanceState.running(), List.of(DEVICE_B)));
        holds.forgetAll();

        assertEquals(Map.of("i-b", List.of(DEVICE_B)), holds.held().devices());
    }

    private void put(String account, Instance instance) {
        store.putForAccount(account, key(instance.getInstanceId()), instance);
    }

    private static String key(String instanceId) {
        return Ec2LifecycleFixtures.REGION + "::" + instanceId;
    }

    private static Instance instance(String id, String type, InstanceState state, List<String> devices) {
        Instance instance = Ec2LifecycleFixtures.instance(id, state, null);
        instance.setInstanceType(type);
        instance.setGpuDevices(devices == null ? null : new ArrayList<>(devices));
        return instance;
    }
}

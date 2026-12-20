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
import java.util.Set;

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
import static org.mockito.Mockito.verifyNoInteractions;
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

        assertEquals(Map.of("i-a", List.of(DEVICE_A), "i-b", List.of(DEVICE_B)), settledHeld().devices());
        clearInvocations(store);
        assertEquals(Map.of("i-a", List.of(DEVICE_A), "i-b", List.of(DEVICE_B)), settledHeld().devices());

        verify(store, never()).scanAllAccountEntries(any());
        // Each of the two holders, once to settle and once to read.
        verify(store, times(4)).getForAccount(anyString(), anyString());
    }

    /** Every launch waits on the lock this is read under, so it must not wait on Docker. */
    @Test
    void whatIsHeldIsReadWithoutAskingTheDaemon() {
        put(ACCOUNT, instance("i-stuck", "g4dn.xlarge", InstanceState.terminated(), List.of(DEVICE_A)));
        put(ACCOUNT, instance("i-old", "g4dn.xlarge", InstanceState.running(), null));

        Ec2GpuDeviceHolds.Held held = holds.held();

        verifyNoInteractions(manager);
        // Not settled yet, so neither is taken to be free.
        assertEquals(Map.of("i-stuck", List.of(DEVICE_A)), held.devices());
        assertEquals(Set.of("i-old"), held.unidentified());
    }

    @Test
    void anInstanceALaunchAddsIsReadAndOneThatHoldsNothingAnyMoreIsDropped() {
        assertEquals(Map.of(), settledHeld().devices());
        Instance launched = instance("i-new", "g4dn.xlarge", InstanceState.pending(), List.of(DEVICE_A));
        put(ACCOUNT, launched);
        holds.add(key("i-new"));
        assertEquals(Map.of("i-new", List.of(DEVICE_A)), settledHeld().devices());

        // As the container manager leaves it once its container is removed.
        launched.setGpuDevices(null);
        launched.setState(InstanceState.terminated());
        assertEquals(Map.of(), settledHeld().devices());
        clearInvocations(store);
        settledHeld();
        verify(store, never()).getForAccount(anyString(), anyString());
    }

    @Test
    void aTerminatedInstanceKeepsItsDevicesUntilItsContainerCouldBeRemoved() {
        Instance stuck = instance("i-stuck", "g4dn.xlarge", InstanceState.terminated(), List.of(DEVICE_A));
        put(ACCOUNT, stuck);
        when(manager.releaseGpuDevicesOfLeftover(stuck)).thenReturn(false);

        assertTrue(holds.keepsRecord(stuck));
        assertEquals(Map.of("i-stuck", List.of(DEVICE_A)), settledHeld().devices());

        // As the container manager does when the removal works.
        when(manager.releaseGpuDevicesOfLeftover(stuck)).thenAnswer(invocation -> {
            stuck.setGpuDevices(null);
            return true;
        });
        assertEquals(Map.of(), settledHeld().devices());
        assertFalse(holds.keepsRecord(stuck));
    }

    @Test
    void aLiveGpuInstanceWithNoDevicesRecordedIsAskedOfItsContainerAndTheAnswerStored() {
        Instance old = instance("i-old", "g4dn.xlarge", InstanceState.stopped(), null);
        Instance byCount = instance("i-bycount", "g3.8xlarge", InstanceState.running(), null);
        Instance noGpu = instance("i-nogpu", "g4dn.xlarge", InstanceState.running(), null);
        put(ACCOUNT, old);
        put(ACCOUNT, byCount);
        put(ACCOUNT, noGpu);
        when(manager.gpuDevicesOfContainer(old)).thenReturn(Optional.of(List.of(DEVICE_B)));
        when(manager.gpuDevicesOfContainer(byCount)).thenReturn(Optional.empty());
        when(manager.gpuDevicesOfContainer(noGpu)).thenReturn(Optional.of(List.of()));

        Ec2GpuDeviceHolds.Held held = settledHeld();

        assertEquals(Map.of("i-old", List.of(DEVICE_B)), held.devices());
        assertEquals(Set.of("i-bycount"), held.unidentified());
        assertEquals(List.of(DEVICE_B), store.getForAccount(ACCOUNT, key("i-old")).orElseThrow().getGpuDevices());
        assertTrue(store.getForAccount(ACCOUNT, key("i-bycount")).orElseThrow().isGpuDevicesUnidentified());
        settledHeld();
        // One that could say is not asked again; one that could not is, in case it can now.
        verify(manager, times(1)).gpuDevicesOfContainer(old);
        verify(manager, times(1)).gpuDevicesOfContainer(noGpu);
        verify(manager, times(2)).gpuDevicesOfContainer(byCount);
    }

    /** Stored on the instance, as its devices would be, so neither a terminate nor a restart loses the hold. */
    @Test
    void anInstanceWhoseContainerCouldNotSayStaysUnidentifiedPastItsTerminationAndARestart() {
        Instance byCount = instance("i-bycount", "g4dn.xlarge", InstanceState.running(), null);
        put(ACCOUNT, byCount);
        when(manager.gpuDevicesOfContainer(byCount)).thenReturn(Optional.empty());
        assertEquals(Set.of("i-bycount"), settledHeld().unidentified());

        // Terminated, but Docker refused to remove its container.
        byCount.setState(InstanceState.terminated());
        assertEquals(Set.of("i-bycount"), settledHeld().unidentified());
        assertTrue(holds.keepsRecord(byCount), "nor may the sweep remove its record");

        // A restart starts from the stored records alone.
        Ec2GpuDeviceHolds restarted = new Ec2GpuDeviceHolds(store, ACCOUNT, manager, new Ec2InstanceTypeCatalog());
        restarted.settle();
        assertEquals(Set.of("i-bycount"), restarted.held().unidentified());

        when(manager.releaseGpuDevicesOfLeftover(byCount)).thenAnswer(invocation -> {
            byCount.setGpuDevicesUnidentified(false);
            return true;
        });
        restarted.settle();
        assertEquals(Set.of(), restarted.held().unidentified());
        assertFalse(restarted.keepsRecord(byCount));
    }

    @Test
    void anInstanceThatCouldNotSayIsAskedAgainAndItsAnswerReplacesTheMark() {
        Instance late = instance("i-late", "g4dn.xlarge", InstanceState.running(), null);
        put(ACCOUNT, late);
        // The daemon could not be reached the first time.
        when(manager.gpuDevicesOfContainer(late)).thenReturn(Optional.empty(), Optional.of(List.of(DEVICE_A)));
        assertEquals(Set.of("i-late"), settledHeld().unidentified());

        Ec2GpuDeviceHolds.Held held = settledHeld();

        assertEquals(Set.of(), held.unidentified());
        assertEquals(Map.of("i-late", List.of(DEVICE_A)), held.devices());
        assertFalse(late.isGpuDevicesUnidentified());
    }

    @Test
    void aTerminatedInstanceThatHoldsNothingIsNeitherKeptNorAskedOfDocker() {
        Instance done = instance("i-done", "g4dn.xlarge", InstanceState.terminated(), null);
        put(ACCOUNT, done);

        assertFalse(holds.keepsRecord(done));
        assertEquals(Map.of(), settledHeld().devices());
        verifyNoInteractions(manager);
    }

    /** It is a view of an instance another service runs, which has no container of its own here. */
    @Test
    void aClusterNodesCopyIsNotAHolder() {
        Instance copy = instance("i-node", "g4dn.xlarge", InstanceState.running(), null);
        copy.setClusterNodeCopy(true);
        put(ACCOUNT, copy);

        Ec2GpuDeviceHolds.Held held = settledHeld();

        assertEquals(Set.of(), held.unidentified());
        verifyNoInteractions(manager);
    }

    @Test
    void theListIsBuiltAgainAfterTheStoreIsWiped() {
        put(ACCOUNT, instance("i-a", "g4dn.xlarge", InstanceState.running(), List.of(DEVICE_A)));
        assertEquals(Map.of("i-a", List.of(DEVICE_A)), settledHeld().devices());

        store.deleteForAccount(ACCOUNT, key("i-a"));
        put(ACCOUNT, instance("i-b", "g4dn.xlarge", InstanceState.running(), List.of(DEVICE_B)));
        holds.forgetAll();

        assertEquals(Map.of("i-b", List.of(DEVICE_B)), settledHeld().devices());
    }

    /** As a launch does: the daemon is asked first, then the records are read under the lock. */
    private Ec2GpuDeviceHolds.Held settledHeld() {
        holds.settle();
        return holds.held();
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

package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceOperator;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;

import java.nio.file.Path;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.testing.Ec2LifecycleFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2LifecycleFixtures.REGION;
import static io.floci.aws.testing.Ec2LifecycleFixtures.config;
import static io.floci.aws.testing.Ec2LifecycleFixtures.instance;
import static io.floci.aws.testing.Ec2LifecycleFixtures.persistedState;
import static io.floci.aws.testing.Ec2LifecycleFixtures.seed;
import static io.floci.aws.testing.Ec2LifecycleFixtures.seedVolumes;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What Floci's shutdown does to the instances still running: each stops, unless EKS keeps its node running. */
class Ec2ShutdownTest {

    private static final String OTHER_ACCOUNT = "111111111111";

    @TempDir
    Path dir;

    /**
     * An EKS Auto Mode node, managed by {@code eks.amazonaws.com}, keeps running when EKS keeps its clusters running
     * on shutdown, as the cluster's own node does; any other instance stops.
     */
    @Test
    void anEksNodeKeepsRunningWhenEksKeepsItsClustersRunning() throws Exception {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2Service service = service(true, containers);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(containers, never()).stopForShutdown(argThat(instance -> "i-node".equals(instance.getInstanceId())));
        verify(containers).stopForShutdown(argThat(instance -> "i-plain".equals(instance.getInstanceId())));
        assertEquals("running", persistedState(dir, "i-node"));
        assertEquals("stopped", persistedState(dir, "i-plain"));
    }

    /** Without it, an EKS node stops with the rest, as before. */
    @Test
    void anEksNodeStopsWhenEksDoesntKeepItsClustersRunning() throws Exception {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2Service service = service(false, containers);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(containers).stopForShutdown(argThat(instance -> "i-node".equals(instance.getInstanceId())));
        assertEquals("stopped", persistedState(dir, "i-node"));
        assertEquals("stopped", persistedState(dir, "i-plain"));
    }

    /**
     * A reset or nuke, which runs the same teardown without {@code beginShutdown} and deletes the records, stops an EKS
     * node too, so none is left running that EC2 no longer knows.
     */
    @Test
    void aResetStopsAnEksNodeEvenWhenEksKeepsItsClustersRunning() throws Exception {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2Service service = service(true, containers);

        service.stopManagedContainers();

        verify(containers).stopForShutdown(argThat(instance -> "i-node".equals(instance.getInstanceId())));
        assertEquals("stopped", persistedState(dir, "i-node"));
    }

    /**
     * On the process shutdown, EC2 tells the volume manager, which tears down after it, which container each attached
     * volume's instance runs in: the manager keeps the loop devices of those still running. A root volume has none.
     */
    @Test
    void shutdownReportsTheContainersOfAttachedVolumesToTheVolumeManager() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(volumeManager).attachedAtShutdown(Map.of("vol-node", "c-node", "vol-plain", "c-plain"));
        verify(volumeManager).stored(argThat(ids -> Set.of("vol-node", "vol-plain", "vol-root").equals(Set.copyOf(ids))),
                eq(List.of()));
    }

    /**
     * A volume of another account attached to a node only its cluster serves (EC2 stores no copy of it) is read in the
     * volume's account, so the node's container is reported too.
     */
    @Test
    void shutdownReportsANodeOnlyItsClusterServesInTheVolumesAccount() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        seedVolumes(config(dir, false, true), OTHER_ACCOUNT, attachedVolume("vol-cluster", "i-cluster", "/dev/xvdf"));
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);
        ClusterNodeInstanceProvider nodes = mock(ClusterNodeInstanceProvider.class);
        when(nodes.findInstance(OTHER_ACCOUNT, REGION, "i-cluster"))
                .thenReturn(Optional.of(instance("i-cluster", InstanceState.running(), "c-cluster")));
        service.setClusterNodeInstanceProvider(nodes);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(volumeManager).attachedAtShutdown(Map.of("vol-node", "c-node", "vol-plain", "c-plain",
                "vol-cluster", "c-cluster"));
    }

    /**
     * Without EKS keeping its clusters running, a cluster's own node does not outlive the shutdown (EKS removes it
     * after this teardown), so its volumes are not reported and their loop devices are released with the rest.
     */
    @Test
    void shutdownLeavesOutAClustersNodeWhenEksDoesntKeepItsClustersRunning() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Instance copy = instance("i-copy", InstanceState.running(), "c-copy");
        copy.setClusterNodeCopy(true);
        EmulatorConfig config = config(dir, false, true);
        seed(config, OTHER_ACCOUNT, copy);
        seedVolumes(config, OTHER_ACCOUNT, attachedVolume("vol-copy", "i-copy", "/dev/xvdf"),
                attachedVolume("vol-cluster", "i-cluster", "/dev/xvdf"));
        Ec2Service service = service(false, mock(Ec2ContainerManager.class), volumeManager);
        ClusterNodeInstanceProvider nodes = mock(ClusterNodeInstanceProvider.class);
        when(nodes.findInstance(OTHER_ACCOUNT, REGION, "i-cluster"))
                .thenReturn(Optional.of(instance("i-cluster", InstanceState.running(), "c-cluster")));
        service.setClusterNodeInstanceProvider(nodes);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(volumeManager).attachedAtShutdown(Map.of("vol-node", "c-node", "vol-plain", "c-plain"));
    }

    /**
     * EC2's stored copy of a cluster node keeps the container the node had when the copy was stored; the node its
     * cluster serves now, which may have been replaced since, gives the container reported.
     */
    @Test
    void shutdownReportsTheContainerTheClusterServesNowForAStoredNodeCopy() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Instance copy = instance("i-copy", InstanceState.running(), "c-replaced");
        copy.setClusterNodeCopy(true);
        EmulatorConfig config = config(dir, false, true);
        seed(config, OTHER_ACCOUNT, copy);
        seedVolumes(config, OTHER_ACCOUNT, attachedVolume("vol-copy", "i-copy", "/dev/xvdf"));
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);
        ClusterNodeInstanceProvider nodes = mock(ClusterNodeInstanceProvider.class);
        when(nodes.findInstance(OTHER_ACCOUNT, REGION, "i-copy"))
                .thenReturn(Optional.of(instance("i-copy", InstanceState.running(), "c-current")));
        service.setClusterNodeInstanceProvider(nodes);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(volumeManager).attachedAtShutdown(argThat(reported -> "c-current".equals(reported.get("vol-copy"))));
    }

    /**
     * Listing the attachments can fail, as when a node's attachments change while they are read. EC2 then reports
     * nothing, so the volume manager keeps every loop device instead of releasing ones still in use, and the shutdown
     * goes on.
     */
    @Test
    void aFailedListOfAttachmentsIsNotReported() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        seedVolumes(config(dir, false, true), ACCOUNT, attachedVolume("vol-moving", "i-moving", "/dev/xvdg"));
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);
        ClusterNodeInstanceProvider nodes = mock(ClusterNodeInstanceProvider.class);
        when(nodes.findInstance(ACCOUNT, REGION, "i-moving")).thenThrow(new ConcurrentModificationException());
        service.setClusterNodeInstanceProvider(nodes);

        service.beginShutdown();
        assertDoesNotThrow(service::stopManagedContainers);

        verify(volumeManager, never()).attachedAtShutdown(anyMap());
    }

    /** The records are gone when the volume manager deletes the files, so it hears of them before, late ones too. */
    @Test
    void aResetReportsTheVolumesAndSnapshotsOfItsRecords() throws Exception {
        seedVolumes(config(dir, false, true), OTHER_ACCOUNT,
                attachedVolume("vol-other-account", "i-gone", "/dev/xvdf"));
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);

        service.stopManagedContainers();
        Volume late = service.createVolume(REGION, REGION + "a", "gp3", 1, false, 0, null, null, List.of());
        service.beforeReset();

        Set<String> atTheTeardown = Set.of("vol-node", "vol-plain", "vol-root", "vol-other-account");
        Set<String> atTheReset = new HashSet<>(atTheTeardown);
        atTheReset.add(late.getVolumeId());
        InOrder order = inOrder(volumeManager);
        order.verify(volumeManager).stored(argThat(ids -> atTheTeardown.equals(Set.copyOf(ids))), eq(List.of()));
        order.verify(volumeManager).stored(argThat(ids -> atTheReset.equals(Set.copyOf(ids))), eq(List.of()));
    }

    /** Records in memory end with the process, and the volume manager hears it. Records on disk do not. */
    @ParameterizedTest
    @CsvSource({"memory,, 1", "persistent,, 0", "memory, persistent, 0", "persistent, memory, 1"})
    void aShutdownReportsWhetherTheRecordsEndWithIt(String mode, String ownMode, int reports) throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        EmulatorConfig config = config(dir, false, true);
        when(config.storage().mode()).thenReturn(mode);
        when(config.storage().services().ec2().mode()).thenReturn(Optional.ofNullable(ownMode));
        Ec2Service service = service(config, true, mock(Ec2ContainerManager.class), volumeManager);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(volumeManager).stored(argThat(ids -> Set.of("vol-node", "vol-plain", "vol-root").equals(Set.copyOf(ids))),
                eq(List.of()));
        verify(volumeManager, times(reports)).forgottenAtShutdown();
    }

    /** What EC2 has in memory before it serves a request came from seed files, and the volume manager hears of that alone. */
    @ParameterizedTest
    @CsvSource({"memory, 1", "persistent, 0"})
    void aStartReportsTheVolumesOfSeedFiles(String mode, int reports) throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        EmulatorConfig config = config(dir, false, true);
        when(config.storage().mode()).thenReturn(mode);
        seedVolumes(config, OTHER_ACCOUNT, attachedVolume("vol-other-account", "i-gone", "/dev/xvdf"));
        Ec2Service service = service(config, true, mock(Ec2ContainerManager.class), volumeManager);

        service.restoreMetadataRegistrations();
        service.createVolume(REGION, REGION + "a", "gp3", 1, false, 0, null, null, List.of());

        verify(volumeManager, times(reports)).seeded(argThat(ids ->
                Set.of("vol-node", "vol-plain", "vol-root", "vol-other-account").equals(Set.copyOf(ids))), eq(List.of()));
        verify(volumeManager, times(reports)).seeded(anyCollection(), anyCollection());
    }

    /** A reset or nuke releases the loop device of every volume in the records, so EC2 reports none for it to keep. */
    @Test
    void aResetReportsNoVolumesToKeep() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);

        service.stopManagedContainers();

        verify(volumeManager, never()).attachedAtShutdown(anyMap());
    }

    /** A running EKS node (i-node) and a running plain instance (i-plain), with EKS's keep-running setting. */
    private Ec2Service service(boolean eksKeepsRunning, Ec2ContainerManager containers) {
        return service(eksKeepsRunning, containers, null);
    }

    /**
     * As above, with {@code volumeManager} managing block devices: vol-node is attached to i-node at /dev/xvdf,
     * vol-plain to i-plain, and vol-root is i-node's root volume.
     */
    private Ec2Service service(boolean eksKeepsRunning, Ec2ContainerManager containers,
                               Ec2VolumeBlockDeviceManager volumeManager) {
        return service(config(dir, false, true), eksKeepsRunning, containers, volumeManager);
    }

    /** As above, with {@code config}. */
    private static Ec2Service service(EmulatorConfig config, boolean eksKeepsRunning, Ec2ContainerManager containers,
                                      Ec2VolumeBlockDeviceManager volumeManager) {
        when(config.services().eks().keepRunningOnShutdown()).thenReturn(eksKeepsRunning);
        when(config.services().ec2().volumeBlockDevices()).thenReturn(volumeManager != null);
        Instance node = instance("i-node", InstanceState.running(), "c-node");
        node.setOperator(new InstanceOperator(true, ServicePrincipals.of("eks"), true));
        node.setRootVolumeId("vol-root");
        node.setRootDeviceName("/dev/xvda");
        seed(config, ACCOUNT, node, instance("i-plain", InstanceState.running(), "c-plain"));
        seedVolumes(config, ACCOUNT, attachedVolume("vol-node", "i-node", "/dev/xvdf"),
                attachedVolume("vol-plain", "i-plain", "/dev/xvdf"), attachedVolume("vol-root", "i-node", "/dev/xvda"));
        StorageFactory storage = StorageFactories.open(config, "persistent");
        if (volumeManager == null) {
            return new Ec2Service(config, containers, mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class),
                    mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage);
        }
        return new Ec2Service(config, containers, mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class),
                mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage, null, null, volumeManager, null,
                new ServiceConfigAccess(new ResolvedServiceCatalog(config), config));
    }

    private static Volume attachedVolume(String volumeId, String instanceId, String device) {
        Volume volume = new Volume();
        volume.setVolumeId(volumeId);
        volume.setRegion(REGION);
        volume.setState("in-use");
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setVolumeId(volumeId);
        attachment.setInstanceId(instanceId);
        attachment.setDevice(device);
        attachment.setState("attached");
        volume.getAttachments().add(attachment);
        return volume;
    }
}

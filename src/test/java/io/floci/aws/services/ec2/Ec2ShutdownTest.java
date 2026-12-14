package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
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

import java.nio.file.Path;
import java.util.Map;

import static io.floci.aws.testing.Ec2LifecycleFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2LifecycleFixtures.REGION;
import static io.floci.aws.testing.Ec2LifecycleFixtures.config;
import static io.floci.aws.testing.Ec2LifecycleFixtures.instance;
import static io.floci.aws.testing.Ec2LifecycleFixtures.persistedState;
import static io.floci.aws.testing.Ec2LifecycleFixtures.seed;
import static io.floci.aws.testing.Ec2LifecycleFixtures.seedVolumes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What Floci's shutdown does to the instances still running: each stops, unless EKS keeps its node running. */
class Ec2ShutdownTest {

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
    }

    /** A reset or nuke releases every loop device, so EC2 reports nothing for it to keep. */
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
        EmulatorConfig config = config(dir, false, true);
        when(config.services().eks().keepRunningOnShutdown()).thenReturn(eksKeepsRunning);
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
                mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage, null, null, volumeManager);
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

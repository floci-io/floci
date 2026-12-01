package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceOperator;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static io.floci.aws.testing.Ec2LifecycleFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2LifecycleFixtures.config;
import static io.floci.aws.testing.Ec2LifecycleFixtures.instance;
import static io.floci.aws.testing.Ec2LifecycleFixtures.persistedState;
import static io.floci.aws.testing.Ec2LifecycleFixtures.seed;
import static org.junit.jupiter.api.Assertions.assertEquals;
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

    /** A running EKS node (i-node) and a running plain instance (i-plain), with EKS's keep-running setting. */
    private Ec2Service service(boolean eksKeepsRunning, Ec2ContainerManager containers) {
        EmulatorConfig config = config(dir, false, true);
        when(config.services().eks().keepRunningOnShutdown()).thenReturn(eksKeepsRunning);
        Instance node = instance("i-node", InstanceState.running(), "c-node");
        node.setOperator(new InstanceOperator(true, ServicePrincipals.of("eks"), true));
        seed(config, ACCOUNT, node, instance("i-plain", InstanceState.running(), "c-plain"));
        return new Ec2Service(config, containers, mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class),
                mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), StorageFactories.open(config, "persistent"));
    }
}

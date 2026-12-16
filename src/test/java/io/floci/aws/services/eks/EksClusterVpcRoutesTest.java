package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** How {@link EksClusterManager#configureVpcRoutes} programs a cluster's server container. */
class EksClusterVpcRoutesTest {

    private static final String CONTAINER_ID = "container-id-123456789012345678901234567890";
    /** The Docker host, which the node must resolve. */
    private static final List<String> FLOCI_HOSTS = List.of("172.17.0.1");
    /** The test endpoint's host, {@link EksTestEndpoints#dockerHostEndpoint()}: guarded when the node resolves it. */
    private static final List<String> IF_RESOLVABLE = List.of("host.docker.internal");
    private static final String[] RECORD_REMOVAL = {"rm", "-f", EksVpcRouteProgramming.LEGACY_ROUTES_FILE};

    private EksClusterManager manager;
    private Ec2Service ec2;
    private SecurityGroupFirewallManager firewall;
    private Cluster cluster;
    private EmulatorConfig.EksServiceConfig eks;
    private ContainerBuilder containerBuilder;
    private DockerClient dockerClient;
    private ContainerLifecycleManager lifecycleManager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        DockerHostResolver dockerHost = Mockito.mock(DockerHostResolver.class);
        when(dockerHost.resolve()).thenReturn("172.17.0.1");
        EksClusterManagers.Mocked mocked = EksClusterManagers.mocked(CONTAINER_ID, dockerHost);
        manager = mocked.manager();
        eks = mocked.eks();
        containerBuilder = mocked.containerBuilder();
        dockerClient = mocked.dockerClient();
        lifecycleManager = mocked.lifecycleManager();
        ec2 = Mockito.mock(Ec2Service.class);
        manager.setEc2Service(ec2);
        firewall = Mockito.mock(SecurityGroupFirewallManager.class);
        // CDI's Instance shares its simple name with the EC2 model Instance imported above.
        manager.firewallManagerInstance = Mockito.mock(jakarta.enterprise.inject.Instance.class);
        when(manager.firewallManagerInstance.get()).thenReturn(firewall);
        when(firewall.runInNamespace(anyString(), anyString(), anyInt())).thenReturn(result(0, ""));
        doReturn(result(0, "")).when(manager).execInContainerForResult(eq(CONTAINER_ID), any(), anyInt());

        cluster = new Cluster();
        cluster.setName("demo");
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setVpcId("vpc-1");
        cluster.setResourcesVpcConfig(vpc);
        manager.startCluster(cluster);
    }

    @Test
    void aClusterWhoseNamespaceHoldsNoRoutesAndHasNoneDueRunsNothing() {
        found("");
        tables();

        manager.configureVpcRoutes(cluster, CONTAINER_ID);
        manager.configureVpcRoutes(cluster, CONTAINER_ID);

        verify(firewall, never()).runInNamespace(anyString(), anyString(), anyInt());
        verify(manager, times(1)).execInContainerForResult(eq(CONTAINER_ID), any(), anyInt());
    }

    @Test
    void routesAreProgrammedWithTheGuardAndAnEarlierFlocisRoutesAreDeletedOnce() {
        found("10.99.0.0/16\n");
        tables(throughInstance("10.100.0.0/16"));
        List<EksVpcRouteProgramming.VpcRouteEntry> due =
                List.of(new EksVpcRouteProgramming.VpcRouteEntry("10.100.0.0/16", "172.18.0.10"));

        manager.configureVpcRoutes(cluster, CONTAINER_ID);
        manager.configureVpcRoutes(cluster, CONTAINER_ID);

        verify(firewall).runInNamespace(CONTAINER_ID, EksVpcRouteProgramming.script(due,
                List.of("10.99.0.0/16", "10.100.0.0/16"), FLOCI_HOSTS, IF_RESOLVABLE), 30);
        verify(firewall).runInNamespace(CONTAINER_ID, EksVpcRouteProgramming.script(due, List.of(), FLOCI_HOSTS, IF_RESOLVABLE), 30);
        verify(manager, times(1)).execInContainerForResult(eq(CONTAINER_ID), eq(RECORD_REMOVAL), anyInt());
    }

    /**
     * A peered caller is judged by the routes the node holds: those of Floci's last programming that succeeded, in
     * the container the cluster runs in now. None before it, after a programming that fails (in its script or before
     * it), and once the container starts again.
     */
    @Test
    void theNodeHoldsTheRoutesOfItsLastProgrammingThatSucceededInItsContainer() {
        Cluster peered = startClusterWithArn();
        tables(throughInstance("10.100.0.0/16"));
        List<EksVpcRouteProgramming.VpcRouteEntry> due =
                List.of(new EksVpcRouteProgramming.VpcRouteEntry("10.100.0.0/16", "172.18.0.10"));
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "not programmed yet");
        ContainerExec.Result setIt = result(0, "set the route to 10.100.0.0/16\n");

        when(firewall.runInNamespace(anyString(), anyString(), anyInt())).thenReturn(result(3, ""));
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "the script failed");

        // A run whose output couldn't be read: nothing is known to be set.
        when(firewall.runInNamespace(anyString(), anyString(), anyInt()))
                .thenReturn(result(0, "(output unavailable: docker is down)"));
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(Optional.of(List.of()), manager.programmedVpcRoutes(peered), "output unavailable");

        when(firewall.runInNamespace(anyString(), anyString(), anyInt())).thenReturn(setIt);
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(Optional.of(due), manager.programmedVpcRoutes(peered));

        // A programming that fails before its script leaves none known, not the earlier ones.
        List<RouteTable> current = ec2.describeRouteTables("000000000000", "us-east-1", List.of(), Map.of());
        doThrow(new IllegalStateException("down")).when(ec2).describeRouteTables(any(), any(), anyList(), anyMap());
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "failed before its script");
        doReturn(current).when(ec2).describeRouteTables(any(), any(), anyList(), anyMap());
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(Optional.of(due), manager.programmedVpcRoutes(peered));

        // The container started again has a fresh namespace.
        manager.deferGuestSetup(CONTAINER_ID, true);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "its container started again");
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(Optional.of(due), manager.programmedVpcRoutes(peered), "programmed in the fresh namespace");
        // Started again while a programming ran in the namespace that is now gone.
        when(firewall.runInNamespace(anyString(), anyString(), anyInt())).thenAnswer(run -> {
            manager.deferGuestSetup(CONTAINER_ID, true);
            return setIt;
        });
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "started again during the run");
        when(firewall.runInNamespace(anyString(), anyString(), anyInt())).thenReturn(setIt);

        manager.configureVpcRoutes(peered, CONTAINER_ID);
        Cluster another = new Cluster();
        another.setArn("arn:aws:eks:us-east-1:000000000000:cluster/other");
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(another));
        when(eks.vpcRouteProgramming()).thenReturn(false);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "route programming off");
    }

    /** Of the routes due, the node holds those the script set: not one it left out or kept as the namespace's own. */
    @Test
    void theNodeHoldsOnlyTheRoutesTheScriptSet() {
        Cluster peered = startClusterWithArn();
        tables(throughInstance("10.100.0.0/16"), throughInstance("10.101.0.0/16"), throughInstance("10.102.0.0/16"));
        // As the script reports them (Ec2InstanceRoutesDockerNightlyIntegrationTest reads a real one).
        // As the runner returns it, stdout and stderr together.
        when(firewall.runInNamespace(anyString(), anyString(), anyInt())).thenReturn(result(0,
                "left out the route to 10.100.0.0/16: it covers an address the namespace reaches Floci at\n"
                        + "kept the route to 10.101.0.0/16 that is not Floci's\n"
                        + "set the route to 10.102.0.0/16\n"));

        manager.configureVpcRoutes(peered, CONTAINER_ID);

        assertEquals(Optional.of(List.of(new EksVpcRouteProgramming.VpcRouteEntry("10.102.0.0/16", "172.18.0.10"))),
                manager.programmedVpcRoutes(peered));
    }

    /**
     * A setup abandoned by a delete keeps the routes, as a delete that fails leaves the cluster running; a container
     * replaced and started again (a replacement rolled back) holds none of the routes programmed before.
     */
    @Test
    void routesProgrammedBeforeAContainerWasReplacedAreGoneOnceItStartsAgain() {
        Cluster peered = startClusterWithArn();
        tables(throughInstance("10.100.0.0/16"));
        when(firewall.runInNamespace(anyString(), anyString(), anyInt()))
                .thenReturn(result(0, "set the route to 10.100.0.0/16\n"));
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(1, manager.programmedVpcRoutes(peered).orElseThrow().size());

        // A delete abandons the setup first; if it fails, the cluster runs on with the routes it holds.
        manager.abandonGuestSetup(CONTAINER_ID, "its cluster was deleted");
        assertEquals(1, manager.programmedVpcRoutes(peered).orElseThrow().size(), "abandoned by a delete");
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(1, manager.programmedVpcRoutes(peered).orElseThrow().size(), "programmed after it");
        // Replaced, then adopted again as a replacement is rolled back: however often it starts again, no start takes
        // the number of the one the routes were programmed after.
        manager.abandonGuestSetup(CONTAINER_ID, "its container was replaced");
        manager.forgetContainerStart(CONTAINER_ID);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "replaced");
        for (int start = 1; start <= 3; start++) {
            manager.deferGuestSetup(CONTAINER_ID, true);
            assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "started again, " + start);
        }
    }

    /**
     * A delete forgets the node's routes from its stop on: even if it fails, they count again only once the node
     * starts again and is programmed.
     */
    @Test
    void aDeleteForgetsTheNodesRoutesEvenIfItFails() {
        Cluster peered = startClusterWithArn();
        tables(throughInstance("10.100.0.0/16"));
        when(firewall.runInNamespace(anyString(), anyString(), anyInt()))
                .thenReturn(result(0, "set the route to 10.100.0.0/16\n"));
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        doThrow(new IllegalStateException("stop refused")).when(lifecycleManager)
                .stopAndRemoveStrict(eq(CONTAINER_ID), any(), eq(5), eq(true));

        assertThrows(IllegalStateException.class, () -> manager.stopCluster(peered));

        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "the delete failed");
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "programmed after it");
        manager.deferGuestSetup(CONTAINER_ID, true);
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(1, manager.programmedVpcRoutes(peered).orElseThrow().size(), "started and programmed again");
    }

    /** A node that exits holds none of its routes, whether or not it is started again, until it is programmed again. */
    @Test
    void aNodeThatExitsHoldsNoneOfItsRoutes() {
        Cluster peered = startClusterWithArn();
        tables(throughInstance("10.100.0.0/16"));
        when(firewall.runInNamespace(anyString(), anyString(), anyInt()))
                .thenReturn(result(0, "set the route to 10.100.0.0/16\n"));
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        when(lifecycleManager.probeContainer(CONTAINER_ID)).thenReturn(ContainerLiveness.UNKNOWN);

        manager.restartExitedNode(new EksClusterManager.NodeExit(peered, CONTAINER_ID, 137));

        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "left stopped");
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "programmed while no start is known");
        manager.deferGuestSetup(CONTAINER_ID, true);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered), "started again, not programmed yet");
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(1, manager.programmedVpcRoutes(peered).orElseThrow().size(), "started and programmed again");
    }

    /**
     * A replacement stops the node before it detaches it from its VPC: from that stop on, its routes are no longer
     * counted, even when the replacement fails and so does its rollback, leaving the cluster on the stopped node.
     */
    @Test
    void aReplacementForgetsTheNodesRoutesWhenItStopsIt() throws Exception {
        Cluster peered = startClusterWithArn();
        tables(throughInstance("10.100.0.0/16"));
        when(firewall.runInNamespace(anyString(), anyString(), anyInt()))
                .thenReturn(result(0, "set the route to 10.100.0.0/16\n"));
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        assertEquals(1, manager.programmedVpcRoutes(peered).orElseThrow().size());
        when(dockerClient.stopContainerCmd(CONTAINER_ID).exec()).thenThrow(new RuntimeException("stop failed"));
        doThrow(new RuntimeException("remove failed")).when(lifecycleManager)
                .removeIfExistsStrict(eq(peered.getDockerName()), anyBoolean());

        assertThrows(IllegalStateException.class, () -> manager.restartForNodeCapacity(peered, null));

        assertEquals(CONTAINER_ID, peered.getContainerId());
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered));
    }

    /** A run in a container with no start known (one that failed to start, or was replaced) is recorded for none. */
    @Test
    void aRunInAContainerWithNoStartKnownIsNotRecorded() {
        Cluster peered = startClusterWithArn();
        tables(throughInstance("10.100.0.0/16"));
        when(firewall.runInNamespace(anyString(), anyString(), anyInt()))
                .thenReturn(result(0, "set the route to 10.100.0.0/16\n"));
        manager.forgetContainerStart(CONTAINER_ID);

        manager.configureVpcRoutes(peered, CONTAINER_ID);

        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered));
    }

    /** A run while the cluster has no container is recorded for none. */
    @Test
    void aRunWhileTheClusterHasNoContainerIsNotRecorded() {
        Cluster peered = startClusterWithArn();
        tables(throughInstance("10.100.0.0/16"));
        when(firewall.runInNamespace(anyString(), anyString(), anyInt()))
                .thenReturn(result(0, "set the route to 10.100.0.0/16\n"));
        peered.setContainerId(null);

        manager.configureVpcRoutes(peered, CONTAINER_ID);

        peered.setContainerId(CONTAINER_ID);
        assertEquals(Optional.empty(), manager.programmedVpcRoutes(peered));
    }

    /** A late run for a container the cluster no longer runs in leaves the current container's record as it is. */
    @Test
    void aRunForAnotherContainerLeavesTheRecordOfTheCurrentOne() {
        Cluster peered = startClusterWithArn();
        tables(throughInstance("10.100.0.0/16"));
        when(firewall.runInNamespace(anyString(), anyString(), anyInt()))
                .thenReturn(result(0, "set the route to 10.100.0.0/16\n"));
        manager.configureVpcRoutes(peered, CONTAINER_ID);
        Optional<List<EksVpcRouteProgramming.VpcRouteEntry>> programmed = manager.programmedVpcRoutes(peered);
        assertEquals(1, programmed.orElseThrow().size());
        doReturn(result(0, "")).when(manager).execInContainerForResult(eq("an-earlier-container"), any(), anyInt());

        when(firewall.runInNamespace(anyString(), anyString(), anyInt())).thenReturn(result(3, ""));
        manager.configureVpcRoutes(peered, "an-earlier-container");
        assertEquals(programmed, manager.programmedVpcRoutes(peered), "a failed run there");
        when(firewall.runInNamespace(anyString(), anyString(), anyInt())).thenReturn(result(0, ""));
        tables();
        manager.configureVpcRoutes(peered, "an-earlier-container");
        assertEquals(programmed, manager.programmedVpcRoutes(peered), "a run there that succeeded");
        manager.deferGuestSetup("an-earlier-container", true);
        assertEquals(programmed, manager.programmedVpcRoutes(peered), "that container started again");
    }

    @Test
    void aRunThatFailsLeavesTheRecordToBeReadAgain() {
        found("10.99.0.0/16\n");
        tables(throughInstance("10.100.0.0/16"));
        when(firewall.runInNamespace(anyString(), anyString(), anyInt())).thenReturn(result(3, ""));

        manager.configureVpcRoutes(cluster, CONTAINER_ID);
        manager.configureVpcRoutes(cluster, CONTAINER_ID);

        verify(firewall, times(2)).runInNamespace(CONTAINER_ID, EksVpcRouteProgramming.script(
                List.of(new EksVpcRouteProgramming.VpcRouteEntry("10.100.0.0/16", "172.18.0.10")),
                List.of("10.99.0.0/16", "10.100.0.0/16"), FLOCI_HOSTS, IF_RESOLVABLE), 30);
        verify(manager, never()).execInContainerForResult(eq(CONTAINER_ID), eq(RECORD_REMOVAL), anyInt());
    }

    @Test
    void aNodeWhoseResolversCantBeReadHasBothEndpointHostsAndTheDnsServerGuarded() {
        when(eks.embeddedDns()).thenReturn(true);
        when(containerBuilder.embeddedDnsServerIpReachableOn(any())).thenReturn(Optional.of("172.18.0.53"));
        when(dockerClient.inspectContainerCmd(CONTAINER_ID)).thenThrow(new IllegalStateException("docker is down"));
        found("");
        tables(throughInstance("10.100.0.0/16"));

        manager.configureVpcRoutes(cluster, CONTAINER_ID);

        // The test endpoint names no host with embedded DNS, which the guard fails closed on.
        verify(firewall).runInNamespace(CONTAINER_ID, EksVpcRouteProgramming.script(
                List.of(new EksVpcRouteProgramming.VpcRouteEntry("10.100.0.0/16", "172.18.0.10")),
                List.of("10.100.0.0/16"), List.of("172.17.0.1", "", "172.18.0.53"), IF_RESOLVABLE), 30);
    }

    @Test
    void theRecordIsReadWhenTheNamespacesRoutesCantBeListed() {
        doReturn(result(1, "10.99.0.0/16\n--floci-routes--\n")).when(manager).execInContainerForResult(
                eq(CONTAINER_ID), argThat(cmd -> cmd != null && cmd.length == 3 && cmd[2].contains("--floci-routes--")),
                anyInt());
        tables();

        manager.configureVpcRoutes(cluster, CONTAINER_ID);

        verify(firewall).runInNamespace(CONTAINER_ID,
                EksVpcRouteProgramming.script(List.of(), List.of("10.99.0.0/16"), FLOCI_HOSTS, IF_RESOLVABLE), 30);
    }

    @Test
    void routesAnEarlierRunOfFlociSetAreDeletedOnceNoneIsDue() {
        found("10.100.0.0/16 via 172.18.0.10 dev eth0 proto 252\n");
        tables();

        manager.configureVpcRoutes(cluster, CONTAINER_ID);
        manager.configureVpcRoutes(cluster, CONTAINER_ID);

        verify(firewall, times(1)).runInNamespace(CONTAINER_ID,
                EksVpcRouteProgramming.script(List.of(), List.of(), FLOCI_HOSTS, IF_RESOLVABLE), 30);
    }

    /** A running cluster with an ARN, which looks its route targets up in its own account, in {@link #CONTAINER_ID}. */
    private Cluster startClusterWithArn() {
        Cluster peered = new Cluster();
        peered.setName("peered");
        peered.setArn("arn:aws:eks:us-east-1:000000000000:cluster/peered");
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setVpcId("vpc-1");
        peered.setResourcesVpcConfig(vpc);
        manager.startCluster(peered);
        assertEquals(CONTAINER_ID, peered.getContainerId());
        found("");
        tables();
        Instance router = ec2.findInstanceById("i-router");
        when(ec2.findInstanceById("000000000000", "i-router")).thenReturn(router);
        return peered;
    }

    /** What the inspection finds: destinations from the record, or the namespace's routes with Floci's protocol. */
    private void found(String output) {
        String stdout = output.contains("proto 252") ? "--floci-routes--\n" + output : output + "--floci-routes--\n";
        doReturn(result(0, stdout)).when(manager).execInContainerForResult(eq(CONTAINER_ID),
                argThat(cmd -> cmd != null && cmd.length == 3 && cmd[2].contains("--floci-routes--")), anyInt());
    }

    private void tables(Route... routes) {
        RouteTable main = new RouteTable();
        main.setRouteTableId("rtb-main");
        main.setVpcId("vpc-1");
        RouteTableAssociation association = new RouteTableAssociation();
        association.setMain(true);
        main.setAssociations(List.of(association));
        main.setRoutes(List.of(routes));
        when(ec2.describeRouteTables(any(), any(), anyList(), anyMap())).thenReturn(List.of(main));
        Instance router = new Instance();
        router.setInstanceId("i-router");
        router.setContainerBridgeIp("172.18.0.10");
        when(ec2.findInstanceById("i-router")).thenReturn(router);
    }

    private static Route throughInstance(String destination) {
        Route route = new Route(destination, null, "CreateRoute");
        route.setInstanceId("i-router");
        return route;
    }

    private static ContainerExec.Result result(long exitCode, String stdout) {
        return new ContainerExec.Result(exitCode, stdout, "", false);
    }
}

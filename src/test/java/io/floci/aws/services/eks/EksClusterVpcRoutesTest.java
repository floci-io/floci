package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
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

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(config.storage()).thenReturn(Mockito.mock(EmulatorConfig.StorageConfig.class));
        when(services.eks()).thenReturn(eks);
        when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
        when(eks.apiServerBasePort()).thenReturn(6440);
        when(eks.apiServerMaxPort()).thenReturn(6499);
        when(eks.dockerNetwork()).thenReturn(Optional.empty());
        when(eks.endpointMode()).thenReturn("host");
        when(eks.vpcRouteProgramming()).thenReturn(true);

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(6440, 6499)).thenReturn(6443);
        dockerClient = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(lifecycleManager.create(any())).thenReturn(CONTAINER_ID);
        when(lifecycleManager.startCreated(any(), any())).thenReturn(new ContainerInfo(CONTAINER_ID, Map.of()));
        DockerHostResolver dockerHost = Mockito.mock(DockerHostResolver.class);
        when(dockerHost.resolve()).thenReturn("172.17.0.1");

        manager = Mockito.spy(EksClusterManagers.create(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerDetector.class), portAllocator, dockerHost,
                Mockito.mock(EcrRegistryManager.class), config, Mockito.mock(RegionResolver.class)));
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

        verify(firewall).runInNamespace(CONTAINER_ID,
                EksVpcRouteProgramming.script(due, List.of("10.99.0.0/16"), FLOCI_HOSTS, IF_RESOLVABLE), 30);
        verify(firewall).runInNamespace(CONTAINER_ID, EksVpcRouteProgramming.script(due, List.of(), FLOCI_HOSTS, IF_RESOLVABLE), 30);
        verify(manager, times(1)).execInContainerForResult(eq(CONTAINER_ID), eq(RECORD_REMOVAL), anyInt());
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
                List.of("10.99.0.0/16"), FLOCI_HOSTS, IF_RESOLVABLE), 30);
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
                List.of(new EksVpcRouteProgramming.VpcRouteEntry("10.100.0.0/16", "172.18.0.10")), List.of(),
                List.of("172.17.0.1", "", "172.18.0.53"), IF_RESOLVABLE), 30);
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

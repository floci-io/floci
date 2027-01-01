package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.UserDataPipeline;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcRouters;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcPeeringConnection;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.BlockStorage;
import io.floci.aws.services.eks.model.CertificateAuthority;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.ClusterOidcKey;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.aws.services.eks.model.CreateFargateProfileRequest;
import io.floci.aws.services.eks.model.CreateNodeGroupRequest;
import io.floci.aws.services.eks.model.ElasticLoadBalancing;
import io.floci.aws.services.eks.model.EncryptionConfig;
import io.floci.aws.services.eks.model.FargateProfile;
import io.floci.aws.services.eks.model.FargateProfileStatus;
import io.floci.aws.services.eks.model.KubernetesNetworkConfig;
import io.floci.aws.services.eks.model.KubernetesPolicyRule;
import io.floci.aws.services.eks.model.LogSetup;
import io.floci.aws.services.eks.model.Logging;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.NodegroupScalingConfig;
import io.floci.aws.services.eks.model.NodegroupStatus;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.eks.model.Provider;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateClusterConfigRequest;
import io.floci.aws.services.eks.model.UpdateClusterVersionRequest;
import io.floci.aws.services.eks.model.UpdateParam;
import io.floci.aws.services.eks.model.UpgradePolicy;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrTerminated;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EksServiceTest {

    private EksService eksService;
    private StorageFactory storageFactory;
    private RegionResolver regionResolver;
    private Ec2Service ec2Service;

    @BeforeEach
    void setUp() {
        storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return AccountAwareStorageBackend.inMemory("000000000000");
            }
        };

        EmulatorConfig config = testConfig();
        EksClusterManager clusterManager = null;
        ec2Service = realEc2Service();
        ec2Service.createLaunchTemplate("us-east-1", "my-node-launch-template",
                new LaunchTemplateData(), null, null);
        ec2Service.createLaunchTemplateVersion("us-east-1", null, "my-node-launch-template",
                "1", new LaunchTemplateData());
        ec2Service.createLaunchTemplateVersion("us-east-1", null, "my-node-launch-template",
                "2", new LaunchTemplateData());
        regionResolver = new RegionResolver("us-east-1", "000000000000");
        eksService = new EksService(storageFactory, config, regionResolver, clusterManager, ec2Service,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class));
    }

    private EmulatorConfig testConfig() {
        return testConfig(true);
    }

    private EmulatorConfig testConfig(boolean mock) {
        return testConfig(mock, false);
    }

    private EmulatorConfig testConfig(boolean mock, boolean keepRunningOnShutdown) {
        EmulatorConfig.EksServiceConfig eksConfig = proxy(EmulatorConfig.EksServiceConfig.class,
                (proxy, method, args) -> switch (method.getName()) {
                    case "enabled" -> true;
                    case "mock" -> mock;
                    case "keepRunningOnShutdown" -> keepRunningOnShutdown;
                    case "apiServerBasePort" -> 6500;
                    default -> defaultValue(method);
                });
        EmulatorConfig.ServicesConfig servicesConfig = proxy(EmulatorConfig.ServicesConfig.class,
                (proxy, method, args) -> switch (method.getName()) {
                    case "eks" -> eksConfig;
                    default -> defaultValue(method);
                });
        return proxy(EmulatorConfig.class, (proxy, method, args) -> switch (method.getName()) {
            case "services" -> servicesConfig;
            case "defaultRegion" -> "us-east-1";
            case "defaultAccountId" -> "000000000000";
            default -> defaultValue(method);
        });
    }

    @SuppressWarnings("unchecked")
    private <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "toString" -> type.getSimpleName() + "TestProxy";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> method.invoke(this, args);
                };
            }
            return handler.invoke(proxy, method, args);
        });
    }

    private Object defaultValue(Method method) {
        Class<?> returnType = method.getReturnType();
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == Optional.class) {
            return Optional.empty();
        }
        if (returnType == String.class) {
            return "";
        }
        return null;
    }

    private Ec2Service realEc2Service() {
        return realEc2Service(new HashMap<>());
    }

    private Ec2Service realEc2Service(Map<String, AccountAwareStorageBackend<?>> stores) {
        EmulatorConfig ec2Config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2ServiceConfig = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(ec2Config.defaultAccountId()).thenReturn("000000000000");
        when(ec2Config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2ServiceConfig);
        when(ec2ServiceConfig.mock()).thenReturn(true);
        when(ec2ServiceConfig.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);

        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                AccountAwareStorageBackend<V> store = AccountAwareStorageBackend.inMemory("000000000000");
                stores.put(fileName, store);
                return store;
            }
        };

        return new Ec2Service(ec2Config, mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class),
                mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storageFactory);
    }

    private void createTestCluster(String name) {
        CreateClusterRequest clusterRequest = new CreateClusterRequest();
        clusterRequest.setName(name);
        clusterRequest.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        eksService.createCluster(clusterRequest);
    }

    /**
     * A caller in a VPC peered with the cluster's is given the private endpoint only while the routes Floci programs
     * carry its traffic to the node and back: the caller is an EC2 instance whose most specific route to the node goes
     * to a peering connection's router, and the node's most specific route back, from the tables of every subnet of
     * the cluster, goes to the same connection's router on the cluster's VPC network.
     */
    @Test
    void aPeeredCallerReachesTheNodeOnlyWhileBothWaysRouteThroughTheSameConnection() {
        String region = "us-east-1";
        String account = "000000000000";
        Ec2Service ec2 = spy(realEc2Service());
        EksClusterManager nodes = mock(EksClusterManager.class);
        EksService service = routedService(ec2, nodes);
        Vpc clusterVpc = ec2.createVpc(region, "10.70.0.0/16", false);
        Vpc callerVpc = ec2.createVpc(region, "10.71.0.0/16", false);
        Subnet nodeSubnet = ec2.createSubnet(region, clusterVpc.getVpcId(), "10.70.1.0/24", "us-east-1a");
        Subnet otherClusterSubnet = ec2.createSubnet(region, clusterVpc.getVpcId(), "10.70.2.0/24", "us-east-1b");
        RouteTable nodeTable = ec2.createRouteTable(region, clusterVpc.getVpcId());
        ec2.associateRouteTable(region, nodeTable.getRouteTableId(), nodeSubnet.getSubnetId());
        RouteTable otherTable = ec2.createRouteTable(region, clusterVpc.getVpcId());
        ec2.associateRouteTable(region, otherTable.getRouteTableId(), otherClusterSubnet.getSubnetId());
        VpcPeeringConnection pcx = ec2.createVpcPeeringConnection(region, callerVpc.getVpcId(),
                clusterVpc.getVpcId(), null, null, List.of());
        String pcxId = pcx.getVpcPeeringConnectionId();
        ec2.acceptVpcPeeringConnection(region, pcxId);
        // The connection's router is a container; its address on each VPC's network is given here.
        doReturn(Optional.of("10.71.255.2")).when(ec2)
                .vpcPeeringRouterAddress(pcxId, account, region, callerVpc.getVpcId());
        doReturn(Optional.of("10.70.255.2")).when(ec2)
                .vpcPeeringRouterAddress(pcxId, account, region, clusterVpc.getVpcId());

        Cluster cluster = clusterWithNode("peered", clusterVpc, "10.70.1.10", nodeSubnet, otherClusterSubnet);
        ClientVpc caller = new ClientVpc(account, region, callerVpc.getVpcId());
        String callerAddress = "172.17.0.9";
        VpcRoutes.Entry toTheCluster = new VpcRoutes.Entry("10.70.0.0/16", "10.71.255.2", null, true);

        // The routes the node holds: none back to the caller's VPC yet.
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of()));
        // No instance there: an ECS task or anything else Floci programs no routes for.
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        // The instance calls Floci from its bridge address; over the tunnel the node sees its VPC address.
        Instance instance = callerInstance(ec2, caller, callerAddress, "i-peered", "10.71.1.20");
        doReturn(Optional.of(List.of(toTheCluster))).when(ec2).programmedRoutesOf(instance);
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress), "no route back");

        // A route back to the bridge address the instance called from wouldn't carry its traffic.
        ec2.createRoute(region, otherTable.getRouteTableId(), "10.71.0.0/16", null, null, null, null, null, pcxId);
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of(
                new EksVpcRouteProgramming.VpcRouteEntry("172.17.0.0/16", "10.70.255.2", true))));
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        // Judged by the routes the node holds, not the tables: the node holds the route back.
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of(
                new EksVpcRouteProgramming.VpcRouteEntry("10.71.0.0/16", "10.70.255.2", true))));
        assertTrue(service.reachesNodeThroughRouter(cluster, caller, callerAddress));

        // Not while the node holds no programmed routes (not programmed yet, or programming off).
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.empty());
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of(
                new EksVpcRouteProgramming.VpcRouteEntry("10.71.0.0/16", "10.70.255.2", true))));

        // A more specific route of the caller's to something else, or a blackhole, wins.
        doReturn(Optional.of(List.of(toTheCluster, new VpcRoutes.Entry("10.70.1.0/24", "10.71.0.5", "i-nat"))))
                .when(ec2).programmedRoutesOf(instance);
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        doReturn(Optional.of(List.of(new VpcRoutes.Entry("10.70.0.0/16", null, null)))).when(ec2).programmedRoutesOf(instance);
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));

        // A tunnel to a router that isn't this connection's on the caller's network.
        doReturn(Optional.of(List.of(new VpcRoutes.Entry("10.70.0.0/16", "10.71.255.9", null, true)))).when(ec2).programmedRoutesOf(instance);
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));

        // Another Region, or the cluster's own VPC, is not a peered caller.
        doReturn(Optional.of(List.of(toTheCluster))).when(ec2).programmedRoutesOf(instance);
        assertTrue(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        assertFalse(service.reachesNodeThroughRouter(cluster,
                new ClientVpc(account, "us-west-2", callerVpc.getVpcId()), callerAddress));
        assertFalse(service.reachesNodeThroughRouter(cluster,
                new ClientVpc(account, region, clusterVpc.getVpcId()), callerAddress));

        // A connection whose router isn't on the cluster's network: the node's tunnel isn't to it.
        doReturn(Optional.empty()).when(ec2).vpcPeeringRouterAddress(pcxId, account, region, clusterVpc.getVpcId());
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        // A blackhole back.
        doReturn(Optional.of("10.70.255.2")).when(ec2)
                .vpcPeeringRouterAddress(pcxId, account, region, clusterVpc.getVpcId());
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of(
                new EksVpcRouteProgramming.VpcRouteEntry("10.71.0.0/16", null, true))));
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));

        // A connection deleted, whose router is still there until its removal runs: its tunnel is about to go.
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of(
                new EksVpcRouteProgramming.VpcRouteEntry("10.71.0.0/16", "10.70.255.2", true))));
        assertTrue(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        ec2.deleteVpcPeeringConnection(region, pcxId);
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
    }

    /**
     * A caller whose VPC reaches the cluster's through a transit gateway is given the private endpoint only while
     * both ways go through the gateway's router: the instance's route to the node and the node's route back go to the
     * router's tunnels on their VPCs' networks, a route of the cluster's VPC goes to the gateway, and the gateway's
     * route tables carry the instance's traffic to the node and the node's back.
     */
    @Test
    void aCallerReachesTheNodeThroughATransitGatewayOnlyWhileItsRouteTablesCarryBothWays() {
        String region = "us-east-1";
        String account = "000000000000";
        Ec2Service ec2 = spy(realEc2Service());
        EksClusterManager nodes = mock(EksClusterManager.class);
        EksService service = routedService(ec2, nodes);
        Vpc clusterVpc = ec2.createVpc(region, "10.72.0.0/16", false);
        Vpc callerVpc = ec2.createVpc(region, "10.73.0.0/16", false);
        Subnet nodeSubnet = ec2.createSubnet(region, clusterVpc.getVpcId(), "10.72.1.0/24", "us-east-1a");
        Subnet callerSubnet = ec2.createSubnet(region, callerVpc.getVpcId(), "10.73.1.0/24", "us-east-1a");
        RouteTable nodeTable = ec2.createRouteTable(region, clusterVpc.getVpcId());
        ec2.associateRouteTable(region, nodeTable.getRouteTableId(), nodeSubnet.getSubnetId());
        String gateway = ec2.createTransitGateway(region, "hub", null, List.of()).getTransitGatewayId();
        ec2.createTransitGatewayVpcAttachment(region, gateway, clusterVpc.getVpcId(),
                List.of(nodeSubnet.getSubnetId()), null, List.of());
        ec2.createTransitGatewayVpcAttachment(region, gateway, callerVpc.getVpcId(),
                List.of(callerSubnet.getSubnetId()), null, List.of());
        // The gateway's router is a container; its address on each VPC's network is given here.
        doReturn(Optional.of("10.73.255.2")).when(ec2)
                .transitGatewayRouterAddress(gateway, account, region, callerVpc.getVpcId());
        doReturn(Optional.of("10.72.255.2")).when(ec2)
                .transitGatewayRouterAddress(gateway, account, region, clusterVpc.getVpcId());
        VpcRouters.Side callerSide = new VpcRouters.Side(account, region, callerVpc.getVpcId());
        VpcRouters.Side clusterSide = new VpcRouters.Side(account, region, clusterVpc.getVpcId());
        // Asked about the instance's own address and the node's, both ways at once.
        long instanceAddress = Cidr4.parse("10.73.1.20/32").orElseThrow().network();
        long nodeAddress = Cidr4.parse("10.72.1.10/32").orElseThrow().network();
        doReturn(true).when(ec2).transitGatewayCarriesBothWays(gateway, callerSide, instanceAddress, clusterSide,
                nodeAddress);

        Cluster cluster = clusterWithNode("hub-spoke", clusterVpc, "10.72.1.10", nodeSubnet);
        ClientVpc caller = new ClientVpc(account, region, callerVpc.getVpcId());
        String callerAddress = "172.17.0.9";
        Instance instance = callerInstance(ec2, caller, callerAddress, "i-spoke", "10.73.1.20");
        doReturn(Optional.of(List.of(new VpcRoutes.Entry("10.72.0.0/16", "10.73.255.2", null, true))))
                .when(ec2).programmedRoutesOf(instance);
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of(
                new EksVpcRouteProgramming.VpcRouteEntry("10.73.0.0/16", "10.72.255.2", true))));

        // No route of the cluster's VPC goes to the gateway yet.
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        ec2.createRoute(region, nodeTable.getRouteTableId(), "10.73.0.0/16", null, null, null, null, null, null, null,
                null, gateway);
        assertTrue(service.reachesNodeThroughRouter(cluster, caller, callerAddress));

        // The gateway's route tables don't carry both ways: the instance's traffic to the node, but not the node's
        // back, say.
        doReturn(false).when(ec2).transitGatewayCarriesBothWays(gateway, callerSide, instanceAddress, clusterSide,
                nodeAddress);
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        doReturn(true).when(ec2).transitGatewayCarriesBothWays(gateway, callerSide, instanceAddress, clusterSide,
                nodeAddress);

        // The instance's tunnel goes to another router on its network.
        doReturn(Optional.of(List.of(new VpcRoutes.Entry("10.72.0.0/16", "10.73.255.9", null, true))))
                .when(ec2).programmedRoutesOf(instance);
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        doReturn(Optional.of(List.of(new VpcRoutes.Entry("10.72.0.0/16", "10.73.255.2", null, true))))
                .when(ec2).programmedRoutesOf(instance);

        // The gateway's router isn't on the cluster's VPC's network: the node's tunnel isn't to it.
        doReturn(Optional.empty()).when(ec2)
                .transitGatewayRouterAddress(gateway, account, region, clusterVpc.getVpcId());
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
    }

    /**
     * A caller in another Region whose VPC is attached to a transit gateway peered with the cluster's VPC's gateway is
     * given the private endpoint only while both ways go over the peering: the instance's route to the node goes to
     * its gateway's router, the node's route back to the cluster's gateway's, a route of each VPC goes to its gateway,
     * the two gateways' peering attachment is available, and their route tables carry the traffic over it both ways.
     */
    @Test
    void aCallerReachesTheNodeThroughTwoPeeredTransitGatewaysOnlyWhileTheirRouteTablesCarryBothWays() {
        String region = "us-east-1";
        String callerRegion = "eu-west-1";
        String account = "000000000000";
        Ec2Service ec2 = spy(realEc2Service());
        EksClusterManager nodes = mock(EksClusterManager.class);
        EksService service = routedService(ec2, nodes);
        Vpc clusterVpc = ec2.createVpc(region, "10.74.0.0/16", false);
        Vpc callerVpc = ec2.createVpc(callerRegion, "10.75.0.0/16", false);
        Subnet nodeSubnet = ec2.createSubnet(region, clusterVpc.getVpcId(), "10.74.1.0/24", "us-east-1a");
        Subnet callerSubnet = ec2.createSubnet(callerRegion, callerVpc.getVpcId(), "10.75.1.0/24", "eu-west-1a");
        RouteTable nodeTable = ec2.createRouteTable(region, clusterVpc.getVpcId());
        ec2.associateRouteTable(region, nodeTable.getRouteTableId(), nodeSubnet.getSubnetId());
        RouteTable callerTable = ec2.createRouteTable(callerRegion, callerVpc.getVpcId());
        ec2.associateRouteTable(callerRegion, callerTable.getRouteTableId(), callerSubnet.getSubnetId());
        String clusterGateway = ec2.createTransitGateway(region, "spoke", null, List.of()).getTransitGatewayId();
        String callerGateway = ec2.createTransitGateway(callerRegion, "hub", null, List.of()).getTransitGatewayId();
        ec2.createTransitGatewayVpcAttachment(region, clusterGateway, clusterVpc.getVpcId(),
                List.of(nodeSubnet.getSubnetId()), null, List.of());
        ec2.createTransitGatewayVpcAttachment(callerRegion, callerGateway, callerVpc.getVpcId(),
                List.of(callerSubnet.getSubnetId()), null, List.of());
        ec2.createRoute(region, nodeTable.getRouteTableId(), "10.75.0.0/16", null, null, null, null, null, null, null,
                null, clusterGateway);
        ec2.createRoute(callerRegion, callerTable.getRouteTableId(), "10.74.0.0/16", null, null, null, null, null,
                null, null, null, callerGateway);
        // Each gateway's router is a container; its address on its VPC's network is given here.
        doReturn(Optional.of("10.75.255.2")).when(ec2)
                .transitGatewayRouterAddress(callerGateway, account, callerRegion, callerVpc.getVpcId());
        doReturn(Optional.of("10.74.255.2")).when(ec2)
                .transitGatewayRouterAddress(clusterGateway, account, region, clusterVpc.getVpcId());
        VpcRouters.Side callerSide = new VpcRouters.Side(account, callerRegion, callerVpc.getVpcId());
        VpcRouters.Side clusterSide = new VpcRouters.Side(account, region, clusterVpc.getVpcId());
        long instanceAddress = Cidr4.parse("10.75.1.20/32").orElseThrow().network();
        long nodeAddress = Cidr4.parse("10.74.1.10/32").orElseThrow().network();

        Cluster cluster = clusterWithNode("peered-gateways", clusterVpc, "10.74.1.10", nodeSubnet);
        ClientVpc caller = new ClientVpc(account, callerRegion, callerVpc.getVpcId());
        String callerAddress = "172.17.0.9";
        Instance instance = callerInstance(ec2, caller, callerAddress, "i-hub", "10.75.1.20");
        doReturn(Optional.of(List.of(new VpcRoutes.Entry("10.74.0.0/16", "10.75.255.2", null, true))))
                .when(ec2).programmedRoutesOf(instance);
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of(
                new EksVpcRouteProgramming.VpcRouteEntry("10.75.0.0/16", "10.74.255.2", true))));

        // The gateways aren't peered yet.
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        String peering = ec2.createTransitGatewayPeeringAttachment(callerRegion, callerGateway, clusterGateway,
                account, region, null, List.of()).getTransitGatewayAttachmentId();
        doReturn(true).when(ec2).transitGatewayCarriesBothWaysOverPeering(callerGateway, callerSide,
                instanceAddress, peering, clusterGateway, clusterSide, nodeAddress);
        // Only once the peering is accepted.
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        ec2.acceptTransitGatewayPeeringAttachment(region, peering);
        assertTrue(service.reachesNodeThroughRouter(cluster, caller, callerAddress));

        // The gateways' route tables don't carry both ways over the peering.
        doReturn(false).when(ec2).transitGatewayCarriesBothWaysOverPeering(callerGateway, callerSide,
                instanceAddress, peering, clusterGateway, clusterSide, nodeAddress);
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        doReturn(true).when(ec2).transitGatewayCarriesBothWaysOverPeering(callerGateway, callerSide,
                instanceAddress, peering, clusterGateway, clusterSide, nodeAddress);

        // The node's tunnel back goes to another router on its network.
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of(
                new EksVpcRouteProgramming.VpcRouteEntry("10.75.0.0/16", "10.74.255.9", true))));
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
        when(nodes.programmedVpcRoutes(cluster)).thenReturn(Optional.of(List.of(
                new EksVpcRouteProgramming.VpcRouteEntry("10.75.0.0/16", "10.74.255.2", true))));

        // The peering deleted.
        ec2.deleteTransitGatewayPeeringAttachment(region, peering);
        assertFalse(service.reachesNodeThroughRouter(cluster, caller, callerAddress));
    }

    /** A service on {@code ec2} whose cluster nodes are {@code nodes}, to ask which callers reach a node. */
    private EksService routedService(Ec2Service ec2, EksClusterManager nodes) {
        return new EksService(storageFactory, testConfig(), regionResolver, nodes, ec2,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class));
    }

    /** A cluster {@code name} in {@code vpc} on {@code subnets}, whose node is at {@code nodeAddress} in the first. */
    private static Cluster clusterWithNode(String name, Vpc vpc, String nodeAddress, Subnet... subnets) {
        Cluster cluster = new Cluster();
        cluster.setName(name);
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/" + name);
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setVpcId(vpc.getVpcId());
        vpcConfig.setSubnetIds(Arrays.stream(subnets).map(Subnet::getSubnetId).toList());
        cluster.setResourcesVpcConfig(vpcConfig);
        cluster.setNodePrivateIp(nodeAddress);
        cluster.setNodeSubnetId(subnets[0].getSubnetId());
        return cluster;
    }

    /**
     * The instance {@code instanceId} at {@code vpcAddress} in the caller's VPC, which {@code ec2} finds there when
     * it calls Floci from {@code callerAddress}.
     */
    private static Instance callerInstance(Ec2Service ec2, ClientVpc caller, String callerAddress, String instanceId,
                                           String vpcAddress) {
        Instance instance = new Instance();
        instance.setInstanceId(instanceId);
        instance.setPrivateIpAddress(vpcAddress);
        doReturn(Optional.of(instance)).when(ec2)
                .instanceAt(caller.accountId(), caller.region(), caller.vpcId(), callerAddress);
        return instance;
    }

    /** A service whose requests are in {@code region}, sharing the EC2 service of {@link #eksService}. */
    private EksService serviceInRegion(String region) {
        return new EksService(storageFactory, testConfig(), new RegionResolver(region, "000000000000"), null,
                ec2Service, new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class));
    }

    private CreateNodeGroupRequest nodeGroupRequest(String name) {
        CreateNodeGroupRequest request = new CreateNodeGroupRequest();
        request.setNodegroupName(name);
        request.setNodeRole("arn:aws:iam::000000000000:role/role-name");
        request.setSubnets(List.of("subnet-0e2907431c9988b72", "subnet-04ad87f71c6e5ab4d"));
        return request;
    }

    private CreateFargateProfileRequest fargateProfileRequest(String name) {
        FargateProfile.Selector selector = new FargateProfile.Selector();
        selector.setNamespace("default");
        selector.setLabels(Map.of("app", "api"));

        CreateFargateProfileRequest request = new CreateFargateProfileRequest();
        request.setFargateProfileName(name);
        request.setPodExecutionRoleArn("arn:aws:iam::000000000000:role/eks-fargate-role");
        request.setSubnets(List.of("subnet-0e2907431c9988b72", "subnet-04ad87f71c6e5ab4d"));
        request.setSelectors(List.of(selector));
        return request;
    }

    @Test
    void createCluster() {
        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("test-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setVersion("1.29");

        Cluster cluster = eksService.createCluster(req);

        assertNotNull(cluster);
        assertEquals("test-cluster", cluster.getName());
        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
        assertTrue(cluster.getArn().contains("test-cluster"));
        assertEquals("1.29", cluster.getVersion());
        assertNotNull(cluster.getCreatedAt());
    }

    @Test
    void createClusterAssignsOidcIssuerAndKey() {
        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("oidc-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");

        Cluster cluster = eksService.createCluster(req);

        assertNotNull(cluster.getIdentity());
        assertNotNull(cluster.getIdentity().getOidc());
        assertTrue(cluster.getIdentity().getOidc().getIssuer()
                .matches("https://oidc\\.eks\\.us-east-1\\.amazonaws\\.com/id/[A-F0-9]{32}"));
    }

    @Test
    void initBackfillsOidcIdentityForClustersPersistedBeforeIrsaSupport() {
        // A cluster restored from storage without an identity — what an upgrade looks like — must
        // gain an issuer and key on startup, or minting and the JWKS routes stay broken for it.
        StorageBackend<String, Cluster> clusterStore = new InMemoryStorage<>();
        StorageBackend<String, ClusterOidcKey> keyStore = new InMemoryStorage<>();

        Cluster legacy = new Cluster();
        legacy.setName("legacy-cluster");
        legacy.setStatus(ClusterStatus.ACTIVE);
        clusterStore.put("legacy-cluster", legacy);
        assertNull(legacy.getIdentity());

        EksOidcService oidcService = new EksOidcService(
                fixedStorageFactory(keyStore), JacksonConfig.jsonMapper());
        EksService restarted = new EksService(fixedStorageFactory(clusterStore), testConfig(),
                new RegionResolver("us-east-1", "000000000000"), null, null, oidcService,
                mock(EksAccessEntryService.class), mock(EksPodIdentityAssociationService.class));
        restarted.init();

        Cluster migrated = restarted.describeCluster("legacy-cluster");
        assertNotNull(migrated.getIdentity());
        String issuer = migrated.getIdentity().getOidc().getIssuer();
        assertTrue(issuer.matches("https://oidc\\.eks\\.us-east-1\\.amazonaws\\.com/id/[A-F0-9]{32}"));
        assertTrue(oidcService.findVerificationKey(issuer).isPresent());
    }

    @Test
    void reportingAClusterWithNoModeOrLoggingDefaultsTheResponseNotTheStoredRecord() {
        Cluster stored = new Cluster();
        stored.setName("old-cluster");
        stored.setResourcesVpcConfig(new ResourcesVpcConfig());

        Cluster shown = EksService.withReportedDefaults(stored);

        assertEquals("AWS_MANAGED", shown.getResourcesVpcConfig().getControlPlaneEgressMode());
        assertNotNull(shown.getLogging());
        assertNull(stored.getResourcesVpcConfig().getControlPlaneEgressMode());
        assertNull(stored.getLogging());
    }

    @Test
    void initBackfillsTheOidcIssuerInTheClustersOwnRegion() {
        StorageBackend<String, Cluster> clusterStore = new InMemoryStorage<>();
        StorageBackend<String, ClusterOidcKey> keyStore = new InMemoryStorage<>();

        Cluster legacy = new Cluster();
        legacy.setName("eu-legacy-cluster");
        legacy.setArn("arn:aws:eks:eu-west-1:000000000000:cluster/eu-legacy-cluster");
        legacy.setStatus(ClusterStatus.ACTIVE);
        clusterStore.put("eu-legacy-cluster", legacy);

        EksOidcService oidcService = new EksOidcService(
                fixedStorageFactory(keyStore), JacksonConfig.jsonMapper());
        EksService restarted = new EksService(fixedStorageFactory(clusterStore), testConfig(),
                new RegionResolver("us-east-1", "000000000000"), null, null, oidcService,
                mock(EksAccessEntryService.class), mock(EksPodIdentityAssociationService.class));
        restarted.init();

        // Migrated onto the key of the Region its ARN names.
        String issuer = restarted.findAuthenticationCluster("000000000000", "eu-west-1", "eu-legacy-cluster")
                .orElseThrow().getIdentity().getOidc().getIssuer();
        assertTrue(issuer.startsWith("https://oidc.eks.eu-west-1.amazonaws.com/id/"), issuer);
    }

    @Test
    void initLeavesAnExistingOidcIssuerUnchanged() {
        StorageBackend<String, Cluster> clusterStore = new InMemoryStorage<>();
        StorageBackend<String, ClusterOidcKey> keyStore = new InMemoryStorage<>();

        String issuer = "https://oidc.eks.us-east-1.amazonaws.com/id/ABCDEF0123456789ABCDEF0123456789";
        Cluster existing = new Cluster();
        existing.setName("existing-cluster");
        existing.setIdentity(new ClusterIdentity(new OidcIdentity(issuer)));
        clusterStore.put("existing-cluster", existing);

        EksOidcService oidcService = new EksOidcService(
                fixedStorageFactory(keyStore), JacksonConfig.jsonMapper());
        EksService restarted = new EksService(fixedStorageFactory(clusterStore), testConfig(),
                new RegionResolver("us-east-1", "000000000000"), null, null, oidcService, mock(EksAccessEntryService.class));
        restarted.init();

        // The issuer a trust policy was written against must survive a restart, and its key must
        // be present so previously minted tokens still verify.
        assertEquals(issuer,
                restarted.describeCluster("existing-cluster").getIdentity().getOidc().getIssuer());
        assertTrue(oidcService.findVerificationKey(issuer).isPresent());
    }

    @Test
    void initBackfillsUnderTheOwningAccountNotTheDefault() {
        // Startup has no request context, so the account-scoped put() resolves to the default
        // account. A cluster owned by another account must still be migrated in place, or the owner
        // keeps an issuer-less record while a duplicate appears under the default account. The
        // record itself carries no accountId (it is @JsonIgnore, dropped on reload) — the owner
        // can only come from the storage key.
        String otherAccount = "999999999999";
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        StorageBackend<String, ClusterOidcKey> rawKeys = new InMemoryStorage<>();
        var clusterStore = new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        var keyStore = new AccountAwareStorageBackend<>(rawKeys, null, "000000000000");

        Cluster legacy = new Cluster();
        legacy.setName("legacy-cluster");
        legacy.setStatus(ClusterStatus.ACTIVE);
        clusterStore.putForAccount(otherAccount, "legacy-cluster", legacy);

        EksOidcService oidcService = new EksOidcService(
                fixedStorageFactory(keyStore), JacksonConfig.jsonMapper());
        new EksService(fixedStorageFactory(clusterStore), testConfig(),
                new RegionResolver("us-east-1", "000000000000"), null, null, oidcService, mock(EksAccessEntryService.class)).init();

        Cluster migrated = clusterStore.getForAccount(otherAccount, "us-east-1::legacy-cluster").orElseThrow();
        String issuer = migrated.getIdentity().getOidc().getIssuer();
        assertNotNull(issuer);
        // The owner rehydrated from the storage key sticks to the record for later puts.
        assertEquals(otherAccount, migrated.getAccountId());
        // No duplicate stranded under the default account.
        assertTrue(clusterStore.getForAccount("000000000000", "us-east-1::legacy-cluster").isEmpty());
        assertTrue(clusterStore.getForAccount(otherAccount, "legacy-cluster").isEmpty());
        // The signing key is stored under the owner too, and is still resolvable by issuer.
        assertTrue(keyStore.getForAccount(otherAccount, "us-east-1::legacy-cluster").isPresent());
        assertTrue(oidcService.findVerificationKey(issuer).isPresent());
    }

    @Test
    void turningAutoModeOnGivesTheRunningNodeBlockStorageAndPodIdentityAndReplacesItForLoadBalancingAndAPoolChangeDoesNone() {
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore = new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        Cluster running = new Cluster();
        running.setName("auto-running");
        running.setArn("arn:aws:eks:us-east-1:000000000000:cluster/auto-running");
        running.setStatus(ClusterStatus.ACTIVE);
        running.setContainerId("k3s-auto-running");
        running.setKubernetesNetworkConfig(new KubernetesNetworkConfig());
        clusterStore.putForAccount("000000000000", EksService.clusterKey("us-east-1", "auto-running"), running);
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        when(clusterManager.replaceNodeForServiceLb(any())).thenReturn(true);
        EksAddonService addons = mock(EksAddonService.class);
        when(addons.recordUpdate(any(), anyString(), any(), any(), any()))
                .thenReturn(new Update("u", "Successful", "AutoModeUpdate", List.of(), 0, List.of()));
        EksService service = new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), addons);
        KubernetesNetworkConfig loadBalancing = new KubernetesNetworkConfig();
        loadBalancing.setElasticLoadBalancing(new ElasticLoadBalancing(true));
        String nodeRole = "arn:aws:iam::000000000000:role/eks-auto-node";

        service.updateClusterConfig("auto-running", new UpdateClusterConfigRequest(null, null, null, null, null,
                new ComputeConfig(true, List.of("general-purpose", "system"), nodeRole),
                new StorageConfig(new BlockStorage(true)), loadBalancing));

        ArgumentCaptor<Cluster> applied = ArgumentCaptor.forClass(Cluster.class);
        verify(clusterManager).applyBlockStorage(eq("k3s-auto-running"), applied.capture());
        assertEquals(Boolean.TRUE, applied.getValue().getStorageConfig().blockStorage().enabled());
        // ServiceLB is a k3s server flag, so turning load balancing on replaces the node, which the poller verifies.
        verify(clusterManager).replaceNodeForServiceLb(running);
        assertTrue(running.isFinalizePending());
        // Auto Mode runs the EKS Pod Identity Agent built in, so turning compute on reaches the node's forward.
        verify(clusterManager).autoModeComputeTurnedOn(running);

        service.updateClusterConfig("auto-running", new UpdateClusterConfigRequest(null, null, null, null, null,
                new ComputeConfig(true, List.of("general-purpose"), nodeRole),
                new StorageConfig(new BlockStorage(true)), loadBalancing));

        verify(clusterManager, times(1)).applyBlockStorage(anyString(), any());
        verify(clusterManager, times(1)).replaceNodeForServiceLb(any());
        verify(clusterManager, times(1)).autoModeComputeTurnedOn(any());

        KubernetesNetworkConfig off = new KubernetesNetworkConfig();
        off.setElasticLoadBalancing(new ElasticLoadBalancing(false));
        service.updateClusterConfig("auto-running", new UpdateClusterConfigRequest(null, null, null, null, null,
                new ComputeConfig(false, List.of(), null), new StorageConfig(new BlockStorage(false)), off));

        verify(clusterManager, times(2)).replaceNodeForServiceLb(running);
        // Each Auto Mode update gives the running node the pools it names, or none once compute is off.
        verify(clusterManager, times(3)).applyCompute(eq("k3s-auto-running"), eq(running));
        // And sets its control plane taint again, as Auto Mode's nodes may now run its pods, or no longer.
        verify(clusterManager, times(3)).applyControlPlaneTaint(running, "k3s-auto-running");
        // Turning it off leaves the address until the node next starts, as a preserved add-on does.
        verify(clusterManager, times(1)).autoModeComputeTurnedOn(any());
        verify(clusterManager, never()).podIdentityAgentChanged(any());
    }

    /** A version update whose node can't be replaced ends Failed once the old node is ready, on the old version. */
    @Test
    void aVersionUpdateThatKeepsTheOldNodeFailsAndKeepsTheVersion() {
        Cluster cluster = versionedCluster(ClusterStatus.ACTIVE);
        EksClusterManager nodes = nodesRunning("1.35");
        when(nodes.isReady(any())).thenReturn(true);
        EksAddonService addons = updatesStore();
        EksService service = versionService(clusterStoreWith(cluster), nodes, addons);

        Update started = service.updateClusterVersion("running-cluster", TO_1_36);

        assertEquals("InProgress", started.status());
        await().until(cluster::isFinalizePending);
        assertEquals(ClusterStatus.UPDATING, cluster.getStatus());
        Update ended = pollUntilEnded(service, addons, cluster, started);
        assertEquals("Failed", ended.status());
        assertEquals(1, ended.errors().size());
        assertEquals("1.35", cluster.getVersion());
        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
    }

    /** The version comes from the node, so it also holds when Floci stopped before it stored the new one. */
    @Test
    void aVersionUpdateEndsOnTheVersionTheNodeRuns() {
        Cluster cluster = versionedCluster(ClusterStatus.ACTIVE);
        EksClusterManager nodes = nodesRunning("1.35", "1.36");
        when(nodes.isReady(any())).thenReturn(true);
        EksAddonService addons = updatesStore();
        EksService service = versionService(clusterStoreWith(cluster), nodes, addons);

        Update started = service.updateClusterVersion("running-cluster", TO_1_36);

        assertEquals("Successful", pollUntilEnded(service, addons, cluster, started).status());
        assertEquals("1.36", cluster.getVersion());
        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
    }

    @Test
    void aVersionUpdateWhoseImageCannotBePulledLeavesTheNodeAlone() {
        Cluster cluster = versionedCluster(ClusterStatus.ACTIVE);
        EksClusterManager nodes = nodesRunning("1.35");
        doThrow(new IllegalStateException("registry down")).when(nodes).pullVersionImage(any(), any());
        EksAddonService addons = updatesStore();
        EksService service = versionService(clusterStoreWith(cluster), nodes, addons);

        Update started = service.updateClusterVersion("running-cluster", TO_1_36);

        await().until(() -> cluster.getStatus() == ClusterStatus.ACTIVE);
        Update ended = addons.describeUpdate(cluster, started.id(), null);
        assertEquals("Failed", ended.status());
        assertTrue(ended.errors().getFirst().errorMessage().contains("registry down"));
        assertEquals("1.35", cluster.getVersion());
        verify(nodes, never()).replaceNodeForVersion(any(), any());
    }

    /** A cluster made without a version reports one its node does not run: the next one may be older than the node. */
    @Test
    void aClusterWhoseNodeRunsAnotherVersionIsNotUpdated() {
        Cluster cluster = versionedCluster(ClusterStatus.ACTIVE);
        EksAddonService addons = updatesStore();
        EksService service = versionService(clusterStoreWith(cluster), nodesRunning("1.37"), addons);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.updateClusterVersion("running-cluster", TO_1_36));

        assertEquals("InvalidRequestException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("1.37"), refused.getMessage());
        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
        assertEquals(Optional.empty(), addons.versionUpdateInProgress(cluster));
    }

    @Test
    void aVersionWithTheImageTheClusterAlreadyRunsIsRefused() {
        EksClusterManager nodes = nodesRunning("1.35");
        when(nodes.hasImageForVersion(any(), any())).thenReturn(false);
        EksService service = versionService(clusterStoreWith(versionedCluster(ClusterStatus.ACTIVE)), nodes,
                updatesStore());

        assertEquals("InvalidRequestException", assertThrows(AwsException.class,
                () -> service.updateClusterVersion("running-cluster", TO_1_36)).getErrorCode());
    }

    @Test
    void aVersionUpdateWhoseNodeIsNotReadyInTimeFailsTheCluster() {
        Cluster cluster = versionedCluster(ClusterStatus.ACTIVE);
        EksClusterManager nodes = nodesRunning("1.35");
        when(nodes.replaceNodeForVersion(any(), any())).thenReturn(true);
        EksAddonService addons = updatesStore();
        EksService service = versionService(clusterStoreWith(cluster), nodes, addons);
        service.versionUpdateReadyTimeout = Duration.ZERO;

        Update started = service.updateClusterVersion("running-cluster", TO_1_36);

        assertEquals("Failed", pollUntilEnded(service, addons, cluster, started).status());
        assertEquals(ClusterStatus.FAILED, cluster.getStatus());
    }

    /** The answer of the old node, probed as an update replaces it, does not make the cluster ACTIVE. */
    @Test
    void aProbeOfTheReplacedNodeDoesNotEndTheUpdate() {
        Cluster cluster = versionedCluster(ClusterStatus.ACTIVE);
        cluster.setFinalizePending(true);
        EksClusterManager nodes = nodesRunning("1.35", "1.36");
        when(nodes.replaceNodeForVersion(any(), any())).thenAnswer(call -> {
            cluster.setContainerId("k3s-new");
            return true;
        });
        EksAddonService addons = updatesStore();
        EksService service = versionService(clusterStoreWith(cluster), nodes, addons);
        AtomicReference<Update> started = new AtomicReference<>();
        when(nodes.isReady(any())).thenAnswer(call -> {
            started.set(service.updateClusterVersion("running-cluster", TO_1_36));
            await().until(() -> "k3s-new".equals(cluster.getContainerId()));
            return true;
        });

        service.pollClusterReadiness();

        assertEquals("InProgress", addons.describeUpdate(cluster, started.get().id(), null).status());
        assertEquals(ClusterStatus.UPDATING, cluster.getStatus());
    }

    /** A pull that ends after its cluster was deleted and made again touches neither the new node nor its update. */
    @Test
    void aVersionUpdateOfADeletedClusterLeavesTheOneMadeAgainUnderItsNameAlone() throws Exception {
        AccountAwareStorageBackend<Cluster> clusterStore = clusterStoreWith(versionedCluster(ClusterStatus.ACTIVE));
        EksClusterManager nodes = nodesRunning("1.35");
        CountDownLatch firstPull = new CountDownLatch(1);
        CountDownLatch secondPull = new CountDownLatch(1);
        CountDownLatch pulling = new CountDownLatch(2);
        AtomicInteger pulls = new AtomicInteger();
        doAnswer(call -> {
            CountDownLatch release = pulls.getAndIncrement() == 0 ? firstPull : secondPull;
            pulling.countDown();
            release.await(20, TimeUnit.SECONDS);
            return null;
        }).when(nodes).pullVersionImage(any(), any());
        EksAddonService addons = updatesStore();
        EksService service = versionService(clusterStore, nodes, addons);

        service.updateClusterVersion("running-cluster", TO_1_36);
        await().until(() -> pulls.get() == 1);
        Cluster madeAgain = versionedCluster(ClusterStatus.CREATING);
        addons.deleteClusterAddons(madeAgain);
        clusterStore.putForAccount("000000000000", EksService.clusterKey("us-east-1", "running-cluster"), madeAgain);
        when(nodes.isReady(any())).thenReturn(true);
        service.pollClusterReadiness();
        assertEquals(ClusterStatus.ACTIVE, madeAgain.getStatus());
        Update second = service.updateClusterVersion("running-cluster", TO_1_36);
        assertTrue(pulling.await(20, TimeUnit.SECONDS));

        firstPull.countDown();
        await().during(Duration.ofMillis(300)).until(() -> madeAgain.getStatus() == ClusterStatus.UPDATING);
        service.pollClusterReadiness();
        verify(nodes, never()).replaceNodeForVersion(any(), any());
        assertEquals("InProgress", addons.describeUpdate(madeAgain, second.id(), null).status());

        secondPull.countDown();
        await().untilAsserted(() -> verify(nodes, times(1)).replaceNodeForVersion(madeAgain, "1.36"));
    }

    /** Floci stopped after the new node started and before it stored the new version: the node tells it. */
    @Test
    void aVersionUpdateInterruptedByARestartEndsOnTheVersionTheNodeRuns() {
        Cluster cluster = versionedCluster(ClusterStatus.UPDATING);
        cluster.setContainerId(null);
        EksClusterManager nodes = nodesRunning("1.36");
        doAnswer(call -> {
            cluster.setContainerId("k3s-adopted");
            return null;
        }).when(nodes).restoreCluster(cluster);
        when(nodes.isReady(any())).thenReturn(true);
        EksAddonService addons = updatesStore();
        Update interrupted = addons.startVersionUpdate(cluster, TO_1_36);
        EksService restarted = versionService(clusterStoreWith(cluster), nodes, addons);
        try {
            restarted.init();

            assertEquals("Successful", pollUntilEnded(restarted, addons, cluster, interrupted).status());
            assertEquals("1.36", cluster.getVersion());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void aVersionUpdateInterruptedByARestartThatCannotRestoreTheNodeFails() {
        Cluster cluster = versionedCluster(ClusterStatus.UPDATING);
        cluster.setContainerId(null);
        EksClusterManager nodes = nodesRunning("1.35");
        doThrow(new IllegalStateException("no such volume")).when(nodes).restoreCluster(cluster);
        EksAddonService addons = updatesStore();
        Update interrupted = addons.startVersionUpdate(cluster, TO_1_36);
        EksService restarted = versionService(clusterStoreWith(cluster), nodes, addons);
        try {
            restarted.init();

            assertEquals("Failed", addons.describeUpdate(cluster, interrupted.id(), null).status());
            assertEquals("1.35", cluster.getVersion());
        } finally {
            restarted.shutdown();
        }
    }

    private static final UpdateClusterVersionRequest TO_1_36 = new UpdateClusterVersionRequest("1.36", null, null);

    private static Cluster versionedCluster(ClusterStatus status) {
        Cluster cluster = new Cluster();
        cluster.setName("running-cluster");
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/running-cluster");
        cluster.setStatus(status);
        cluster.setVersion("1.35");
        cluster.setPlatformVersion("eks.1");
        cluster.setContainerId("k3s-running");
        return cluster;
    }

    /** Nodes that run {@code first} until a version update asks again, then {@code later}. */
    private static EksClusterManager nodesRunning(String first, String... later) {
        EksClusterManager nodes = mock(EksClusterManager.class);
        when(nodes.hasImageForVersion(any(), any())).thenReturn(true);
        when(nodes.runningVersion(any())).thenReturn(Optional.of(first),
                Arrays.stream(later).map(Optional::of).toArray(Optional[]::new));
        return nodes;
    }

    private static EksAddonService updatesStore() {
        return new EksAddonService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                null, null, null);
    }

    private EksService versionService(AccountAwareStorageBackend<Cluster> clusterStore, EksClusterManager nodes,
                                      EksAddonService addons) {
        return new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), nodes, null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), addons);
    }

    private static Update pollUntilEnded(EksService service, EksAddonService addons, Cluster cluster, Update started) {
        await().until(() -> {
            service.pollClusterReadiness();
            return !"InProgress".equals(addons.describeUpdate(cluster, started.id(), null).status());
        });
        return addons.describeUpdate(cluster, started.id(), null);
    }

    /** An authentication change whose node entry failed makes it on the retry the client token returns. */
    @Test
    void aRetriedAuthenticationChangeMakesTheNodeEntryTheFirstAttemptMissed() {
        Cluster cluster = activeCluster();
        cluster.setAccessConfig(new AccessConfig("CONFIG_MAP", false));
        cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"), "arn:aws:iam::000000000000:role/node"));
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        doThrow(new IllegalStateException("entry write failed")).doNothing()
                .when(accessEntries).ensureAutoModeNodeEntry(any(), any());
        UpdateClusterConfigRequest request = new UpdateClusterConfigRequest(null, null,
                new AccessConfig("API_AND_CONFIG_MAP", null), null, "retry-token");
        Update recorded = new Update("u", "Successful", "AccessConfigUpdate", List.of(), 0, List.of());
        EksAddonService addons = mock(EksAddonService.class);
        when(addons.recordUpdate(any(), anyString(), any(), any(), any())).thenReturn(recorded);
        when(addons.findConfigUpdateByToken(any(), eq("retry-token"))).thenReturn(Optional.empty())
                .thenReturn(Optional.of(new EksAddonService.StoredUpdate(recorded, null, request)));
        EksService service = new EksService(fixedStorageFactory(clusterStoreWith(cluster)), testConfig(true),
                new RegionResolver("us-east-1", "000000000000"), mock(EksClusterManager.class), null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), accessEntries, mock(EksPodIdentityAssociationService.class), addons);

        assertThrows(IllegalStateException.class, () -> service.updateClusterConfig("running-cluster", request));
        assertEquals(List.of(recorded), service.updateClusterConfig("running-cluster", request));

        verify(accessEntries, times(2)).ensureAutoModeNodeEntry(cluster, "arn:aws:iam::000000000000:role/node");
    }

    /** A retry of an update that makes no node entry, such as a logging change, doesn't make one. */
    @Test
    void aRetriedLoggingUpdateLeavesTheNodeEntriesAlone() {
        Cluster cluster = activeCluster();
        cluster.setAccessConfig(new AccessConfig("API", false));
        cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"), "arn:aws:iam::000000000000:role/node"));
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        UpdateClusterConfigRequest request = new UpdateClusterConfigRequest(null, new Logging(List.of()), null, null,
                "logging-token");
        Update recorded = new Update("u", "Successful", "LoggingUpdate", List.of(), 0, List.of());
        EksAddonService addons = mock(EksAddonService.class);
        when(addons.findConfigUpdateByToken(any(), eq("logging-token")))
                .thenReturn(Optional.of(new EksAddonService.StoredUpdate(recorded, null, request)));
        EksService service = new EksService(fixedStorageFactory(clusterStoreWith(cluster)), testConfig(true),
                new RegionResolver("us-east-1", "000000000000"), mock(EksClusterManager.class), null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), accessEntries, mock(EksPodIdentityAssociationService.class), addons);

        assertEquals(List.of(recorded), service.updateClusterConfig("running-cluster", request));

        verify(accessEntries, never()).ensureAutoModeNodeEntry(any(), any());
    }

    // Catches: the creator of a cluster not recorded at CreateCluster, or its access entry not made with the cluster.
    @Test
    void aCreatedClusterRecordsItsCreatorAndMakesItsEntry() {
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        when(accessEntries.requestPrincipal()).thenReturn("arn:aws:iam::000000000000:role/admin");
        when(accessEntries.principalId("arn:aws:iam::000000000000:role/admin")).thenReturn(Optional.of("AROAADMIN"));
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2Service,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), accessEntries,
                mock(EksPodIdentityAssociationService.class));
        CreateClusterRequest request = new CreateClusterRequest();
        request.setName("created-by-admin");
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        request.setAccessConfig(new AccessConfig("API", null));

        service.createCluster(request);

        assertEquals("arn:aws:iam::000000000000:role/admin",
                service.describeCluster("created-by-admin").getCreatorPrincipalArn());
        assertEquals("AROAADMIN", service.describeCluster("created-by-admin").getCreatorPrincipalId());
        verify(accessEntries).ensureCreatorEntry(argThat(cluster -> "created-by-admin".equals(cluster.getName())));
    }

    // Catches: a cluster that turns access entries on left without its creator's entry, as the user guide has EKS
    // make it then.
    @Test
    void turningAccessEntriesOnMakesTheCreatorsEntry() {
        Cluster cluster = activeCluster();
        cluster.setAccessConfig(new AccessConfig("CONFIG_MAP", true));
        cluster.setCreatorPrincipalArn("arn:aws:iam::000000000000:role/admin");
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        UpdateClusterConfigRequest request = new UpdateClusterConfigRequest(null, null,
                new AccessConfig("API_AND_CONFIG_MAP", null), null, null);
        EksAddonService addons = mock(EksAddonService.class);
        when(addons.recordUpdate(any(), anyString(), any(), any(), any()))
                .thenReturn(new Update("u", "Successful", "AccessConfigUpdate", List.of(), 0, List.of()));
        EksService service = new EksService(fixedStorageFactory(clusterStoreWith(cluster)), testConfig(true),
                new RegionResolver("us-east-1", "000000000000"), mock(EksClusterManager.class), null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), accessEntries, mock(EksPodIdentityAssociationService.class),
                addons);

        service.updateClusterConfig("running-cluster", request);

        verify(accessEntries).ensureCreatorEntry(argThat(updated -> updated.getAccessConfig() != null
                && "API_AND_CONFIG_MAP".equals(updated.getAccessConfig().authenticationMode())));
    }

    // Catches: the mode saved before the creator's entry is made, so that a failed write leaves the creator without its
    // entry and a retry of the same request, answered from the saved update, never makes it.
    @Test
    void aFailedCreatorEntryLeavesTheClusterOnConfigMapForTheSameRequestToFinish() {
        Cluster cluster = activeCluster();
        cluster.setAccessConfig(new AccessConfig("CONFIG_MAP", true));
        cluster.setCreatorPrincipalArn("arn:aws:iam::000000000000:role/admin");
        cluster.setCreatorPrincipalId("AROAADMIN");
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        doThrow(new IllegalStateException("storage unavailable")).doNothing()
                .when(accessEntries).ensureCreatorEntry(any());
        UpdateClusterConfigRequest request = new UpdateClusterConfigRequest(null, null,
                new AccessConfig("API_AND_CONFIG_MAP", null), null, "enable-entries");
        EksAddonService addons = mock(EksAddonService.class);
        when(addons.recordUpdate(any(), anyString(), any(), any(), any()))
                .thenReturn(new Update("u", "Successful", "AccessConfigUpdate", List.of(), 0, List.of()));
        EksService service = new EksService(fixedStorageFactory(clusterStoreWith(cluster)), testConfig(true),
                new RegionResolver("us-east-1", "000000000000"), mock(EksClusterManager.class), null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), accessEntries, mock(EksPodIdentityAssociationService.class),
                addons);

        assertThrows(IllegalStateException.class, () -> service.updateClusterConfig("running-cluster", request));
        assertEquals("CONFIG_MAP", service.describeCluster("running-cluster").getAccessConfig().authenticationMode());
        verify(addons, never()).recordUpdate(any(), anyString(), any(), any(), any());

        service.updateClusterConfig("running-cluster", request);

        assertEquals("API_AND_CONFIG_MAP",
                service.describeCluster("running-cluster").getAccessConfig().authenticationMode());
        verify(accessEntries, times(2)).ensureCreatorEntry(argThat(enabling -> "AROAADMIN".equals(
                enabling.getCreatorPrincipalId())
                && "API_AND_CONFIG_MAP".equals(enabling.getAccessConfig().authenticationMode())));
    }

    // Catches: the creator's entry made again on the move from API_AND_CONFIG_MAP to API, which brings back an admin
    // entry deleted since access entries were turned on; EKS makes it only as they are.
    @Test
    void movingFromApiAndConfigMapToApiDoesNotMakeTheCreatorsEntryAgain() {
        Cluster cluster = activeCluster();
        cluster.setAccessConfig(new AccessConfig("API_AND_CONFIG_MAP", true));
        cluster.setCreatorPrincipalArn("arn:aws:iam::000000000000:role/admin");
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        UpdateClusterConfigRequest request = new UpdateClusterConfigRequest(null, null,
                new AccessConfig("API", null), null, null);
        EksAddonService addons = mock(EksAddonService.class);
        when(addons.recordUpdate(any(), anyString(), any(), any(), any()))
                .thenReturn(new Update("u", "Successful", "AccessConfigUpdate", List.of(), 0, List.of()));
        EksService service = new EksService(fixedStorageFactory(clusterStoreWith(cluster)), testConfig(true),
                new RegionResolver("us-east-1", "000000000000"), mock(EksClusterManager.class), null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), accessEntries, mock(EksPodIdentityAssociationService.class),
                addons);

        service.updateClusterConfig("running-cluster", request);

        assertEquals("API", service.describeCluster("running-cluster").getAccessConfig().authenticationMode());
        verify(accessEntries, never()).ensureCreatorEntry(any());
    }

    @Test
    void aCreateWhoseNodeEntryFailsStoresNoClusterAndLeavesNoEntry() {
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        doThrow(new IllegalStateException("entry write failed")).when(accessEntries).ensureAutoModeNodeEntry(any(), any());
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2Service,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), accessEntries,
                mock(EksPodIdentityAssociationService.class));
        CreateClusterRequest request = new CreateClusterRequest();
        request.setName("auto-failing");
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        request.setAccessConfig(new AccessConfig("API", false));
        request.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"), "arn:aws:iam::000000000000:role/node"));
        request.setStorageConfig(new StorageConfig(new BlockStorage(true)));
        KubernetesNetworkConfig loadBalancing = new KubernetesNetworkConfig();
        loadBalancing.setElasticLoadBalancing(new ElasticLoadBalancing(true));
        request.setKubernetesNetworkConfig(loadBalancing);

        assertThrows(IllegalStateException.class, () -> service.createCluster(request));

        assertThrows(AwsException.class, () -> service.describeCluster("auto-failing"));
        verify(accessEntries).deleteClusterEntries(argThat(cluster -> "auto-failing".equals(cluster.getName())));
    }

    @Test
    void aCreateWhoseEntryCleanupFailsTooKeepsTheCreatesError() {
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        doThrow(new IllegalStateException("entry write failed")).when(accessEntries).ensureAutoModeNodeEntry(any(), any());
        doThrow(new IllegalStateException("entry cleanup failed")).when(accessEntries).deleteClusterEntries(any());
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2Service,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), accessEntries,
                mock(EksPodIdentityAssociationService.class));
        CreateClusterRequest request = new CreateClusterRequest();
        request.setName("auto-failing-twice");
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        request.setAccessConfig(new AccessConfig("API", false));
        request.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"), "arn:aws:iam::000000000000:role/node"));
        request.setStorageConfig(new StorageConfig(new BlockStorage(true)));
        KubernetesNetworkConfig loadBalancing = new KubernetesNetworkConfig();
        loadBalancing.setElasticLoadBalancing(new ElasticLoadBalancing(true));
        request.setKubernetesNetworkConfig(loadBalancing);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> service.createCluster(request));

        assertEquals("entry write failed", failure.getMessage());
        assertThrows(AwsException.class, () -> service.describeCluster("auto-failing-twice"));
    }

    @Test
    void aDeleteWhoseEntryCleanupFailsKeepsTheClusterForARetry() {
        Cluster cluster = activeCluster();
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        doThrow(new IllegalStateException("entry delete failed")).doNothing()
                .when(accessEntries).deleteClusterEntries(cluster);
        EksService service = new EksService(fixedStorageFactory(clusterStoreWith(cluster)), testConfig(true),
                new RegionResolver("us-east-1", "000000000000"), mock(EksClusterManager.class), null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), accessEntries);

        assertThrows(IllegalStateException.class, () -> service.deleteCluster("running-cluster"));
        assertEquals("running-cluster", service.describeCluster("running-cluster").getName());

        service.deleteCluster("running-cluster");
        assertThrows(AwsException.class, () -> service.describeCluster("running-cluster"));
    }

    /**
     * A delete that starts while an update is past its status check, and has removed the cluster's entries before
     * the update makes the node's, leaves no entry to outlive the cluster.
     */
    @Test
    void anUpdateTurningComputeOnDuringADeleteMakesNoNodeEntry() {
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore = new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        Cluster cluster = new Cluster();
        cluster.setName("deleting");
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/deleting");
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setAccessConfig(new AccessConfig("API", false));
        cluster.setKubernetesNetworkConfig(new KubernetesNetworkConfig());
        cluster.setContainerId("k3s-deleting");
        clusterStore.putForAccount("000000000000", EksService.clusterKey("us-east-1", "deleting"), cluster);
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        EksPodIdentityAssociationService podIdentity = mock(EksPodIdentityAssociationService.class);
        EksAddonService addons = mock(EksAddonService.class);
        when(addons.recordUpdate(any(), anyString(), any(), any(), any()))
                .thenReturn(new Update("u", "Successful", "AutoModeUpdate", List.of(), 0, List.of()));
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        // A delete begins (its first step marks the cluster DELETING) after the update stored the configuration and
        // before it makes the node entry: the block storage the update turns on is applied to the node in between.
        doAnswer(inv -> {
            cluster.setStatus(ClusterStatus.DELETING);
            return null;
        }).when(clusterManager).applyBlockStorage(anyString(), any());
        EksService service = new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), accessEntries, podIdentity, addons);
        KubernetesNetworkConfig loadBalancing = new KubernetesNetworkConfig();
        loadBalancing.setElasticLoadBalancing(new ElasticLoadBalancing(true));

        service.updateClusterConfig("deleting", new UpdateClusterConfigRequest(null, null, null, null, null,
                new ComputeConfig(true, List.of("general-purpose"), "arn:aws:iam::000000000000:role/node"),
                new StorageConfig(new BlockStorage(true)), loadBalancing));

        verify(accessEntries, never()).ensureAutoModeNodeEntry(any(), any());
    }

    /**
     * A service's own service-linked role gets its entry on the cluster read again under the lock a delete removes
     * entries under: one being deleted, gone, or of another account gets none.
     */
    @Test
    void aServiceLinkedRoleEntryIsMadeOnlyOnAClusterThatIsThereAndNotBeingDeleted() {
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        Cluster cluster = new Cluster();
        cluster.setName("metrics");
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/metrics");
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setAccessConfig(new AccessConfig("API", false));
        clusterStore.putForAccount("000000000000", EksService.clusterKey("us-east-1", "metrics"), cluster);
        Cluster gone = new Cluster();
        gone.setName("gone");
        gone.setArn("arn:aws:eks:us-east-1:000000000000:cluster/gone");
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        EksService service = new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), mock(EksClusterManager.class), null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), accessEntries, mock(EksPodIdentityAssociationService.class),
                mock(EksAddonService.class));
        String role = "arn:aws:iam::000000000000:role/aws-service-role/scraper.aps.amazonaws.com/"
                + "AWSServiceRoleForAmazonPrometheusScraper_1234abcd-56ef-7";

        List<KubernetesPolicyRule> rules = List.of(new KubernetesPolicyRule(null, null, List.of("get"),
                List.of("/metrics")));

        service.ensureServiceLinkedRoleEntry("000000000000", gone, role, rules);
        service.ensureServiceLinkedRoleEntry("111111111111", cluster, role, rules);
        service.ensureServiceLinkedRoleEntry("000000000000", cluster, role, rules);
        // A delete's first step marks the cluster DELETING.
        cluster.setStatus(ClusterStatus.DELETING);
        service.ensureServiceLinkedRoleEntry("000000000000", cluster, role, rules);

        verify(accessEntries).ensureServiceLinkedRoleEntry(any(), any(), any());
        verify(accessEntries).ensureServiceLinkedRoleEntry(cluster, role, rules);
    }

    @Test
    void initRestoresPersistedClustersAfterARestart() {
        // A cluster restored from eks-clusters.json after a Floci/Docker restart (#2609) has no
        // container attached — init must re-latch it and hand it back to the readiness poller.
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        var clusterStore = new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        Cluster persisted = new Cluster();
        persisted.setName("persisted-cluster");
        persisted.setStatus(ClusterStatus.ACTIVE);
        clusterStore.putForAccount("000000000000", "persisted-cluster", persisted);

        Cluster failed = new Cluster();
        failed.setName("failed-cluster");
        failed.setStatus(ClusterStatus.FAILED);
        clusterStore.putForAccount("000000000000", "failed-cluster", failed);

        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksService restarted = new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));
        try {
            restarted.init();

            verify(clusterManager).restoreCluster(persisted);
            // CREATING hands the cluster to the readiness poller, which re-extracts the CA and
            // flips it back to ACTIVE once the API server answers.
            assertEquals(ClusterStatus.CREATING,
                    restarted.describeCluster("persisted-cluster").getStatus());
            // A FAILED record has nothing to re-latch.
            verify(clusterManager, never()).restoreCluster(failed);
            assertEquals(ClusterStatus.FAILED,
                    restarted.describeCluster("failed-cluster").getStatus());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void initRestoresUnderTheOwningAccountNotTheDefault() {
        // Cluster.accountId is @JsonIgnore: a record reloaded from eks-clusters.json carries no
        // account — only its storage key does. Restoration must derive the owner from the key,
        // or the restored state lands under the default account while the owner keeps a stale
        // record with no restored runtime fields.
        String otherAccount = "999999999999";
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        var clusterStore = new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");

        Cluster persisted = new Cluster();
        persisted.setName("persisted-cluster");
        persisted.setStatus(ClusterStatus.ACTIVE);
        // An existing identity keeps backfillOidcIdentities from writing the record itself.
        persisted.setIdentity(new ClusterIdentity(new OidcIdentity(
                "https://oidc.eks.us-east-1.amazonaws.com/id/ABCDEF0123456789ABCDEF0123456789")));
        clusterStore.putForAccount(otherAccount, "persisted-cluster", persisted);

        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksService restarted = new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));
        try {
            restarted.init();

            verify(clusterManager).restoreCluster(persisted);
            Cluster restored = clusterStore.getForAccount(otherAccount, "us-east-1::persisted-cluster").orElseThrow();
            assertEquals(ClusterStatus.CREATING, restored.getStatus());
            // Rehydrated from the storage key, so the readiness poller's later put also lands
            // under the owner.
            assertEquals(otherAccount, restored.getAccountId());
            // No duplicate stranded under the default account.
            assertTrue(clusterStore.getForAccount("000000000000", "us-east-1::persisted-cluster").isEmpty());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void initDoesNotRestoreClustersWithNamesOutsideTheAwsCharset() {
        // A record persisted before create-time name validation can carry a name with a dot —
        // which would map to another account's qualified Docker name (999999999999.demo in the
        // default account aliases account 999999999999's "demo"). Restoration must refuse it
        // rather than adopt or remove that account's container.
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        var clusterStore = new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        Cluster invalid = new Cluster();
        invalid.setName("999999999999.demo");
        invalid.setStatus(ClusterStatus.ACTIVE);
        clusterStore.putForAccount("000000000000", "999999999999.demo", invalid);

        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksService restarted = new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));
        try {
            restarted.init();

            verify(clusterManager, never()).restoreCluster(any(Cluster.class));
            assertEquals(ClusterStatus.FAILED,
                    restarted.describeCluster("999999999999.demo").getStatus());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void initMarksAClusterFailedWhenItsContainerCannotBeRestored() {
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        var clusterStore = new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        Cluster persisted = new Cluster();
        persisted.setName("persisted-cluster");
        persisted.setStatus(ClusterStatus.ACTIVE);
        clusterStore.putForAccount("000000000000", "persisted-cluster", persisted);

        EksClusterManager clusterManager = mock(EksClusterManager.class);
        // The daemon is reachable, so this is a genuine restore failure: the daemonless
        // degradation path (which marks the cluster metadata-only ACTIVE) must not kick in.
        when(clusterManager.isDockerReachable()).thenReturn(true);
        doThrow(new RuntimeException("bad container state")).when(clusterManager).restoreCluster(persisted);
        EksService restarted = new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));
        try {
            restarted.init();

            // Better an honest FAILED than an ACTIVE cluster no kubectl can reach.
            assertEquals(ClusterStatus.FAILED,
                    restarted.describeCluster("persisted-cluster").getStatus());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void initRestoresAClusterAsMetadataOnlyWhenNoDockerDaemonIsReachable() {
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        var clusterStore = new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        Cluster persisted = new Cluster();
        persisted.setName("persisted-cluster");
        persisted.setStatus(ClusterStatus.ACTIVE);
        clusterStore.putForAccount("000000000000", "persisted-cluster", persisted);

        EksClusterManager clusterManager = mock(EksClusterManager.class);
        when(clusterManager.isDockerReachable()).thenReturn(false);
        doThrow(new RuntimeException("no docker")).when(clusterManager).restoreCluster(persisted);
        EksService restarted = new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));
        try {
            restarted.init();

            // Same degradation as create: losing the daemon is not the cluster's fault.
            assertEquals(ClusterStatus.ACTIVE,
                    restarted.describeCluster("persisted-cluster").getStatus());
        } finally {
            restarted.shutdown();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void shutdownLeavesClusterContainersRunningWhenRetentionIsEnabled() {
        Cluster cluster = activeCluster();
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksService service = serviceWithCluster(cluster, clusterManager, true);

        service.shutdown();

        verify(clusterManager).detachCluster(cluster);
        verify(clusterManager, never()).stopCluster(any(Cluster.class));
    }

    @Test
    void shutdownStopsClusterContainersWhenRetentionIsDisabled() {
        Cluster cluster = activeCluster();
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksService service = serviceWithCluster(cluster, clusterManager, false);

        service.shutdown();

        verify(clusterManager).stopCluster(cluster);
        verify(clusterManager, never()).detachCluster(any(Cluster.class));
    }

    /** Each Auto Mode capability's own resources go with the cluster, even when another's cleanup fails. */
    @Test
    void aDeletedClustersAutoModeResourcesGoWithIt() {
        Cluster cluster = activeCluster();
        EksAutoModeCleanup loadBalancers = mock(EksAutoModeCleanup.class);
        EksAutoModeCleanup compute = mock(EksAutoModeCleanup.class);
        doThrow(new IllegalStateException("ELBv2 refused")).doNothing().when(loadBalancers).clusterDeleted(any(), any());
        // Fully qualified: the CDI lookup's Instance clashes with the EC2 Instance this class imports.
        @SuppressWarnings("unchecked")
        jakarta.enterprise.inject.Instance<EksAutoModeCleanup> lookup = mock(jakarta.enterprise.inject.Instance.class);
        when(lookup.iterator()).thenAnswer(inv -> List.of(loadBalancers, compute).iterator());
        EksService service = serviceWithCluster(cluster, mock(EksClusterManager.class), false, lookup);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.deleteCluster("running-cluster"));

        assertEquals("ELBv2 refused", failure.getMessage());
        verify(compute).clusterDeleted(cluster, service.clusterRegion(cluster));
        // The record stays, so a retried delete finishes the cleanup and deletes the cluster.
        assertEquals("running-cluster", service.describeCluster("running-cluster").getName());

        service.deleteCluster("running-cluster");

        verify(loadBalancers, times(2)).clusterDeleted(cluster, service.clusterRegion(cluster));
        assertThrows(AwsException.class, () -> service.describeCluster("running-cluster"));
    }

    /** Auto Mode's instances hold the cluster security group, so they go before EC2 is asked to delete it. */
    @Test
    void aDeletedClustersAutoModeInstancesGoBeforeItsSecurityGroup() {
        Cluster cluster = activeCluster();
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setClusterSecurityGroupId("sg-cluster");
        cluster.setResourcesVpcConfig(vpc);
        EksAutoModeCleanup compute = mock(EksAutoModeCleanup.class);
        // Fully qualified: the CDI lookup's Instance clashes with the EC2 Instance this class imports.
        @SuppressWarnings("unchecked")
        jakarta.enterprise.inject.Instance<EksAutoModeCleanup> lookup = mock(jakarta.enterprise.inject.Instance.class);
        when(lookup.iterator()).thenAnswer(inv -> List.of(compute).iterator());
        Ec2Service ec2 = mock(Ec2Service.class);
        EksService service = serviceWithCluster(cluster, mock(EksClusterManager.class), false, lookup, ec2);

        service.deleteCluster("running-cluster");

        InOrder order = inOrder(compute, ec2);
        order.verify(compute).clusterDeleted(cluster, service.clusterRegion(cluster));
        order.verify(ec2).deleteSecurityGroup(service.clusterRegion(cluster), "sg-cluster");
    }

    @Test
    void aDeleteOverlappingOneStillInProgressIsRejectedAndCannotReviveTheCluster() {
        Cluster cluster = activeCluster();
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksService service = serviceWithCluster(cluster, clusterManager, false);
        AwsException[] overlapping = new AwsException[1];
        doAnswer(firstDelete -> {
            // Nested on the same thread, so the reentrant capacity lock lets it through and the
            // clustersBeingDeleted check refuses it. Another thread waits instead; see
            // aSecondDeleteWaitsAndFindsTheClusterGone.
            overlapping[0] = assertThrows(AwsException.class, () -> service.deleteCluster("running-cluster"));
            return null;
        }).when(clusterManager).stopCluster(cluster);

        service.deleteCluster("running-cluster");

        assertEquals("ResourceInUseException", overlapping[0].getErrorCode());
        assertThrows(AwsException.class, () -> service.describeCluster("running-cluster"));
    }

    @Test
    void aClusterLeftDeletingCanBeDeletedAgainOnceTheEarlierDeleteFinished() {
        Cluster cluster = activeCluster();
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksService service = serviceWithCluster(cluster, clusterManager, false);
        doThrow(new IllegalStateException("Failed to remove container"))
                .doNothing()
                .when(clusterManager).stopCluster(cluster);
        assertThrows(IllegalStateException.class, () -> service.deleteCluster("running-cluster"));

        service.deleteCluster("running-cluster");

        assertThrows(AwsException.class, () -> service.describeCluster("running-cluster"));
    }

    @Test
    void aDeleteThatCouldNotRemoveTheClusterContainerLeavesTheClusterActive() {
        Cluster cluster = activeCluster();
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksService service = serviceWithCluster(cluster, clusterManager, false);
        doThrow(new IllegalStateException("Failed to remove container")).when(clusterManager).stopCluster(cluster);

        assertThrows(IllegalStateException.class, () -> service.deleteCluster("running-cluster"));

        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("running-cluster").getStatus());
    }

    @Test
    void deletingAClusterEndsItsNodeInEc2BeforeDeletingItsSecurityGroup() {
        Cluster cluster = activeCluster();
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/running-cluster");
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setVpcId("vpc-1");
        vpc.setClusterSecurityGroupId("sg-cluster");
        cluster.setResourcesVpcConfig(vpc);
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        when(clusterManager.deriveClusterNodeInstanceId(cluster, "us-east-1", "000000000000")).thenReturn("i-0de00node");
        Ec2Service ec2 = mock(Ec2Service.class);
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        clusterStore.putForAccount("000000000000", EksService.clusterKey("us-east-1", cluster.getName()), cluster);
        EksService service = new EksService(fixedStorageFactory(clusterStore), testConfig(false, false),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, ec2,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        service.deleteCluster(cluster.getName());

        InOrder order = inOrder(clusterManager, ec2);
        order.verify(clusterManager).stopCluster(cluster);
        order.verify(ec2).endClusterNodeInstance("000000000000", "us-east-1", "i-0de00node");
        order.verify(ec2).deleteSecurityGroup("us-east-1", "sg-cluster");
    }

    private static Cluster activeCluster() {
        Cluster cluster = new Cluster();
        cluster.setName("running-cluster");
        cluster.setStatus(ClusterStatus.ACTIVE);
        return cluster;
    }

    private AccountAwareStorageBackend<Cluster> clusterStoreWith(Cluster cluster) {
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        clusterStore.putForAccount("000000000000", EksService.clusterKey(
                AwsArnUtils.regionOrDefault(cluster.getArn(), "us-east-1"), cluster.getName()), cluster);
        return clusterStore;
    }

    /**
     * A stack's {@code Endpoint} is the endpoint name while the manager gives it to every caller, and the endpoint
     * published on the Docker host otherwise, or without a manager (EKS mocked).
     */
    @Test
    void theStackEndpointIsTheEndpointNameWhileEveryCallerIsGivenIt() {
        Cluster cluster = new Cluster();
        cluster.setName("named");
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/named");
        cluster.setEndpoint("https://localhost:6440");
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksService service = serviceWithCluster(cluster, clusterManager, false);

        assertEquals("https://localhost:6440", service.stackEndpoint(cluster));
        when(clusterManager.endpointNameForEveryCaller(cluster))
                .thenReturn(Optional.of("https://ABC.gr7.us-east-1.eks.amazonaws.com"));
        assertEquals("https://ABC.gr7.us-east-1.eks.amazonaws.com", service.stackEndpoint(cluster));
        assertEquals("https://localhost:6440", serviceWithCluster(cluster, null, false).stackEndpoint(cluster));
    }

    private EksService serviceWithCluster(Cluster cluster, EksClusterManager clusterManager,
            boolean keepRunningOnShutdown) {
        return serviceWithCluster(cluster, clusterManager, keepRunningOnShutdown, null);
    }

    // The overloads below name the CDI lookup's Instance fully qualified: it clashes with the EC2 Instance imported here.
    private EksService serviceWithCluster(Cluster cluster, EksClusterManager clusterManager,
            boolean keepRunningOnShutdown,
            jakarta.enterprise.inject.Instance<EksAutoModeCleanup> autoModeCleanups) {
        return serviceWithCluster(cluster, clusterManager, keepRunningOnShutdown, autoModeCleanups, null);
    }

    private EksService serviceWithCluster(Cluster cluster, EksClusterManager clusterManager,
            boolean keepRunningOnShutdown,
            jakarta.enterprise.inject.Instance<EksAutoModeCleanup> autoModeCleanups, Ec2Service ec2) {
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        clusterStore.putForAccount("000000000000", EksService.clusterKey(
                AwsArnUtils.regionOrDefault(cluster.getArn(), "us-east-1"), cluster.getName()), cluster);
        return new EksService(fixedStorageFactory(clusterStore), testConfig(false, keepRunningOnShutdown),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, ec2,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class), null, null, null,
                autoModeCleanups);
    }

    private StorageFactory fixedStorageFactory(StorageBackend<String, ?> backend) {
        return new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                if (backend instanceof AccountAwareStorageBackend<?> aware) {
                    return (AccountAwareStorageBackend<V>) aware;
                }
                return new AccountAwareStorageBackend<>(
                        (StorageBackend<String, V>) backend, null, "000000000000");
            }
        };
    }

    @Test
    void createClusterDuplicateFails() {
        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("dup-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");

        eksService.createCluster(req);

        assertThrows(AwsException.class, () -> eksService.createCluster(req));
    }

    @Test
    void createClusterRetryWithSameClientRequestTokenReturnsExistingCluster() {
        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("retry-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setClientRequestToken("retry-token");

        Cluster created = eksService.createCluster(req);
        Cluster retried = eksService.createCluster(req);

        assertEquals(created.getArn(), retried.getArn());
        assertEquals(created.getCreatedAt(), retried.getCreatedAt());
        assertEquals(List.of("retry-cluster"), eksService.listClusters());
    }

    @Test
    void createClusterRejectsReusedTokenWithDifferentParameters() {
        CreateClusterRequest original = clusterRequest("token-conflict");
        original.setClientRequestToken("shared-token");
        eksService.createCluster(original);

        CreateClusterRequest changedRole = clusterRequest("token-conflict");
        changedRole.setRoleArn("arn:aws:iam::000000000000:role/another-role");
        changedRole.setClientRequestToken("shared-token");
        AwsException changed = assertThrows(AwsException.class, () -> eksService.createCluster(changedRole));
        assertEquals("InvalidParameterException", changed.getErrorCode());
        assertEquals(400, changed.getHttpStatus());

        CreateClusterRequest changedName = clusterRequest("another-cluster");
        changedName.setClientRequestToken("shared-token");
        AwsException renamed = assertThrows(AwsException.class, () -> eksService.createCluster(changedName));
        assertEquals("InvalidParameterException", renamed.getErrorCode());
        assertEquals(List.of("token-conflict"), eksService.listClusters());
    }

    @Test
    void createClusterRetryUsesTheOriginalRequestAfterTagsChange() {
        CreateClusterRequest original = clusterRequest("retagged-cluster");
        original.setClientRequestToken("retag-token");
        original.setTags(Map.of("env", "initial"));
        Cluster created = eksService.createCluster(original);
        eksService.tagResource(created.getArn(), Map.of("env", "updated"));

        CreateClusterRequest retry = clusterRequest("retagged-cluster");
        retry.setClientRequestToken("retag-token");
        retry.setTags(Map.of("env", "initial"));
        Cluster retried = eksService.createCluster(retry);

        assertEquals(created.getArn(), retried.getArn());
        assertEquals(created.getCreatedAt(), retried.getCreatedAt());
        assertEquals(Map.of("env", "updated"), retried.getTags());
    }

    @Test
    void createClusterRetrySurvivesPersistentStorageRestart(@TempDir Path directory) {
        EksService before = persistentEksService(directory, null);
        CreateClusterRequest original = clusterRequest("persisted-token-cluster");
        original.setClientRequestToken("persisted-token");
        ObjectNode rawRequest = JacksonConfig.jsonMapper().createObjectNode().put("deletionProtection", true);
        Cluster created = before.createCluster(original, rawRequest);

        EksService after = persistentEksService(directory, null);
        CreateClusterRequest retry = clusterRequest("persisted-token-cluster");
        retry.setClientRequestToken("persisted-token");
        ObjectNode rawRetry = JacksonConfig.jsonMapper().createObjectNode().put("deletionProtection", true);
        Cluster retried = after.createCluster(retry, rawRetry);

        assertEquals(created.getArn(), retried.getArn());
        assertEquals(created.getCreatedAt(), retried.getCreatedAt());
        assertEquals(List.of("persisted-token-cluster"), after.listClusters());

        rawRetry.put("deletionProtection", false);
        AwsException changed = assertThrows(AwsException.class, () -> after.createCluster(retry, rawRetry));
        assertEquals("InvalidParameterException", changed.getErrorCode());
    }

    @Test
    void createClusterFailedRequestReleasesItsToken() {
        CreateClusterRequest invalid = clusterRequest("retry-after-failure");
        invalid.setVersion("1.0");
        invalid.setClientRequestToken("failure-token");
        AwsException failure = assertThrows(AwsException.class, () -> eksService.createCluster(invalid));
        assertEquals("InvalidParameterException", failure.getErrorCode());

        CreateClusterRequest corrected = clusterRequest("retry-after-failure");
        corrected.setClientRequestToken("failure-token");
        Cluster created = eksService.createCluster(corrected);
        assertEquals("retry-after-failure", created.getName());
        assertEquals(List.of("retry-after-failure"), eksService.listClusters());
    }

    @Test
    void createClusterRetryWithWhitespaceTokenStillReplays() {
        CreateClusterRequest original = clusterRequest("blank-token-cluster");
        original.setClientRequestToken(" ");
        Cluster created = eksService.createCluster(original);

        CreateClusterRequest retry = clusterRequest("blank-token-cluster");
        retry.setClientRequestToken(" ");
        Cluster retried = eksService.createCluster(retry);

        assertEquals(created.getArn(), retried.getArn());
        assertEquals(created.getCreatedAt(), retried.getCreatedAt());
    }

    @Test
    void createClusterRejectsNamesOutsideTheAwsCharset() {
        // Matches real EKS validation. The dot matters most: EksClusterManager account-qualifies
        // Docker names as <account>.<name>, so a name containing a dot could spell out another
        // account's qualified name and collide with its container and data volume.
        for (String invalid : List.of("999999999999.demo", "has space", "-starts-with-dash",
                "_starts-with-underscore", "a".repeat(101))) {
            CreateClusterRequest req = new CreateClusterRequest();
            req.setName(invalid);
            req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");

            AwsException ex = assertThrows(AwsException.class, () -> eksService.createCluster(req),
                    "should reject: " + invalid);
            assertEquals("InvalidParameterException", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }
        assertTrue(eksService.listClusters().isEmpty());
    }

    @Test
    void createClusterAcceptsTheFullAwsNameCharset() {
        createTestCluster("Valid-Name_123");

        assertTrue(eksService.listClusters().contains("Valid-Name_123"));
    }

    @Test
    void createClusterWithNonExistentSubnetFails() {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return AccountAwareStorageBackend.inMemory("000000000000");
            }
        };
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, realEc2Service(),
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of("subnet-1", "subnet-2"));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("fake-subnet-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        AwsException ex = assertThrows(AwsException.class, () -> service.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(service.listClusters().isEmpty());
    }

    @Test
    void createClusterWithExistingSubnetSucceeds() {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return AccountAwareStorageBackend.inMemory("000000000000");
            }
        };
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, realEc2Service(),
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"),
                Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("real-subnet-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        Cluster cluster = service.createCluster(req);

        assertEquals("real-subnet-cluster", cluster.getName());
        assertEquals(List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"),
                Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")),
                cluster.getResourcesVpcConfig().getSubnetIds());
    }

    @Test
    void createClusterResolvesVpcIdFromTheSubnets() {
        // The second half of #1942: resourcesVpcConfig.vpcId came back blank.
        //
        // CreateCluster does not carry a vpcId — real EKS derives it from the
        // subnets, and so should this. requireSubnet already returns the
        // resolved Subnet, which carries the vpcId; it was simply discarded.
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return AccountAwareStorageBackend.inMemory("000000000000");
            }
        };
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                realEc2Service(), new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"),
                Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("vpc-id-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        Cluster cluster = service.createCluster(req);

        assertEquals(Ec2Service.defaultVpcId("us-east-1", "000000000000"), cluster.getResourcesVpcConfig().getVpcId());
    }

    @Test
    void createClusterBuildsArnFromRequestRegionNotDefaultRegion() {
        // testConfig() always reports defaultRegion = "us-east-1"; the request's
        // region is eu-west-2. This pins the ARN only — see the test below for
        // the validation half.
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return AccountAwareStorageBackend.inMemory("000000000000");
            }
        };
        RegionResolver regionResolver = new RegionResolver("eu-west-2", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                realEc2Service(), new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(Ec2Service.defaultSubnetId("eu-west-2", "a", "000000000000")));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("cross-region-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        Cluster cluster = service.createCluster(req);

        assertEquals("cross-region-cluster", cluster.getName());
        assertTrue(cluster.getArn().contains("eu-west-2"));
    }

    @Test
    void createClusterValidatesSubnetsInRequestRegionNotDefaultRegion() {
        // A subnet that exists in the DEFAULT region and nowhere else.
        //
        // The distinction matters: requireSubnet() calls ensureDefaultResources()
        // on whatever region it is handed, which seeds that region's own default
        // subnets there on the spot. Before #21's fix, those default subnets shared
        // the same literal id in every region, so a default subnet id resolved in
        // EVERY region and could not discriminate between "validated against the
        // request region" and "validated against the configured default" — a test
        // written with one passes with or without the fix.
        //
        // An explicitly created subnet is not seeded anywhere else, so asking
        // for it from a different region is the only thing that pins the
        // behaviour.
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return AccountAwareStorageBackend.inMemory("000000000000");
            }
        };
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String usEastOnlySubnet = ec2Service
                .createSubnet("us-east-1", Ec2Service.defaultVpcId("us-east-1", "000000000000"), "172.31.200.0/24", "us-east-1a")
                .getSubnetId();

        // The request is for eu-west-2, where that subnet does not exist.
        RegionResolver regionResolver = new RegionResolver("eu-west-2", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                ec2Service, new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(usEastOnlySubnet));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("wrong-region-subnet-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        // Resolving against config.defaultRegion() would find it in us-east-1
        // and let the cluster through, which is the bug.
        AwsException ex = assertThrows(AwsException.class, () -> service.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(service.listClusters().isEmpty());
    }

    @Test
    void describeCluster() {
        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("my-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        eksService.createCluster(req);

        Cluster described = eksService.describeCluster("my-cluster");
        assertEquals("my-cluster", described.getName());
    }

    @Test
    void describeClusterNotFound() {
        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.describeCluster("nonexistent"));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void listClusters() {
        CreateClusterRequest req1 = new CreateClusterRequest();
        req1.setName("cluster-a");
        req1.setRoleArn("arn:aws:iam::000000000000:role/eks-role");

        CreateClusterRequest req2 = new CreateClusterRequest();
        req2.setName("cluster-b");
        req2.setRoleArn("arn:aws:iam::000000000000:role/eks-role");

        eksService.createCluster(req1);
        eksService.createCluster(req2);

        List<String> names = eksService.listClusters();
        assertEquals(2, names.size());
        assertTrue(names.contains("cluster-a"));
        assertTrue(names.contains("cluster-b"));
    }

    @Test
    void listClustersAcceptsBlankAndLowercaseAllIncludeAndRefusesOtherValues() {
        eksService.createCluster(clusterRequest("cluster-include"));

        assertEquals(List.of("cluster-include"), eksService.listClusters(null, null, null).items());
        assertEquals(List.of("cluster-include"), eksService.listClusters(null, null, List.of()).items());
        assertEquals(List.of("cluster-include"), eksService.listClusters(null, null, List.of("")).items());
        assertEquals(List.of("cluster-include"), eksService.listClusters(null, null, List.of("all")).items());

        for (List<String> invalid : List.of(
                List.of("ALL"),
                List.of("All"),
                List.of("external"),
                List.of("all", "external"),
                List.of(" "))) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> eksService.listClusters(null, null, invalid));
            assertEquals("InvalidParameterException", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }
    }

    @Test
    void deleteCluster() {
        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("to-delete");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        eksService.createCluster(req);

        Cluster deleted = eksService.deleteCluster("to-delete");
        assertEquals(ClusterStatus.DELETING, deleted.getStatus());
        assertTrue(eksService.listClusters().isEmpty());
    }

    /**
     * EKS's default publicAccessCidrs is 0.0.0.0/0 "and additionally ::/0 for dual-stack IPv6 clusters" (API
     * reference): a cluster naming none, with or without a resourcesVpcConfig, stores its family's default.
     */
    @Test
    void createClusterStoresTheDefaultPublicAccessCidrsOfItsIpFamily() {
        for (String family : List.of("ipv4", "ipv6")) {
            for (boolean withVpcConfig : new boolean[]{false, true}) {
                CreateClusterRequest create = new CreateClusterRequest();
                create.setName("default-cidrs-" + family + "-" + withVpcConfig);
                create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
                create.setKubernetesNetworkConfig(network(family, null));
                if (withVpcConfig) {
                    ResourcesVpcConfig vpc = new ResourcesVpcConfig();
                    vpc.setEndpointPublicAccess(true);
                    create.setResourcesVpcConfig(vpc);
                }
                eksService.createCluster(create);

                assertEquals("ipv6".equals(family) ? List.of("0.0.0.0/0", "::/0") : List.of("0.0.0.0/0"),
                        eksService.describeCluster(create.getName()).getResourcesVpcConfig().getPublicAccessCidrs(),
                        create.getName());
            }
        }
    }

    @Test
    void updateClusterConfigRefusesBadPublicAccessCidrsOnAnIpv4ClusterAndChangesNothing() {
        EksAddonService addons = mock(EksAddonService.class);
        Update recorded = new Update("u", "Successful", "EndpointAccessUpdate", List.of(), 0, List.of());
        when(addons.recordUpdate(any(), anyString(), any(), any(), any())).thenReturn(recorded);
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2Service,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), addons);
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("cidr-cluster");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        service.createCluster(create);
        for (String cidr : List.of("10.0.0.0/33", "::/0")) {
            ResourcesVpcConfig vpc = new ResourcesVpcConfig();
            vpc.setEndpointPublicAccess(false);
            vpc.setPublicAccessCidrs(List.of(cidr));
            AwsException e = assertThrows(AwsException.class, () -> service.updateClusterConfig(
                    "cidr-cluster", new UpdateClusterConfigRequest(vpc, null, null, null, null)), cidr);
            assertEquals("InvalidParameterException", e.getErrorCode(), cidr);
            ResourcesVpcConfig stored = service.describeCluster("cidr-cluster").getResourcesVpcConfig();
            assertEquals(Boolean.TRUE, stored.getEndpointPublicAccess(), cidr);
            assertEquals(List.of("0.0.0.0/0"), stored.getPublicAccessCidrs(), cidr);
        }
        verify(addons, never()).recordUpdate(any(), anyString(), any(), any(), any());
    }

    @Test
    void createClusterGivesExtendedSupportUnlessTheRequestAsksForStandard() {
        CreateClusterRequest noSupportType = new CreateClusterRequest();
        noSupportType.setName("policy-default");
        noSupportType.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        noSupportType.setUpgradePolicy(new UpgradePolicy(null));
        assertEquals(new UpgradePolicy("EXTENDED"), eksService.createCluster(noSupportType).getUpgradePolicy());

        CreateClusterRequest standard = new CreateClusterRequest();
        standard.setName("policy-standard");
        standard.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        standard.setUpgradePolicy(new UpgradePolicy("STANDARD"));
        eksService.createCluster(standard);
        assertEquals(new UpgradePolicy("STANDARD"), eksService.describeCluster("policy-standard").getUpgradePolicy());

        CreateClusterRequest bogus = new CreateClusterRequest();
        bogus.setName("policy-bogus");
        bogus.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        bogus.setUpgradePolicy(new UpgradePolicy("standard"));
        AwsException e = assertThrows(AwsException.class, () -> eksService.createCluster(bogus));
        assertEquals("InvalidParameterException", e.getErrorCode());
        assertEquals("Invalid supportType 'standard'. Valid values: STANDARD | EXTENDED", e.getMessage());
        assertFalse(eksService.listClusters().contains("policy-bogus"));
    }

    @Test
    void standardSupportIsRefusedForAVersionPastItsEndOfStandardSupport() {
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("policy-retired");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        create.setVersion("1.30");
        create.setUpgradePolicy(new UpgradePolicy("STANDARD"));
        AwsException refused = assertThrows(AwsException.class, () -> eksService.createCluster(create));
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals("The requested Kubernetes version \"1.30\" is only supported under extended support. "
                + "Please change the supportType to extended support to create the cluster.", refused.getMessage());
        assertFalse(eksService.listClusters().contains("policy-retired"));

        create.setUpgradePolicy(null);
        eksService.createCluster(create);
        AwsException update = assertThrows(AwsException.class, () -> eksService.updateClusterConfig("policy-retired",
                new UpdateClusterConfigRequest(null, null, null, new UpgradePolicy("STANDARD"), null)));
        assertEquals("InvalidParameterException", update.getErrorCode());
        assertEquals("The Kubernetes version \"1.30\" is not in standard support. Please update the cluster to a "
                + "version in standard support to change the supportType", update.getMessage());
        assertEquals(new UpgradePolicy("EXTENDED"), eksService.describeCluster("policy-retired").getUpgradePolicy());
    }

    @Test
    void standardSupportIsAcceptedForAVersionTheCalendarDoesNotListYet() {
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("policy-newest");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        create.setVersion("1.38");
        create.setUpgradePolicy(new UpgradePolicy("STANDARD"));

        assertEquals(new UpgradePolicy("STANDARD"), eksService.createCluster(create).getUpgradePolicy());
    }

    @Test
    void aClusterStoredBeforeFlociKeptTheUpgradePolicyReportsExtendedSupport() throws Exception {
        // AWS gave existing clusters extended support too.
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        Cluster stored = mapper.readValue("{\"name\":\"old\"}", Cluster.class);

        assertEquals("EXTENDED", mapper.valueToTree(stored).path("upgradePolicy").path("supportType").asString());
    }

    private EksService serviceRecordingUpdates(EksAddonService addons) {
        when(addons.recordUpdate(any(), anyString(), any(), any(), any())).thenReturn(
                new Update("u", "Successful", "VpcConfigUpdate", List.of(), 0, List.of()));
        return new EksService(storageFactory, testConfig(), regionResolver, null, ec2Service,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), addons);
    }

    private static String defaultSubnet(String zone) {
        return Ec2Service.defaultSubnetId("us-east-1", zone, "000000000000");
    }

    private static UpdateClusterConfigRequest vpcUpdate(ResourcesVpcConfig vpc) {
        return new UpdateClusterConfigRequest(vpc, null, null, null, null);
    }

    @Test
    void aClusterNotHeldIsReportedWithAFullStop() {
        AwsException e = assertThrows(AwsException.class, () -> eksService.describeCluster("no-such-cluster"));
        assertEquals("No cluster found for name: no-such-cluster.", e.getMessage());
        e = assertThrows(AwsException.class, () -> eksService.updateClusterConfig("no-such-cluster",
                new UpdateClusterConfigRequest(null, null, null, new UpgradePolicy("EXTENDED"), null)));
        assertEquals("No cluster found for name: no-such-cluster.", e.getMessage());
    }

    @Test
    void createClusterKeepsTheControlPlaneEgressModeAndReportsAwsManagedWhenNoneWasGiven() {
        CreateClusterRequest plain = new CreateClusterRequest();
        plain.setName("egress-default");
        plain.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        assertEquals("AWS_MANAGED", eksService.createCluster(plain).getResourcesVpcConfig().getControlPlaneEgressMode());

        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setControlPlaneEgressMode("CUSTOMER_ISOLATED");
        CreateClusterRequest isolated = new CreateClusterRequest();
        isolated.setName("egress-isolated");
        isolated.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        isolated.setResourcesVpcConfig(vpc);
        eksService.createCluster(isolated);
        assertEquals("CUSTOMER_ISOLATED",
                eksService.describeCluster("egress-isolated").getResourcesVpcConfig().getControlPlaneEgressMode());
    }

    @Test
    void aControlPlaneEgressModeOutsideTheModelledSetIsRefusedOnCreateAndUpdate() {
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setControlPlaneEgressMode("PUBLIC");
        CreateClusterRequest bad = new CreateClusterRequest();
        bad.setName("egress-bad");
        bad.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        bad.setResourcesVpcConfig(vpc);
        assertEquals("InvalidParameterException",
                assertThrows(AwsException.class, () -> eksService.createCluster(bad)).getErrorCode());

        CreateClusterRequest ok = new CreateClusterRequest();
        ok.setName("egress-ok");
        ok.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        eksService.createCluster(ok);
        AwsException e = assertThrows(AwsException.class, () -> eksService.updateClusterConfig("egress-ok",
                vpcUpdate(vpc)));
        assertEquals("InvalidParameterException", e.getErrorCode());
        assertTrue(e.getMessage().contains("controlPlaneEgressMode"), e.getMessage());
    }

    @Test
    void resubmittingTheStoredSubnetsAloneRecordsAVpcConfigUpdate() {
        EksAddonService addons = mock(EksAddonService.class);
        EksService service = serviceRecordingUpdates(addons);
        ResourcesVpcConfig created = new ResourcesVpcConfig();
        created.setSubnetIds(List.of(defaultSubnet("a"), defaultSubnet("b")));
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("vpc-same");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        create.setResourcesVpcConfig(created);
        service.createCluster(create);

        ResourcesVpcConfig same = new ResourcesVpcConfig();
        same.setSubnetIds(List.of(defaultSubnet("a"), defaultSubnet("b")));
        service.updateClusterConfig("vpc-same", vpcUpdate(same));
        verify(addons).recordUpdate(any(), eq("VpcConfigUpdate"), any(), any(), any());
    }

    @Test
    void resubmittedSubnetsWithAnEndpointChangeAreTwoTypesOfUpdate() {
        EksAddonService addons = mock(EksAddonService.class);
        EksService service = serviceRecordingUpdates(addons);
        ResourcesVpcConfig created = new ResourcesVpcConfig();
        created.setSubnetIds(List.of(defaultSubnet("a"), defaultSubnet("b")));
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("vpc-mixed");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        create.setResourcesVpcConfig(created);
        service.createCluster(create);

        ResourcesVpcConfig mixed = new ResourcesVpcConfig();
        mixed.setSubnetIds(List.of(defaultSubnet("a"), defaultSubnet("b")));
        mixed.setEndpointPrivateAccess(true);
        AwsException e = assertThrows(AwsException.class, () -> service.updateClusterConfig("vpc-mixed", vpcUpdate(mixed)));
        assertEquals("Only one type of update can be allowed.", e.getMessage());
        verify(addons, never()).recordUpdate(any(), anyString(), any(), any(), any());
    }

    @Test
    void reportedClusterIsAwsManagedForAStoredClusterWithoutAnEgressMode() {
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("egress-legacy");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        eksService.createCluster(create);
        eksService.describeCluster("egress-legacy").getResourcesVpcConfig().setControlPlaneEgressMode(null);

        Cluster stored = eksService.describeCluster("egress-legacy");

        assertEquals("AWS_MANAGED",
                EksService.withReportedDefaults(stored).getResourcesVpcConfig().getControlPlaneEgressMode());
        // Reporting must not write the default onto the live record a concurrent update may be changing.
        assertNull(eksService.describeCluster("egress-legacy").getResourcesVpcConfig().getControlPlaneEgressMode());
    }

    /**
     * The running node, Floci's DNS and its port 443 follow a change of endpoint access (private, public, or the public
     * access CIDRs), from an update or a stack rollback, with the record as it was saved; a rollback that leaves the
     * access as it is doesn't reach them.
     */
    @Test
    void theRunningClusterFollowsAChangeOfEndpointAccess() {
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        Cluster running = new Cluster();
        running.setName("private-running");
        running.setArn("arn:aws:eks:us-east-1:000000000000:cluster/private-running");
        running.setStatus(ClusterStatus.ACTIVE);
        running.setContainerId("k3s-private-running");
        running.setResourcesVpcConfig(endpointAccess(true, false));
        clusterStore.putForAccount("000000000000", EksService.clusterKey("us-east-1", "private-running"), running);
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        EksAddonService addons = mock(EksAddonService.class);
        when(addons.recordUpdate(any(), anyString(), any(), any(), any()))
                .thenReturn(new Update("u", "Successful", "EndpointAccessUpdate", List.of(), 0, List.of()));
        EksService service = new EksService(fixedStorageFactory(clusterStore), testConfig(false),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), addons);

        service.updateClusterConfig("private-running", vpcUpdate(endpointAccess(true, true)));
        verify(clusterManager).endpointAccessChanged(running, true);
        assertEquals(Boolean.TRUE, running.getResourcesVpcConfig().getEndpointPrivateAccess());
        // Public access alone: port 443 and the DNS answer read it.
        service.updateClusterConfig("private-running", vpcUpdate(endpointAccess(false, true)));
        verify(clusterManager).endpointAccessChanged(running, false);
        assertEquals(Boolean.FALSE, running.getResourcesVpcConfig().getEndpointPublicAccess());

        service.restoreClusterConfig("private-running", endpointAccess(true, false), null, null, null);
        verify(clusterManager, times(2)).endpointAccessChanged(running, true);
        assertEquals(Boolean.FALSE, running.getResourcesVpcConfig().getEndpointPrivateAccess());
        service.restoreClusterConfig("private-running", endpointAccess(true, false), null, null, null);
        verify(clusterManager, times(3)).endpointAccessChanged(any(), anyBoolean());
        // A snapshot without private access names it off, as the stored FALSE does.
        ResourcesVpcConfig unnamed = endpointAccess(true, false);
        unnamed.setEndpointPrivateAccess(null);
        service.restoreClusterConfig("private-running", unnamed, null, null, null);
        verify(clusterManager, times(3)).endpointAccessChanged(any(), anyBoolean());
        // The public access CIDRs alone.
        ResourcesVpcConfig narrowed = endpointAccess(true, false);
        narrowed.setPublicAccessCidrs(List.of("203.0.113.0/24"));
        service.restoreClusterConfig("private-running", narrowed, null, null, null);
        verify(clusterManager, times(2)).endpointAccessChanged(running, false);
        assertEquals(List.of("203.0.113.0/24"), running.getResourcesVpcConfig().getPublicAccessCidrs());
    }

    private static ResourcesVpcConfig endpointAccess(boolean publicAccess, boolean privateAccess) {
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setEndpointPublicAccess(publicAccess);
        vpc.setEndpointPrivateAccess(privateAccess);
        return vpc;
    }

    @Test
    void restoreClusterConfigPutsBackTheSubnetsAndSecurityGroups() {
        EksService service = serviceRecordingUpdates(mock(EksAddonService.class));
        ResourcesVpcConfig created = new ResourcesVpcConfig();
        created.setSubnetIds(List.of(defaultSubnet("a"), defaultSubnet("b")));
        created.setSecurityGroupIds(List.of("sg-1"));
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("vpc-restore");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        create.setResourcesVpcConfig(created);
        service.createCluster(create);
        ResourcesVpcConfig changed = new ResourcesVpcConfig();
        changed.setSubnetIds(List.of(defaultSubnet("b"), defaultSubnet("c")));
        changed.setSecurityGroupIds(List.of("sg-2"));
        service.updateClusterConfig("vpc-restore", vpcUpdate(changed));

        ResourcesVpcConfig before = new ResourcesVpcConfig();
        before.setSubnetIds(List.of(defaultSubnet("a"), defaultSubnet("b")));
        before.setSecurityGroupIds(List.of("sg-1"));
        service.restoreClusterConfig("vpc-restore", before, null, null, null);

        ResourcesVpcConfig stored = service.describeCluster("vpc-restore").getResourcesVpcConfig();
        assertEquals(List.of(defaultSubnet("a"), defaultSubnet("b")), stored.getSubnetIds());
        assertEquals(List.of("sg-1"), stored.getSecurityGroupIds());
    }

    @Test
    void anUpdateThatChangesNothingNamedNamesDeletionProtectionAmongWhatIsSupported() {
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("empty-update");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        eksService.createCluster(create);
        AwsException e = assertThrows(AwsException.class, () -> eksService.updateClusterConfig("empty-update",
                new UpdateClusterConfigRequest(null, null, null, null, null)));
        assertTrue(e.getMessage().contains("deletionProtection"), e.getMessage());
    }

    @Test
    void updateClusterConfigAppliesChangedSubnetsAndSecurityGroups() {
        EksAddonService addons = mock(EksAddonService.class);
        EksService service = serviceRecordingUpdates(addons);
        ResourcesVpcConfig created = new ResourcesVpcConfig();
        created.setSubnetIds(List.of(defaultSubnet("a"), defaultSubnet("b")));
        created.setSecurityGroupIds(List.of("sg-1"));
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("vpc-update");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        create.setResourcesVpcConfig(created);
        service.createCluster(create);

        ResourcesVpcConfig requested = new ResourcesVpcConfig();
        requested.setSubnetIds(List.of(defaultSubnet("b"), defaultSubnet("c")));
        requested.setSecurityGroupIds(List.of("sg-2", "sg-3"));
        service.updateClusterConfig("vpc-update", vpcUpdate(requested));

        verify(addons).recordUpdate(any(), eq("VpcConfigUpdate"), eq(List.of(
                new UpdateParam("Subnets", "[\"" + defaultSubnet("b") + "\",\"" + defaultSubnet("c") + "\"]"),
                new UpdateParam("SecurityGroups", "[\"sg-2\",\"sg-3\"]"))), any(), any());
        ResourcesVpcConfig stored = service.describeCluster("vpc-update").getResourcesVpcConfig();
        assertEquals(List.of(defaultSubnet("b"), defaultSubnet("c")), stored.getSubnetIds());
        assertEquals(List.of("sg-2", "sg-3"), stored.getSecurityGroupIds());
        assertEquals(Ec2Service.defaultVpcId("us-east-1", "000000000000"), stored.getVpcId());
    }

    @Test
    void updateClusterConfigRefusesSubnetsAndSecurityGroupsEksRefusesAndChangesNothing() {
        EksAddonService addons = mock(EksAddonService.class);
        EksService service = serviceRecordingUpdates(addons);
        ResourcesVpcConfig created = new ResourcesVpcConfig();
        created.setSubnetIds(List.of(defaultSubnet("a"), defaultSubnet("b")));
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("vpc-refuse");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        create.setResourcesVpcConfig(created);
        service.createCluster(create);
        String otherVpc = ec2Service.createVpc("us-east-1", "10.9.0.0/16", false).getVpcId();
        String foreignSubnet = ec2Service.createSubnet("us-east-1", otherVpc, "10.9.1.0/24", "us-east-1a").getSubnetId();

        List<ResourcesVpcConfig> refused = new ArrayList<>();
        for (List<String> subnets : List.of(List.of(defaultSubnet("a")), List.of(defaultSubnet("a"), "subnet-nope"), List.of(defaultSubnet("a"), defaultSubnet("a")),
                List.of(defaultSubnet("a"), foreignSubnet))) {
            ResourcesVpcConfig vpc = new ResourcesVpcConfig();
            vpc.setSubnetIds(subnets);
            refused.add(vpc);
        }
        ResourcesVpcConfig tooManyGroups = new ResourcesVpcConfig();
        tooManyGroups.setSecurityGroupIds(List.of("sg-1", "sg-2", "sg-3", "sg-4", "sg-5", "sg-6"));
        refused.add(tooManyGroups);
        for (ResourcesVpcConfig vpc : refused) {
            AwsException e = assertThrows(AwsException.class,
                    () -> service.updateClusterConfig("vpc-refuse", vpcUpdate(vpc)));
            assertEquals("InvalidParameterException", e.getErrorCode());
        }
        assertEquals(List.of(defaultSubnet("a"), defaultSubnet("b")),
                service.describeCluster("vpc-refuse").getResourcesVpcConfig().getSubnetIds());
        verify(addons, never()).recordUpdate(any(), anyString(), any(), any(), any());
    }

    @Test
    void updateClusterConfigSetsTheControlPlaneEgressModeAndNeverMovesBackToAwsManaged() {
        EksAddonService addons = mock(EksAddonService.class);
        EksService service = serviceRecordingUpdates(addons);
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("egress-update");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        service.createCluster(create);

        ResourcesVpcConfig routed = new ResourcesVpcConfig();
        routed.setControlPlaneEgressMode("CUSTOMER_ROUTED");
        service.updateClusterConfig("egress-update", vpcUpdate(routed));
        verify(addons).recordUpdate(any(), eq("ControlPlaneEgressUpdate"),
                eq(List.of(new UpdateParam("ControlPlaneEgressMode", "CUSTOMER_ROUTED"))), any(), any());
        assertEquals("CUSTOMER_ROUTED",
                service.describeCluster("egress-update").getResourcesVpcConfig().getControlPlaneEgressMode());

        ResourcesVpcConfig back = new ResourcesVpcConfig();
        back.setControlPlaneEgressMode("AWS_MANAGED");
        AwsException e = assertThrows(AwsException.class,
                () -> service.updateClusterConfig("egress-update", vpcUpdate(back)));
        assertEquals("InvalidParameterException", e.getErrorCode());
        assertEquals("CUSTOMER_ROUTED",
                service.describeCluster("egress-update").getResourcesVpcConfig().getControlPlaneEgressMode());

        ResourcesVpcConfig mixed = new ResourcesVpcConfig();
        mixed.setControlPlaneEgressMode("CUSTOMER_ISOLATED");
        mixed.setEndpointPrivateAccess(true);
        e = assertThrows(AwsException.class, () -> service.updateClusterConfig("egress-update", vpcUpdate(mixed)));
        assertEquals("Only one type of update can be allowed.", e.getMessage());
    }

    @Test
    void deleteClusterIsRefusedWhileDeletionProtectionIsOnAndUpdateClusterConfigTurnsItOff() {
        EksAddonService addons = mock(EksAddonService.class);
        EksService service = serviceRecordingUpdates(addons);
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("protected");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        create.setDeletionProtection(true);
        service.createCluster(create);
        assertTrue(service.describeCluster("protected").isDeletionProtection());

        AwsException e = assertThrows(AwsException.class, () -> service.deleteCluster("protected"));
        assertEquals("InvalidRequestException", e.getErrorCode());
        assertEquals("Cluster protected cannot be deleted while DeletionProtection is enabled.", e.getMessage());
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("protected").getStatus());

        UpdateClusterConfigRequest off = new UpdateClusterConfigRequest(null, null, null, null, null, null, null,
                null, false);
        service.updateClusterConfig("protected", off);
        verify(addons).recordUpdate(any(), eq("DeletionProtectionUpdate"),
                eq(List.of(new UpdateParam("DeletionProtection", "false"))), any(), any());
        assertFalse(service.describeCluster("protected").isDeletionProtection());
        e = assertThrows(AwsException.class, () -> service.updateClusterConfig("protected", off));
        assertEquals("InvalidParameterException", e.getErrorCode());

        assertEquals(ClusterStatus.DELETING, service.deleteCluster("protected").getStatus());
    }

    @Test
    void updateClusterConfigRecordsTheUpgradePolicyAsJsonAndRefusesAnUnknownSupportType() {
        EksAddonService addons = mock(EksAddonService.class);
        Update recorded = new Update("u", "Successful", "UpgradePolicyUpdate", List.of(), 0, List.of());
        when(addons.recordUpdate(any(), anyString(), any(), any(), any())).thenReturn(recorded);
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2Service,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), addons);
        CreateClusterRequest create = new CreateClusterRequest();
        create.setName("policy-update");
        create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        service.createCluster(create);

        AwsException e = assertThrows(AwsException.class, () -> service.updateClusterConfig("policy-update",
                new UpdateClusterConfigRequest(null, null, null, new UpgradePolicy("LONG"), null)));
        assertEquals("InvalidParameterException", e.getErrorCode());
        assertEquals(new UpgradePolicy("EXTENDED"), service.describeCluster("policy-update").getUpgradePolicy());
        verify(addons, never()).recordUpdate(any(), anyString(), any(), any(), any());

        UpdateClusterConfigRequest request =
                new UpdateClusterConfigRequest(null, null, null, new UpgradePolicy("STANDARD"), null);
        service.updateClusterConfig("policy-update", request);

        verify(addons).recordUpdate(any(), eq("UpgradePolicyUpdate"),
                eq(List.of(new UpdateParam("UpgradePolicy", "{\"supportType\":\"STANDARD\"}"))), any(), eq(request));
        assertEquals(new UpgradePolicy("STANDARD"), service.describeCluster("policy-update").getUpgradePolicy());
    }

    @Test
    void updateClusterConfigMovesTheAuthenticationModeOneStepForwardOnly() {
        EksAddonService addons = mock(EksAddonService.class);
        Update recorded = new Update("u", "Successful", "AuthenticationModeUpdate", List.of(), 0, List.of());
        when(addons.recordUpdate(any(), anyString(), any(), any(), any())).thenReturn(recorded);
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2Service,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), addons);
        List<String> modes = List.of("CONFIG_MAP", "API_AND_CONFIG_MAP", "API");
        for (int from = 0; from < modes.size(); from++) {
            for (int to = 0; to < modes.size(); to++) {
                String pair = modes.get(from) + " to " + modes.get(to);
                String name = "mode-" + from + "-" + to;
                CreateClusterRequest create = new CreateClusterRequest();
                create.setName(name);
                create.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
                create.setAccessConfig(new AccessConfig(modes.get(from), null));
                service.createCluster(create);
                UpdateClusterConfigRequest request = new UpdateClusterConfigRequest(
                        null, null, new AccessConfig(modes.get(to), null), null, null);
                if (to == from + 1) {
                    service.updateClusterConfig(name, request);
                    assertEquals(modes.get(to), service.describeCluster(name).getAccessConfig()
                            .authenticationMode(), pair);
                } else {
                    AwsException e = assertThrows(AwsException.class,
                            () -> service.updateClusterConfig(name, request), pair);
                    assertEquals("InvalidParameterException", e.getErrorCode(), pair);
                    assertEquals("Unsupported authentication mode update from " + pair,
                            e.getMessage(), pair);
                    assertEquals(modes.get(from), service.describeCluster(name).getAccessConfig()
                            .authenticationMode(), pair);
                }
            }
        }
    }

    @Test
    void deleteClusterDeletesAddons() {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return AccountAwareStorageBackend.inMemory("000000000000");
            }
        };

        EksAddonService mockAddons = mock(EksAddonService.class);
        EksService service = new EksService(storageFactory, testConfig(),
                new RegionResolver("us-east-1", "000000000000"), null, null,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), mockAddons);

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("addons-cluster-to-delete");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        service.createCluster(req);

        service.deleteCluster("addons-cluster-to-delete");
        verify(mockAddons).deleteClusterAddons(any(Cluster.class));
    }

    @Test
    void taggingOperations() {
        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("tagged-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        Cluster cluster = eksService.createCluster(req);

        String arn = cluster.getArn();

        // tagResource
        eksService.tagResource(arn, Map.of("env", "test", "team", "platform"));
        Map<String, String> tags = eksService.listTagsForResource(arn);
        assertEquals("test", tags.get("env"));
        assertEquals("platform", tags.get("team"));

        // untagResource
        eksService.untagResource(arn, List.of("env"));
        tags = eksService.listTagsForResource(arn);
        assertFalse(tags.containsKey("env"));
        assertEquals("platform", tags.get("team"));
    }

    @Test
    void createNodeGroupIncludesAwsShapeFields() {
        createTestCluster("my-eks-cluster");

        NodegroupScalingConfig scalingConfig = new NodegroupScalingConfig();
        scalingConfig.setMinSize(1);
        scalingConfig.setMaxSize(3);
        scalingConfig.setDesiredSize(1);

        CreateNodeGroupRequest nodeGroupRequest = new CreateNodeGroupRequest();
        nodeGroupRequest.setNodegroupName("my-eks-nodegroup");
        nodeGroupRequest.setNodeRole("arn:aws:iam::000000000000:role/role-name");
        nodeGroupRequest.setVersion("1.26");
        nodeGroupRequest.setReleaseVersion("1.26.12-20240329");
        nodeGroupRequest.setScalingConfig(scalingConfig);
        nodeGroupRequest.setSubnets(List.of("subnet-0e2907431c9988b72", "subnet-04ad87f71c6e5ab4d"));
        nodeGroupRequest.setInstanceTypes(List.of("t3.medium"));

        Nodegroup nodeGroup = eksService.createNodeGroup("my-eks-cluster", nodeGroupRequest);

        assertEquals("my-eks-nodegroup", nodeGroup.getNodegroupName());
        assertTrue(nodeGroup.getNodegroupArn().contains("nodegroup/my-eks-cluster/my-eks-nodegroup"));
        assertEquals("my-eks-cluster", nodeGroup.getClusterName());
        assertEquals(NodegroupStatus.ACTIVE, nodeGroup.getStatus());
        assertEquals("ON_DEMAND", nodeGroup.getCapacityType());
        assertEquals(3, nodeGroup.getScalingConfig().getMaxSize());
        assertEquals(List.of("t3.medium"), nodeGroup.getInstanceTypes());
        assertEquals("AL2_x86_64", nodeGroup.getAmiType());
        assertEquals("arn:aws:iam::000000000000:role/role-name", nodeGroup.getNodeRole());
        assertEquals(20, nodeGroup.getDiskSize());
        Map<?, ?> resources = (Map<?, ?>) nodeGroup.getResources();
        List<?> autoScalingGroups = (List<?>) resources.get("autoScalingGroups");
        assertEquals(1, autoScalingGroups.size());
        assertTrue(((Map<?, ?>) autoScalingGroups.getFirst()).get("name").toString()
                .startsWith("eks-my-eks-nodegroup-"));
        assertEquals(List.of(), ((Map<?, ?>) nodeGroup.getHealth()).get("issues"));
        assertEquals(1, ((Map<?, ?>) nodeGroup.getUpdateConfig()).get("maxUnavailable"));
        assertEquals("my-eks-nodegroup", eksService.listNodeGroups("my-eks-cluster").getFirst());
    }

    @Test
    void createNodeGroupDefaultsVersionFromCluster() {
        CreateClusterRequest clusterRequest = new CreateClusterRequest();
        clusterRequest.setName("my-eks-cluster");
        clusterRequest.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        clusterRequest.setVersion("1.30");
        eksService.createCluster(clusterRequest);

        Nodegroup nodeGroup = eksService.createNodeGroup("my-eks-cluster", nodeGroupRequest("my-eks-nodegroup"));

        assertEquals("1.30", nodeGroup.getVersion());
        assertEquals("1.30-eks-1", nodeGroup.getReleaseVersion());
    }

    @Test
    void firstNodeGroupSelectsAndRestartsTheSharedNodeOnce() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "capacity-cluster");

        service.createNodeGroup("capacity-cluster", nodeGroupRequest("first"));
        assertEquals("t3.medium", cluster.getNodeInstanceType());
        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("capacity-cluster").getStatus());
        verify(clusterManager).restartForNodeCapacity(cluster, "m5.large");

        service.createNodeGroup("capacity-cluster", nodeGroupRequest("second"));
        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("capacity-cluster").getStatus());
        verify(clusterManager).restartForNodeCapacity(cluster, "m5.large");
    }

    /**
     * Creating or deleting a node group on a running cluster sets the node's control plane taint again, as the node
     * runs user pods only while it stands for a node group's nodes.
     */
    @Test
    void aNodeGroupCreatedOrDeletedOnARunningClusterSetsTheControlPlaneTaint() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "tainted-cluster");

        service.createNodeGroup("tainted-cluster", nodeGroupRequest("first"));
        verify(clusterManager, never()).applyControlPlaneTaint(any(), any());

        when(clusterManager.isReady(cluster)).thenReturn(true);
        service.pollClusterReadiness();
        verify(clusterManager, times(1)).applyControlPlaneTaint(any(), eq(cluster.getContainerId()));

        service.deleteNodeGroup("tainted-cluster", "first");
        verify(clusterManager, times(2)).applyControlPlaneTaint(any(), eq(cluster.getContainerId()));
    }

    @Test
    void readinessPollerFinalizesTheReplacedNodeOfAnActiveCluster() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "replaced-node");

        service.createNodeGroup("replaced-node", nodeGroupRequest("first"));
        assertTrue(cluster.isFinalizePending());

        service.pollClusterReadiness();
        verify(clusterManager, never()).finalizeCluster(cluster);
        assertTrue(cluster.isFinalizePending());
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("replaced-node").getStatus());

        when(clusterManager.isReady(cluster)).thenReturn(true);
        service.pollClusterReadiness();
        verify(clusterManager).finalizeCluster(cluster);
        assertFalse(cluster.isFinalizePending());
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("replaced-node").getStatus());

        service.pollClusterReadiness();
        verify(clusterManager).finalizeCluster(cluster);
    }

    @Test
    void firstNodeGroupStaysCreatingUntilItsReplacedNodeIsReady() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "creating-until-ready");

        Nodegroup created = service.createNodeGroup("creating-until-ready", nodeGroupRequest("first"));

        assertEquals(NodegroupStatus.CREATING, created.getStatus());
        assertEquals(NodegroupStatus.CREATING,
                service.describeNodeGroup("creating-until-ready", "first").getStatus());
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("creating-until-ready").getStatus());

        service.pollClusterReadiness();
        assertEquals(NodegroupStatus.CREATING,
                service.describeNodeGroup("creating-until-ready", "first").getStatus());

        when(clusterManager.isReady(cluster)).thenReturn(true);
        service.pollClusterReadiness();
        assertEquals(NodegroupStatus.ACTIVE,
                service.describeNodeGroup("creating-until-ready", "first").getStatus());
        verify(clusterManager).applyControlPlaneTaint(any(), eq(cluster.getContainerId()));
    }

    @Test
    void nodeGroupCreatedWhileTheReplacedNodeStartsWaitsForTheSameNodeWithoutAnotherSwap() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "waiting-second");

        service.createNodeGroup("waiting-second", nodeGroupRequest("first"));
        CreateNodeGroupRequest secondRequest = nodeGroupRequest("second");
        secondRequest.setInstanceTypes(List.of("m5.large"));
        Nodegroup second = service.createNodeGroup("waiting-second", secondRequest);

        assertEquals(NodegroupStatus.CREATING, second.getStatus());
        verify(clusterManager, times(1)).restartForNodeCapacity(cluster, "m5.large");

        when(clusterManager.isReady(cluster)).thenReturn(true);
        service.pollClusterReadiness();
        assertEquals(NodegroupStatus.ACTIVE, service.describeNodeGroup("waiting-second", "first").getStatus());
        assertEquals(NodegroupStatus.ACTIVE, service.describeNodeGroup("waiting-second", "second").getStatus());
        verify(clusterManager, times(1)).restartForNodeCapacity(cluster, "m5.large");
    }

    @Test
    void firstNodeGroupOnTheRunningNodesCapacityIsActiveAtOnce() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "same-capacity");
        cluster.setNodeInstanceType("t3.medium");

        Nodegroup created = service.createNodeGroup("same-capacity", nodeGroupRequest("first"));

        assertEquals(NodegroupStatus.ACTIVE, created.getStatus());
        verify(clusterManager, never()).restartForNodeCapacity(any(), anyString());
        assertFalse(cluster.isFinalizePending());
    }

    @Test
    void firstNodeGroupWhoseNodeCannotBeReplacedFailsInsteadOfWaiting() {
        EksClusterManager clusterManager = capacitySwapManager(false);
        EksService service = newService(clusterManager, false);
        activeClusterWithRunningNode(service, "failed-swap");

        Nodegroup failed = service.createNodeGroup("failed-swap", nodeGroupRequest("first"));

        assertEquals(NodegroupStatus.CREATE_FAILED, failed.getStatus());
    }

    @Test
    void recreatedClusterSwapsItsNodeForItsFirstNodeGroupAfterTheOldClusterWasDeleted() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        activeClusterWithRunningNode(service, "recreated");
        service.createNodeGroup("recreated", nodeGroupRequest("first"));
        service.deleteNodeGroup("recreated", "first");
        service.deleteCluster("recreated");

        Cluster recreated = activeClusterWithRunningNode(service, "recreated");
        Nodegroup first = service.createNodeGroup("recreated", nodeGroupRequest("first"));

        assertEquals(NodegroupStatus.CREATING, first.getStatus());
        verify(clusterManager, times(2)).restartForNodeCapacity(any(), eq("m5.large"));
        assertEquals("t3.medium", recreated.getNodeInstanceType());
    }

    private EksService serviceOverStores(Map<String, AccountAwareStorageBackend<?>> stores,
                                         EksClusterManager clusterManager) {
        StorageFactory shared = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName,
                        ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
            }
        };
        return new EksService(shared, testConfig(false), new RegionResolver("us-east-1", "000000000000"),
                clusterManager, null, new EksOidcService(shared, JacksonConfig.jsonMapper()),
                mock(EksAccessEntryService.class), mock(EksPodIdentityAssociationService.class));
    }

    private EksService restartAfterCapacitySwap(Map<String, AccountAwareStorageBackend<?>> stores,
                                                EksClusterManager clusterManager, String clusterName) {
        EksService before = serviceOverStores(stores, clusterManager);
        activeClusterWithRunningNode(before, clusterName);
        before.createNodeGroup(clusterName, nodeGroupRequest("first"));
        Cluster persisted = before.describeCluster(clusterName);
        persisted.setContainerId(null);
        persisted.setFinalizePending(false);
        return serviceOverStores(stores, clusterManager);
    }

    @Test
    void nodeGroupLeftCreatingByARestartWaitsForTheRestoredNode() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService restarted = restartAfterCapacitySwap(new HashMap<>(), clusterManager, "restored-waiting");
        try {
            restarted.init();

            assertEquals(ClusterStatus.CREATING, restarted.describeCluster("restored-waiting").getStatus());
            assertEquals(NodegroupStatus.CREATING,
                    restarted.describeNodeGroup("restored-waiting", "first").getStatus());

            when(clusterManager.isReady(any())).thenReturn(true);
            restarted.pollClusterReadiness();
            assertEquals(ClusterStatus.ACTIVE, restarted.describeCluster("restored-waiting").getStatus());
            assertEquals(NodegroupStatus.ACTIVE,
                    restarted.describeNodeGroup("restored-waiting", "first").getStatus());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void nodeGroupLeftCreatingByARestartBecomesActiveWhenItsClusterIsMetadataOnly() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService restarted = restartAfterCapacitySwap(new HashMap<>(), clusterManager, "metadata-only");
        try {
            when(clusterManager.isDockerReachable()).thenReturn(false);
            doThrow(new RuntimeException("no Docker daemon")).when(clusterManager).restoreCluster(any());

            restarted.init();

            assertEquals(ClusterStatus.ACTIVE, restarted.describeCluster("metadata-only").getStatus());
            assertEquals(NodegroupStatus.ACTIVE, restarted.describeNodeGroup("metadata-only", "first").getStatus());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void nodeGroupLeftCreatingByARestartFailsWhenItsClusterCannotBeRestored() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService restarted = restartAfterCapacitySwap(new HashMap<>(), clusterManager, "unrestorable");
        try {
            when(clusterManager.isDockerReachable()).thenReturn(true);
            doThrow(new RuntimeException("bad container state")).when(clusterManager).restoreCluster(any());

            restarted.init();

            assertEquals(ClusterStatus.FAILED, restarted.describeCluster("unrestorable").getStatus());
            assertEquals(NodegroupStatus.CREATE_FAILED, restarted.describeNodeGroup("unrestorable", "first").getStatus());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void nodeGroupOfAClusterNamedOutsideTheAwsCharsetFailsInsteadOfWaitingForever() {
        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        AccountAwareStorageBackend<Cluster> clusters = AccountAwareStorageBackend.inMemory("000000000000");
        AccountAwareStorageBackend<Nodegroup> nodeGroups = AccountAwareStorageBackend.inMemory("000000000000");
        stores.put("eks-clusters.json", clusters);
        stores.put("eks-nodegroups.json", nodeGroups);
        Cluster legacy = new Cluster();
        legacy.setName("bad.name");
        legacy.setArn("arn:aws:eks:us-east-1:000000000000:cluster/bad.name");
        legacy.setStatus(ClusterStatus.ACTIVE);
        clusters.putForAccount("000000000000", "us-east-1::bad.name", legacy);
        Nodegroup group = new Nodegroup();
        group.setNodegroupName("first");
        group.setClusterName("bad.name");
        group.setStatus(NodegroupStatus.CREATING);
        nodeGroups.putForAccount("000000000000", "us-east-1::bad.name/first", group);
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService restarted = serviceOverStores(stores, clusterManager);
        try {
            restarted.init();

            assertEquals(ClusterStatus.FAILED, restarted.describeCluster("bad.name").getStatus());
            assertEquals(NodegroupStatus.CREATE_FAILED, restarted.describeNodeGroup("bad.name", "first").getStatus());
            verify(clusterManager, never()).restoreCluster(any());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void readinessPollingDoesNotActivateANodeGroupWhoseUserDataIsStillRunning() throws Exception {
        String clusterName = "polled-during-bootstrap";
        EksClusterManager clusterManager = capacitySwapManager(true);
        AutoScalingService autoScaling = mock(AutoScalingService.class);
        EksService service = serviceWithAutoScaling(clusterManager, autoScaling, false, ec2Service);
        Cluster cluster = activeClusterWithRunningNode(service, clusterName);
        String userData = Base64.getEncoder().encodeToString("echo bootstrap\n".getBytes(StandardCharsets.UTF_8));
        LaunchTemplateData templateData = new LaunchTemplateData();
        templateData.setUserData(userData);
        LaunchTemplate template = ec2Service.createLaunchTemplate("us-east-1", "polled-bootstrap-template",
                templateData, null, null);
        CreateNodeGroupRequest request = nodeGroupRequest("first");
        request.setLaunchTemplate(Map.of("id", template.getLaunchTemplateId(), "version", "1"));
        CountDownLatch bootstrapStarted = new CountDownLatch(1);
        CountDownLatch releaseBootstrap = new CountDownLatch(1);
        when(clusterManager.executeUserData(any(), eq("first"), eq(userData))).thenAnswer(invocation -> {
            bootstrapStarted.countDown();
            assertTrue(releaseBootstrap.await(10, TimeUnit.SECONDS));
            return UserDataPipeline.ExecutionResult.success(0L, "ok");
        });
        when(clusterManager.isReady(cluster)).thenReturn(true);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Nodegroup> created = executor.submit(() -> service.createNodeGroup(clusterName, request));
            assertTrue(bootstrapStarted.await(10, TimeUnit.SECONDS));

            service.pollClusterReadiness();
            assertEquals(NodegroupStatus.CREATING, service.describeNodeGroup(clusterName, "first").getStatus());

            releaseBootstrap.countDown();
            assertEquals(NodegroupStatus.ACTIVE, created.get(10, TimeUnit.SECONDS).getStatus());
            verify(clusterManager, times(1)).applyControlPlaneTaint(any(), eq(cluster.getContainerId()));
        } finally {
            releaseBootstrap.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void nodeGroupWhoseUserDataWasRunningAtARestartFailsWhileAnotherWaitsForTheRestoredNode() {
        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        AccountAwareStorageBackend<Nodegroup> nodeGroups = AccountAwareStorageBackend.inMemory("000000000000");
        stores.put("eks-nodegroups.json", nodeGroups);
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService before = serviceOverStores(stores, clusterManager);
        Cluster cluster = activeClusterWithRunningNode(before, "interrupted-bootstrap");
        cluster.setContainerId(null);
        cluster.setFinalizePending(false);
        Nodegroup bootstrapping = new Nodegroup();
        bootstrapping.setNodegroupName("bootstrapping");
        bootstrapping.setClusterName("interrupted-bootstrap");
        bootstrapping.setStatus(NodegroupStatus.CREATING);
        bootstrapping.setBootstrapPending(true);
        nodeGroups.putForAccount("000000000000", "us-east-1::interrupted-bootstrap/bootstrapping", bootstrapping);
        Nodegroup waiting = new Nodegroup();
        waiting.setNodegroupName("waiting");
        waiting.setClusterName("interrupted-bootstrap");
        waiting.setStatus(NodegroupStatus.CREATING);
        nodeGroups.putForAccount("000000000000", "us-east-1::interrupted-bootstrap/waiting", waiting);
        EksService restarted = serviceOverStores(stores, clusterManager);
        try {
            restarted.init();

            Nodegroup failed = restarted.describeNodeGroup("interrupted-bootstrap", "bootstrapping");
            assertEquals(NodegroupStatus.CREATE_FAILED, failed.getStatus());
            assertNotNull(failed.getHealth());
            assertEquals(NodegroupStatus.CREATING,
                    restarted.describeNodeGroup("interrupted-bootstrap", "waiting").getStatus());
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void clusterDeletedThroughTheAccountPathForgetsTheNodeGroupItWaitedFor() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        activeClusterWithRunningNode(service, "account-delete");
        service.createNodeGroup("account-delete", nodeGroupRequest("first"));

        service.deleteClusterForAccount("000000000000", "account-delete");
        createdStorage("eks-nodegroups.json").deleteForAccount("000000000000", "us-east-1::account-delete/first");
        activeClusterWithRunningNode(service, "account-delete");
        service.createNodeGroup("account-delete", nodeGroupRequest("first"));

        verify(clusterManager, times(2)).restartForNodeCapacity(any(), eq("m5.large"));
    }

    @Test
    void readinessPollerSetsUpAndFinalizesANodeStartedAgainAfterItExited() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "restarted-node");
        when(clusterManager.nodeRestart(cluster)).thenReturn(7L);

        // Its API server not answering yet, isReady (which starts the node's setup once it does) is asked again.
        service.pollClusterReadiness();
        verify(clusterManager).isReady(cluster);
        verify(clusterManager, never()).finalizeCluster(cluster);

        when(clusterManager.isReady(cluster)).thenReturn(true);
        service.pollClusterReadiness();
        verify(clusterManager).finalizeCluster(cluster);
        // Only the restart read before the finalize is marked done.
        verify(clusterManager).restartedNodeFinalized(cluster, 7L);
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("restarted-node").getStatus());

        when(clusterManager.nodeRestart(cluster)).thenReturn(0L);
        service.pollClusterReadiness();
        verify(clusterManager).finalizeCluster(cluster);
    }

    @Test
    void aNodeExitOfAnActiveClusterStartsItsNodeAgain() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "exited-node");
        EksClusterManager.NodeExit exit = new EksClusterManager.NodeExit(cluster, "existing-container", 1);

        service.onNodeExit(exit);

        verify(clusterManager).restartExitedNode(exit, cluster);
    }

    /**
     * A cluster whose control plane never became ready, its node left stopped after its restarts, is FAILED, and the
     * node group that waited for its node fails with it; an ACTIVE cluster's node left stopped keeps it ACTIVE.
     */
    @Test
    void aNeverReadyClusterWhoseNodeIsLeftStoppedIsFailedWithTheNodeGroupsThatWaitedForIt() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "never-ready");
        service.createNodeGroup("never-ready", nodeGroupRequest("first"));
        assertEquals(NodegroupStatus.CREATING, service.describeNodeGroup("never-ready", "first").getStatus());
        cluster.setStatus(ClusterStatus.CREATING);
        cluster.setCertificateAuthority(new CertificateAuthority(""));
        EksClusterManager.NodeExit exit = new EksClusterManager.NodeExit(cluster, "existing-container", 1);
        when(clusterManager.restartExitedNode(exit, cluster))
                .thenReturn(EksClusterManager.NodeExitOutcome.LEFT_STOPPED);

        service.onNodeExit(exit);

        assertEquals(ClusterStatus.FAILED, service.describeCluster("never-ready").getStatus());
        assertEquals(NodegroupStatus.CREATE_FAILED, service.describeNodeGroup("never-ready", "first").getStatus());

        Cluster active = activeClusterWithRunningNode(service, "was-ready");
        EksClusterManager.NodeExit activeExit = new EksClusterManager.NodeExit(active, "existing-container", 1);
        when(clusterManager.restartExitedNode(activeExit, active))
                .thenReturn(EksClusterManager.NodeExitOutcome.LEFT_STOPPED);
        service.onNodeExit(activeExit);
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("was-ready").getStatus());
    }

    /**
     * A late exit of a cluster deleted and created again under its name leaves the new cluster alone: its node isn't
     * touched and it isn't failed.
     */
    @Test
    void aLateExitOfAClusterDeletedAndCreatedAgainLeavesTheNewOneAlone() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster deleted = activeClusterWithRunningNode(service, "made-again");
        deleted.setStatus(ClusterStatus.CREATING);
        service.deleteCluster("made-again");
        Cluster createdAgain = activeClusterWithRunningNode(service, "made-again");
        createdAgain.setStatus(ClusterStatus.CREATING);
        createdAgain.setContainerId("new-container");
        when(clusterManager.restartExitedNode(any(), any()))
                .thenReturn(EksClusterManager.NodeExitOutcome.LEFT_STOPPED);

        service.onNodeExit(new EksClusterManager.NodeExit(deleted, "existing-container", 1));

        verify(clusterManager, never()).restartExitedNode(any(), any());
        assertEquals(ClusterStatus.CREATING, service.describeCluster("made-again").getStatus());
    }

    /**
     * An exit is decided on the cluster's record read again under the capacity lock, not on the cluster the exit
     * captured: a cluster ready by its record isn't failed for how the captured one looked.
     */
    @Test
    void aNodeExitIsDecidedOnTheRecordReadAgainUnderTheLock() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster stored = activeClusterWithRunningNode(service, "read-again");
        Cluster captured = new Cluster();
        captured.setName(stored.getName());
        captured.setArn(stored.getArn());
        captured.setAccountId(stored.getAccountId());
        captured.setStatus(ClusterStatus.CREATING);
        captured.setContainerId("existing-container");
        EksClusterManager.NodeExit exit = new EksClusterManager.NodeExit(captured, "existing-container", 1);
        // What a decision on the captured cluster would give.
        when(clusterManager.restartExitedNode(exit, captured))
                .thenReturn(EksClusterManager.NodeExitOutcome.LEFT_STOPPED);

        service.onNodeExit(exit);

        verify(clusterManager).restartExitedNode(same(exit), same(stored));
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("read-again").getStatus());
    }

    /**
     * A node exit seen while its cluster is deleted waits for the delete, which holds the cluster's capacity lock,
     * and then finds the cluster gone: the node the delete removed isn't started again.
     */
    @Test
    void aNodeExitDuringADeleteWaitsAndLeavesTheNodeStopped() throws Exception {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "exit-during-delete");
        CountDownLatch stopping = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            stopping.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(clusterManager).stopCluster(cluster);
        AtomicReference<Throwable> deleteError = new AtomicReference<>();
        Thread deleter = deleteThread(service, "exit-during-delete", deleteError);
        Thread exiting = Thread.ofPlatform().unstarted(() -> service.onNodeExit(
                new EksClusterManager.NodeExit(cluster, "existing-container", 1)));
        try {
            deleter.start();
            assertTrue(stopping.await(10, TimeUnit.SECONDS));
            exiting.start();

            assertEquals(Thread.State.BLOCKED,
                    awaitBlockedOrTerminated(exiting, Duration.ofSeconds(5), "the exit waits for the delete"));
        } finally {
            release.countDown();
            deleter.join(10_000);
            exiting.join(10_000);
        }

        assertNull(deleteError.get());
        verify(clusterManager, never()).restartExitedNode(any(), any());
    }

    @Test
    void registeredNodesAreRenewedInActiveClustersOnly() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster active = activeClusterWithRunningNode(service, "renewed");
        Cluster failing = activeClusterWithRunningNode(service, "failing");
        Cluster creating = activeClusterWithRunningNode(service, "creating");
        creating.setStatus(ClusterStatus.CREATING);
        doThrow(new IllegalStateException("boom")).when(clusterManager).renewRegisteredNodes(failing);

        service.renewRegisteredNodes();

        // One cluster's failure doesn't stop the others, nor the next run.
        verify(clusterManager, timeout(5000)).renewRegisteredNodes(active);
        verify(clusterManager, timeout(5000)).renewRegisteredNodes(failing);
        verify(clusterManager, never()).renewRegisteredNodes(creating);
    }

    /** A cluster whose renewal hangs delays no other cluster's, and isn't renewed again until its renewal is done. */
    @Test
    void aSlowClustersRenewalDelaysNoOtherAndIsNotQueuedBehindItself() throws Exception {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster slow = activeClusterWithRunningNode(service, "slow");
        Cluster fast = activeClusterWithRunningNode(service, "fast");
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger slowRenewals = new AtomicInteger();
        AtomicInteger fastRenewals = new AtomicInteger();
        doAnswer(invocation -> {
            slowRenewals.incrementAndGet();
            slowStarted.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(clusterManager).renewRegisteredNodes(slow);
        doAnswer(invocation -> fastRenewals.incrementAndGet()).when(clusterManager).renewRegisteredNodes(fast);
        try {
            service.renewRegisteredNodes();
            assertTrue(slowStarted.await(5, TimeUnit.SECONDS));
            // While the slow renewal hangs, the sweeps go on renewing the other cluster, each once its last is done.
            await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
                service.renewRegisteredNodes();
                assertTrue(fastRenewals.get() >= 3);
            });
            assertEquals(1, slowRenewals.get());
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
            service.renewRegisteredNodes();
            assertTrue(slowRenewals.get() >= 2);
        });
    }

    @Test
    void failedNodeReplacementStillHasThePreviousNodeVerified() {
        EksClusterManager clusterManager = capacitySwapManager(false);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "restored-node");

        Nodegroup nodeGroup = service.createNodeGroup("restored-node", nodeGroupRequest("first"));

        assertEquals(NodegroupStatus.CREATE_FAILED, nodeGroup.getStatus());
        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("restored-node").getStatus());
        assertTrue(cluster.isFinalizePending());
    }

    @Test
    void readinessPollerDoesNotWriteBackAClusterDeletedWhileItsNodeIsProbed() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        Cluster cluster = activeClusterWithRunningNode(service, "deleted-node");
        service.createNodeGroup("deleted-node", nodeGroupRequest("first"));
        when(clusterManager.isReady(cluster)).thenAnswer(invocation -> {
            service.deleteCluster("deleted-node");
            return true;
        });

        service.pollClusterReadiness();

        assertEquals(ClusterStatus.DELETING, cluster.getStatus());
        assertThrows(AwsException.class, () -> service.describeCluster("deleted-node"));
    }

    @Test
    void deleteIssuedDuringTheFirstNodeGroupSwapWaitsAndThenDeletesCleanly() throws Exception {
        EksClusterManager clusterManager = capacitySwapManager(true);
        AutoScalingService autoScaling = mock(AutoScalingService.class);
        EksService service = serviceWithAutoScaling(clusterManager, autoScaling, false, null);
        activeClusterWithRunningNode(service, "deleted-during-swap");
        List<String> stoppedContainers = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            stoppedContainers.add(String.valueOf(invocation.<Cluster>getArgument(0).getContainerId()));
            return null;
        }).when(clusterManager).stopCluster(any());
        AtomicReference<Throwable> deleteError = new AtomicReference<>();
        AtomicReference<Thread.State> deleterDuringSwap = new AtomicReference<>();
        Thread deleter = deleteThread(service, "deleted-during-swap", deleteError);
        when(clusterManager.restartForNodeCapacity(any(), anyString())).thenAnswer(invocation -> {
            // As replaceClusterContainer does: no container while the replacement starts.
            Cluster swapping = invocation.getArgument(0);
            swapping.setContainerId(null);
            deleter.start();
            deleterDuringSwap.set(awaitBlockedOrTerminated(deleter, Duration.ofSeconds(5),
                    "the delete during the swap"));
            swapping.setContainerId("replacement-container");
            return true;
        });
        Nodegroup group;
        try {
            group = service.createNodeGroup("deleted-during-swap", nodeGroupRequest("first"));
        } finally {
            deleter.join(5000);
        }

        assertEquals(Thread.State.BLOCKED, deleterDuringSwap.get());
        assertFalse(deleter.isAlive());
        assertNull(deleteError.get());
        assertEquals(NodegroupStatus.CREATING, group.getStatus());
        AwsException missing = assertThrows(AwsException.class, () -> service.describeCluster("deleted-during-swap"));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        String groupName = reportedAutoScalingGroup(group);
        InOrder order = inOrder(autoScaling, clusterManager);
        order.verify(autoScaling).createEksManagedGroup(eq("us-east-1"), eq(groupName),
                anyInt(), anyInt(), anyInt(), any(), any());
        order.verify(clusterManager).stopCluster(any());
        order.verify(autoScaling).deleteEksManagedGroup("us-east-1", groupName);
        verifyNoMoreInteractions(autoScaling);
        assertEquals(List.of("replacement-container"), stoppedContainers);
    }

    /**
     * A delete waiting on the first node group's swap cannot slip in once the swap is done and before the node group
     * has its Auto Scaling group: with no user data to run, the create finishes under the swap's lock. Were the lock
     * let go in between, the delete waiting on it would take it there, which this check makes it do: it would stop
     * the node and delete an Auto Scaling group the node group never got.
     */
    @Test
    void aDeleteWaitingOnTheFirstNodeGroupSwapCannotSlipInBeforeItsAutoScalingGroup() throws Exception {
        EksClusterManager clusterManager = capacitySwapManager(true);
        AutoScalingService autoScaling = mock(AutoScalingService.class);
        EksService service = serviceWithAutoScaling(clusterManager, autoScaling, false, null);
        activeClusterWithRunningNode(service, "slipped-delete");
        List<String> stoppedContainers = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            stoppedContainers.add(String.valueOf(invocation.<Cluster>getArgument(0).getContainerId()));
            return null;
        }).when(clusterManager).stopCluster(any());
        AtomicReference<Throwable> deleteError = new AtomicReference<>();
        Thread deleter = deleteThread(service, "slipped-delete", deleteError);
        AtomicReference<Thread> creator = new AtomicReference<>();
        when(clusterManager.restartForNodeCapacity(any(), anyString())).thenAnswer(invocation -> {
            Cluster swapping = invocation.getArgument(0);
            creator.set(Thread.currentThread());
            swapping.setContainerId(null);
            deleter.start();
            assertEquals(Thread.State.BLOCKED, awaitBlockedOrTerminated(deleter, Duration.ofSeconds(5),
                    "the delete during the swap"));
            swapping.setContainerId("replacement-container");
            return true;
        });
        // Where the create lets the lock go, the delete waiting on it runs to its end first.
        EksService.capacityLockReleasedHook = () -> {
            if (Thread.currentThread() == creator.get()) {
                try {
                    deleter.join(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        Nodegroup group;
        try {
            group = service.createNodeGroup("slipped-delete", nodeGroupRequest("first"));
        } finally {
            EksService.capacityLockReleasedHook = null;
            deleter.join(5000);
        }

        assertFalse(deleter.isAlive());
        assertNull(deleteError.get());
        assertEquals(NodegroupStatus.CREATING, group.getStatus());
        String groupName = reportedAutoScalingGroup(group);
        InOrder order = inOrder(autoScaling, clusterManager);
        order.verify(autoScaling).createEksManagedGroup(eq("us-east-1"), eq(groupName),
                anyInt(), anyInt(), anyInt(), any(), any());
        order.verify(clusterManager).stopCluster(any());
        order.verify(autoScaling).deleteEksManagedGroup("us-east-1", groupName);
        verifyNoMoreInteractions(autoScaling);
        assertEquals(List.of("replacement-container"), stoppedContainers);
    }

    @Test
    void deleteIssuedDuringLaunchTemplateNodeGroupStorageWaitsForTheTaintUpdate() throws Exception {
        String clusterName = "deleted-after-bootstrap";
        EksClusterManager clusterManager = capacitySwapManager(true);
        AutoScalingService autoScaling = mock(AutoScalingService.class);
        EksService service = serviceWithAutoScaling(clusterManager, autoScaling, false, ec2Service);
        Cluster cluster = activeClusterWithRunningNode(service, clusterName);
        String userData = Base64.getEncoder().encodeToString("echo bootstrap\n".getBytes(StandardCharsets.UTF_8));
        LaunchTemplateData templateData = new LaunchTemplateData();
        templateData.setUserData(userData);
        LaunchTemplate template = ec2Service.createLaunchTemplate("us-east-1", "bootstrap-template",
                templateData, null, null);
        CreateNodeGroupRequest request = nodeGroupRequest("first");
        request.setLaunchTemplate(Map.of("id", template.getLaunchTemplateId(), "version", "1"));
        when(clusterManager.executeUserData(any(), eq("first"), eq(userData)))
                .thenReturn(UserDataPipeline.ExecutionResult.success(0L, "ok"));

        AtomicReference<Throwable> deleteError = new AtomicReference<>();
        Thread deleter = deleteThread(service, clusterName, deleteError);
        doAnswer(invocation -> {
            deleter.start();
            assertEquals(Thread.State.BLOCKED,
                    awaitBlockedOrTerminated(deleter, Duration.ofSeconds(5),
                            "the delete during launch-template node group storage"));
            return null;
        }).when(autoScaling).createEksManagedGroup(anyString(), anyString(), anyInt(), anyInt(), anyInt(), any(), any());

        Nodegroup group;
        try {
            group = service.createNodeGroup(clusterName, request);
        } finally {
            deleter.join(5000);
        }

        assertFalse(deleter.isAlive());
        assertNull(deleteError.get());
        assertEquals(NodegroupStatus.CREATING, group.getStatus());
        AwsException missing = assertThrows(AwsException.class, () -> service.describeCluster(clusterName));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        String groupName = reportedAutoScalingGroup(group);
        InOrder order = inOrder(clusterManager, autoScaling);
        order.verify(clusterManager).executeUserData(any(), eq("first"), eq(userData));
        order.verify(autoScaling).createEksManagedGroup(eq("us-east-1"), eq(groupName),
                anyInt(), anyInt(), anyInt(), any(), any());
        order.verify(clusterManager).stopCluster(any());
        order.verify(autoScaling).deleteEksManagedGroup("us-east-1", groupName);
        verifyNoMoreInteractions(autoScaling);
    }

    @Test
    void aSecondDeleteWaitsAndFindsTheClusterGone() throws Exception {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        activeClusterWithRunningNode(service, "deleted-twice");
        CountDownLatch firstStopping = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        doAnswer(invocation -> {
            firstStopping.countDown();
            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
            return null;
        }).when(clusterManager).stopCluster(any());
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        AtomicReference<Throwable> secondError = new AtomicReference<>();
        Thread first = deleteThread(service, "deleted-twice", firstError);
        Thread second = deleteThread(service, "deleted-twice", secondError);

        first.start();
        assertTrue(firstStopping.await(5, TimeUnit.SECONDS));
        second.start();
        Thread.State secondWhileFirstRuns = awaitBlockedOrTerminated(second, Duration.ofSeconds(5), "the second delete");
        releaseFirst.countDown();
        first.join(5000);
        second.join(5000);

        assertEquals(Thread.State.BLOCKED, secondWhileFirstRuns);
        assertFalse(first.isAlive());
        assertFalse(second.isAlive());
        assertNull(firstError.get());
        assertTrue(secondError.get() instanceof AwsException e
                && "ResourceNotFoundException".equals(e.getErrorCode()), String.valueOf(secondError.get()));
        verify(clusterManager, times(1)).stopCluster(any());
        assertTrue(createdStorage("eks-clusters.json").get("deleted-twice").isEmpty());
    }

    /** An unstarted thread that deletes {@code name} and keeps what it threw in {@code error}. */
    private static Thread deleteThread(EksService service, String name, AtomicReference<Throwable> error) {
        return Thread.ofPlatform().unstarted(() -> {
            try {
                service.deleteCluster(name);
            } catch (Throwable e) {
                error.set(e);
            }
        });
    }

    @Test
    void firstNodeGroupSwapOnALiveClusterStoresBoth() {
        EksClusterManager clusterManager = capacitySwapManager(true);
        EksService service = newService(clusterManager, false);
        activeClusterWithRunningNode(service, "kept-during-swap");

        Nodegroup group = service.createNodeGroup("kept-during-swap", nodeGroupRequest("first"));

        assertEquals(NodegroupStatus.CREATING, group.getStatus());
        Cluster stored = (Cluster) createdStorage("eks-clusters.json").get("us-east-1::kept-during-swap").orElseThrow();
        assertTrue(stored.isFinalizePending());
        assertTrue(createdStorage("eks-nodegroups.json").get("us-east-1::kept-during-swap/first").isPresent());
    }

    private static Cluster activeClusterWithRunningNode(EksService service, String name) {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setName(name);
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        Cluster cluster = service.createCluster(request);
        cluster.setContainerId("existing-container");
        cluster.setStatus(ClusterStatus.ACTIVE);
        return cluster;
    }

    private static EksClusterManager capacitySwapManager(boolean swapSucceeds) {
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        when(clusterManager.tryStartCluster(any())).thenReturn(true);
        when(clusterManager.selectNodeInstanceType("t3.medium")).thenReturn("t3.medium");
        when(clusterManager.restartForNodeCapacity(any(), anyString())).thenReturn(swapSucceeds);
        return clusterManager;
    }

    @Test
    void concurrentFirstNodeGroupsChooseOnlyOneCapacity() throws Exception {
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        when(clusterManager.tryStartCluster(any())).thenReturn(true);
        when(clusterManager.selectNodeInstanceType("t3.medium")).thenReturn("t3.medium");
        CountDownLatch restartEntered = new CountDownLatch(1);
        CountDownLatch releaseRestart = new CountDownLatch(1);
        when(clusterManager.restartForNodeCapacity(any(), anyString())).thenAnswer(invocation -> {
            restartEntered.countDown();
            if (!releaseRestart.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to finish the first restart");
            }
            return true;
        });
        EksService service = newService(clusterManager, false);
        CreateClusterRequest request = new CreateClusterRequest();
        request.setName("concurrent-capacity");
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        Cluster cluster = service.createCluster(request);
        cluster.setContainerId("existing-container");

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Nodegroup> first = executor.submit(() -> service.createNodeGroup(
                    "concurrent-capacity", nodeGroupRequest("first")));
            assertTrue(restartEntered.await(10, TimeUnit.SECONDS));
            CreateNodeGroupRequest secondRequest = nodeGroupRequest("second");
            secondRequest.setInstanceTypes(List.of("m5.large"));
            Future<Nodegroup> second = executor.submit(() -> service.createNodeGroup(
                    "concurrent-capacity", secondRequest));
            releaseRestart.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);

            assertEquals("t3.medium", cluster.getNodeInstanceType());
            verify(clusterManager, times(1)).restartForNodeCapacity(cluster, "m5.large");
        } finally {
            releaseRestart.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void nodeGroupLifecycleDescribeListDelete() {
        createTestCluster("my-eks-cluster");
        eksService.createNodeGroup("my-eks-cluster", nodeGroupRequest("nodegroup-a"));
        eksService.createNodeGroup("my-eks-cluster", nodeGroupRequest("nodegroup-b"));

        List<String> names = eksService.listNodeGroups("my-eks-cluster");
        assertEquals(2, names.size());
        assertTrue(names.contains("nodegroup-a"));
        assertTrue(names.contains("nodegroup-b"));

        Nodegroup described = eksService.describeNodeGroup("my-eks-cluster", "nodegroup-a");
        assertEquals("nodegroup-a", described.getNodegroupName());

        Nodegroup deleted = eksService.deleteNodeGroup("my-eks-cluster", "nodegroup-a");
        assertEquals(NodegroupStatus.DELETING, deleted.getStatus());
        assertThrows(AwsException.class, () -> eksService.describeNodeGroup("my-eks-cluster", "nodegroup-a"));
        assertEquals(List.of("nodegroup-b"), eksService.listNodeGroups("my-eks-cluster"));
    }

    @Test
    void aNodeGroupGetsTheAutoScalingGroupItReportsHoldingTheClusterNode() {
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        AutoScalingService autoScaling = mock(AutoScalingService.class);
        EksService service = serviceWithAutoScaling(clusterManager, autoScaling, true, null);
        service.createCluster(createTestClusterRequest("asg-cluster"));
        Instance node = clusterNode("i-0123456789abcdef0", "asg-cluster");
        when(clusterManager.getRegisteredClusterNodeInstance(any())).thenReturn(node);
        NodegroupScalingConfig scalingConfig = new NodegroupScalingConfig();
        scalingConfig.setMinSize(1);
        scalingConfig.setMaxSize(3);
        scalingConfig.setDesiredSize(2);
        CreateNodeGroupRequest request = nodeGroupRequest("workers");
        request.setScalingConfig(scalingConfig);

        String groupName = reportedAutoScalingGroup(service.createNodeGroup("asg-cluster", request));

        InOrder order = inOrder(autoScaling);
        order.verify(autoScaling).createEksManagedGroup("us-east-1", groupName, 1, 3, 2,
                List.of("subnet-0e2907431c9988b72", "subnet-04ad87f71c6e5ab4d"),
                nodeGroupAutoScalingTags("asg-cluster", "workers"));
        order.verify(autoScaling).addEksManagedInstance("us-east-1", groupName, node);
        verifyNoMoreInteractions(autoScaling);
    }

    @Test
    void aNodeRegisteringAfterItsNodeGroupsJoinsEachOfTheirAutoScalingGroups() {
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        AutoScalingService autoScaling = mock(AutoScalingService.class);
        EksService service = serviceWithAutoScaling(clusterManager, autoScaling, true, null);
        service.init();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<Instance>> listener = ArgumentCaptor.forClass(Consumer.class);
        verify(clusterManager).addNodeRegistrationListener(listener.capture());
        service.createCluster(createTestClusterRequest("late-node"));
        String first = reportedAutoScalingGroup(service.createNodeGroup("late-node", nodeGroupRequest("first")));
        String second = reportedAutoScalingGroup(service.createNodeGroup("late-node", nodeGroupRequest("second")));
        Instance node = clusterNode("i-0123456789abcdef0", "late-node");
        when(clusterManager.getRegisteredClusterNodeInstance(any())).thenReturn(node);

        // An EC2 instance joining the cluster is in no managed node group, even tagged with the cluster's name.
        listener.getValue().accept(clusterNode("i-0fedcba9876543210", "late-node"));
        // Only the cluster the node names, in the node's Region, is read.
        listener.getValue().accept(clusterNode("i-0123456789abcdef0", "other-cluster"));
        Instance inAnotherRegion = clusterNode("i-0123456789abcdef0", "late-node");
        inAnotherRegion.setRegion("eu-west-1");
        listener.getValue().accept(inAnotherRegion);
        verify(autoScaling, never()).addEksManagedInstance(any(), any(), any());

        // A group that fails to take the node does not keep it from the other node groups' groups.
        doThrow(new IllegalStateException("group storage write failed"))
                .when(autoScaling).addEksManagedInstance("us-east-1", first, node);
        listener.getValue().accept(node);

        verify(autoScaling).addEksManagedInstance("us-east-1", first, node);
        verify(autoScaling).addEksManagedInstance("us-east-1", second, node);
        verify(autoScaling, times(2)).addEksManagedInstance(any(), any(), any());
    }

    @Test
    void deletingANodeGroupOrItsClusterDeletesTheirAutoScalingGroups() {
        AutoScalingService autoScaling = mock(AutoScalingService.class);
        EksService service = serviceWithAutoScaling(mock(EksClusterManager.class), autoScaling, true, null);
        service.createCluster(createTestClusterRequest("asg-delete"));
        String first = reportedAutoScalingGroup(service.createNodeGroup("asg-delete", nodeGroupRequest("first")));
        String second = reportedAutoScalingGroup(service.createNodeGroup("asg-delete", nodeGroupRequest("second")));
        String third = reportedAutoScalingGroup(service.createNodeGroup("asg-delete", nodeGroupRequest("third")));

        service.deleteNodeGroup("asg-delete", "first");

        verify(autoScaling).deleteEksManagedGroup("us-east-1", first);
        verify(autoScaling, times(1)).deleteEksManagedGroup(any(), any());

        service.deleteCluster("asg-delete");

        verify(autoScaling).deleteEksManagedGroup("us-east-1", second);
        verify(autoScaling).deleteEksManagedGroup("us-east-1", third);
        verify(autoScaling, times(3)).deleteEksManagedGroup(any(), any());
    }

    @Test
    void anAutoScalingGroupThatFailsToDeleteLeavesTheNodeGroupAndClusterDeletionsToFinish() {
        AutoScalingService autoScaling = mock(AutoScalingService.class);
        EksService service = serviceWithAutoScaling(mock(EksClusterManager.class), autoScaling, true, null);
        service.createCluster(createTestClusterRequest("asg-delete-failure"));
        String first = reportedAutoScalingGroup(
                service.createNodeGroup("asg-delete-failure", nodeGroupRequest("first")));
        String second = reportedAutoScalingGroup(
                service.createNodeGroup("asg-delete-failure", nodeGroupRequest("second")));
        String third = reportedAutoScalingGroup(
                service.createNodeGroup("asg-delete-failure", nodeGroupRequest("third")));
        RuntimeException failure = new IllegalStateException("target group storage write failed");
        doThrow(failure).when(autoScaling).deleteEksManagedGroup("us-east-1", first);
        doThrow(failure).when(autoScaling).deleteEksManagedGroup("us-east-1", second);

        service.deleteNodeGroup("asg-delete-failure", "first");

        assertEquals(List.of("second", "third"), service.listNodeGroups("asg-delete-failure").stream().sorted().toList());

        service.deleteCluster("asg-delete-failure");

        verify(autoScaling).deleteEksManagedGroup("us-east-1", second);
        verify(autoScaling).deleteEksManagedGroup("us-east-1", third);
        assertThrows(AwsException.class, () -> service.describeCluster("asg-delete-failure"));
    }

    @Test
    void aNodeGroupStoredBeforeTheseGroupsGetsItsGroupAtOneStartOnly(@TempDir Path directory) {
        // A node group stored by a Floci that did not keep these groups.
        EksService legacy = persistentEksService(directory);
        legacy.init();
        legacy.createCluster(createTestClusterRequest("backfill-once"));
        String legacyGroup = reportedAutoScalingGroup(
                legacy.createNodeGroup("backfill-once", nodeGroupRequest("legacy")));
        AutoScalingService firstStart = mock(AutoScalingService.class);

        EksService upgraded = persistentEksService(directory, ec2Service, null, firstStart);
        upgraded.init();
        String createdGroup = reportedAutoScalingGroup(
                upgraded.createNodeGroup("backfill-once", nodeGroupRequest("created")));

        List<String> subnets = List.of("subnet-0e2907431c9988b72", "subnet-04ad87f71c6e5ab4d");
        verify(firstStart).createEksManagedGroup("us-east-1", legacyGroup, 1, 1, 1, subnets,
                nodeGroupAutoScalingTags("backfill-once", "legacy"));
        verify(firstStart).createEksManagedGroup("us-east-1", createdGroup, 1, 1, 1, subnets,
                nodeGroupAutoScalingTags("backfill-once", "created"));

        // Both groups were created, so a group deleted through Auto Scaling since is not created again.
        AutoScalingService secondStart = mock(AutoScalingService.class);
        persistentEksService(directory, ec2Service, null, secondStart).init();

        verifyNoInteractions(secondStart);
    }

    @Test
    void aRestartedNodeJoinsTheGroupItsNodeGroupAlreadyHas(@TempDir Path directory) {
        EksService before = persistentEksService(directory, ec2Service, null, mock(AutoScalingService.class));
        before.init();
        before.createCluster(createTestClusterRequest("restarted-node"));
        String groupName = reportedAutoScalingGroup(
                before.createNodeGroup("restarted-node", nodeGroupRequest("workers")));
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        AutoScalingService autoScaling = mock(AutoScalingService.class);
        EksService after = persistentEksService(directory, null, clusterManager, autoScaling);

        after.init();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<Instance>> listener = ArgumentCaptor.forClass(Consumer.class);
        verify(clusterManager).addNodeRegistrationListener(listener.capture());
        Instance node = clusterNode("i-0123456789abcdef0", "restarted-node");
        when(clusterManager.getRegisteredClusterNodeInstance(any())).thenReturn(node);
        listener.getValue().accept(node);

        verify(autoScaling).addEksManagedInstance("us-east-1", groupName, node);
        verifyNoMoreInteractions(autoScaling);
    }

    private EksService serviceWithAutoScaling(EksClusterManager clusterManager, AutoScalingService autoScaling,
                                              boolean mock, Ec2Service launchTemplates) {
        return new EksService(storageFactory, testConfig(mock), regionResolver, clusterManager, launchTemplates,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), null, autoScaling);
    }

    /** The tags EKS puts on a node group's Auto Scaling group. */
    private static Map<String, String> nodeGroupAutoScalingTags(String clusterName, String nodegroupName) {
        return Map.of(
                "eks:cluster-name", clusterName,
                "eks:nodegroup-name", nodegroupName,
                "k8s.io/cluster-autoscaler/enabled", "true",
                "k8s.io/cluster-autoscaler/" + clusterName, "owned");
    }

    private static String reportedAutoScalingGroup(Nodegroup nodeGroup) {
        List<?> autoScalingGroups = (List<?>) ((Map<?, ?>) nodeGroup.getResources()).get("autoScalingGroups");
        return (String) ((Map<?, ?>) autoScalingGroups.getFirst()).get("name");
    }

    /** An instance in us-east-1 tagged, as a cluster's node is, with its cluster's name. */
    private static Instance clusterNode(String instanceId, String clusterName) {
        Instance instance = new Instance();
        instance.setInstanceId(instanceId);
        instance.setRegion("us-east-1");
        instance.setTags(List.of(new Tag("eks:cluster-name", clusterName)));
        return instance;
    }

    @Test
    void createNodeGroupRecordsLabelsAndTaints() {
        createTestCluster("metadata-cluster");
        CreateNodeGroupRequest request = nodeGroupRequest("labeled-ng");
        request.setLabels(Map.of("role", "worker", "tier", "frontend"));
        request.setTaints(List.of(Map.of("key", "dedicated", "value", "special", "effect", "NO_SCHEDULE")));
        request.setCapacityType("SPOT");

        Nodegroup nodegroup = eksService.createNodeGroup("metadata-cluster", request);
        assertEquals("SPOT", nodegroup.getCapacityType());
        assertEquals("worker", nodegroup.getLabels().get("role"));
        assertEquals(1, nodegroup.getTaints().size());

        Nodegroup retrieved = eksService.describeNodeGroup("metadata-cluster", "labeled-ng");
        assertEquals("SPOT", retrieved.getCapacityType());
        assertEquals("worker", retrieved.getLabels().get("role"));
        assertEquals(1, retrieved.getTaints().size());

        eksService.deleteNodeGroup("metadata-cluster", "labeled-ng");
        assertEquals(List.of(), eksService.listNodeGroups("metadata-cluster"));
    }

    @Test
    void createNodeGroupDuplicateFails() {
        createTestCluster("my-eks-cluster");
        CreateNodeGroupRequest request = nodeGroupRequest("my-eks-nodegroup");
        eksService.createNodeGroup("my-eks-cluster", request);

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("my-eks-cluster", request));
        assertEquals(409, ex.getHttpStatus());
    }

    @Test
    void createNodeGroupWithoutClusterFails() {
        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("missing-cluster", nodeGroupRequest("my-eks-nodegroup")));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void createNodeGroupWithoutNameFails() {
        createTestCluster("my-eks-cluster");
        CreateNodeGroupRequest request = nodeGroupRequest("");

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("my-eks-cluster", request));
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createNodeGroupWithoutNodeRoleFails() {
        createTestCluster("my-eks-cluster");
        CreateNodeGroupRequest request = nodeGroupRequest("my-eks-nodegroup");
        request.setNodeRole("");

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("my-eks-cluster", request));
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createNodeGroupWithoutSubnetsFails() {
        createTestCluster("my-eks-cluster");
        CreateNodeGroupRequest request = nodeGroupRequest("my-eks-nodegroup");
        request.setSubnets(List.of());

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("my-eks-cluster", request));
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void describeAndDeleteNodeGroupNotFoundFail() {
        createTestCluster("my-eks-cluster");

        AwsException describe = assertThrows(AwsException.class,
                () -> eksService.describeNodeGroup("my-eks-cluster", "missing-nodegroup"));
        assertEquals(404, describe.getHttpStatus());

        AwsException delete = assertThrows(AwsException.class,
                () -> eksService.deleteNodeGroup("my-eks-cluster", "missing-nodegroup"));
        assertEquals(404, delete.getHttpStatus());
    }

    @Test
    void createFargateProfileIncludesAwsShapeFields() {
        createTestCluster("my-eks-cluster");

        CreateFargateProfileRequest profileRequest = fargateProfileRequest("my-fargate-profile");
        profileRequest.setTags(Map.of("env", "test"));

        FargateProfile profile = eksService.createFargateProfile("my-eks-cluster", profileRequest);

        assertEquals("my-fargate-profile", profile.getFargateProfileName());
        assertTrue(profile.getFargateProfileArn()
                .matches("arn:aws:eks:[^:]+:[0-9]+:fargateprofile/my-eks-cluster/my-fargate-profile/.+"));
        assertEquals("my-eks-cluster", profile.getClusterName());
        assertEquals(FargateProfileStatus.ACTIVE, profile.getStatus());
        assertEquals("arn:aws:iam::000000000000:role/eks-fargate-role", profile.getPodExecutionRoleArn());
        assertEquals(List.of("subnet-0e2907431c9988b72", "subnet-04ad87f71c6e5ab4d"), profile.getSubnets());
        assertEquals("default", profile.getSelectors().getFirst().getNamespace());
        assertEquals("api", profile.getSelectors().getFirst().getLabels().get("app"));
        assertTrue(profile.getHealth().getIssues().isEmpty());
        assertEquals("test", profile.getTags().get("env"));
        assertEquals("my-fargate-profile", eksService.listFargateProfiles("my-eks-cluster").getFirst());
    }

    @Test
    void fargateProfileLifecycleDescribeListDelete() {
        createTestCluster("my-eks-cluster");
        eksService.createFargateProfile("my-eks-cluster", fargateProfileRequest("profile-a"));
        eksService.createFargateProfile("my-eks-cluster", fargateProfileRequest("profile-b"));

        List<String> names = eksService.listFargateProfiles("my-eks-cluster");
        assertEquals(2, names.size());
        assertTrue(names.contains("profile-a"));
        assertTrue(names.contains("profile-b"));

        FargateProfile described = eksService.describeFargateProfile("my-eks-cluster", "profile-a");
        assertEquals("profile-a", described.getFargateProfileName());

        FargateProfile deleted = eksService.deleteFargateProfile("my-eks-cluster", "profile-a");
        assertEquals(FargateProfileStatus.DELETING, deleted.getStatus());
        assertThrows(AwsException.class, () -> eksService.describeFargateProfile("my-eks-cluster", "profile-a"));
        assertEquals(List.of("profile-b"), eksService.listFargateProfiles("my-eks-cluster"));
        assertEquals(Optional.of(deleted.getFargateProfileArn()),
                eksService.findResourceArn("my-eks-cluster", "fargate-profiles", "profile-a"));
        FargateProfile replacement = eksService.createFargateProfile("my-eks-cluster", fargateProfileRequest("profile-a"));
        assertNotEquals(deleted.getFargateProfileArn(), replacement.getFargateProfileArn());
        assertEquals(Optional.of(replacement.getFargateProfileArn()),
                eksService.findResourceArn("my-eks-cluster", "fargate-profiles", "profile-a"));
        eksService.deleteFargateProfile("my-eks-cluster", "profile-a");
        eksService.deleteFargateProfile("my-eks-cluster", "profile-b");
        eksService.deleteCluster("my-eks-cluster");
        createTestCluster("my-eks-cluster");
        assertTrue(eksService.findResourceArn("my-eks-cluster", "fargate-profiles", "profile-a").isEmpty());
    }

    @Test
    void createFargateProfileDuplicateFails() {
        createTestCluster("my-eks-cluster");
        CreateFargateProfileRequest request = fargateProfileRequest("my-fargate-profile");
        eksService.createFargateProfile("my-eks-cluster", request);

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createFargateProfile("my-eks-cluster", request));
        assertEquals(409, ex.getHttpStatus());
    }

    @Test
    void createFargateProfileWithoutClusterFails() {
        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createFargateProfile("missing-cluster", fargateProfileRequest("my-fargate-profile")));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void createFargateProfileWithoutNameFails() {
        createTestCluster("my-eks-cluster");
        CreateFargateProfileRequest request = fargateProfileRequest("");

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createFargateProfile("my-eks-cluster", request));
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createFargateProfileWithoutPodExecutionRoleFails() {
        createTestCluster("my-eks-cluster");
        CreateFargateProfileRequest request = fargateProfileRequest("my-fargate-profile");
        request.setPodExecutionRoleArn("");

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createFargateProfile("my-eks-cluster", request));
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void describeAndDeleteFargateProfileNotFoundFail() {
        createTestCluster("my-eks-cluster");

        AwsException describe = assertThrows(AwsException.class,
                () -> eksService.describeFargateProfile("my-eks-cluster", "missing-profile"));
        assertEquals(404, describe.getHttpStatus());

        AwsException delete = assertThrows(AwsException.class,
                () -> eksService.deleteFargateProfile("my-eks-cluster", "missing-profile"));
        assertEquals(404, delete.getHttpStatus());
    }

    private final Map<String, AccountAwareStorageBackend<?>> createdStorages = new HashMap<>();

    @SuppressWarnings("unchecked")
    private <V> AccountAwareStorageBackend<V> createdStorage(String fileName) {
        return (AccountAwareStorageBackend<V>) createdStorages.get(fileName);
    }

    private EksService newService(EksClusterManager clusterManager, boolean mock) {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                AccountAwareStorageBackend<V> backend = AccountAwareStorageBackend.inMemory("000000000000");
                createdStorages.put(fileName, backend);
                return backend;
            }
        };
        return new EksService(storageFactory, testConfig(mock),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, null,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));
    }

    @Test
    void createClusterStaysCreatingWhileTheK3sContainerBoots() {
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        when(clusterManager.tryStartCluster(any())).thenReturn(true);
        EksService service = newService(clusterManager, false);

        CreateClusterRequest request = new CreateClusterRequest();
        request.setName("real-eks");
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");

        assertEquals(ClusterStatus.CREATING, service.createCluster(request).getStatus());
    }

    @Test
    void createClusterReachesActiveMetadataWhenNoDockerDaemonIsReachable() {
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        when(clusterManager.tryStartCluster(any())).thenReturn(false);
        EksService service = newService(clusterManager, false);

        CreateClusterRequest request = new CreateClusterRequest();
        request.setName("probe-eks");
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        request.setTags(Map.of("team", "probe1"));

        Cluster cluster = service.createCluster(request);

        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
        assertEquals("https://localhost:6500", cluster.getEndpoint());
        assertEquals("probe1", cluster.getTags().get("team"));
        // No k3s API server exists. The empty CA is what says so.
        assertEquals("", cluster.getCertificateAuthority().getData());
        assertNull(cluster.getContainerId());
    }

    @Test
    void clusterMetadataCrudWorksWhenNoDockerDaemonIsReachable() {
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        when(clusterManager.tryStartCluster(any())).thenReturn(false);
        EksService service = newService(clusterManager, false);

        CreateClusterRequest request = new CreateClusterRequest();
        request.setName("probe-eks");
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        request.setTags(Map.of("team", "probe1"));
        String arn = service.createCluster(request).getArn();

        assertEquals(ClusterStatus.ACTIVE, service.describeCluster("probe-eks").getStatus());
        assertEquals(List.of("probe-eks"), service.listClusters());
        assertEquals("probe1", service.listTagsForResource(arn).get("team"));

        service.tagResource(arn, Map.of("Name", "probe-eks"));
        assertEquals("probe-eks", service.listTagsForResource(arn).get("Name"));

        assertEquals(NodegroupStatus.ACTIVE,
                service.createNodeGroup("probe-eks", nodeGroupRequest("ng-1")).getStatus());

        service.deleteCluster("probe-eks");
        assertThrows(AwsException.class, () -> service.describeCluster("probe-eks"));
    }

    @Test
    void createClusterStillFailsOnAGenuineProvisioningErrorWithAReachableDaemon() {
        EksClusterManager clusterManager = mock(EksClusterManager.class);
        when(clusterManager.tryStartCluster(any()))
                .thenThrow(new RuntimeException("no such image: rancher/k3s"));
        EksService service = newService(clusterManager, false);

        CreateClusterRequest request = new CreateClusterRequest();
        request.setName("broken-eks");
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");

        assertEquals(ClusterStatus.FAILED, service.createCluster(request).getStatus());
    }

    @Test
    void createClusterCreatesClusterSecurityGroupInResolvedVpc() {
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");
        String subnetId = ec2Service
                .createSubnet("us-east-1", defaultVpc, "172.31.100.0/24", "us-east-1a")
                .getSubnetId();

        StorageFactory storageFactory = fixedStorageFactory(new InMemoryStorage<>());
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                ec2Service, new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("cluster-sg-test");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        Cluster created = service.createCluster(req);
        assertNotNull(created.getResourcesVpcConfig());
        String sgId = created.getResourcesVpcConfig().getClusterSecurityGroupId();
        assertNotNull(sgId);
        assertTrue(sgId.startsWith("sg-"), "Security group ID should start with sg-");

        Cluster described = service.describeCluster("cluster-sg-test");
        assertEquals(sgId, described.getResourcesVpcConfig().getClusterSecurityGroupId());

        List<SecurityGroup> sgs = ec2Service.describeSecurityGroups("us-east-1", List.of(sgId), List.of(), Map.of());
        assertEquals(1, sgs.size());
        SecurityGroup sg = sgs.getFirst();
        assertEquals(sgId, sg.getGroupId());
        assertTrue(sg.getGroupName().matches("^eks-cluster-sg-cluster-sg-test-[0-9a-f]{8}$"),
                "Group name should match pattern, got: " + sg.getGroupName());
        assertEquals("EKS created security group applied to ENI that is attached to EKS Control Plane master nodes, as well as any managed workloads.",
                sg.getDescription());
        assertEquals(defaultVpc, sg.getVpcId());

        Map<String, String> tagMap = sg.getTags().stream()
                .collect(Collectors.toMap(Tag::getKey, Tag::getValue));
        assertEquals(sg.getGroupName(), tagMap.get("Name"));
        assertEquals("owned", tagMap.get("kubernetes.io/cluster/cluster-sg-test"));
        assertEquals("cluster-sg-test", tagMap.get("aws:eks:cluster-name"));

        assertEquals(1, sg.getIpPermissions().size());
        assertEquals("-1", sg.getIpPermissions().getFirst().getIpProtocol());
        assertEquals(sgId, sg.getIpPermissions().getFirst().getUserIdGroupPairs().getFirst().getGroupId());

        boolean hasSelfEgress = sg.getIpPermissionsEgress().stream()
                .anyMatch(p -> "-1".equals(p.getIpProtocol())
                        && p.getUserIdGroupPairs().stream().anyMatch(u -> sgId.equals(u.getGroupId())));
        assertTrue(hasSelfEgress, "Security group should have self-referencing outbound egress rule for EFA");

        String otherVpc = ec2Service.createVpc("us-east-1", "10.50.0.0/16", false).getVpcId();
        String otherSubnet = ec2Service.createSubnet("us-east-1", otherVpc, "10.50.1.0/24", "us-east-1b").getSubnetId();
        Map<String, Consumer<CreateClusterRequest>> rejected = new LinkedHashMap<>();
        rejected.put("ipFamily ipv5", r -> r.setKubernetesNetworkConfig(network("ipv5", null)));
        rejected.put("service CIDR 8.8.8.0/24", r -> r.setKubernetesNetworkConfig(network("ipv4", "8.8.8.0/24")));
        rejected.put("unknown log type", r -> r.setLogging(new Logging(List.of(new LogSetup(List.of("bogus"), true)))));
        rejected.put("subnets in two VPCs", r -> vpcConfig.setSubnetIds(List.of(subnetId, otherSubnet)));
        rejected.put("public CIDR /33", r -> vpcConfig.setPublicAccessCidrs(List.of("10.0.0.0/33")));
        rejected.put("IPv6 public CIDR on ipv4", r -> vpcConfig.setPublicAccessCidrs(List.of("::/0")));
        int row = 0;
        List<String> failed = new ArrayList<>();
        for (Map.Entry<String, Consumer<CreateClusterRequest>> entry : rejected.entrySet()) {
            vpcConfig.setSubnetIds(List.of(subnetId));
            vpcConfig.setPublicAccessCidrs(null);
            CreateClusterRequest bad = new CreateClusterRequest();
            bad.setName("cluster-sg-bad-" + row++);
            bad.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
            bad.setResourcesVpcConfig(vpcConfig);
            entry.getValue().accept(bad);
            int groupsBefore = ec2Service.describeSecurityGroups("us-east-1", List.of(), List.of(), Map.of()).size();
            try {
                service.createCluster(bad);
                failed.add(entry.getKey() + ": accepted");
            } catch (AwsException e) {
                boolean clean = groupsBefore
                        == ec2Service.describeSecurityGroups("us-east-1", List.of(), List.of(), Map.of()).size();
                if (!"InvalidParameterException".equals(e.getErrorCode()) || !clean) {
                    failed.add(entry.getKey() + ": " + e.getErrorCode() + (clean ? "" : ", security group left"));
                }
            }
        }
        vpcConfig.setSubnetIds(List.of(subnetId));
        vpcConfig.setPublicAccessCidrs(List.of("::/0"));
        CreateClusterRequest v6 = new CreateClusterRequest();
        v6.setName("cluster-sg-ipv6");
        v6.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        v6.setResourcesVpcConfig(vpcConfig);
        v6.setKubernetesNetworkConfig(network("ipv6", null));
        try {
            service.createCluster(v6);
        } catch (AwsException e) {
            failed.add("ipv6 with ::/0: " + e.getErrorCode());
        }
        assertEquals(List.of(), failed);
    }

    private static KubernetesNetworkConfig network(String family, String serviceCidr) {
        KubernetesNetworkConfig network = new KubernetesNetworkConfig();
        network.setIpFamily(family);
        network.setServiceIpv4Cidr(serviceCidr);
        return network;
    }

    @Test
    void createClusterWithoutVpcLeavesClusterSecurityGroupIdNull() {
        StorageFactory storageFactory = fixedStorageFactory(new InMemoryStorage<>());
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        Ec2Service ec2Service = realEc2Service();
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                ec2Service, new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("cluster-no-vpc");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");

        Cluster created = service.createCluster(req);
        assertNotNull(created.getResourcesVpcConfig());
        assertEquals("", created.getResourcesVpcConfig().getVpcId());
        assertNull(created.getResourcesVpcConfig().getClusterSecurityGroupId());
    }

    @Test
    void deleteClusterDeletesClusterSecurityGroup() {
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");
        String subnetId = ec2Service
                .createSubnet("us-east-1", defaultVpc, "172.31.101.0/24", "us-east-1a")
                .getSubnetId();

        StorageFactory storageFactory = fixedStorageFactory(new InMemoryStorage<>());
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                ec2Service, new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("cluster-to-delete");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        Cluster created = service.createCluster(req);
        String sgId = created.getResourcesVpcConfig().getClusterSecurityGroupId();
        assertFalse(ec2Service.describeSecurityGroups("us-east-1", List.of(sgId), List.of(), Map.of()).isEmpty());

        service.deleteCluster("cluster-to-delete");
        assertTrue(ec2Service.describeSecurityGroups("us-east-1", List.of(sgId), List.of(), Map.of()).isEmpty());
    }

    @Test
    void deleteClusterSucceedsWhenClusterSecurityGroupAlreadyDeleted() {
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");
        String subnetId = ec2Service
                .createSubnet("us-east-1", defaultVpc, "172.31.102.0/24", "us-east-1a")
                .getSubnetId();

        StorageFactory storageFactory = fixedStorageFactory(new InMemoryStorage<>());
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                ec2Service, new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("cluster-pre-deleted-sg");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        Cluster created = service.createCluster(req);
        String sgId = created.getResourcesVpcConfig().getClusterSecurityGroupId();

        // Delete the security group before deleting the cluster
        ec2Service.deleteSecurityGroup("us-east-1", sgId);

        // Deleting the cluster must tolerate InvalidGroup.NotFound
        Cluster deleted = service.deleteCluster("cluster-pre-deleted-sg");
        assertEquals(ClusterStatus.DELETING, deleted.getStatus());
    }

    @Test
    void deleteClusterPropagatesGenuineEc2Failure() {
        Ec2Service mockEc2 = mock(Ec2Service.class);
        doThrow(new AwsException("DependencyViolation", "Rules reference this group", 400))
                .when(mockEc2).deleteSecurityGroup(any(), any());

        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");

        Cluster cluster = new Cluster();
        cluster.setName("failing-delete-cluster");
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/failing-delete-cluster");
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setClusterSecurityGroupId("sg-12345678");
        cluster.setResourcesVpcConfig(vpcConfig);
        clusterStore.putForAccount("000000000000", "us-east-1::failing-delete-cluster", cluster);

        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        StorageFactory storageFactory = fixedStorageFactory(clusterStore);
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                mockEc2, new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        AwsException ex = assertThrows(AwsException.class, () -> service.deleteCluster("failing-delete-cluster"));
        assertEquals("DependencyViolation", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void backfillClusterSecurityGroupOnStartup() {
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");

        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");

        Cluster legacyCluster = new Cluster();
        legacyCluster.setName("legacy-eks");
        legacyCluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/legacy-eks");
        legacyCluster.setStatus(ClusterStatus.ACTIVE);
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setVpcId(defaultVpc);
        vpcConfig.setClusterSecurityGroupId(null);
        legacyCluster.setResourcesVpcConfig(vpcConfig);
        clusterStore.putForAccount("000000000000", "legacy-eks", legacyCluster);

        StorageFactory storageFactory = fixedStorageFactory(clusterStore);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(true), regionResolver, null,
                ec2Service, new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        service.init();

        Cluster described = service.describeCluster("legacy-eks");
        String sgId = described.getResourcesVpcConfig().getClusterSecurityGroupId();
        assertNotNull(sgId);
        assertTrue(sgId.startsWith("sg-"));

        List<SecurityGroup> sgs = ec2Service.describeSecurityGroups("us-east-1", List.of(sgId), List.of(), Map.of());
        assertEquals(1, sgs.size());
        SecurityGroup sg = sgs.getFirst();
        assertEquals(defaultVpc, sg.getVpcId());
        assertTrue(sg.getGroupName().startsWith("eks-cluster-sg-legacy-eks-"));
    }

    @Test
    void backfillClusterSecurityGroupLeavesExistingSecurityGroupUnchanged() {
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");

        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");

        Cluster existingCluster = new Cluster();
        existingCluster.setName("existing-eks");
        existingCluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/existing-eks");
        existingCluster.setStatus(ClusterStatus.ACTIVE);
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setVpcId(defaultVpc);
        vpcConfig.setClusterSecurityGroupId("sg-already-present");
        existingCluster.setResourcesVpcConfig(vpcConfig);
        clusterStore.putForAccount("000000000000", "existing-eks", existingCluster);

        StorageFactory storageFactory = fixedStorageFactory(clusterStore);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(true), regionResolver, null,
                ec2Service, new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        service.init();

        Cluster described = service.describeCluster("existing-eks");
        assertEquals("sg-already-present", described.getResourcesVpcConfig().getClusterSecurityGroupId());
    }

    @Test
    void restartRoundTripPersistsClusterSecurityGroupId() {
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");
        String subnetId = ec2Service
                .createSubnet("us-east-1", defaultVpc, "172.31.103.0/24", "us-east-1a")
                .getSubnetId();

        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        StorageFactory storageFactory = fixedStorageFactory(clusterStore);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        StorageFactory oidcStorageFactory = fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>());

        EksService firstRun = new EksService(storageFactory, testConfig(), regionResolver, null,
                ec2Service, new EksOidcService(oidcStorageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("round-trip-cluster");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        Cluster created = firstRun.createCluster(req);
        String sgId = created.getResourcesVpcConfig().getClusterSecurityGroupId();
        assertNotNull(sgId);
        assertTrue(sgId.startsWith("sg-"));

        // Simulate restart by creating a new EksService instance backed by the same storage and ec2Service
        EksService restarted = new EksService(storageFactory, testConfig(true), regionResolver, null,
                ec2Service, new EksOidcService(oidcStorageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));
        restarted.init();

        Cluster described = restarted.describeCluster("round-trip-cluster");
        assertEquals(sgId, described.getResourcesVpcConfig().getClusterSecurityGroupId());

        // And verify it still resolves in EC2
        List<SecurityGroup> sgs = ec2Service.describeSecurityGroups("us-east-1", List.of(sgId), List.of(), Map.of());
        assertEquals(1, sgs.size());
        assertEquals(sgId, sgs.getFirst().getGroupId());
    }

    @Test
    void createClusterWithNonExistentVpcThrowsInvalidParameterException() {
        StorageFactory storageFactory = fixedStorageFactory(new InMemoryStorage<>());
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        Ec2Service ec2Service = realEc2Service();
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                ec2Service, new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setVpcId("vpc-nonexistent");

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("cluster-invalid-vpc");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        AwsException ex = assertThrows(AwsException.class, () -> service.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("vpc-nonexistent"));
    }

    @Test
    void createClusterCleansUpSecurityGroupWhenClusterCreationFails() {
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");
        String subnetId = ec2Service
                .createSubnet("us-east-1", defaultVpc, "172.31.104.0/24", "us-east-1a")
                .getSubnetId();

        StorageBackend<String, Cluster> failingStorage = new InMemoryStorage<>() {
            @Override
            public void put(String key, Cluster value) {
                throw new RuntimeException("Simulated storage failure");
            }
        };
        StorageFactory storageFactory = fixedStorageFactory(failingStorage);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                ec2Service, new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));

        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("cluster-leak-test");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        assertThrows(RuntimeException.class, () -> service.createCluster(req));

        List<SecurityGroup> allSgs = ec2Service.describeSecurityGroups("us-east-1", List.of(), List.of(), Map.of());
        boolean leaked = allSgs.stream().anyMatch(sg -> sg.getGroupName().startsWith("eks-cluster-sg-cluster-leak-test-"));
        assertFalse(leaked, "Cluster security group should have been deleted when cluster creation failed");
    }

    @Test
    void backfillClusterSecurityGroupsSkipsMissingVpcWithoutFailingStartup() {
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");

        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");

        Cluster brokenCluster = new Cluster();
        brokenCluster.setName("broken-eks");
        brokenCluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/broken-eks");
        brokenCluster.setStatus(ClusterStatus.ACTIVE);
        ResourcesVpcConfig brokenVpc = new ResourcesVpcConfig();
        brokenVpc.setVpcId("vpc-missing");
        brokenCluster.setResourcesVpcConfig(brokenVpc);
        clusterStore.putForAccount("000000000000", "broken-eks", brokenCluster);

        Cluster validCluster = new Cluster();
        validCluster.setName("valid-eks");
        validCluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/valid-eks");
        validCluster.setStatus(ClusterStatus.ACTIVE);
        ResourcesVpcConfig validVpc = new ResourcesVpcConfig();
        validVpc.setVpcId(defaultVpc);
        validCluster.setResourcesVpcConfig(validVpc);
        clusterStore.putForAccount("000000000000", "valid-eks", validCluster);

        StorageFactory storageFactory = fixedStorageFactory(clusterStore);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(true), regionResolver, null,
                ec2Service, new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        assertDoesNotThrow(service::init);

        Cluster describedBroken = service.describeCluster("broken-eks");
        assertNull(describedBroken.getResourcesVpcConfig().getClusterSecurityGroupId());

        Cluster describedValid = service.describeCluster("valid-eks");
        String validSgId = describedValid.getResourcesVpcConfig().getClusterSecurityGroupId();
        assertNotNull(validSgId);
        assertTrue(validSgId.startsWith("sg-"));
    }

    @Test
    void backfillClusterSecurityGroupsInNonDefaultAccount() {
        String nonDefaultAccount = "123456789012";
        Ec2Service ec2Service = realEc2Service();
        ec2Service.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");

        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");

        Cluster legacyCluster = new Cluster();
        legacyCluster.setName("non-default-eks");
        legacyCluster.setArn("arn:aws:eks:us-east-1:" + nonDefaultAccount + ":cluster/non-default-eks");
        legacyCluster.setAccountId(nonDefaultAccount);
        legacyCluster.setStatus(ClusterStatus.ACTIVE);
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setVpcId(defaultVpc);
        legacyCluster.setResourcesVpcConfig(vpcConfig);
        clusterStore.putForAccount(nonDefaultAccount, "non-default-eks", legacyCluster);

        StorageFactory storageFactory = fixedStorageFactory(clusterStore);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(true), regionResolver, null,
                ec2Service, new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        assertDoesNotThrow(service::init);

        Cluster described = clusterStore.getForAccount(nonDefaultAccount, "us-east-1::non-default-eks")
                .orElseThrow();
        String sgId = described.getResourcesVpcConfig().getClusterSecurityGroupId();
        assertNotNull(sgId);
        assertTrue(sgId.startsWith("sg-"));
        assertEquals(nonDefaultAccount, described.getAccountId());
    }

    @Test
    void createClusterSecurityGroupCleansUpWhenTaggingFails() {
        Ec2Service spyEc2 = spy(realEc2Service());
        spyEc2.ensureDefaultResources("us-east-1");
        String defaultVpc = Ec2Service.defaultVpcId("us-east-1", "000000000000");

        doThrow(new RuntimeException("Simulated tagging failure"))
                .when(spyEc2).createSystemTags(any(), any(), any());

        StorageFactory storageFactory = fixedStorageFactory(new InMemoryStorage<>());
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null,
                spyEc2, new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setVpcId(defaultVpc);
        CreateClusterRequest req = new CreateClusterRequest();
        req.setName("cluster-tag-fail");
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setResourcesVpcConfig(vpcConfig);

        assertThrows(RuntimeException.class, () -> service.createCluster(req));

        List<SecurityGroup> allSgs = spyEc2.describeSecurityGroups("us-east-1", List.of(), List.of(), Map.of());
        boolean leaked = allSgs.stream().anyMatch(sg -> sg.getGroupName().startsWith("eks-cluster-sg-cluster-tag-fail-"));
        assertFalse(leaked, "Cluster security group should have been deleted when tagging failed");
    }

    private CreateClusterRequest createTestClusterRequest(String name) {
        CreateClusterRequest req = new CreateClusterRequest();
        req.setName(name);
        req.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        req.setVersion("1.29");
        return req;
    }

    private static final String AUTO_MODE_NODE_ROLE = "arn:aws:iam::000000000000:role/eks-auto-node";
    private static final String AUTO_MODE_PARTIAL = "For EKS Auto Mode, please ensure that all required configs, "
            + "including computeConfig, kubernetesNetworkConfig, and blockStorage are all either fully enabled or "
            + "fully disabled.";

    /** A cluster request with EKS Auto Mode's three capabilities; a null one is left out of the request. */
    private CreateClusterRequest autoModeRequest(String name, ComputeConfig compute, Boolean blockStorage,
                                                 Boolean loadBalancing) {
        CreateClusterRequest req = createTestClusterRequest(name);
        req.setComputeConfig(compute);
        if (blockStorage != null) {
            req.setStorageConfig(new StorageConfig(new BlockStorage(blockStorage)));
        }
        if (loadBalancing != null) {
            KubernetesNetworkConfig network = new KubernetesNetworkConfig();
            network.setElasticLoadBalancing(new ElasticLoadBalancing(loadBalancing));
            req.setKubernetesNetworkConfig(network);
        }
        return req;
    }

    private void assertCreateClusterRefused(CreateClusterRequest req, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> eksService.createCluster(req));
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> eksService.describeCluster(req.getName())).getErrorCode());
    }

    @Test
    void aClusterCreatedWithAutoModeDescribesItsComputeStorageAndLoadBalancing() {
        ComputeConfig compute = new ComputeConfig(true, List.of("general-purpose", "system"), AUTO_MODE_NODE_ROLE);

        eksService.createCluster(autoModeRequest("auto-mode-cluster", compute, true, true));
        Cluster described = eksService.describeCluster("auto-mode-cluster");

        assertEquals(compute, described.getComputeConfig());
        assertEquals(new StorageConfig(new BlockStorage(true)), described.getStorageConfig());
        assertEquals(new ElasticLoadBalancing(true), described.getKubernetesNetworkConfig().getElasticLoadBalancing());
    }

    /**
     * A cluster created with Auto Mode compute has its node labelled as Auto Mode's; a cluster created without it that
     * turns compute on later through UpdateClusterConfig keeps its node unlabelled, as Auto Mode leaves existing nodes.
     */
    @Test
    void anExistingClustersNodeIsNotLabelledWhenAutoModeComputeTurnsOn() {
        ComputeConfig on = new ComputeConfig(true, List.of("general-purpose", "system"), AUTO_MODE_NODE_ROLE);
        eksService.createCluster(autoModeRequest("born-auto", on, true, true));
        eksService.createCluster(createTestClusterRequest("turned-auto"));

        assertEquals(AUTO_MODE_LABEL, nodeLabelApplied(eksService.describeCluster("born-auto")));

        Cluster turnedAuto = eksService.describeCluster("turned-auto");
        turnAutoModeOn(turnedAuto);

        assertTrue(EksClusterManager.computeOn(turnedAuto));
        assertEquals(AUTO_MODE_LABEL_REMOVED, nodeLabelApplied(turnedAuto));
    }

    /**
     * A cluster stored before Floci recorded how it was created: one that turns compute on now had none, so its node
     * stays unlabelled; one that has compute on already keeps its label.
     */
    @Test
    void aClusterStoredBeforeTheRecordFollowsWhetherItHadComputeWhenItTurnsOn() {
        Cluster legacy = activeCluster();
        legacy.setKubernetesNetworkConfig(new KubernetesNetworkConfig());

        turnAutoModeOn(legacy);

        assertEquals(AUTO_MODE_LABEL_REMOVED, nodeLabelApplied(legacy));

        Cluster legacyOn = activeCluster();
        legacyOn.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"), AUTO_MODE_NODE_ROLE));
        assertEquals(AUTO_MODE_LABEL, nodeLabelApplied(legacyOn));
    }

    private static final String AUTO_MODE_LABEL = "eks.amazonaws.com/compute-type=auto";
    private static final String AUTO_MODE_LABEL_REMOVED = "eks.amazonaws.com/compute-type-";

    /** The label a cluster manager gives {@code cluster}'s running node: Auto Mode's, or its removal. */
    private String nodeLabelApplied(Cluster cluster) {
        EksClusterManager manager = spy(EksClusterManagers.create(mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), mock(ContainerDetector.class), mock(PortAllocator.class),
                mock(DockerHostResolver.class), mock(EcrRegistryManager.class),
                mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS), regionResolver));
        doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                .execInContainerForResult(anyString(), any(), anyInt());

        manager.applyComputeLabel(cluster, "container-1");

        ArgumentCaptor<String[]> command = ArgumentCaptor.forClass(String[].class);
        verify(manager).execInContainerForResult(eq("container-1"), command.capture(), anyInt());
        return command.getValue()[command.getValue().length - 1];
    }

    /** Turns Auto Mode on for {@code cluster} through UpdateClusterConfig, in a service that stores it alone. */
    private void turnAutoModeOn(Cluster cluster) {
        EksAddonService addons = mock(EksAddonService.class);
        when(addons.recordUpdate(any(), anyString(), any(), any(), any()))
                .thenReturn(new Update("u", "Successful", "AutoModeUpdate", List.of(), 0, List.of()));
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        clusterStore.putForAccount("000000000000", EksService.clusterKey("us-east-1", cluster.getName()), cluster);
        EksService service = new EksService(fixedStorageFactory(clusterStore), testConfig(true),
                new RegionResolver("us-east-1", "000000000000"), mock(EksClusterManager.class), null,
                new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()),
                        JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), addons);
        KubernetesNetworkConfig loadBalancing = new KubernetesNetworkConfig();
        loadBalancing.setElasticLoadBalancing(new ElasticLoadBalancing(true));
        service.updateClusterConfig(cluster.getName(), new UpdateClusterConfigRequest(null, null, null, null, null,
                new ComputeConfig(true, List.of("general-purpose"), AUTO_MODE_NODE_ROLE),
                new StorageConfig(new BlockStorage(true)), loadBalancing));
    }

    @Test
    void autoModeIsRefusedUnlessComputeBlockStorageAndLoadBalancingAreEnabledTogether() {
        ComputeConfig on = new ComputeConfig(true, List.of("general-purpose"), AUTO_MODE_NODE_ROLE);
        ComputeConfig off = new ComputeConfig(false, null, null);
        assertCreateClusterRefused(autoModeRequest("auto-compute", on, false, false), AUTO_MODE_PARTIAL);
        assertCreateClusterRefused(autoModeRequest("auto-storage", off, true, false), AUTO_MODE_PARTIAL);
        assertCreateClusterRefused(autoModeRequest("auto-load-balancing", off, false, true), AUTO_MODE_PARTIAL);
        assertCreateClusterRefused(autoModeRequest("auto-no-load-balancing", on, true, false), AUTO_MODE_PARTIAL);
        // A capability the request leaves out is not enabled.
        assertCreateClusterRefused(autoModeRequest("auto-compute-alone", on, null, null), AUTO_MODE_PARTIAL);
        assertCreateClusterRefused(autoModeRequest("auto-storage-alone", null, true, null), AUTO_MODE_PARTIAL);
    }

    @Test
    void autoModeNodePoolsAreRefusedWithoutANodeRole() {
        String message = "When Compute Config nodeRoleArn is null or empty, nodePool list cannot be populated";
        assertCreateClusterRefused(autoModeRequest("auto-null-node-role",
                new ComputeConfig(true, List.of("general-purpose", "system"), null), true, true), message);
        assertCreateClusterRefused(autoModeRequest("auto-empty-node-role",
                new ComputeConfig(true, List.of("general-purpose", "system"), ""), true, true), message);
    }

    @Test
    void autoModeNodeRoleIsRefusedWithoutNodePools() {
        String message = "When Compute Config nodeRoleArn is not null or empty, nodePool value(s) must be provided.";
        assertCreateClusterRefused(autoModeRequest("auto-null-node-pools",
                new ComputeConfig(true, null, AUTO_MODE_NODE_ROLE), true, true), message);
        assertCreateClusterRefused(autoModeRequest("auto-empty-node-pools",
                new ComputeConfig(true, List.of(), AUTO_MODE_NODE_ROLE), true, true), message);

        // Without built-in node pools, Auto Mode takes no node role either.
        eksService.createCluster(autoModeRequest("auto-without-node-pools", new ComputeConfig(true, List.of(), null),
                true, true));
        assertEquals(new ComputeConfig(true, List.of(), null),
                eksService.describeCluster("auto-without-node-pools").getComputeConfig());
    }

    @Test
    void createClusterWithEncryptionConfigAndLogging() {
        CreateClusterRequest req = createTestClusterRequest("enc-log-cluster");
        req.setEncryptionConfig(List.of(
                new EncryptionConfig(List.of("secrets"), new Provider("arn:aws:kms:us-east-1:000000000000:key/12345678-1234-1234-1234-123456789012"))
        ));
        req.setLogging(new Logging(List.of(
                new LogSetup(List.of("api", "audit"), true),
                new LogSetup(List.of("authenticator", "controllerManager", "scheduler"), false)
        )));

        Cluster created = eksService.createCluster(req);
        assertNotNull(created.getEncryptionConfig());
        assertEquals(1, created.getEncryptionConfig().size());
        assertEquals(List.of("secrets"), created.getEncryptionConfig().getFirst().getResources());
        assertEquals("arn:aws:kms:us-east-1:000000000000:key/12345678-1234-1234-1234-123456789012",
                created.getEncryptionConfig().getFirst().getProvider().getKeyArn());

        assertNotNull(created.getLogging());
        List<LogSetup> logSetups = created.getLogging().getClusterLogging();
        assertEquals(2, logSetups.size());
        assertEquals(List.of("api", "audit"), logSetups.get(0).getTypes());
        assertTrue(logSetups.get(0).getEnabled());
        assertEquals(List.of("authenticator", "controllerManager", "scheduler"), logSetups.get(1).getTypes());
        assertFalse(logSetups.get(1).getEnabled());

        Cluster described = eksService.describeCluster("enc-log-cluster");
        assertEquals(created.getEncryptionConfig(), described.getEncryptionConfig());
        assertEquals(created.getLogging(), described.getLogging());
    }

    @Test
    void createClusterWithoutEncryptionConfigOrLoggingUsesDefaults() {
        CreateClusterRequest req = createTestClusterRequest("default-cluster");

        Cluster created = eksService.createCluster(req);
        assertNull(created.getEncryptionConfig());

        assertNotNull(created.getLogging());
        List<LogSetup> logSetups = created.getLogging().getClusterLogging();
        assertEquals(1, logSetups.size());
        assertEquals(List.of("api", "audit", "authenticator", "controllerManager", "scheduler"),
                logSetups.getFirst().getTypes());
        assertFalse(logSetups.getFirst().getEnabled());

        Cluster described = eksService.describeCluster("default-cluster");
        assertNull(described.getEncryptionConfig());
        assertNotNull(described.getLogging());
        assertEquals(logSetups, described.getLogging().getClusterLogging());
    }

    @Test
    void createClusterWithPartiallyEnabledLoggingSplitsEntries() {
        CreateClusterRequest req = createTestClusterRequest("partial-log-cluster");
        req.setLogging(new Logging(List.of(
                new LogSetup(List.of("authenticator", "api"), true)
        )));

        Cluster created = eksService.createCluster(req);
        assertNotNull(created.getLogging());
        List<LogSetup> logSetups = created.getLogging().getClusterLogging();
        assertEquals(2, logSetups.size());
        assertEquals(List.of("api", "authenticator"), logSetups.get(0).getTypes());
        assertTrue(logSetups.get(0).getEnabled());
        assertEquals(List.of("audit", "controllerManager", "scheduler"), logSetups.get(1).getTypes());
        assertFalse(logSetups.get(1).getEnabled());
    }

    @Test
    void createClusterWithInvalidLogTypeThrowsInvalidParameterException() {
        CreateClusterRequest req = createTestClusterRequest("invalid-log-cluster");
        req.setLogging(new Logging(List.of(
                new LogSetup(List.of("nonexistentLogType"), true)
        )));

        AwsException ex = assertThrows(AwsException.class, () -> eksService.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createClusterWithInvalidEncryptionResourcesThrowsInvalidParameterException() {
        CreateClusterRequest req1 = createTestClusterRequest("invalid-enc-res-1");
        req1.setEncryptionConfig(List.of(
                new EncryptionConfig(List.of("configmaps"), new Provider("arn:aws:kms:us-east-1:000000000000:key/12345678"))
        ));
        AwsException ex1 = assertThrows(AwsException.class, () -> eksService.createCluster(req1));
        assertEquals("InvalidParameterException", ex1.getErrorCode());
        assertEquals(400, ex1.getHttpStatus());

        CreateClusterRequest req2 = createTestClusterRequest("invalid-enc-res-2");
        req2.setEncryptionConfig(List.of(
                new EncryptionConfig(List.of("Secrets"), new Provider("arn:aws:kms:us-east-1:000000000000:key/12345678"))
        ));
        AwsException ex2 = assertThrows(AwsException.class, () -> eksService.createCluster(req2));
        assertEquals("InvalidParameterException", ex2.getErrorCode());
        assertEquals(400, ex2.getHttpStatus());
    }

    @Test
    void createClusterWithMultipleEncryptionConfigsThrowsInvalidParameterException() {
        CreateClusterRequest req = createTestClusterRequest("multiple-enc-cluster");
        req.setEncryptionConfig(List.of(
                new EncryptionConfig(List.of("secrets"), new Provider("arn:aws:kms:us-east-1:000000000000:key/1")),
                new EncryptionConfig(List.of("secrets"), new Provider("arn:aws:kms:us-east-1:000000000000:key/2"))
        ));
        AwsException ex = assertThrows(AwsException.class, () -> eksService.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createClusterWithMissingEncryptionKeyArnThrowsInvalidParameterException() {
        CreateClusterRequest req1 = createTestClusterRequest("missing-keyarn-1");
        req1.setEncryptionConfig(List.of(
                new EncryptionConfig(List.of("secrets"), null)
        ));
        AwsException ex1 = assertThrows(AwsException.class, () -> eksService.createCluster(req1));
        assertEquals("InvalidParameterException", ex1.getErrorCode());
        assertEquals(400, ex1.getHttpStatus());

        CreateClusterRequest req2 = createTestClusterRequest("missing-keyarn-2");
        req2.setEncryptionConfig(List.of(
                new EncryptionConfig(List.of("secrets"), new Provider(""))
        ));
        AwsException ex2 = assertThrows(AwsException.class, () -> eksService.createCluster(req2));
        assertEquals("InvalidParameterException", ex2.getErrorCode());
        assertEquals(400, ex2.getHttpStatus());
    }

    @Test
    void backfillLoggingPopulatesDefaultLoggingForPreExistingClusters() {
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");

        Cluster legacyCluster = new Cluster();
        legacyCluster.setName("legacy-eks");
        legacyCluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/legacy-eks");
        legacyCluster.setAccountId("000000000000");
        legacyCluster.setStatus(ClusterStatus.ACTIVE);
        legacyCluster.setLogging(null);
        legacyCluster.setEncryptionConfig(null);
        clusterStore.putForAccount("000000000000", "legacy-eks", legacyCluster);

        StorageFactory storageFactory = fixedStorageFactory(clusterStore);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(true), regionResolver, null,
                realEc2Service(), new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        assertDoesNotThrow(service::init);

        Cluster described = service.describeCluster("legacy-eks");
        assertNotNull(described.getLogging());
        assertEquals(1, described.getLogging().getClusterLogging().size());
        assertEquals(List.of("api", "audit", "authenticator", "controllerManager", "scheduler"),
                described.getLogging().getClusterLogging().getFirst().getTypes());
        assertFalse(described.getLogging().getClusterLogging().getFirst().getEnabled());
        assertNull(described.getEncryptionConfig());
    }

    @Test
    void backfillLoggingPreservesExistingLogging() {
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");

        Cluster existingCluster = new Cluster();
        existingCluster.setName("custom-logging-eks");
        existingCluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/custom-logging-eks");
        existingCluster.setAccountId("000000000000");
        existingCluster.setStatus(ClusterStatus.ACTIVE);
        Logging customLogging = new Logging(List.of(new LogSetup(List.of("api"), true)));
        existingCluster.setLogging(customLogging);
        clusterStore.putForAccount("000000000000", "custom-logging-eks", existingCluster);

        StorageFactory storageFactory = fixedStorageFactory(clusterStore);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        EksService service = new EksService(storageFactory, testConfig(true), regionResolver, null,
                realEc2Service(), new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));

        assertDoesNotThrow(service::init);

        Cluster described = service.describeCluster("custom-logging-eks");
        assertEquals(customLogging, described.getLogging());
    }

    @Test
    void restartRoundTripPreservesEncryptionConfigAndLogging() {
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        AccountAwareStorageBackend<Cluster> clusterStore =
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000");
        StorageFactory storageFactory = fixedStorageFactory(clusterStore);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");

        EksService service1 = new EksService(storageFactory, testConfig(true), regionResolver, null,
                realEc2Service(), new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));
        service1.init();

        CreateClusterRequest req = createTestClusterRequest("restart-cluster");
        req.setEncryptionConfig(List.of(
                new EncryptionConfig(List.of("secrets"), new Provider("arn:aws:kms:us-east-1:000000000000:key/persist-key"))
        ));
        req.setLogging(new Logging(List.of(
                new LogSetup(List.of("api", "audit"), true)
        )));
        Cluster created = service1.createCluster(req);

        EksService service2 = new EksService(storageFactory, testConfig(true), regionResolver, null,
                realEc2Service(), new EksOidcService(fixedStorageFactory(new InMemoryStorage<String, ClusterOidcKey>()), JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class));
        service2.init();

        Cluster described = service2.describeCluster("restart-cluster");
        assertEquals(created.getEncryptionConfig(), described.getEncryptionConfig());
        assertEquals(created.getLogging(), described.getLogging());
    }

    @Test
    void createClusterWithSupportedVersion() {
        CreateClusterRequest req = createTestClusterRequest("v30-cluster");
        req.setVersion("1.30");

        Cluster created = eksService.createCluster(req);
        assertEquals("1.30", created.getVersion());

        Cluster described = eksService.describeCluster("v30-cluster");
        assertEquals("1.30", described.getVersion());
    }

    @Test
    void createClusterWithFutureVersionSucceeds() {
        CreateClusterRequest req = createTestClusterRequest("v37-cluster");
        req.setVersion("1.37");

        Cluster created = eksService.createCluster(req);
        assertEquals("1.37", created.getVersion());

        Cluster described = eksService.describeCluster("v37-cluster");
        assertEquals("1.37", described.getVersion());
    }

    @Test
    void createClusterWithoutVersionDefaultsTo129() {
        CreateClusterRequest req = createTestClusterRequest("default-ver-cluster");
        req.setVersion(null);
        Cluster created = eksService.createCluster(req);
        assertEquals("1.29", created.getVersion());
        assertFalse(created.isExplicitVersion());
    }

    @Test
    void explicitVersionPreservedAcrossRestart() throws Exception {
        CreateClusterRequest explicitReq = createTestClusterRequest("explicit-129-cluster");
        explicitReq.setVersion("1.29");
        Cluster createdExplicit = eksService.createCluster(explicitReq);
        assertTrue(createdExplicit.isExplicitVersion());

        CreateClusterRequest defaultReq = createTestClusterRequest("default-129-cluster");
        defaultReq.setVersion(null);
        Cluster createdDefault = eksService.createCluster(defaultReq);
        assertFalse(createdDefault.isExplicitVersion());

        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        Cluster reloadedExplicit = mapper.readValue(mapper.writeValueAsString(createdExplicit), Cluster.class);
        assertTrue(reloadedExplicit.isExplicitVersion());
        assertEquals("1.29", reloadedExplicit.getVersion());

        Cluster reloadedDefault = mapper.readValue(mapper.writeValueAsString(createdDefault), Cluster.class);
        assertFalse(reloadedDefault.isExplicitVersion());
        assertEquals("1.29", reloadedDefault.getVersion());
    }

    @Test
    void clusterCopyClearsExplicitVersionForWireResponse() throws Exception {
        CreateClusterRequest explicitReq = createTestClusterRequest("wire-explicit-cluster");
        explicitReq.setVersion("1.29");
        Cluster explicitCluster = eksService.createCluster(explicitReq);
        assertTrue(explicitCluster.isExplicitVersion());

        Cluster responseCopy = explicitCluster.copy();
        responseCopy.setExplicitVersion(false);
        assertFalse(responseCopy.isExplicitVersion());
        assertEquals("wire-explicit-cluster", responseCopy.getName());
        assertEquals("1.29", responseCopy.getVersion());

        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        String json = mapper.writeValueAsString(responseCopy);
        assertFalse(json.contains("explicitVersion"));
        assertTrue(json.contains("\"version\":\"1.29\""));
    }

    @Test
    void createClusterWithInvalidVersionFormatThrowsInvalidParameterException() {
        CreateClusterRequest req1 = createTestClusterRequest("v-prefix-cluster");
        req1.setVersion("v1.30");
        AwsException ex1 = assertThrows(AwsException.class, () -> eksService.createCluster(req1));
        assertEquals("InvalidParameterException", ex1.getErrorCode());
        assertTrue(ex1.getMessage().contains("The specified parameter version is not valid: v1.30"));

        CreateClusterRequest req2 = createTestClusterRequest("patch-version-cluster");
        req2.setVersion("1.30.2");
        AwsException ex2 = assertThrows(AwsException.class, () -> eksService.createCluster(req2));
        assertEquals("InvalidParameterException", ex2.getErrorCode());
        assertTrue(ex2.getMessage().contains("The specified parameter version is not valid: 1.30.2"));
    }

    @Test
    void createClusterWithUnsupportedVersionThrowsInvalidParameterException() {
        CreateClusterRequest req = createTestClusterRequest("bad-version-cluster");
        req.setVersion("1.15");

        AwsException ex = assertThrows(AwsException.class, () -> eksService.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Unsupported Kubernetes version '1.15'"));
    }

    @Test
    void createClusterWithCustomServiceIpv4Cidr() {
        CreateClusterRequest req = createTestClusterRequest("cidr-cluster");
        KubernetesNetworkConfig netConfig = new KubernetesNetworkConfig();
        netConfig.setServiceIpv4Cidr("172.20.0.0/16");
        req.setKubernetesNetworkConfig(netConfig);

        Cluster created = eksService.createCluster(req);
        assertNotNull(created.getKubernetesNetworkConfig());
        assertEquals("172.20.0.0/16", created.getKubernetesNetworkConfig().getServiceIpv4Cidr());

        Cluster described = eksService.describeCluster("cidr-cluster");
        assertEquals("172.20.0.0/16", described.getKubernetesNetworkConfig().getServiceIpv4Cidr());
    }

    @Test
    void createClusterWithInvalidServiceIpv4CidrThrowsInvalidParameterException() {
        CreateClusterRequest req = createTestClusterRequest("bad-cidr-cluster");
        KubernetesNetworkConfig netConfig = new KubernetesNetworkConfig();
        netConfig.setServiceIpv4Cidr("invalid-cidr");
        req.setKubernetesNetworkConfig(netConfig);

        AwsException ex = assertThrows(AwsException.class, () -> eksService.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("kubernetesNetworkConfig.serviceIpv4Cidr is not valid"));
    }

    @Test
    void createClusterWithNonRfc1918ServiceIpv4CidrThrowsInvalidParameterException() {
        CreateClusterRequest req = createTestClusterRequest("public-ip-cluster");
        KubernetesNetworkConfig netConfig = new KubernetesNetworkConfig();
        netConfig.setServiceIpv4Cidr("8.8.8.0/24");
        req.setKubernetesNetworkConfig(netConfig);

        AwsException ex = assertThrows(AwsException.class, () -> eksService.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("must fall within RFC 1918 private address ranges"));
    }

    @Test
    void createClusterWithInvalidPrefixServiceIpv4CidrThrowsInvalidParameterException() {
        CreateClusterRequest req1 = createTestClusterRequest("wide-cidr-cluster");
        KubernetesNetworkConfig netConfig1 = new KubernetesNetworkConfig();
        netConfig1.setServiceIpv4Cidr("10.0.0.0/8");
        req1.setKubernetesNetworkConfig(netConfig1);

        AwsException ex1 = assertThrows(AwsException.class, () -> eksService.createCluster(req1));
        assertEquals("InvalidParameterException", ex1.getErrorCode());
        assertTrue(ex1.getMessage().contains("must have a prefix between /12 and /24"));

        CreateClusterRequest req2 = createTestClusterRequest("narrow-cidr-cluster");
        KubernetesNetworkConfig netConfig2 = new KubernetesNetworkConfig();
        netConfig2.setServiceIpv4Cidr("10.0.0.0/28");
        req2.setKubernetesNetworkConfig(netConfig2);

        AwsException ex2 = assertThrows(AwsException.class, () -> eksService.createCluster(req2));
        assertEquals("InvalidParameterException", ex2.getErrorCode());
        assertTrue(ex2.getMessage().contains("must have a prefix between /12 and /24"));
    }

    @Test
    void createClusterUsesStandardK3sPodCidrToAvoidDockerCollisions() {
        Ec2Service ec2 = realEc2Service();
        ec2.ensureDefaultResources("us-east-1");
        String vpcId = ec2.createVpc("us-east-1", "172.31.0.0/16", false).getVpcId();
        String subnetId = ec2.createSubnet("us-east-1", vpcId, "172.31.1.0/24", "us-east-1a").getSubnetId();

        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class));

        CreateClusterRequest req = createTestClusterRequest("vpc-cidr-cluster");
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));
        req.setResourcesVpcConfig(vpcConfig);

        Cluster cluster = service.createCluster(req);
        assertEquals("10.42.0.0/16", cluster.getPodCidr());
    }

    @Test
    void createClusterWithOverlappingServiceIpv4CidrThrowsInvalidParameterException() {
        Ec2Service ec2 = realEc2Service();
        ec2.ensureDefaultResources("us-east-1");
        String vpcId = ec2.createVpc("us-east-1", "10.0.0.0/16", false).getVpcId();
        String subnetId = ec2.createSubnet("us-east-1", vpcId, "10.0.1.0/24", "us-east-1a").getSubnetId();

        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class));

        CreateClusterRequest req = createTestClusterRequest("overlap-cidr-cluster");
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));
        req.setResourcesVpcConfig(vpcConfig);

        KubernetesNetworkConfig netConfig = new KubernetesNetworkConfig();
        netConfig.setServiceIpv4Cidr("10.0.50.0/24");
        req.setKubernetesNetworkConfig(netConfig);

        AwsException ex = assertThrows(AwsException.class, () -> service.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("overlaps with the VPC CIDR"));
    }

    @Test
    void createClusterWithDefaultServiceCidrOverlappingVpcPicksAlternative() {
        Ec2Service ec2 = realEc2Service();
        ec2.ensureDefaultResources("us-east-1");
        String vpcId = ec2.createVpc("us-east-1", "10.100.0.0/16", false).getVpcId();
        String subnetId = ec2.createSubnet("us-east-1", vpcId, "10.100.1.0/24", "us-east-1a").getSubnetId();

        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class));

        CreateClusterRequest req = createTestClusterRequest("alt-cidr-cluster");
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));
        req.setResourcesVpcConfig(vpcConfig);

        Cluster cluster = service.createCluster(req);
        assertEquals(EksService.ALTERNATIVE_SERVICE_IPV4_CIDR, cluster.getKubernetesNetworkConfig().getServiceIpv4Cidr());
    }

    @Test
    void createClusterWithBothDefaultServiceCidrsOverlappingVpcThrowsInvalidParameterException() {
        // No VPC block CreateVpc accepts (/16 to /28) covers both defaults, so the VPC is created
        // normally and its block is then widened in the store, as state stored before that check is.
        Map<String, AccountAwareStorageBackend<?>> ec2Stores = new HashMap<>();
        Ec2Service ec2 = realEc2Service(ec2Stores);
        ec2.ensureDefaultResources("us-east-1");
        Vpc vpc = ec2.createVpc("us-east-1", "10.100.0.0/16", false);
        String vpcId = vpc.getVpcId();
        String subnetId = ec2.createSubnet("us-east-1", vpcId, "10.100.0.0/24", "us-east-1a").getSubnetId();
        vpc.setCidrBlock("0.0.0.0/0");
        @SuppressWarnings("unchecked")
        AccountAwareStorageBackend<Vpc> vpcStore = (AccountAwareStorageBackend<Vpc>) ec2Stores.get("ec2-vpcs.json");
        vpcStore.put("us-east-1::" + vpcId, vpc);

        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class));

        CreateClusterRequest req = createTestClusterRequest("both-overlap-cluster");
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));
        req.setResourcesVpcConfig(vpcConfig);

        AwsException ex = assertThrows(AwsException.class, () -> service.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Default service IPv4 CIDR blocks"));
    }

    @Test
    void createClusterWithoutVpcDefaultsToK3sPodCidr() {
        CreateClusterRequest req = createTestClusterRequest("no-vpc-cluster");
        Cluster cluster = eksService.createCluster(req);
        assertEquals("10.42.0.0/16", cluster.getPodCidr());
    }

    private static final Map<String, Object> LAUNCH_TEMPLATE = Map.of(
            "name", "my-node-launch-template",
            "version", "3");

    private static final Map<String, Object> REMOTE_ACCESS = Map.of(
            "ec2SshKey", "my-keypair",
            "sourceSecurityGroups", List.of("sg-0123456789abcdef0", "sg-0fedcba9876543210"));

    private static final List<Object> TAINTS = List.of(
            Map.of("key", "dedicated", "value", "gpu", "effect", "NO_SCHEDULE"),
            Map.of("key", "spot", "value", "true", "effect", "PREFER_NO_SCHEDULE"));

    private static final Map<String, Object> NODE_REPAIR_CONFIG = Map.of(
            "enabled", true,
            "maxUnhealthyNodeThresholdPercentage", 20,
            "maxParallelNodesRepairedCount", 2);

    private static final Map<String, Object> WARM_POOL_CONFIG = Map.of(
            "enabled", true,
            "minSize", 2,
            "maxGroupPreparedCapacity", 5,
            "poolState", "Stopped",
            "reuseOnScaleIn", false);

    private CreateNodeGroupRequest nodeGroupRequestWithStructuredInputs(String name) {
        CreateNodeGroupRequest request = nodeGroupRequest(name);
        request.setLaunchTemplate(LAUNCH_TEMPLATE);
        request.setRemoteAccess(REMOTE_ACCESS);
        request.setTaints(TAINTS);
        request.setNodeRepairConfig(NODE_REPAIR_CONFIG);
        request.setWarmPoolConfig(WARM_POOL_CONFIG);
        return request;
    }

    private void assertStructuredInputsEchoed(Nodegroup nodeGroup) {
        assertEquals(LAUNCH_TEMPLATE, nodeGroup.getLaunchTemplate());
        assertEquals(REMOTE_ACCESS, nodeGroup.getRemoteAccess());
        assertEquals(TAINTS, nodeGroup.getTaints());
        assertEquals(NODE_REPAIR_CONFIG, nodeGroup.getNodeRepairConfig());
        assertEquals(WARM_POOL_CONFIG, nodeGroup.getWarmPoolConfig());
    }

    @Test
    void createNodeGroupStoresStructuredInputs() {
        createTestCluster("my-eks-cluster");

        Nodegroup created = eksService.createNodeGroup("my-eks-cluster",
                nodeGroupRequestWithStructuredInputs("structured-ng"));

        assertStructuredInputsEchoed(created);
    }

    @Test
    void describeNodeGroupReturnsStructuredInputsWithNestedFieldsIntact() {
        createTestCluster("my-eks-cluster");
        eksService.createNodeGroup("my-eks-cluster", nodeGroupRequestWithStructuredInputs("structured-ng"));

        Nodegroup described = eksService.describeNodeGroup("my-eks-cluster", "structured-ng");

        assertStructuredInputsEchoed(described);
        // The nested members are what OpenTofu diffs against its declared block, so spot-check
        // them individually rather than trusting the whole-map comparison alone.
        Map<?, ?> launchTemplate = (Map<?, ?>) described.getLaunchTemplate();
        assertNull(launchTemplate.get("id"));
        assertEquals("my-node-launch-template", launchTemplate.get("name"));
        assertEquals("3", launchTemplate.get("version"));
        Map<?, ?> remoteAccess = (Map<?, ?>) described.getRemoteAccess();
        assertEquals("my-keypair", remoteAccess.get("ec2SshKey"));
        assertEquals(List.of("sg-0123456789abcdef0", "sg-0fedcba9876543210"),
                remoteAccess.get("sourceSecurityGroups"));
        Map<?, ?> firstTaint = (Map<?, ?>) described.getTaints().getFirst();
        assertEquals("dedicated", firstTaint.get("key"));
        assertEquals("gpu", firstTaint.get("value"));
        assertEquals("NO_SCHEDULE", firstTaint.get("effect"));
        assertEquals(20, ((Map<?, ?>) described.getNodeRepairConfig())
                .get("maxUnhealthyNodeThresholdPercentage"));
        assertEquals("Stopped", ((Map<?, ?>) described.getWarmPoolConfig()).get("poolState"));
    }

    @Test
    void createNodeGroupWithoutStructuredInputsOmitsThemInsteadOfEmittingNulls() throws Exception {
        createTestCluster("my-eks-cluster");
        eksService.createNodeGroup("my-eks-cluster", nodeGroupRequest("bare-ng"));

        Nodegroup described = eksService.describeNodeGroup("my-eks-cluster", "bare-ng");
        assertNull(described.getLaunchTemplate());
        assertNull(described.getRemoteAccess());
        assertNull(described.getTaints());
        assertNull(described.getNodeRepairConfig());
        assertNull(described.getWarmPoolConfig());

        // An explicit null on the wire is drift in its own right: OpenTofu reads it as "the remote
        // value is set to nothing" rather than "unset", so the keys must be absent entirely.
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        Map<String, Object> wire = mapper.readValue(mapper.writeValueAsString(described),
                new TypeReference<Map<String, Object>>() {
                });
        assertFalse(wire.containsKey("launchTemplate"));
        assertFalse(wire.containsKey("remoteAccess"));
        assertFalse(wire.containsKey("taints"));
        assertFalse(wire.containsKey("nodeRepairConfig"));
        assertFalse(wire.containsKey("warmPoolConfig"));
    }

    @Test
    void nodeGroupStructuredInputsSurviveRestart(@TempDir Path directory) {
        EksService before = persistentEksService(directory);
        before.init();
        before.createCluster(createTestClusterRequest("restart-ng-cluster"));
        Nodegroup created = before.createNodeGroup("restart-ng-cluster",
                nodeGroupRequestWithStructuredInputs("restart-ng"));

        EksService after = persistentEksService(directory);
        after.init();

        Nodegroup described = after.describeNodeGroup("restart-ng-cluster", "restart-ng");
        assertStructuredInputsEchoed(described);
        assertEquals(created.getLaunchTemplate(), described.getLaunchTemplate());
        assertEquals(created.getTaints(), described.getTaints());
    }

    @Test
    void createNodeGroupWithValidLaunchTemplateIdAndVersionSucceeds() {
        createTestCluster("lt-cluster");
        LaunchTemplate lt = ec2Service.createLaunchTemplate("us-east-1", "test-lt-id",
                new LaunchTemplateData(), null, null);

        CreateNodeGroupRequest request = nodeGroupRequest("valid-lt-id-ng");
        request.setLaunchTemplate(Map.of("id", lt.getLaunchTemplateId(), "version", "1"));

        Nodegroup created = eksService.createNodeGroup("lt-cluster", request);
        assertNotNull(created);
        assertEquals(Map.of("id", lt.getLaunchTemplateId(), "version", "1"), created.getLaunchTemplate());
    }

    @Test
    void createNodeGroupWithValidLaunchTemplateNameAndVersionSucceeds() {
        createTestCluster("lt-cluster");
        ec2Service.createLaunchTemplate("us-east-1", "test-lt-name",
                new LaunchTemplateData(), null, null);

        CreateNodeGroupRequest request = nodeGroupRequest("valid-lt-name-ng");
        request.setLaunchTemplate(Map.of("name", "test-lt-name", "version", "1"));

        Nodegroup created = eksService.createNodeGroup("lt-cluster", request);
        assertNotNull(created);
        assertEquals(Map.of("name", "test-lt-name", "version", "1"), created.getLaunchTemplate());
    }

    @Test
    void createNodeGroupWithValidLaunchTemplateWithoutVersionDefaultsVersion() {
        createTestCluster("lt-cluster");
        LaunchTemplate lt = ec2Service.createLaunchTemplate("us-east-1", "test-lt-default-ver",
                new LaunchTemplateData(), null, null);

        CreateNodeGroupRequest request = nodeGroupRequest("default-ver-ng");
        request.setLaunchTemplate(Map.of("id", lt.getLaunchTemplateId()));

        Nodegroup created = eksService.createNodeGroup("lt-cluster", request);
        assertNotNull(created);
    }

    @Test
    void createNodeGroupWithNonExistentLaunchTemplateIdFails() {
        createTestCluster("lt-cluster");
        CreateNodeGroupRequest request = nodeGroupRequest("missing-lt-id-ng");
        request.setLaunchTemplate(Map.of("id", "lt-missing123456789", "version", "1"));

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("lt-cluster", request));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Launch template could not be found"));
    }

    @Test
    void createNodeGroupWithNonExistentLaunchTemplateNameFails() {
        createTestCluster("lt-cluster");
        CreateNodeGroupRequest request = nodeGroupRequest("missing-lt-name-ng");
        request.setLaunchTemplate(Map.of("name", "non-existent-template", "version", "1"));

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("lt-cluster", request));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Launch template could not be found"));
    }

    @Test
    void createNodeGroupWithNonExistentLaunchTemplateVersionFails() {
        createTestCluster("lt-cluster");
        LaunchTemplate lt = ec2Service.createLaunchTemplate("us-east-1", "test-lt-missing-ver",
                new LaunchTemplateData(), null, null);

        CreateNodeGroupRequest request = nodeGroupRequest("missing-ver-ng");
        request.setLaunchTemplate(Map.of("id", lt.getLaunchTemplateId(), "version", "99"));

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("lt-cluster", request));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("The specified launch template version does not exist.", ex.getMessage());
    }

    @Test
    void createNodeGroupWithMalformedLaunchTemplateVersionFails() {
        createTestCluster("lt-cluster");
        LaunchTemplate lt = ec2Service.createLaunchTemplate("us-east-1", "test-lt-malformed-ver",
                new LaunchTemplateData(), null, null);

        CreateNodeGroupRequest request = nodeGroupRequest("malformed-ver-ng");
        request.setLaunchTemplate(Map.of("id", lt.getLaunchTemplateId(), "version", "not-a-number"));

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("lt-cluster", request));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("The specified launch template version is not valid.", ex.getMessage());
    }

    @Test
    void createNodeGroupUsesClusterRegionForArnAndLaunchTemplate() {
        Cluster cluster = new Cluster();
        cluster.setName("regional-cluster");
        cluster.setArn("arn:aws:eks:eu-west-1:000000000000:cluster/regional-cluster");
        cluster.setStatus(ClusterStatus.ACTIVE);
        EksService euService = serviceInRegion("eu-west-1");
        euService.putClusterForAccount("000000000000", cluster);

        LaunchTemplate lt = ec2Service.createLaunchTemplate("eu-west-1", "eu-lt",
                new LaunchTemplateData(), null, null);

        CreateNodeGroupRequest request = nodeGroupRequest("regional-ng");
        request.setLaunchTemplate(Map.of("id", lt.getLaunchTemplateId(), "version", "1"));

        Nodegroup created = euService.createNodeGroup("regional-cluster", request);
        assertNotNull(created);
        assertTrue(created.getNodegroupArn().startsWith(
                "arn:aws:eks:eu-west-1:000000000000:nodegroup/regional-cluster/regional-ng/"));
    }

    @Test
    void createNodeGroupValidatesLaunchTemplateInClusterRegion() {
        Cluster cluster = new Cluster();
        cluster.setName("eu-cluster");
        cluster.setArn("arn:aws:eks:eu-west-1:000000000000:cluster/eu-cluster");
        cluster.setStatus(ClusterStatus.ACTIVE);
        EksService euService = serviceInRegion("eu-west-1");
        euService.putClusterForAccount("000000000000", cluster);

        LaunchTemplate lt = ec2Service.createLaunchTemplate("us-east-1", "us-only-lt",
                new LaunchTemplateData(), null, null);

        CreateNodeGroupRequest request = nodeGroupRequest("eu-ng");
        request.setLaunchTemplate(Map.of("id", lt.getLaunchTemplateId(), "version", "1"));

        AwsException ex = assertThrows(AwsException.class,
                () -> euService.createNodeGroup("eu-cluster", request));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Launch template could not be found"));
    }

    @Test
    void createNodeGroupWithBothLaunchTemplateIdAndNameFails() {
        createTestCluster("lt-cluster");
        LaunchTemplate lt = ec2Service.createLaunchTemplate("us-east-1", "test-lt-both",
                new LaunchTemplateData(), null, null);

        CreateNodeGroupRequest request = nodeGroupRequest("both-id-name-ng");
        request.setLaunchTemplate(Map.of(
                "id", lt.getLaunchTemplateId(),
                "name", lt.getLaunchTemplateName(),
                "version", "1"));

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("lt-cluster", request));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("You must specify either the launch template ID or the launch template name in the request, but not both.",
                ex.getMessage());
    }

    @Test
    void createNodeGroupWithNeitherLaunchTemplateIdNorNameFails() {
        createTestCluster("lt-cluster");
        CreateNodeGroupRequest request = nodeGroupRequest("neither-id-name-ng");
        request.setLaunchTemplate(Map.of("version", "1"));

        AwsException ex = assertThrows(AwsException.class,
                () -> eksService.createNodeGroup("lt-cluster", request));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("You must specify either the launch template ID or the launch template name in the request, but not both.",
                ex.getMessage());
    }

    @Test
    void createNodeGroupWithNoLaunchTemplateUnaffected() {
        createTestCluster("lt-cluster");
        CreateNodeGroupRequest request = nodeGroupRequest("no-lt-ng");
        request.setLaunchTemplate(null);

        Nodegroup created = eksService.createNodeGroup("lt-cluster", request);
        assertNotNull(created);
        assertNull(created.getLaunchTemplate());
    }

    /**
     * A service whose stores are real JSON files under {@code directory}, one per store name, so a
     * second instance over the same directory reloads through Jackson exactly as a restart does.
     */
    private EksService persistentEksService(Path directory) {
        return persistentEksService(directory, ec2Service);
    }

    private EksService persistentEksService(Path directory, Ec2Service ec2) {
        return persistentEksService(directory, ec2, null, null);
    }

    private EksService persistentEksService(Path directory, Ec2Service ec2, EksClusterManager clusterManager,
                                            AutoScalingService autoScaling) {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                PersistentStorage<String, V> backend =
                        new PersistentStorage<>(directory.resolve(fileName), typeReference);
                backend.load();
                return new AccountAwareStorageBackend<>(backend, null, "000000000000");
            }
        };
        return new EksService(storageFactory, testConfig(true),
                new RegionResolver("us-east-1", "000000000000"), clusterManager, ec2,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class), null, autoScaling);
    }

    @Test
    void createClusterWithClusterArgsExtractsArgsAndStripsReservedTags() {
        CreateClusterRequest req = createTestClusterRequest("args-cluster");
        req.setTags(Map.of(
                "floci:kubelet-arg:max-pods=250", "true",
                "floci:kube-apiserver-arg:runtime-config=batch/v1=true", "true",
                "env", "production"
        ));

        Cluster created = eksService.createCluster(req);
        assertNotNull(created.getClusterArgs());
        assertEquals(2, created.getClusterArgs().size());
        assertTrue(created.getClusterArgs().contains("--kubelet-arg=max-pods=250"));
        assertTrue(created.getClusterArgs().contains("--kube-apiserver-arg=runtime-config=batch/v1=true"));

        // Reserved tags must be stripped from public tags
        assertNotNull(created.getTags());
        assertEquals(Map.of("env", "production"), created.getTags());
        assertFalse(created.getTags().containsKey("floci:kubelet-arg:max-pods=250"));

        Cluster described = eksService.describeCluster("args-cluster");
        assertEquals(Map.of("env", "production"), described.getTags());
        assertEquals(created.getClusterArgs(), described.getClusterArgs());
    }

    @Test
    void createClusterWithCollidingArgThrowsInvalidParameterException() {
        CreateClusterRequest req = createTestClusterRequest("colliding-cluster");
        req.setTags(Map.of("floci:kubelet-arg:provider-id", "my-id"));

        AwsException ex = assertThrows(AwsException.class, () -> eksService.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("collides with Floci-managed kubelet argument"));
    }

    @Test
    void createClusterWithCollidingArgDoesNotLeakSecurityGroup() {
        Ec2Service ec2 = realEc2Service();
        ec2.ensureDefaultResources("us-east-1");
        String vpcId = ec2.createVpc("us-east-1", "172.31.0.0/16", false).getVpcId();
        String subnetId = ec2.createSubnet("us-east-1", vpcId, "172.31.1.0/24", "us-east-1a").getSubnetId();

        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, ec2,
                new EksOidcService(storageFactory, JacksonConfig.jsonMapper()), mock(EksAccessEntryService.class),
                mock(EksPodIdentityAssociationService.class));

        CreateClusterRequest req = createTestClusterRequest("colliding-sg-leak");
        ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
        vpcConfig.setSubnetIds(List.of(subnetId));
        req.setResourcesVpcConfig(vpcConfig);
        req.setTags(Map.of("floci:kubelet-arg:provider-id", "my-id"));

        AwsException ex = assertThrows(AwsException.class, () -> service.createCluster(req));
        assertEquals("InvalidParameterException", ex.getErrorCode());

        List<SecurityGroup> allSgs = ec2.describeSecurityGroups("us-east-1", List.of(), List.of(), Map.of());
        boolean leaked = allSgs.stream().anyMatch(sg -> sg.getGroupName().startsWith("eks-cluster-sg-colliding-sg-leak-"));
        assertFalse(leaked, "Cluster security group should not be created when argument validation fails");
    }

    @Test
    void tagResourceWithReservedTagThrowsValidationException() {
        createTestCluster("tag-resource-cluster");
        Cluster cluster = eksService.describeCluster("tag-resource-cluster");

        AwsException ex = assertThrows(AwsException.class, () ->
                eksService.tagResource(cluster.getArn(), Map.of("floci:kubelet-arg:max-pods=250", "true")));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void clusterArgsSurviveRestart(@TempDir Path directory) {
        EksService before = persistentEksService(directory);
        before.init();

        CreateClusterRequest req = createTestClusterRequest("restart-args-cluster");
        req.setTags(Map.of("floci:kubelet-arg:max-pods=250", "true", "owner", "ops"));
        Cluster created = before.createCluster(req);
        assertEquals(List.of("--kubelet-arg=max-pods=250"), created.getClusterArgs());

        EksService after = persistentEksService(directory);
        after.init();

        Cluster described = after.describeCluster("restart-args-cluster");
        assertEquals(List.of("--kubelet-arg=max-pods=250"), described.getClusterArgs());
        assertEquals(Map.of("owner", "ops"), described.getTags());
    }

    // ─── Regional cluster names (#7966) ───────────────────────────────────────

    /**
     * Services whose requests are in each of {@code regions}, over one set of stores keyed by file
     * name, as the handlers of one Floci are. Stores already in {@code stores} are used as they are.
     */
    private List<EksService> servicesSharingStores(Map<String, AccountAwareStorageBackend<?>> stores,
                                                   String... regions) {
        StorageFactory shared = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName,
                        ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
            }
        };
        EksOidcService oidc = new EksOidcService(shared, JacksonConfig.jsonMapper());
        List<EksService> services = new ArrayList<>();
        for (String region : regions) {
            services.add(new EksService(shared, testConfig(), new RegionResolver(region, "000000000000"), null,
                    null, oidc, mock(EksAccessEntryService.class), mock(EksPodIdentityAssociationService.class)));
        }
        return services;
    }

    private static CreateClusterRequest clusterRequest(String name) {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setName(name);
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        return request;
    }

    @Test
    void aClusterNameCanBeReusedInAnotherRegionOfTheAccount() {
        List<EksService> services = servicesSharingStores(new HashMap<>(), "us-east-1", "eu-west-1");
        EksService east = services.get(0);
        EksService west = services.get(1);

        Cluster eastDemo = east.createCluster(clusterRequest("demo"));
        Cluster westDemo = west.createCluster(clusterRequest("demo"));

        assertEquals("arn:aws:eks:us-east-1:000000000000:cluster/demo", eastDemo.getArn());
        assertEquals("arn:aws:eks:eu-west-1:000000000000:cluster/demo", westDemo.getArn());
        assertNotEquals(eastDemo.getIdentity().getOidc().getIssuer(), westDemo.getIdentity().getOidc().getIssuer());
        AwsException duplicate = assertThrows(AwsException.class, () -> west.createCluster(clusterRequest("demo")));
        assertEquals("ResourceInUseException", duplicate.getErrorCode());

        // Children, tags and deletion each reach only their own Region's cluster.
        west.createNodeGroup("demo", nodeGroupRequest("workers"));
        west.createFargateProfile("demo", fargateProfileRequest("pods"));
        assertEquals(List.of("workers"), west.listNodeGroups("demo"));
        assertEquals(List.of(), east.listNodeGroups("demo"));
        assertEquals(List.of(), east.listFargateProfiles("demo"));
        east.createNodeGroup("demo", nodeGroupRequest("workers"));

        west.tagResource(westDemo.getArn(), Map.of("env", "west"));
        assertEquals(Map.of("env", "west"), west.listTagsForResource(westDemo.getArn()));
        assertEquals(Map.of(), east.listTagsForResource(eastDemo.getArn()));

        west.deleteCluster("demo");
        assertThrows(AwsException.class, () -> west.describeCluster("demo"));
        assertSame(eastDemo, east.describeCluster("demo"));
        assertEquals(List.of("workers"), east.listNodeGroups("demo"));
    }

    @Test
    void onlyClustersOutsideTheDefaultRegionOrSharingANameAreRegionQualifiedInDocker() {
        List<EksService> services = servicesSharingStores(new HashMap<>(), "us-east-1", "eu-west-1");
        EksService east = services.get(0);
        EksService west = services.get(1);

        // The default Region keeps the historical name, so existing containers and DNS names hold.
        assertNull(east.createCluster(clusterRequest("solo")).getDockerNameRegion());
        assertEquals("eu-west-1", west.createCluster(clusterRequest("shared")).getDockerNameRegion());
        // A same-named cluster in another Region may hold the unqualified name.
        assertEquals("us-east-1", east.createCluster(clusterRequest("shared")).getDockerNameRegion());
    }

    @Test
    void initMovesRecordsPersistedUnderTheBareClusterNameOntoRegionalKeys() {
        String account = "000000000000";
        String issuer = "https://oidc.eks.eu-west-1.amazonaws.com/id/ABCDEF0123456789ABCDEF0123456789";
        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        AccountAwareStorageBackend<Cluster> clusters = AccountAwareStorageBackend.inMemory(account);
        AccountAwareStorageBackend<Nodegroup> nodeGroups = AccountAwareStorageBackend.inMemory(account);
        AccountAwareStorageBackend<FargateProfile> profiles = AccountAwareStorageBackend.inMemory(account);
        AccountAwareStorageBackend<ClusterOidcKey> keys = AccountAwareStorageBackend.inMemory(account);
        stores.put("eks-clusters.json", clusters);
        stores.put("eks-nodegroups.json", nodeGroups);
        stores.put("eks-fargate-profiles.json", profiles);
        stores.put("eks-oidc-keys.json", keys);

        Cluster legacy = new Cluster();
        legacy.setName("legacy");
        legacy.setArn("arn:aws:eks:eu-west-1:" + account + ":cluster/legacy");
        legacy.setStatus(ClusterStatus.ACTIVE);
        legacy.setLogging(EksService.defaultLogging());
        legacy.setIdentity(new ClusterIdentity(new OidcIdentity(issuer)));
        clusters.putForAccount(account, "legacy", legacy);
        Nodegroup group = new Nodegroup();
        group.setNodegroupName("workers");
        group.setClusterName("legacy");
        group.setNodegroupArn("arn:aws:eks:eu-west-1:" + account + ":nodegroup/legacy/workers/id");
        group.setStatus(NodegroupStatus.ACTIVE);
        nodeGroups.putForAccount(account, "legacy/workers", group);
        FargateProfile profile = new FargateProfile();
        profile.setFargateProfileName("pods");
        profile.setClusterName("legacy");
        profile.setFargateProfileArn("arn:aws:eks:eu-west-1:" + account + ":fargateprofile/legacy/pods/id");
        profiles.putForAccount(account, "legacy/pods", profile);
        String keyId = new EksOidcService(fixedStorageFactory(keys), JacksonConfig.jsonMapper())
                .ensureKeyForAccount(account, "legacy", issuer).getKeyId();

        List<EksService> services = servicesSharingStores(stores, "us-east-1", "eu-west-1");
        EksService east = services.get(0);
        EksService west = services.get(1);
        west.init();

        assertSame(legacy, west.describeCluster("legacy"));
        assertThrows(AwsException.class, () -> east.describeCluster("legacy"));
        assertEquals(List.of("workers"), west.listNodeGroups("legacy"));
        assertEquals("pods", west.describeFargateProfile("legacy", "pods").getFargateProfileName());
        assertTrue(clusters.getForAccount(account, "legacy").isEmpty());
        assertTrue(nodeGroups.getForAccount(account, "legacy/workers").isEmpty());
        assertTrue(profiles.getForAccount(account, "legacy/pods").isEmpty());
        // The signing key moves rather than being re-minted, so tokens it signed still verify.
        assertTrue(keys.getForAccount(account, "legacy").isEmpty());
        assertEquals(keyId, keys.getForAccount(account, "eu-west-1::legacy").orElseThrow().getKeyId());
        // It keeps the unqualified Docker name its container and volume already have.
        assertNull(legacy.getDockerNameRegion());

        // The name is now free in every other Region, under a Docker name of its own.
        assertEquals("us-east-1", east.createCluster(clusterRequest("legacy")).getDockerNameRegion());
    }

    @Test
    void aRegionlessWebhookRouteResolvesTheClusterThatPredatesRegionalNames() {
        String account = "000000000000";
        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        AccountAwareStorageBackend<Cluster> clusters = AccountAwareStorageBackend.inMemory(account);
        stores.put("eks-clusters.json", clusters);
        Cluster legacy = new Cluster();
        legacy.setName("demo");
        legacy.setArn("arn:aws:eks:eu-west-1:" + account + ":cluster/demo");
        legacy.setStatus(ClusterStatus.ACTIVE);
        legacy.setLogging(EksService.defaultLogging());
        clusters.putForAccount(account, "demo", legacy);
        EksService east = servicesSharingStores(stores, "us-east-1").getFirst();
        east.init();

        Cluster newer = east.createCluster(clusterRequest("demo"));

        // The request's Region would pick the newer default-Region cluster; the route was
        // registered by the pre-upgrade cluster, the only one without a Region in its Docker name.
        assertSame(newer, east.findAuthenticationCluster(account, "demo").orElseThrow());
        assertSame(legacy, east.findPreRegionalCluster(account, "demo").orElseThrow());
    }

    @Test
    void initMovesASigningKeyStoredBeforeAccountPrefixes() {
        // Data from before multi-account storage has neither the account prefix nor the Region.
        String issuer = "https://oidc.eks.eu-west-1.amazonaws.com/id/0123456789ABCDEF0123456789ABCDEF";
        StorageBackend<String, Cluster> rawClusters = new InMemoryStorage<>();
        StorageBackend<String, ClusterOidcKey> rawKeys = new InMemoryStorage<>();
        Cluster legacy = new Cluster();
        legacy.setName("gen0");
        legacy.setArn("arn:aws:eks:eu-west-1:000000000000:cluster/gen0");
        legacy.setStatus(ClusterStatus.ACTIVE);
        legacy.setLogging(EksService.defaultLogging());
        legacy.setIdentity(new ClusterIdentity(new OidcIdentity(issuer)));
        rawClusters.put("gen0", legacy);
        ClusterOidcKey key = new ClusterOidcKey(issuer, "gen0-kid", "public", "private");
        rawKeys.put("gen0", key);

        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        stores.put("eks-clusters.json", new AccountAwareStorageBackend<>(rawClusters, null, "000000000000"));
        stores.put("eks-oidc-keys.json", new AccountAwareStorageBackend<>(rawKeys, null, "000000000000"));
        EksService west = servicesSharingStores(stores, "eu-west-1").getFirst();
        west.init();

        assertSame(legacy, west.describeCluster("gen0"));
        assertTrue(rawKeys.get("gen0").isEmpty());
        assertEquals("gen0-kid", rawKeys.get("000000000000/eu-west-1::gen0").orElseThrow().getKeyId());
    }

    @Test
    void aConcurrentCreateOfTheSameNameInTheSameRegionIsRefused() throws Exception {
        EksOidcService oidc = mock(EksOidcService.class);
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(oidc.newIssuerUrl(anyString())).thenAnswer(invocation -> {
            building.countDown();
            release.await();
            return "https://oidc.eks.us-east-1.amazonaws.com/id/0123456789ABCDEF0123456789ABCDEF";
        });
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, null, oidc,
                mock(EksAccessEntryService.class), mock(EksPodIdentityAssociationService.class));

        CompletableFuture<Cluster> first = CompletableFuture
                .supplyAsync(() -> service.createCluster(clusterRequest("racing")));
        assertTrue(building.await(5, TimeUnit.SECONDS));
        try {
            AwsException second = assertThrows(AwsException.class, () -> service.createCluster(clusterRequest("racing")));
            assertEquals("ResourceInUseException", second.getErrorCode());
        } finally {
            release.countDown();
        }

        assertEquals("racing", first.get(5, TimeUnit.SECONDS).getName());
        AwsException after = assertThrows(AwsException.class, () -> service.createCluster(clusterRequest("racing")));
        assertEquals("ResourceInUseException", after.getErrorCode());
    }

    @Test
    void aConcurrentRetryWithTheSameTokenWaitsForTheFirstCreate() throws Exception {
        EksOidcService oidc = mock(EksOidcService.class);
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(oidc.newIssuerUrl(anyString())).thenAnswer(invocation -> {
            building.countDown();
            release.await();
            return "https://oidc.eks.us-east-1.amazonaws.com/id/0123456789ABCDEF0123456789ABCDEF";
        });
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, null, oidc,
                mock(EksAccessEntryService.class), mock(EksPodIdentityAssociationService.class));

        CreateClusterRequest firstRequest = clusterRequest("retry-while-creating");
        firstRequest.setClientRequestToken("in-flight-token");
        CreateClusterRequest retryRequest = clusterRequest("retry-while-creating");
        retryRequest.setClientRequestToken("in-flight-token");
        CompletableFuture<Cluster> first = CompletableFuture.supplyAsync(() -> service.createCluster(firstRequest));
        assertTrue(building.await(5, TimeUnit.SECONDS));
        AtomicReference<Thread> retryThread = new AtomicReference<>();
        CompletableFuture<Cluster> retry = CompletableFuture.supplyAsync(() -> {
            retryThread.set(Thread.currentThread());
            return service.createCluster(retryRequest);
        });
        try {
            ThreadStates.awaitBlockedOrDone(retryThread, retry);
        } finally {
            release.countDown();
        }

        Cluster created = first.get(5, TimeUnit.SECONDS);
        Cluster retried = retry.get(5, TimeUnit.SECONDS);
        assertEquals(created.getArn(), retried.getArn());
        assertEquals(created.getCreatedAt(), retried.getCreatedAt());
        verify(oidc, times(1)).newIssuerUrl("us-east-1");
        assertEquals(List.of("retry-while-creating"), service.listClusters());
    }

    @Test
    void aConcurrentRetryEndsWhenTheFirstCreateThrowsAnError() throws Exception {
        EksOidcService oidc = mock(EksOidcService.class);
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(oidc.newIssuerUrl(anyString())).thenAnswer(invocation -> {
            building.countDown();
            release.await();
            throw new AssertionError("failed during cluster creation");
        });
        EksService service = new EksService(storageFactory, testConfig(), regionResolver, null, null, oidc,
                mock(EksAccessEntryService.class), mock(EksPodIdentityAssociationService.class));

        CreateClusterRequest request = clusterRequest("failed-in-flight-create");
        request.setClientRequestToken("failed-in-flight-token");
        CompletableFuture<Cluster> first = CompletableFuture.supplyAsync(() -> service.createCluster(request));
        assertTrue(building.await(5, TimeUnit.SECONDS));
        AtomicReference<Thread> retryThread = new AtomicReference<>();
        CompletableFuture<Cluster> retry = CompletableFuture.supplyAsync(() -> {
            retryThread.set(Thread.currentThread());
            return service.createCluster(request);
        });
        try {
            ThreadStates.awaitBlockedOrDone(retryThread, retry);
        } finally {
            release.countDown();
        }

        ExecutionException firstFailure = assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
        assertEquals(AssertionError.class, firstFailure.getCause().getClass());
        ExecutionException retryFailure = assertThrows(ExecutionException.class,
                () -> retry.get(2, TimeUnit.SECONDS));
        assertEquals(AssertionError.class, retryFailure.getCause().getClass());
    }
}

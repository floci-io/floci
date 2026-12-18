package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.ServiceConnectAlias;
import io.floci.aws.services.ecs.model.ServiceConnectServiceResource;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A task of a service with Service Connect resolves the client aliases of its namespace, fixed when it starts, and the
 * proxies of the running tasks follow the instances ECS registers and deregisters.
 */
class EcsServiceConnectRoutingServiceTest {

    private static final String REGION = "us-east-1";
    private static final String NAMESPACE = "arn:aws:servicediscovery:" + REGION + ":000000000000:namespace/ns-shop";
    private static final List<ServiceConnectAlias> ALIASES = List.of(
            new ServiceConnectAlias("orders.shop", 80, "127.255.0.1", "srv-orders"));

    private EcsServiceDiscoveryRegistrar discoveryRegistrar;
    private EcsContainerManager containerManager;
    private EcsService service;

    @BeforeEach
    void setUp() {
        discoveryRegistrar = mock(EcsServiceDiscoveryRegistrar.class);
        when(discoveryRegistrar.namespaceArn("shop", REGION)).thenReturn(NAMESPACE);
        when(discoveryRegistrar.syncServiceConnectServices(any(), any(), eq(NAMESPACE), eq(REGION), any(), any()))
                .thenReturn(List.of(new ServiceConnectServiceResource("orders",
                        "arn:aws:servicediscovery:" + REGION + ":000000000000:service/srv-orders")));
        when(discoveryRegistrar.clientAliases(eq(NAMESPACE), any(), eq(REGION))).thenReturn(ALIASES);
        when(discoveryRegistrar.registersTasks(any(), any())).thenReturn(true);
        doAnswer(invocation -> {
            invocation.<EcsTask>getArgument(0).setServiceDiscoveryServiceIds(List.of("srv-orders"));
            return Set.of("srv-orders");
        }).when(discoveryRegistrar).registerTask(any(), any(), any(), anyString());
        doAnswer(invocation -> {
            invocation.<EcsTask>getArgument(0).setServiceDiscoveryServiceIds(List.of());
            return null;
        }).when(discoveryRegistrar).deregisterTask(any(), anyString());
        containerManager = mock(EcsContainerManager.class);
        when(containerManager.startTask(any(), any(), any(), anyString())).thenAnswer(invocation -> new EcsTaskHandle(
                invocation.<EcsTask>getArgument(0).getTaskArn(), Map.of("app", "docker-id"), Map.of()));
        when(containerManager.stopTaskAndCollectExitCodes(any())).thenAnswer(invocation -> {
            EcsTaskHandle handle = invocation.getArgument(0);
            handle.getContainerIds().keySet().forEach(handle::recordContainerRemoved);
            return Map.of("app", 0);
        });
        service = EcsServiceFixtures.builder()
                .containerManager(containerManager)
                .storageFactory(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT))
                .discoveryRegistrar(discoveryRegistrar)
                .dockerMode()
                .build();
        service.createCluster("sc-cluster", REGION);
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:1");
        service.registerTaskDefinition("sc-fam", List.of(app), NetworkMode.awsvpc, null, null, null, null, List.of(),
                REGION);
        service.registerTaskDefinition("sc-bridge", List.of(app), NetworkMode.bridge, null, null, null, null,
                List.of(), REGION);
        service.registerTaskDefinition("sc-host", List.of(app), NetworkMode.host, null, null, null, null,
                List.of(), REGION);
    }

    @Test
    void aServiceConnectServicesTaskResolvesItsNamespacesAliasesAndItsInstanceReachesTheProxies() {
        createService("sc-svc", Map.of("enabled", true, "namespace", "shop",
                "services", List.of(Map.of("portName", "http", "discoveryName", "orders"))));

        service.reconcileServices();

        EcsTask task = onlyTask();
        assertEquals(ALIASES, task.getServiceConnectAliases());
        InOrder order = inOrder(discoveryRegistrar, containerManager);
        order.verify(discoveryRegistrar).registerTask(argThat(t -> task.getTaskArn().equals(t.getTaskArn())),
                any(), any(), eq(REGION));
        order.verify(containerManager).refreshServiceConnectTargets(
                argThat(t -> task.getTaskArn().equals(t.getTaskArn())), eq(Set.of("srv-orders")));

        service.stopTask("sc-cluster", task.getTaskArn(), "done", REGION);

        order.verify(discoveryRegistrar).deregisterTask(argThat(t -> task.getTaskArn().equals(t.getTaskArn())),
                eq(REGION));
        order.verify(containerManager).refreshServiceConnectTargets(any(), eq(Set.of("srv-orders")));
    }

    @Test
    void aStartThatEvictsNoStaleInstanceLeavesTheProxiesAlone() {
        when(discoveryRegistrar.cloudMapServiceIds(any())).thenReturn(List.of("srv-orders"));
        createService("sc-svc", Map.of("enabled", true, "namespace", "shop",
                "services", List.of(Map.of("portName", "http", "discoveryName", "orders"))));

        service.reconcileServices();

        EcsTask task = onlyTask();
        verify(discoveryRegistrar).evictUnrecordedInstances(argThat(t -> task.getTaskArn().equals(t.getTaskArn())),
                eq(Set.of("srv-orders")), any(), eq(REGION));
        // Only the task's own registration changed srv-orders; the eviction scan found nothing to remove.
        verify(containerManager, times(1)).refreshServiceConnectTargets(any(), any());
    }

    /** ECS runs Service Connect in bridge tasks on EC2 too, each with the namespace's aliases. */
    @Test
    void aBridgeTaskOfAServiceConnectServiceResolvesItsNamespacesAliases() {
        createService("sc-bridge-svc", "sc-bridge", Map.of("enabled", true, "namespace", "shop",
                "services", List.of(Map.of("portName", "http", "discoveryName", "orders"))));

        service.reconcileServices();

        assertEquals(ALIASES, onlyTask().getServiceConnectAliases());
    }

    @Test
    void aHostTaskOfAServiceConnectServiceResolvesNoAlias() {
        createService("sc-host-svc", "sc-host", Map.of("enabled", true, "namespace", "shop",
                "services", List.of(Map.of("portName", "http", "discoveryName", "orders"))));

        service.reconcileServices();

        assertNull(onlyTask().getServiceConnectAliases());
    }

    @Test
    void aTaskOfAServiceWithoutServiceConnectResolvesNoAlias() {
        createService("plain-svc", null);

        service.reconcileServices();

        assertNull(onlyTask().getServiceConnectAliases());
    }

    private void createService(String name, Map<String, Object> serviceConnect) {
        createService(name, "sc-fam", serviceConnect);
    }

    private void createService(String name, String family, Map<String, Object> serviceConnect) {
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster("sc-cluster");
        request.setServiceName(name);
        request.setTaskDefinition(family);
        if (!"sc-bridge".equals(family) && !"sc-host".equals(family)) {
            AwsVpcConfiguration awsvpc = new AwsVpcConfiguration();
            awsvpc.setSubnets(List.of("subnet-1"));
            NetworkConfiguration network = new NetworkConfiguration();
            network.setAwsvpcConfiguration(awsvpc);
            request.setNetworkConfiguration(network);
        }
        request.setDesiredCount(1);
        request.setLaunchType(LaunchType.FARGATE);
        request.setServiceConnectConfiguration(serviceConnect);
        service.createService(request, REGION);
    }

    private EcsTask onlyTask() {
        List<EcsTask> tasks = service.describeTasks(null, service.listTasks(null, null, null, null, REGION), REGION);
        assertEquals(1, tasks.size());
        return tasks.getFirst();
    }
}

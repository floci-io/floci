package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudmap.model.Instance;
import io.floci.aws.services.cloudmap.model.Operation;
import io.floci.aws.services.cloudmap.model.Service;
import io.floci.aws.services.ecs.container.EcsServiceConnectProxy;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.EcsTaskAddress;
import io.floci.aws.services.ecs.model.NetworkBinding;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.ServiceConnectAlias;
import io.floci.aws.services.ecs.model.ServiceConnectServiceResource;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.testing.ThreadStates;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Component test for {@link EcsServiceDiscoveryRegistrar}: drives register/deregister directly
 * with a synthetic task against a real {@link CloudMapService}, mirroring
 * {@link EcsLoadBalancerRegistrarTest}. Also asserts the point of the whole exercise, that a
 * registered task is what makes {@code <service>.<namespace>} resolve.
 */
@QuarkusTest
class EcsServiceDiscoveryRegistrarTest {

    private static final String REGION = "us-east-1";

    @Inject
    EcsServiceDiscoveryRegistrar registrar;

    @InjectSpy
    CloudMapService cloudMapService;

    @Test
    void registerTaskMakesTheServiceNameResolve() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service cloudMapSvc = createDnsService(namespace, "valkey");
        EcsTask task = task("172.31.0.6", "valkey", 6379, 6379);
        EcsServiceModel svc = serviceWithRegistry(cloudMapSvc.getArn(), "valkey", 6379);

        registrar.registerTask(task, svc, REGION);

        List<Instance> instances = cloudMapService.listInstances(cloudMapSvc.getId(), REGION);
        assertEquals(1, instances.size());
        assertEquals("172.31.0.6", instances.getFirst().getAttributes().get("AWS_INSTANCE_IPV4"));
        assertEquals("6379", instances.getFirst().getAttributes().get("AWS_INSTANCE_PORT"));
        assertEquals(List.of("172.31.0.6"), cloudMapService.resolveDnsName("valkey." + namespace));
    }

    @Test
    void deregisterTaskStopsTheServiceNameResolving() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service cloudMapSvc = createDnsService(namespace, "auth");
        EcsTask task = task("172.31.0.7", "auth", 8080, 8080);
        EcsServiceModel svc = serviceWithRegistry(cloudMapSvc.getArn(), "auth", 8080);
        registrar.registerTask(task, svc, REGION);

        registrar.deregisterTask(task, REGION);

        assertTrue(cloudMapService.listInstances(cloudMapSvc.getId(), REGION).isEmpty());
        assertTrue(cloudMapService.resolveDnsName("auth." + namespace).isEmpty());
    }

    @Test
    void deregisterTaskUsesItsRegisteredServiceAfterTheEcsServiceChanges() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service original = createDnsService(namespace, "original");
        Service replacement = cloudMapService.createService("replacement", original.getNamespaceId(),
                null, null, null, null, null, null, Map.of(), REGION);
        EcsTask task = task("172.31.0.7", "app", 8080, 8080);
        EcsServiceModel svc = serviceWithRegistry(original.getArn(), "app", 8080);
        registrar.registerTask(task, svc, REGION);
        assertEquals(List.of(original.getId()), task.getServiceDiscoveryServiceIds());

        svc.setServiceRegistries(List.of(Map.of("registryArn", replacement.getArn())));
        registrar.deregisterTask(task, REGION);

        assertTrue(cloudMapService.listInstances(original.getId(), REGION).isEmpty());
        assertTrue(cloudMapService.listInstances(replacement.getId(), REGION).isEmpty());
        assertTrue(task.getServiceDiscoveryServiceIds().isEmpty());
    }

    @Test
    void registerTaskAdvertisesThePublishedHostPortInBridgeMode() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service cloudMapSvc = createDnsService(namespace, "api");
        // No task-level ENI address: a bridge-mode task is reached on its published host port.
        EcsTask task = task(null, "api", 8080, 32768);
        EcsServiceModel svc = serviceWithRegistry(cloudMapSvc.getArn(), "api", 8080);

        registrar.registerTask(task, svc, REGION);

        Instance instance = cloudMapService.listInstances(cloudMapSvc.getId(), REGION).getFirst();
        assertEquals("32768", instance.getAttributes().get("AWS_INSTANCE_PORT"));
    }

    @Test
    void registerTaskRecordsTheMetadataAttributesAwsAdds() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service cloudMapSvc = createDnsService(namespace, "billing");
        EcsTask task = task("172.31.0.10", "billing", 9090, 9090);
        task.setAvailabilityZone("us-east-1a");
        task.setClusterArn("arn:aws:ecs:" + REGION + ":000000000000:cluster/payments");
        task.setTaskDefinitionArn("arn:aws:ecs:" + REGION + ":000000000000:task-definition/billing-td:7");
        EcsServiceModel svc = serviceWithRegistry(cloudMapSvc.getArn(), "billing", 9090);
        svc.setServiceName("billing-svc");

        registrar.registerTask(task, svc, REGION);

        Map<String, String> attributes = cloudMapService.listInstances(cloudMapSvc.getId(), REGION)
                .getFirst().getAttributes();
        assertEquals("us-east-1a", attributes.get("AVAILABILITY_ZONE"));
        assertEquals(REGION, attributes.get("REGION"));
        assertEquals("billing-svc", attributes.get("ECS_SERVICE_NAME"));
        assertEquals("payments", attributes.get("ECS_CLUSTER_NAME"));
        assertEquals("billing-td", attributes.get("ECS_TASK_DEFINITION_FAMILY"));
    }

    @Test
    void registryWithAnUnusableArnIsIgnored() {
        EcsTask task = task("172.31.0.8", "orphan", 80, 80);
        EcsServiceModel svc = serviceWithRegistry("not-an-arn", "orphan", 80);

        registrar.registerTask(task, svc, REGION);
        registrar.deregisterTask(task, REGION);
    }

    @Test
    void hasRegistriesIsFalseForAServiceThatDeclaredNone() {
        EcsServiceModel svc = new EcsServiceModel();
        assertTrue(!registrar.hasRegistries(svc));

        svc.setServiceRegistries(List.of());
        assertTrue(!registrar.hasRegistries(svc));
    }

    @Test
    void releaseRecordedInstancesKeepsInstancesRegisteredByHand() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service cloudMapSvc = createDnsService(namespace, "web");
        EcsServiceModel web = serviceWithRegistry(cloudMapSvc.getArn(), "web", 8080);
        web.setServiceName("web-svc");
        registrar.registerTask(taskInCluster("172.31.0.11", "payments"), web, REGION);
        registrar.registerTask(taskInCluster("172.31.0.12", "payments"), web, REGION);
        cloudMapService.registerInstance(cloudMapSvc.getId(), "registered-by-hand", null,
                Map.of("AWS_INSTANCE_IPV4", "172.31.0.15",
                        "ECS_SERVICE_NAME", "web-svc", "ECS_CLUSTER_NAME", "payments"), REGION);

        registrar.releaseRecordedInstances();

        List<String> remaining = cloudMapService.listInstances(cloudMapSvc.getId(), REGION).stream()
                .map(Instance::getInstanceId)
                .toList();
        assertEquals(List.of("registered-by-hand"), remaining);
    }

    @Test
    void releaseRecordedInstancesReleasesAnInstanceWhoseRegistrationWasCutShort() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service cloudMapSvc = createDnsService(namespace, "killed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new ProcessKilled();
        }).when(cloudMapService).registerInstance(eq(cloudMapSvc.getId()), any(), any(), any(), any());

        assertThrows(ProcessKilled.class, () -> registrar.registerTask(task("172.31.0.13", "killed", 8080, 8080),
                serviceWithRegistry(cloudMapSvc.getArn(), "killed", 8080), REGION));
        registrar.releaseRecordedInstances();

        assertTrue(cloudMapService.listInstances(cloudMapSvc.getId(), REGION).isEmpty(),
                "an instance registered just before the process died should be released");
    }

    @Test
    void evictUnrecordedInstancesRemovesAStaleInstanceAtTheTasksAddress() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service auth = createDnsService(namespace, "auth");
        Service document = cloudMapService.createService("document", auth.getNamespaceId(),
                null, null, null, null, null, null, Map.of(), REGION);
        // Left by an auth task of a run that kept no record; the address now belongs to a document task.
        cloudMapService.registerInstance(auth.getId(), "bdf778f0", null,
                Map.of("AWS_INSTANCE_IPV4", "172.31.0.21"), REGION);
        cloudMapService.registerInstance(auth.getId(), "elsewhere", null,
                Map.of("AWS_INSTANCE_IPV4", "172.31.0.17"), REGION);
        EcsTask documentTask = task("172.31.0.21", "document", 8080, 8080);
        registrar.registerTask(documentTask, serviceWithRegistry(document.getArn(), "document", 8080), REGION);

        Set<String> evicted = registrar.evictUnrecordedInstances(documentTask,
                List.of(auth.getId(), document.getId()), List.of(new EcsTaskAddress("172.31.0.21", null)), REGION);

        assertEquals(Set.of(auth.getId()), evicted, "only the service an instance left changed");
        assertEquals(List.of("elsewhere"), cloudMapService.listInstances(auth.getId(), REGION).stream()
                .map(Instance::getInstanceId).toList());
        assertEquals(1, cloudMapService.listInstances(document.getId(), REGION).size(),
                "the task's own recorded instance should stay");
        assertEquals(List.of("172.31.0.17"), cloudMapService.resolveDnsName("auth." + namespace));
    }

    @Test
    void evictUnrecordedInstancesMatchesALoopbackAddressOnlyByItsPort() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service cloudMapSvc = createDnsService(namespace, "api");
        cloudMapService.registerInstance(cloudMapSvc.getId(), "stale", null,
                Map.of("AWS_INSTANCE_IPV4", "127.0.0.1", "AWS_INSTANCE_PORT", "32768"), REGION);
        cloudMapService.registerInstance(cloudMapSvc.getId(), "other-port", null,
                Map.of("AWS_INSTANCE_IPV4", "127.0.0.1", "AWS_INSTANCE_PORT", "32769"), REGION);

        registrar.evictUnrecordedInstances(task(null, "api", 8080, 32768), List.of(cloudMapSvc.getId()),
                List.of(EcsTaskAddress.of("127.0.0.1", 32768)), REGION);

        assertEquals(List.of("other-port"), cloudMapService.listInstances(cloudMapSvc.getId(), REGION).stream()
                .map(Instance::getInstanceId).toList());
    }

    @Test
    void evictUnrecordedInstancesMatchesAnEniAddressOnlyInItsOwnVpc() {
        String namespace = uniqueName("svcdisc") + ".internal";
        Service cloudMapSvc = createDnsService(namespace, "api");
        cloudMapService.registerInstance(cloudMapSvc.getId(), "by-hand", null,
                Map.of("AWS_INSTANCE_IPV4", "10.0.1.5"), REGION);

        registrar.evictUnrecordedInstances(task("10.0.1.5", "api", 8080, 8080), List.of(cloudMapSvc.getId()),
                List.of(new EcsTaskAddress("10.0.1.5", null, "vpc-elsewhere")), REGION);
        assertEquals(List.of("by-hand"), cloudMapService.listInstances(cloudMapSvc.getId(), REGION).stream()
                .map(Instance::getInstanceId).toList(), "an instance in another VPC's namespace should stay");

        registrar.evictUnrecordedInstances(task("10.0.1.5", "api", 8080, 8080), List.of(cloudMapSvc.getId()),
                List.of(new EcsTaskAddress("10.0.1.5", null, "vpc-svcdisc")), REGION);
        assertTrue(cloudMapService.listInstances(cloudMapSvc.getId(), REGION).isEmpty(),
                "an instance at the task's ENI address in its own VPC should be evicted");
    }

    @Test
    void registerTaskRegistersAServiceConnectEndpointWithTheAttributesEcsGives() {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        EcsTask task = task("172.31.25.159", "web", 80, 80);
        task.setAvailabilityZone("us-east-1b");
        task.setClusterArn("arn:aws:ecs:" + REGION + ":000000000000:cluster/payments");
        task.setDeploymentId("ecs-svc/7f3a");
        EcsServiceModel svc = serviceConnectService("web-svc", "http", null, endpoint);

        registrar.registerTask(task, svc, taskDefinition("web", "http", 80), REGION);

        Instance instance = cloudMapService.listInstances(endpoint.getId(), REGION).getFirst();
        assertEquals(task.getTaskArn().substring(task.getTaskArn().lastIndexOf('/') + 1), instance.getInstanceId());
        assertEquals(Map.of(
                "AWS_INSTANCE_IPV4", "172.31.25.159",
                "AWS_INSTANCE_PORT", "80",
                "AvailabilityZone", "us-east-1b",
                "AvailabilityZoneId", "use1-az2",
                "DeploymentId", "arn:aws:ecs:" + REGION + ":000000000000:task-set/payments/web-svc/ecs-svc/7f3a"),
                instance.getAttributes());
        assertEquals(List.of(endpoint.getId()), task.getServiceDiscoveryServiceIds());

        registrar.deregisterTask(task, REGION);
        assertTrue(cloudMapService.listInstances(endpoint.getId(), REGION).isEmpty());
    }

    @Test
    void aServiceConnectEndpointNamedByItsDiscoveryNameAdvertisesThePublishedHostPortInBridgeMode() {
        Service endpoint = createHttpService(uniqueName("scns"), "orders");
        EcsTask task = task(null, "api", 8080, 32771);
        EcsServiceModel svc = serviceConnectService("api-svc", "api-port", "orders", endpoint);

        registrar.registerTask(task, svc, taskDefinition("api", "api-port", 8080), REGION);

        assertEquals("32771", cloudMapService.listInstances(endpoint.getId(), REGION).getFirst()
                .getAttributes().get("AWS_INSTANCE_PORT"));
    }

    @Test
    void aServiceConnectEntryWhosePortNameNamesNoPortMappingRegistersNothing() {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        EcsTask task = task("172.31.0.40", "web", 80, 80);
        EcsServiceModel svc = serviceConnectService("web-svc", "http", null, endpoint);

        assertTrue(!registrar.registersTasks(svc, taskDefinition("web", "other", 80)));
        registrar.registerTask(task, svc, taskDefinition("web", "other", 80), REGION);
        registrar.registerTask(task, svc, null, REGION);

        assertTrue(cloudMapService.listInstances(endpoint.getId(), REGION).isEmpty());
        assertTrue(task.getServiceDiscoveryServiceIds().isEmpty());
    }

    @Test
    void deletingAServiceConnectEndpointDeregistersTheTasksInstancesFirst() {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        EcsServiceModel svc = serviceConnectService("web-svc", "http", null, endpoint);
        EcsTask task = task("172.31.0.41", "web", 80, 80);
        registrar.registerTask(task, svc, taskDefinition("web", "http", 80), REGION);

        registrar.deleteServiceConnectServices(svc.getServiceConnectResources());

        assertTrue(cloudMapService.listServices(REGION, endpoint.getNamespaceId()).isEmpty(),
                "the Cloud Map service should be deleted while the task still runs, as ECS deletes it");
        registrar.deregisterTask(task, REGION);
        registrar.releaseRecordedInstances();
    }

    @Test
    void aTaskRegisteringWhileItsEndpointIsDeletedLeavesNothingThatKeepsTheServiceFromBeingDeleted() throws Exception {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        EcsServiceModel svc = serviceConnectService("web-svc", "http", null, endpoint);
        EcsTask task = task("172.31.0.42", "web", 80, 80);
        Thread[] registering = new Thread[1];
        // A task starts after the endpoint's instances were released and before the endpoint is deleted.
        doAnswer(invocation -> {
            registering[0] = new Thread(() -> registrar.registerTask(task, svc, taskDefinition("web", "http", 80),
                    REGION));
            registering[0].start();
            ThreadStates.awaitBlockedOrDone(registering[0]);
            return invocation.callRealMethod();
        }).when(cloudMapService).deleteService(endpoint.getId(), REGION);

        registrar.deleteServiceConnectServices(svc.getServiceConnectResources());
        registering[0].join(10_000);

        assertTrue(cloudMapService.listServices(REGION, endpoint.getNamespaceId()).isEmpty(),
                "the endpoint should be deleted, not kept by the starting task's instance");
        assertTrue(task.getServiceDiscoveryServiceIds().isEmpty());
    }

    @Test
    void reregisterTaskUpdatesARemappedEndpointWithoutEverDeregisteringIt() {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        Service dropped = cloudMapService.createService("dropped", endpoint.getNamespaceId(), null, null, null, null,
                null, null, Map.of(), REGION);
        EcsTask task = task("172.31.0.43", "web", 80, 80);
        EcsServiceModel svc = serviceConnectService("web-svc", "http", "orders", endpoint);
        svc.setServiceRegistries(List.of(Map.of("registryArn", dropped.getArn(), "containerName", "web",
                "containerPort", 80)));
        TaskDefinition taskDefinition = taskDefinition("web", "http", 80);
        taskDefinition.getContainerDefinitions().getFirst().setPortMappings(List.of(
                new PortMapping(80, 0, "tcp", "http", "http", null),
                new PortMapping(9000, 0, "tcp", "admin", "http", null)));
        registrar.registerTask(task, svc, taskDefinition, REGION);

        // The same discovery name now offers the admin port, and the registry is gone.
        svc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(Map.of(
                "portName", "admin", "discoveryName", "orders", "clientAliases", List.of(Map.of("port", 8080))))));
        svc.setServiceRegistries(List.of());
        registrar.reregisterTask(task, svc, taskDefinition, REGION);

        assertEquals("9000", cloudMapService.listInstances(endpoint.getId(), REGION).getFirst()
                .getAttributes().get("AWS_INSTANCE_PORT"));
        assertTrue(cloudMapService.listInstances(dropped.getId(), REGION).isEmpty());
        verify(cloudMapService, never()).deregisterInstance(eq(endpoint.getId()), any(), any());
        assertEquals(List.of(endpoint.getId()), task.getServiceDiscoveryServiceIds());
    }

    @Test
    void anInstanceThatCouldNotBeDeregisteredKeepsItsRecordForTheNextRelease() {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        EcsServiceModel svc = serviceConnectService("web-svc", "http", null, endpoint);
        EcsTask task = task("172.31.0.44", "web", 80, 80);
        registrar.registerTask(task, svc, taskDefinition("web", "http", 80), REGION);
        doThrow(new AwsException("ThrottlingException", "Rate exceeded", 400)).doCallRealMethod()
                .when(cloudMapService).deregisterInstance(eq(endpoint.getId()), any(), any());

        registrar.deleteServiceConnectServices(svc.getServiceConnectResources());
        registrar.releaseRecordedInstances();

        assertTrue(cloudMapService.listInstances(endpoint.getId(), REGION).isEmpty(),
                "the record kept after the failed deregistration should let the next release remove the instance");
    }

    @Test
    void reregisterTaskKeepsAnInstanceItCouldNotDeregisterForTheTasksStop() {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        Service dropped = cloudMapService.createService("dropped", endpoint.getNamespaceId(), null, null, null, null,
                null, null, Map.of(), REGION);
        EcsTask task = task("172.31.0.45", "web", 80, 80);
        EcsServiceModel svc = serviceConnectService("web-svc", "http", null, endpoint);
        svc.setServiceRegistries(List.of(Map.of("registryArn", dropped.getArn(), "containerName", "web",
                "containerPort", 80)));
        registrar.registerTask(task, svc, taskDefinition("web", "http", 80), REGION);
        doThrow(new AwsException("ThrottlingException", "Rate exceeded", 400)).doCallRealMethod()
                .when(cloudMapService).deregisterInstance(eq(dropped.getId()), any(), any());

        svc.setServiceRegistries(List.of());
        registrar.reregisterTask(task, svc, taskDefinition("web", "http", 80), REGION);
        registrar.deregisterTask(task, REGION);

        assertTrue(cloudMapService.listInstances(dropped.getId(), REGION).isEmpty(),
                "the instance left behind by the failed deregistration should go when the task stops");
    }

    @Test
    void reregisterTaskKeepsATaskInAnEndpointOnlyANewerTaskDefinitionServes() {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        EcsTask task = task("172.31.0.46", "web", 80, 80);
        EcsServiceModel svc = serviceConnectService("web-svc", "http", "orders", endpoint);
        registrar.registerTask(task, svc, taskDefinition("web", "http", 80), REGION);

        // The new configuration names a port mapping only the next task definition has.
        svc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(Map.of(
                "portName", "http2", "discoveryName", "orders", "clientAliases", List.of(Map.of("port", 8080))))));
        registrar.reregisterTask(task, svc, taskDefinition("web", "http", 80), REGION);

        assertEquals(1, cloudMapService.listInstances(endpoint.getId(), REGION).size(),
                "the old task should keep serving the endpoint until a task of the new definition replaces it");
    }

    @Test
    void anUnexpectedFailureDeregisteringAnEndpointsInstanceDoesNotAbortTheDeletion() {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        EcsServiceModel svc = serviceConnectService("web-svc", "http", null, endpoint);
        registrar.registerTask(task("172.31.0.47", "web", 80, 80), svc, taskDefinition("web", "http", 80), REGION);
        doThrow(new IllegalStateException("storage unavailable")).doCallRealMethod()
                .when(cloudMapService).deregisterInstance(eq(endpoint.getId()), any(), any());

        registrar.deleteServiceConnectServices(svc.getServiceConnectResources());
        registrar.releaseRecordedInstances();

        assertTrue(cloudMapService.listInstances(endpoint.getId(), REGION).isEmpty());
    }

    @Test
    void aFailedRegistrationAgainKeepsTheEarlierInstanceRecordedForTheNextRelease() {
        Service endpoint = createHttpService(uniqueName("scns"), "http");
        EcsServiceModel svc = serviceConnectService("web-svc", "http", null, endpoint);
        EcsTask task = task("172.31.0.48", "web", 80, 80);
        registrar.registerTask(task, svc, taskDefinition("web", "http", 80), REGION);
        doThrow(new AwsException("InvalidInput", "Rejected", 400)).doCallRealMethod()
                .when(cloudMapService).registerInstance(eq(endpoint.getId()), any(), any(), any(), any());

        // A re-registration whose new instance is refused, and a process that dies before anything else runs.
        registrar.registerTask(task, svc, taskDefinition("web", "http", 80), REGION);
        registrar.releaseRecordedInstances();

        assertTrue(cloudMapService.listInstances(endpoint.getId(), REGION).isEmpty(),
                "the earlier instance, still registered, should stay recorded and be released");
    }

    @Test
    void clientAliasesGivesEachAliasOfTheNamespaceItsOwnLoopbackAddress() {
        String namespaceName = uniqueName("scns");
        Service orders = createHttpService(namespaceName, "orders");
        Service payments = cloudMapService.createService("payments", orders.getNamespaceId(), null, null, null, null,
                null, null, Map.of(EcsServiceDiscoveryRegistrar.ECS_MANAGED_TAG, "true"), REGION);
        Service elsewhere = createHttpService(uniqueName("scns"), "elsewhere");
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        // Both on port 80: one by its default name, one by the dnsName it gives.
        EcsServiceModel ordersSvc = serviceConnectService("orders-svc", "http", "orders", orders);
        ordersSvc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/orders-svc");
        ordersSvc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(Map.of(
                "portName", "http", "discoveryName", "orders", "clientAliases", List.of(Map.of("port", 80))))));
        ordersSvc.setServiceConnectNamespaceArn(namespaceArn);
        EcsServiceModel paymentsSvc = serviceConnectService("payments-svc", "http", "payments", payments);
        paymentsSvc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/payments-svc");
        paymentsSvc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(Map.of(
                "portName", "http", "discoveryName", "payments",
                "clientAliases", List.of(Map.of("port", 80, "dnsName", "pay"))))));
        paymentsSvc.setServiceConnectNamespaceArn(namespaceArn);
        // A client-only service, and a service of another namespace, offer no alias.
        EcsServiceModel clientSvc = new EcsServiceModel();
        clientSvc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/client-svc");
        clientSvc.setServiceConnectConfiguration(Map.of("enabled", true));
        clientSvc.setServiceConnectNamespaceArn(namespaceArn);
        EcsServiceModel otherSvc = serviceConnectService("other-svc", "http", "elsewhere", elsewhere);
        otherSvc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/other-svc");
        otherSvc.setServiceConnectNamespaceArn(registrar.namespaceArn(
                cloudMapService.getNamespace(elsewhere.getNamespaceId(), REGION).getName(), REGION));

        List<ServiceConnectAlias> aliases = registrar.clientAliases(namespaceArn,
                List.of(paymentsSvc, otherSvc, clientSvc, ordersSvc), REGION);

        assertEquals(List.of(
                new ServiceConnectAlias("orders." + namespaceName, 80, "127.255.0.1", orders.getId()),
                new ServiceConnectAlias("pay", 80, "127.255.0.2", payments.getId())), aliases);
    }

    @Test
    void aNameAliasedOnTwoPortsKeepsOneAddress() {
        String namespaceName = uniqueName("scns");
        Service web = createHttpService(namespaceName, "web");
        Service admin = cloudMapService.createService("admin", web.getNamespaceId(), null, null, null, null,
                null, null, Map.of(EcsServiceDiscoveryRegistrar.ECS_MANAGED_TAG, "true"), REGION);
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        EcsServiceModel svc = serviceConnectService("web-svc", "http", "web", web);
        svc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/web-svc");
        svc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(
                Map.of("portName", "http", "discoveryName", "web",
                        "clientAliases", List.of(Map.of("port", 80, "dnsName", "app"))),
                Map.of("portName", "admin", "discoveryName", "admin",
                        "clientAliases", List.of(Map.of("port", 9000, "dnsName", "app"))))));
        svc.setServiceConnectResources(List.of(new ServiceConnectServiceResource("web", web.getArn()),
                new ServiceConnectServiceResource("admin", admin.getArn())));
        svc.setServiceConnectNamespaceArn(namespaceArn);

        assertEquals(List.of(
                new ServiceConnectAlias("app", 80, "127.255.0.1", web.getId()),
                new ServiceConnectAlias("app", 9000, "127.255.0.1", admin.getId())),
                registrar.clientAliases(namespaceArn, List.of(svc), REGION));
    }

    @Test
    void aNameInAnotherCaseIsTheSameAlias() {
        String namespaceName = uniqueName("scns");
        Service web = createHttpService(namespaceName, "web");
        Service admin = cloudMapService.createService("admin", web.getNamespaceId(), null, null, null, null,
                null, null, Map.of(EcsServiceDiscoveryRegistrar.ECS_MANAGED_TAG, "true"), REGION);
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        EcsServiceModel svc = serviceConnectService("web-svc", "http", "web", web);
        svc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/web-svc");
        svc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(
                Map.of("portName", "http", "discoveryName", "web",
                        "clientAliases", List.of(Map.of("port", 80, "dnsName", "App"))),
                Map.of("portName", "admin", "discoveryName", "admin",
                        "clientAliases", List.of(Map.of("port", 80, "dnsName", "app"),
                                Map.of("port", 9000, "dnsName", "app"))))));
        svc.setServiceConnectResources(List.of(new ServiceConnectServiceResource("web", web.getArn()),
                new ServiceConnectServiceResource("admin", admin.getArn())));
        svc.setServiceConnectNamespaceArn(namespaceArn);

        // app:80 is App:80 already; app:9000 shares App's address.
        assertEquals(List.of(
                new ServiceConnectAlias("App", 80, "127.255.0.1", web.getId()),
                new ServiceConnectAlias("app", 9000, "127.255.0.1", admin.getId())),
                registrar.clientAliases(namespaceArn, List.of(svc), REGION));
    }

    @Test
    void anAliasOnAPortOutOfRangeResolvesNowhere() {
        String namespaceName = uniqueName("scns");
        Service web = createHttpService(namespaceName, "web");
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        EcsServiceModel svc = serviceConnectService("web-svc", "http", "web", web);
        svc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/web-svc");
        svc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(Map.of(
                "portName", "http", "discoveryName", "web",
                "clientAliases", List.of(Map.of("port", 70000, "dnsName", "big"), Map.of("port", 0, "dnsName", "zero"),
                        // Neither is port 80, though intValue() would make both 80.
                        Map.of("port", 4294967376L, "dnsName", "wrapped"), Map.of("port", 80.5, "dnsName", "half"),
                        Map.of("port", 81))))));
        svc.setServiceConnectNamespaceArn(namespaceArn);

        assertEquals(List.of(new ServiceConnectAlias("web." + namespaceName, 81, "127.255.0.1", web.getId())),
                registrar.clientAliases(namespaceArn, List.of(svc), REGION));
    }

    @Test
    void anAliasNameNoHostsFileCanHoldResolvesNowhere() {
        String namespaceName = uniqueName("scns");
        Service web = createHttpService(namespaceName, "web");
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        EcsServiceModel svc = serviceConnectService("web-svc", "http", "web", web);
        svc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/web-svc");
        svc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(Map.of(
                "portName", "http", "discoveryName", "web",
                "clientAliases", List.of(Map.of("port", 80, "dnsName", "bad:name"), Map.of("port", 81))))));
        svc.setServiceConnectNamespaceArn(namespaceArn);

        assertEquals(List.of(new ServiceConnectAlias("web." + namespaceName, 81, "127.255.0.1", web.getId())),
                registrar.clientAliases(namespaceArn, List.of(svc), REGION));
    }

    /** A name ECS takes, as CreateService checks it, resolves: a trailing hyphen included. */
    @Test
    void anAliasNameEndingInAHyphenResolves() {
        String namespaceName = uniqueName("scns");
        Service web = createHttpService(namespaceName, "web");
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        EcsServiceModel svc = serviceConnectService("web-svc", "http", "web", web);
        svc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/web-svc");
        svc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(Map.of(
                "portName", "http", "discoveryName", "web",
                "clientAliases", List.of(Map.of("port", 80, "dnsName", "web-"))))));
        EcsServiceDiscoveryRegistrar.validateDiscoveryNames(svc.getServiceConnectConfiguration(), "ClientException");
        svc.setServiceConnectNamespaceArn(namespaceArn);

        assertEquals(List.of(new ServiceConnectAlias("web-", 80, "127.255.0.1", web.getId())),
                registrar.clientAliases(namespaceArn, List.of(svc), REGION));
    }

    /**
     * A pair a request checked is the service's from then on, though the service isn't stored yet: a second request
     * claiming it meanwhile is refused, until the first lets it go.
     */
    @Test
    void aClientAliasPairClaimedByARequestNotStoredYetIsRefusedUntilReleased() {
        String namespaceName = uniqueName("scns");
        createHttpService(namespaceName, "web");
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        String webArn = "arn:aws:ecs:" + REGION + ":000000000000:service/c/web-svc";
        String apiArn = "arn:aws:ecs:" + REGION + ":000000000000:service/c/api-svc";

        registrar.claimClientAliases(webArn, aliasedOn("front", "app", 80), namespaceArn, List.of(), List::of,
                REGION, "ClientException");
        AwsException refused = assertThrows(AwsException.class, () -> registrar.claimClientAliases(apiArn,
                aliasedOn("back", "app", 80), namespaceArn, List.of(), List::of, REGION, "ClientException"));
        assertEquals("ClientAlias app:80 is already used by service with discovery name front in namespace "
                + namespaceArn, refused.getMessage());

        registrar.releaseClientAliases(webArn);
        registrar.claimClientAliases(apiArn, aliasedOn("back", "app", 80), namespaceArn, List.of(), List::of,
                REGION, "ClientException");
        registrar.releaseClientAliases(apiArn);
    }

    /**
     * A pair counts against a request only where a task resolves it from another service: not from one whose
     * endpoint has no Cloud Map service (as a rollback that could not take its names leaves it), and, when two
     * services stored before the check share a pair, only from the one it resolves to, the first by ARN.
     */
    @Test
    void aClientAliasPairCountsWhereATaskResolvesIt() {
        String namespaceName = uniqueName("scns");
        Service web = createHttpService(namespaceName, "web");
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        EcsServiceModel withoutEndpoint = storedOn(namespaceArn, "a-svc", aliasedOn("front", "app", 80), List.of());
        String otherArn = "arn:aws:ecs:" + REGION + ":000000000000:service/c/z-svc";

        registrar.claimClientAliases(otherArn, aliasedOn("back", "app", 80), namespaceArn, List.of(),
                () -> List.of(withoutEndpoint), REGION, "ClientException");
        registrar.releaseClientAliases(otherArn);

        List<ServiceConnectServiceResource> firstEndpoints = List.of(new ServiceConnectServiceResource("front",
                web.getArn()));
        EcsServiceModel first = storedOn(namespaceArn, "a-svc", aliasedOn("front", "app", 80), firstEndpoints);
        EcsServiceModel second = storedOn(namespaceArn, "b-svc", aliasedOn("back", "app", 80),
                List.of(new ServiceConnectServiceResource("back", web.getArn())));
        registrar.claimClientAliases(first.getServiceArn(), aliasedOn("front", "app", 80), namespaceArn,
                firstEndpoints, () -> List.of(first, second), REGION, "InvalidParameterException");
        registrar.releaseClientAliases(first.getServiceArn());
        AwsException refused = assertThrows(AwsException.class, () -> registrar.claimClientAliases(
                second.getServiceArn(), aliasedOn("back", "app", 80), namespaceArn, second.getServiceConnectResources(),
                () -> List.of(first, second), REGION, "InvalidParameterException"));
        assertEquals("ClientAlias app:80 is already used by service with discovery name front in namespace "
                + namespaceArn, refused.getMessage());

        // Another request's claim comes first, though the pair resolves to the service itself.
        String claimantArn = "arn:aws:ecs:" + REGION + ":000000000000:service/c/d-svc";
        registrar.claimClientAliases(claimantArn, aliasedOn("other", "free", 81), namespaceArn, List.of(),
                () -> List.of(first, second), REGION, "ClientException");
        EcsServiceModel resolving = storedOn(namespaceArn, "a-svc", aliasedOn("front", "free", 81), firstEndpoints);
        AwsException claimedFirst = assertThrows(AwsException.class, () -> registrar.claimClientAliases(
                resolving.getServiceArn(), aliasedOn("front", "free", 81), namespaceArn, firstEndpoints,
                () -> List.of(resolving), REGION, "InvalidParameterException"));
        assertEquals("ClientAlias free:81 is already used by service with discovery name other in namespace "
                + namespaceArn, claimedFirst.getMessage());
        registrar.releaseClientAliases(claimantArn);
    }

    /**
     * A pair given in three entries is named once in the refusal. AWS was measured with two entries only, which name
     * it once.
     */
    @Test
    void aClientAliasPairGivenThreeTimesIsNamedOnce() {
        String namespaceName = uniqueName("scns");
        createHttpService(namespaceName, "web");
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        List<Map<String, Object>> entries = new ArrayList<>();
        for (String discoveryName : List.of("one", "two", "three")) {
            entries.add(Map.of("portName", discoveryName, "discoveryName", discoveryName,
                    "clientAliases", List.of(Map.of("port", 7070, "dnsName", "dup.local"))));
        }

        AwsException refused = assertThrows(AwsException.class, () -> registrar.claimClientAliases(
                "arn:aws:ecs:" + REGION + ":000000000000:service/c/dup-svc", Map.of("enabled", true, "services",
                        entries), namespaceArn, List.of(), List::of, REGION, "ClientException"));
        assertEquals("The following dnsNames: [dup.local:7070] have been declared more than once.",
                refused.getMessage());
    }

    /**
     * A request checking its aliases while another service moves to another namespace reads that service either as
     * it was or as moved, never its new aliases on its old endpoints in the old namespace.
     */
    @Test
    void aClientAliasCheckWaitsForAServiceConnectChangeInProgress() throws Exception {
        String namespaceName = uniqueName("scns");
        Service web = createHttpService(namespaceName, "web");
        String namespaceArn = registrar.namespaceArn(namespaceName, REGION);
        String claimantArn = "arn:aws:ecs:" + REGION + ":000000000000:service/c/z-svc";
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        Thread[] checking = new Thread[1];
        List<EcsServiceModel> stored = new ArrayList<>();
        EcsServiceModel moving = new EcsServiceModel() {
            @Override
            public void setServiceConnectNamespaceArn(String arn) {
                if (checking[0] == null && !namespaceArn.equals(arn)) {
                    // The configuration is the new one already; the namespace and endpoints are not yet.
                    checking[0] = new Thread(() -> {
                        try {
                            registrar.claimClientAliases(claimantArn, aliasedOn("back", "moved", 80), namespaceArn,
                                    List.of(), () -> stored, REGION, "ClientException");
                        } catch (Throwable e) {
                            outcome.set(e);
                        }
                    });
                    checking[0].start();
                    ThreadStates.awaitBlockedOrTerminated(checking[0], Duration.ofSeconds(10), "the alias check");
                }
                super.setServiceConnectNamespaceArn(arn);
            }
        };
        moving.setServiceName("a-svc");
        moving.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/a-svc");
        moving.setStatus("ACTIVE");
        moving.setServiceConnectConfiguration(aliasedOn("front", "old", 80));
        moving.setServiceConnectNamespaceArn(namespaceArn);
        moving.setServiceConnectResources(List.of(new ServiceConnectServiceResource("front", web.getArn())));
        stored.add(moving);

        EcsServiceDiscoveryRegistrar.storeServiceConnect(moving, aliasedOn("front", "moved", 80),
                namespaceArn.replace(":namespace/", ":namespace/other-"), List.of());
        checking[0].join(10_000);

        assertEquals(null, outcome.get(), "the pair is free in the namespace the service left");
        registrar.releaseClientAliases(claimantArn);
    }

    private static EcsServiceModel storedOn(String namespaceArn, String serviceName, Map<String, Object> configuration,
                                            List<ServiceConnectServiceResource> endpoints) {
        EcsServiceModel svc = new EcsServiceModel();
        svc.setServiceName(serviceName);
        svc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/c/" + serviceName);
        svc.setStatus("ACTIVE");
        svc.setServiceConnectConfiguration(configuration);
        svc.setServiceConnectNamespaceArn(namespaceArn);
        svc.setServiceConnectResources(endpoints);
        return svc;
    }

    private static Map<String, Object> aliasedOn(String discoveryName, String dnsName, int port) {
        return Map.of("enabled", true, "services", List.of(Map.of("portName", "http", "discoveryName", discoveryName,
                "clientAliases", List.of(Map.of("port", port, "dnsName", dnsName)))));
    }

    @Test
    void theAliasAddressesFollowEcsRangeAcrossItsThirdOctet() {
        assertEquals("127.255.0.1", EcsServiceConnectProxy.aliasAddress(0));
        assertEquals("127.255.0.254", EcsServiceConnectProxy.aliasAddress(253));
        assertEquals("127.255.1.1", EcsServiceConnectProxy.aliasAddress(254));
    }

    /** Stands in for the process dying between the registration and anything after it. */
    private static final class ProcessKilled extends Error {
    }

    private Service createDnsService(String namespaceName, String serviceName) {
        Operation operation = cloudMapService.createPrivateDnsNamespace(
                namespaceName, "vpc-svcdisc", null, null, Map.of(), REGION);
        String namespaceId = operation.getTargets().get("NAMESPACE");
        return cloudMapService.createService(serviceName, namespaceId, null, null,
                null, null, null, null, Map.of(), REGION);
    }

    private Service createHttpService(String namespaceName, String serviceName) {
        Operation operation = cloudMapService.createHttpNamespace(namespaceName, null, null, Map.of(), REGION);
        String namespaceId = operation.getTargets().get("NAMESPACE");
        return cloudMapService.createService(serviceName, namespaceId, null, null,
                null, null, null, null, Map.of(EcsServiceDiscoveryRegistrar.ECS_MANAGED_TAG, "true"), REGION);
    }

    /** A client-server service whose one Service Connect entry offers {@code portName} through {@code endpoint}. */
    private static EcsServiceModel serviceConnectService(String serviceName, String portName, String discoveryName,
                                                         Service endpoint) {
        EcsServiceModel svc = new EcsServiceModel();
        svc.setServiceName(serviceName);
        svc.setServiceArn("arn:aws:ecs:" + REGION + ":000000000000:service/payments/" + serviceName);
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("portName", portName);
        if (discoveryName != null) {
            entry.put("discoveryName", discoveryName);
        }
        entry.put("clientAliases", List.of(Map.of("port", 8080)));
        svc.setServiceConnectConfiguration(Map.of("enabled", true, "services", List.of(entry)));
        svc.setServiceConnectResources(List.of(new ServiceConnectServiceResource(
                discoveryName != null ? discoveryName : portName, endpoint.getArn())));
        return svc;
    }

    private static TaskDefinition taskDefinition(String containerName, String portName, int containerPort) {
        ContainerDefinition container = new ContainerDefinition();
        container.setName(containerName);
        container.setPortMappings(List.of(new PortMapping(containerPort, 0, "tcp", portName, "http", null)));
        TaskDefinition taskDefinition = new TaskDefinition();
        taskDefinition.setContainerDefinitions(List.of(container));
        return taskDefinition;
    }

    private EcsServiceModel serviceWithRegistry(String registryArn, String containerName, int containerPort) {
        EcsServiceModel svc = new EcsServiceModel();
        svc.setServiceRegistries(List.of(Map.of(
                "registryArn", registryArn,
                "containerName", containerName,
                "containerPort", containerPort)));
        return svc;
    }

    private EcsTask task(String privateIpAddress, String containerName, int containerPort, int hostPort) {
        Container container = new Container();
        container.setName(containerName);
        container.setNetworkBindings(List.of(
                new NetworkBinding("0.0.0.0", containerPort, hostPort, "tcp")));
        EcsTask task = new EcsTask();
        task.setTaskArn("arn:aws:ecs:" + REGION + ":000000000000:task/c/" + uniqueName("task"));
        task.setPrivateIpAddress(privateIpAddress);
        task.setContainers(List.of(container));
        return task;
    }

    private EcsTask taskInCluster(String privateIpAddress, String clusterName) {
        EcsTask task = task(privateIpAddress, "web", 8080, 8080);
        task.setClusterArn("arn:aws:ecs:" + REGION + ":000000000000:cluster/" + clusterName);
        return task;
    }

    private static String uniqueName(String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }
    @Test
    void staleInstanceEvictionDoesNotInspectAnotherRegion() {
        Service service = createDnsService(uniqueName("regional") + ".internal", "api");
        cloudMapService.registerInstance(service.getId(), "stale", null,
                Map.of("AWS_INSTANCE_IPV4", "172.31.0.21"), REGION);
        try {
            Set<String> evicted = registrar.evictUnrecordedInstances(task("172.31.0.21", "api", 8080, 8080),
                    List.of(service.getId()), List.of(new EcsTaskAddress("172.31.0.21", null)), "eu-west-1");
            assertTrue(evicted.isEmpty());
            assertEquals(1, cloudMapService.listInstances(service.getId(), REGION).size());
            verify(cloudMapService, never()).listInstances(service.getId(), "eu-west-1");
        } finally {
            cloudMapService.deregisterInstance(service.getId(), "stale", REGION);
            cloudMapService.deleteService(service.getId(), REGION);
            cloudMapService.deleteNamespace(service.getNamespaceId(), REGION);
        }
    }

    @Test
    void serviceConnectDeletionChecksTheRecordedArnRegionBeforeReleasingInstances() {
        Service service = createHttpService(uniqueName("regional"), "api");
        String foreignArn = service.getArn().replace(":" + REGION + ":", ":eu-west-1:");
        try {
            registrar.deleteServiceConnectServices(List.of(new ServiceConnectServiceResource("api", foreignArn)));
            assertEquals(service.getId(), cloudMapService.getService(service.getId(), REGION).getId());
            registrar.deleteServiceConnectServices(List.of(new ServiceConnectServiceResource("api", service.getArn())));
            assertEquals("ServiceNotFound", assertThrows(AwsException.class,
                    () -> cloudMapService.getService(service.getId(), REGION)).getErrorCode());
        } finally {
            cloudMapService.deleteNamespace(service.getNamespaceId(), REGION);
        }
    }

}

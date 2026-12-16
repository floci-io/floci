package io.floci.aws.services.ecs;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudmap.model.Instance;
import io.floci.aws.services.cloudmap.model.Operation;
import io.floci.aws.services.cloudmap.model.Service;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testing.ValidateSignaturesProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the ECS to Cloud Map wiring in docker mode, which is the only mode that registers
 * anything: {@link EcsServiceDiscoveryRegistrarTest} drives the registrar directly, so on its
 * own it stays green even if {@link EcsService} never calls it.
 *
 * <p>Nothing here touches the registrar. A service that declares {@code serviceRegistries} has a
 * real container launched for it, and the assertions are that the Cloud Map name resolves to the
 * task's address while it runs and stops resolving once the task does.
 *
 * <p>ECS runs unmocked here, and security-group enforcement goes back to its shipped default of
 * off, both from {@link ValidateSignaturesProfile}: the suite turns enforcement on, and its helper
 * needs rootful Docker, a requirement of security groups rather than of service discovery.
 */
@QuarkusTest
@TestProfile(ValidateSignaturesProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsServiceDiscoveryDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String SUBNET = Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000");
    private static final String BUSYBOX_IMAGE = TestImages.BUSYBOX;
    private static final String CONTAINER_NAME = "app";
    private static final String CLOUD_MAP_SERVICE_NAME = "cache";
    private static final String ECS_SERVICE_NAME = "cache-svc";

    @Inject
    EcsService ecsService;

    @Inject
    CloudMapService cloudMapService;

    @Inject
    DockerClient dockerClient;

    @Inject
    SecurityGroupFirewallManager firewallManager;

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(isDockerAvailable(),
                "Docker daemon must be available for the ECS service discovery test");
    }

    @Test
    void changingAServiceRegistryLeavesNoStaleDnsRecordWhenItsTaskStops() {
        String namespaceName = unique("ecsdisc") + ".internal";
        String dnsName = CLOUD_MAP_SERVICE_NAME + "." + namespaceName;
        Service cloudMapSvc = createDnsService(namespaceName);
        Service replacementRegistry = cloudMapService.createService("replacement", cloudMapSvc.getNamespaceId(),
                null, null, null, null, null, null, Map.of(), REGION);
        String clusterName = unique("disc-cluster");
        ecsService.createCluster(clusterName, REGION);
        TaskDefinition taskDef = registerTaskDefinition(unique("disc-td"));
        ecsService.createService(createServiceRequest(clusterName, taskDef, cloudMapSvc), REGION);

        String taskArn = null;
        try {
            // The reconciler is what launches a service's tasks. Driving one tick keeps the test
            // off the five second timer rather than polling for the container to show up.
            ecsService.reconcile();

            List<String> taskArns = ecsService.listTasks(clusterName, null, null, null, REGION);
            assertEquals(1, taskArns.size(), "the reconciler must launch the service's task");
            taskArn = taskArns.getFirst();
            EcsTask task = ecsService.describeTasks(clusterName, taskArns, REGION).getFirst();
            assertEquals("RUNNING", task.getLastStatus(), "the container must be up: "
                    + task.getStoppedReason());
            assertNotNull(task.getPrivateIpAddress(), "an awsvpc task must carry its ENI address");
            List<String> containerAddresses = containerAddresses(task);

            List<String> resolved = cloudMapService.resolveDnsName(dnsName);
            assertEquals(1, resolved.size(),
                    "starting the task must register it, so the Cloud Map name resolves to it");
            assertTrue(containerAddresses.contains(resolved.getFirst()),
                    "the name must resolve to an address the container holds, " + containerAddresses
                            + ", not to the ENI address " + task.getPrivateIpAddress()
                            + " that no peer can connect to");

            // Updating the registry moves the running task to the replacement. Scaling to zero
            // keeps the reconciler from replacing it between the stop and the final assertions.
            UpdateServiceRequest update = new UpdateServiceRequest();
            update.setCluster(clusterName);
            update.setService(ECS_SERVICE_NAME);
            update.setDesiredCount(0);
            update.setServiceRegistries(List.of(Map.of(
                    "registryArn", replacementRegistry.getArn(),
                    "containerName", CONTAINER_NAME,
                    "containerPort", 6379)));
            ecsService.updateService(update, REGION);
            assertTrue(cloudMapService.listInstances(cloudMapSvc.getId()).isEmpty(),
                    "updating the registry must remove the old Cloud Map instance");
            assertEquals(resolved,
                    cloudMapService.resolveDnsName("replacement." + namespaceName),
                    "updating the registry must register the running task in the new service");
            ecsService.stopTask(clusterName, taskArn, "service discovery test", REGION);
            taskArn = null;

            assertTrue(cloudMapService.listInstances(cloudMapSvc.getId()).isEmpty(),
                    "stopping the task must deregister its Cloud Map instance");
            assertTrue(cloudMapService.resolveDnsName(dnsName).isEmpty(),
                    "a stopped task must not keep answering DNS");
            assertTrue(cloudMapService.listInstances(replacementRegistry.getId()).isEmpty(),
                    "stopping the task must remove its replacement registry instance");
        } finally {
            if (taskArn != null) {
                ecsService.stopTask(clusterName, taskArn, "test teardown", REGION);
            }
            ecsService.deleteService(clusterName, ECS_SERVICE_NAME, true, REGION);
        }
    }

    @Test
    void aServiceConnectServicesTaskIsAnInstanceOfItsEndpointWhileItRuns() {
        String namespaceName = unique("ecssc");
        String namespaceId = cloudMapService.createHttpNamespace(namespaceName, null, null, Map.of(), REGION)
                .getTargets().get("NAMESPACE");
        String clusterName = unique("sc-cluster");
        String serviceName = "orders-svc";
        ecsService.createCluster(clusterName, REGION);
        ContainerDefinition app = new ContainerDefinition();
        app.setName(CONTAINER_NAME);
        app.setImage(BUSYBOX_IMAGE);
        app.setCommand(List.of("sh", "-c", "trap 'exit 0' TERM; sleep 120 & wait"));
        app.setPortMappings(List.of(new PortMapping(8080, 0, "tcp", "http", "http", null)));
        TaskDefinition taskDef = ecsService.registerTaskDefinition(unique("sc-td"), List.of(app), NetworkMode.awsvpc,
                null, null, null, null, null, REGION);
        CreateServiceRequest request = createServiceRequest(clusterName, taskDef, null);
        request.setServiceName(serviceName);
        request.setServiceConnectConfiguration(Map.of("enabled", true, "namespace", namespaceName,
                "services", List.of(Map.of("portName", "http", "discoveryName", "orders",
                        "clientAliases", List.of(Map.of("port", 80))))));
        String endpointId = ecsService.createService(request, REGION).getServiceConnectResources().getFirst()
                .discoveryArn().replaceAll(".*/", "");

        boolean deleted = false;
        try {
            ecsService.reconcile();
            List<String> taskArns = ecsService.listTasks(clusterName, null, null, null, REGION);
            assertEquals(1, taskArns.size(), "the reconciler must launch the service's task");
            EcsTask task = ecsService.describeTasks(clusterName, taskArns, REGION).getFirst();
            assertEquals("RUNNING", task.getLastStatus(), "the container must be up: " + task.getStoppedReason());

            List<Instance> instances = cloudMapService.listInstances(endpointId);
            assertEquals(1, instances.size(), "starting the task must register it in its endpoint's Cloud Map service");
            Map<String, String> attributes = instances.getFirst().getAttributes();
            assertTrue(containerAddresses(task).contains(attributes.get("AWS_INSTANCE_IPV4")),
                    "the instance must be at an address the container holds: " + attributes);
            assertEquals("8080", attributes.get("AWS_INSTANCE_PORT"));
            assertEquals("arn:aws:ecs:" + REGION + ":000000000000:task-set/" + clusterName + "/" + serviceName + "/"
                    + task.getDeploymentId(), attributes.get("DeploymentId"),
                    "the instance must name the deployment that started the task");

            // An UpdateService renaming the endpoint moves the running task to the renamed one.
            UpdateServiceRequest rename = new UpdateServiceRequest();
            rename.setCluster(clusterName);
            rename.setService(serviceName);
            rename.setServiceConnectConfiguration(Map.of("enabled", true, "namespace", namespaceName,
                    "services", List.of(Map.of("portName", "http", "discoveryName", "orders1",
                            "clientAliases", List.of(Map.of("port", 80))))));
            String firstRenameId = ecsService.updateService(rename, REGION).getServiceConnectResources().getFirst()
                    .discoveryArn().replaceAll(".*/", "");
            assertEquals(List.of(attributes.get("AWS_INSTANCE_IPV4")), cloudMapService.listInstances(firstRenameId)
                    .stream().map(instance -> instance.getAttributes().get("AWS_INSTANCE_IPV4")).toList(),
                    "the running task must be an instance of the renamed endpoint");

            // One UpdateService changing the registries and the endpoints moves the running task to the new endpoint.
            Service registry = cloudMapService.createService("registry", namespaceId, null, null, null, null, null,
                    null, Map.of(), REGION);
            UpdateServiceRequest update = new UpdateServiceRequest();
            update.setCluster(clusterName);
            update.setService(serviceName);
            update.setServiceRegistries(List.of(Map.of("registryArn", registry.getArn(),
                    "containerName", CONTAINER_NAME, "containerPort", 8080)));
            update.setServiceConnectConfiguration(Map.of("enabled", true, "namespace", namespaceName,
                    "services", List.of(Map.of("portName", "http", "discoveryName", "orders2",
                            "clientAliases", List.of(Map.of("port", 80))))));
            String renamedId = ecsService.updateService(update, REGION).getServiceConnectResources().getFirst()
                    .discoveryArn().replaceAll(".*/", "");
            assertEquals(List.of(attributes.get("AWS_INSTANCE_IPV4")), cloudMapService.listInstances(renamedId)
                    .stream().map(instance -> instance.getAttributes().get("AWS_INSTANCE_IPV4")).toList(),
                    "the running task must be an instance of the endpoint renamed with the registries");

            ecsService.deleteService(clusterName, serviceName, true, REGION);
            deleted = true;
            assertEquals(List.of("registry"), cloudMapService.listServices(REGION, namespaceId).stream()
                    .map(Service::getName).toList(),
                    "DeleteService must delete the endpoint's Cloud Map service, its task's instance first");
        } finally {
            if (!deleted) {
                ecsService.deleteService(clusterName, serviceName, true, REGION);
            }
        }
    }

    @Test
    void aClientTaskReachesEachEndpointThroughItsAliasEvenWhenTwoAliasesShareAPort() {
        String namespaceName = unique("ecsscr");
        cloudMapService.createHttpNamespace(namespaceName, null, null, Map.of(), REGION);
        String clusterName = unique("scr-cluster");
        ecsService.createCluster(clusterName, REGION);
        List<String> services = new ArrayList<>();
        try {
            // Two endpoints whose aliases take the same port; each answers its own name.
            for (String name : List.of("orders", "payments")) {
                ContainerDefinition app = new ContainerDefinition();
                app.setName(CONTAINER_NAME);
                app.setImage(BUSYBOX_IMAGE);
                app.setCommand(List.of("sh", "-c", "mkdir -p /www && echo " + name + " > /www/index.html"
                        + " && exec httpd -f -p 8080 -h /www"));
                app.setPortMappings(List.of(new PortMapping(8080, 0, "tcp", "http", "http", null)));
                TaskDefinition taskDef = ecsService.registerTaskDefinition(unique(name), List.of(app),
                        NetworkMode.awsvpc, null, null, null, null, null, REGION);
                CreateServiceRequest request = createServiceRequest(clusterName, taskDef, null);
                request.setServiceName(name + "-svc");
                // Both aliases take 8080, the port each application listens on too, in a task that resolves both.
                request.setServiceConnectConfiguration(Map.of("enabled", true, "namespace", namespaceName,
                        "services", List.of(Map.of("portName", "http", "discoveryName", name,
                                "clientAliases", List.of(Map.of("port", 8080))))));
                ecsService.createService(request, REGION);
                services.add(name + "-svc");
            }
            ecsService.reconcile();
            // A client-only service in the namespace: its task resolves both aliases through its proxy.
            CreateServiceRequest client = createServiceRequest(clusterName,
                    registerTaskDefinition(unique("client")), null);
            client.setServiceName("client-svc");
            client.setServiceConnectConfiguration(Map.of("enabled", true, "namespace", namespaceName));
            ecsService.createService(client, REGION);
            services.add("client-svc");
            ecsService.reconcile();

            EcsTask clientTask = ecsService.describeTasks(clusterName,
                    ecsService.listTasks(clusterName, null, null, "client-svc", REGION), REGION).getFirst();
            assertEquals("RUNNING", clientTask.getLastStatus(), "the client must be up: "
                    + clientTask.getStoppedReason());
            String clientContainer = clientTask.getContainers().getFirst().getDockerId();
            for (String name : List.of("orders", "payments")) {
                await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).untilAsserted(() ->
                        assertEquals(name, fetch(clientContainer,
                                        "http://" + name + "." + namespaceName + ":8080/"),
                                "the alias must reach the " + name + " endpoint's task"));
            }

            // An endpoint whose service is gone takes its task out of the client's proxy.
            ecsService.deleteService(clusterName, "orders-svc", true, REGION);
            services.remove("orders-svc");
            assertEquals("", fetch(clientContainer, "http://orders." + namespaceName + ":8080/"),
                    "the alias of a deleted endpoint must reach no task");
            assertEquals("payments", fetch(clientContainer, "http://payments." + namespaceName + ":8080/"));
        } finally {
            for (String service : services) {
                ecsService.deleteService(clusterName, service, true, REGION);
            }
        }
    }

    /**
     * A bridge task of a Service Connect service resolves the namespace's aliases too, as ECS runs Service Connect in
     * bridge tasks on EC2: its container, in a namespace of its own, reaches an awsvpc endpoint through its alias.
     */
    @Test
    void aBridgeClientTaskReachesAnEndpointThroughItsAlias() {
        String namespaceName = unique("ecsscb");
        cloudMapService.createHttpNamespace(namespaceName, null, null, Map.of(), REGION);
        String clusterName = unique("scb-cluster");
        ecsService.createCluster(clusterName, REGION);
        List<String> services = new ArrayList<>();
        try {
            ContainerDefinition app = new ContainerDefinition();
            app.setName(CONTAINER_NAME);
            app.setImage(BUSYBOX_IMAGE);
            app.setCommand(List.of("sh", "-c", "mkdir -p /www && echo orders > /www/index.html"
                    + " && exec httpd -f -p 8080 -h /www"));
            app.setPortMappings(List.of(new PortMapping(8080, 0, "tcp", "http", "http", null)));
            TaskDefinition endpoint = ecsService.registerTaskDefinition(unique("orders"), List.of(app),
                    NetworkMode.awsvpc, null, null, null, null, null, REGION);
            CreateServiceRequest orders = createServiceRequest(clusterName, endpoint, null);
            orders.setServiceName("orders-svc");
            orders.setServiceConnectConfiguration(Map.of("enabled", true, "namespace", namespaceName,
                    "services", List.of(Map.of("portName", "http", "discoveryName", "orders",
                            "clientAliases", List.of(Map.of("port", 80))))));
            ecsService.createService(orders, REGION);
            services.add("orders-svc");
            ecsService.reconcile();

            ContainerDefinition clientApp = new ContainerDefinition();
            clientApp.setName(CONTAINER_NAME);
            clientApp.setImage(BUSYBOX_IMAGE);
            clientApp.setCommand(List.of("sh", "-c", "trap 'exit 0' TERM; sleep 120 & wait"));
            TaskDefinition bridge = ecsService.registerTaskDefinition(unique("client"), List.of(clientApp),
                    NetworkMode.bridge, null, null, null, null, null, REGION);
            CreateServiceRequest client = new CreateServiceRequest();
            client.setCluster(clusterName);
            client.setServiceName("client-svc");
            client.setTaskDefinition(bridge.getTaskDefinitionArn());
            client.setDesiredCount(1);
            client.setServiceConnectConfiguration(Map.of("enabled", true, "namespace", namespaceName));
            ecsService.createService(client, REGION);
            services.add("client-svc");
            ecsService.reconcile();

            EcsTask clientTask = ecsService.describeTasks(clusterName,
                    ecsService.listTasks(clusterName, null, null, "client-svc", REGION), REGION).getFirst();
            assertEquals("RUNNING", clientTask.getLastStatus(), "the client must be up: "
                    + clientTask.getStoppedReason());
            String clientContainer = clientTask.getContainers().getFirst().getDockerId();
            assertFalse(dockerClient.inspectContainerCmd(clientContainer).exec().getHostConfig().getNetworkMode()
                    .startsWith("container:"), "a bridge task's container keeps a namespace of its own");
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).untilAsserted(() ->
                    assertEquals("orders", fetch(clientContainer, "http://orders." + namespaceName + "/"),
                            "the alias must reach the orders endpoint's task"));

            // The proxy's listener, on the task's network, serves the task's own container and no other.
            String proxy = dockerClient.inspectContainerCmd(firewallManager.sharedNamespaceName(
                    clientTask.getTaskArn().substring(clientTask.getTaskArn().lastIndexOf('/') + 1))).exec()
                    .getNetworkSettings().getNetworks().values().stream().map(ContainerNetwork::getIpAddress)
                    .filter(address -> address != null && !address.isBlank()).findFirst().orElseThrow();
            assertEquals("orders", fetch(clientContainer, "http://" + proxy + ":61000/"));
            EcsTask ordersTask = ecsService.describeTasks(clusterName,
                    ecsService.listTasks(clusterName, null, null, "orders-svc", REGION), REGION).getFirst();
            assertEquals("", fetch(ordersTask.getContainers().getFirst().getDockerId(),
                    "http://" + proxy + ":61000/"), "another task's container must not be relayed by the proxy");
        } finally {
            for (String service : services) {
                ecsService.deleteService(clusterName, service, true, REGION);
            }
        }
    }

    /** What {@code url} answers inside the container, or an empty string when nothing answers. */
    private String fetch(String containerId, String url) {
        ContainerExec.Result result = ContainerExec.run(dockerClient, containerId,
                new String[]{"wget", "-q", "-T", "3", "-O", "-", url}, 15);
        return result.exitCode() == 0 ? result.stdout().trim() : "";
    }

    /**
     * Every address the task container holds on a Docker network, i.e. where a peer reaches it: the namespace
     * helper's, for a container that joined one.
     */
    private List<String> containerAddresses(EcsTask task) {
        String dockerId = task.getContainers().getFirst().getDockerId();
        String networkMode = dockerClient.inspectContainerCmd(dockerId).exec().getHostConfig().getNetworkMode();
        if (networkMode != null && networkMode.startsWith("container:")) {
            dockerId = networkMode.substring("container:".length());
        }
        return dockerClient.inspectContainerCmd(dockerId).exec()
                .getNetworkSettings().getNetworks().values().stream()
                .map(ContainerNetwork::getIpAddress)
                .filter(address -> address != null && !address.isBlank())
                .toList();
    }

    private CreateServiceRequest createServiceRequest(String clusterName, TaskDefinition taskDef,
                                                      Service cloudMapSvc) {
        AwsVpcConfiguration awsvpc = new AwsVpcConfiguration();
        awsvpc.setSubnets(List.of(SUBNET));
        NetworkConfiguration networkConfiguration = new NetworkConfiguration();
        networkConfiguration.setAwsvpcConfiguration(awsvpc);

        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster(clusterName);
        request.setServiceName(ECS_SERVICE_NAME);
        request.setTaskDefinition(taskDef.getTaskDefinitionArn());
        request.setDesiredCount(1);
        request.setNetworkConfiguration(networkConfiguration);
        if (cloudMapSvc != null) {
            request.setServiceRegistries(List.of(Map.of(
                    "registryArn", cloudMapSvc.getArn(),
                    "containerName", CONTAINER_NAME,
                    "containerPort", 6379)));
        }
        return request;
    }

    /** awsvpc, which is the mode AWS answers service discovery with A records for. */
    private TaskDefinition registerTaskDefinition(String family) {
        ContainerDefinition app = new ContainerDefinition();
        app.setName(CONTAINER_NAME);
        app.setImage(BUSYBOX_IMAGE);
        // PID 1 must handle TERM so discovery cleanup does not wait out the stop timeout.
        app.setCommand(List.of("sh", "-c", "trap 'exit 0' TERM; sleep 120 & wait"));
        return ecsService.registerTaskDefinition(family, List.of(app), NetworkMode.awsvpc,
                null, null, null, null, null, REGION);
    }

    private Service createDnsService(String namespaceName) {
        Operation operation = cloudMapService.createPrivateDnsNamespace(
                namespaceName, "vpc-ecsdisc", null, null, Map.of(), REGION);
        String namespaceId = operation.getTargets().get("NAMESPACE");
        return cloudMapService.createService(CLOUD_MAP_SERVICE_NAME, namespaceId, null, null,
                null, null, null, null, Map.of(), REGION);
    }

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private boolean isDockerAvailable() {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }
}

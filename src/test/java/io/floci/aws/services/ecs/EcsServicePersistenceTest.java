package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.core.type.TypeReference;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that ECS durable resources survive a restart by backing the service maps with a
 * {@link StorageFactory} whose backends are shared between two service instances (the second
 * instance simulates a process restart reloading from the same persistent store).
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsServicePersistenceTest {

    private static final String REGION = "us-west-2";

    @Test
    void durableResourcesAndTagsSurviveRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        EcsService first = serviceWithStorage(storage);
        EcsCluster cluster = first.createCluster("app-cluster", Map.of("owner", "platform"), REGION);
        TaskDefinition td = first.registerTaskDefinition("web", List.of(container("app", "nginx:latest")),
                NetworkMode.awsvpc, "256", "512", null, null, List.of("FARGATE"),
                Map.of("tier", "web"), REGION);
        EcsServiceModel svc = first.createService("app-cluster", "web-svc", td.getTaskDefinitionArn(),
                0, LaunchType.FARGATE, List.of(), awsvpcConfiguration(), Map.of("team", "payments"), REGION);
        // An attribute names a container instance of the cluster, as it must on AWS.
        String instanceArn = first.registerContainerInstance("app-cluster", null, List.of(), REGION)
                .getContainerInstanceArn();
        first.putAttributes("app-cluster",
                List.of(new Attribute("stack", "prod", "container-instance", instanceArn)), REGION);
        first.putAccountSetting("containerInsights", "enabled", null, REGION);

        // Simulate restart: a fresh instance reloading from the same shared store.
        EcsService reloaded = serviceWithStorage(storage);

        EcsCluster reloadedCluster = reloaded.describeClusters(List.of("app-cluster"), REGION).getFirst();
        assertEquals(cluster.getClusterArn(), reloadedCluster.getClusterArn());
        assertEquals("platform", reloadedCluster.getTags().get("owner"));

        TaskDefinition reloadedTd = reloaded.describeTaskDefinition(td.getTaskDefinitionArn(), REGION);
        assertEquals("ACTIVE", reloadedTd.getStatus());
        assertEquals("web", reloadedTd.getTags().get("tier"));

        EcsServiceModel reloadedSvc = reloaded.describeServices("app-cluster",
                List.of(svc.getServiceArn()), REGION).getFirst();
        assertEquals("payments", reloadedSvc.getTags().get("team"));

        assertEquals("prod", reloaded.listAttributes("app-cluster", "container-instance", "stack",
                null, null, null, REGION).attributes().getFirst().value());
        assertEquals("enabled", reloaded.listAccountSettings("containerInsights", null, null,
                false, null, null, REGION).settings().getFirst().value());

        // latestRevisions persisted: registering the same family again yields the next revision.
        assertEquals(2, reloaded.registerTaskDefinition("web", List.of(container("app", "nginx:latest")),
                NetworkMode.awsvpc, "256", "512", null, null, List.of("FARGATE"), null, REGION).getRevision());
    }

    @Test
    void tagAndAttributeMutationsArePersistedAfterRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        EcsService first = serviceWithStorage(storage);
        EcsCluster cluster = first.createCluster("c1", Map.of(), REGION);
        first.tagResource(cluster.getClusterArn(), Map.of("env", "test", "owner", "qa"));
        first.untagResource(cluster.getClusterArn(), List.of("owner"));
        String instanceArn = first.registerContainerInstance("c1", null, List.of(), REGION)
                .getContainerInstanceArn();
        first.putAttributes("c1", List.of(new Attribute("a", "1", "container-instance", instanceArn)), REGION);
        first.deleteAttributes("c1", List.of(new Attribute("a", "1", "container-instance", instanceArn)), REGION);

        EcsService reloaded = serviceWithStorage(storage);

        Map<String, String> tags = reloaded.listTagsForResource(cluster.getClusterArn());
        assertEquals("test", tags.get("env"));
        assertFalse(tags.containsKey("owner"), "untagged key must not reappear after restart");
        assertTrue(reloaded.listAttributes("c1", "container-instance", "a", null, null, null, REGION)
                        .attributes().isEmpty(),
                "deleted attribute must not reappear after restart");
    }

    /**
     * IAM's tag lookup reads the tags of the cluster, task definition or container instance whose ARN it is given, as
     * tag calls leave them and a restart keeps them. A tag call gives the resource a new map rather than changing the
     * one a reader already holds, and an ARN of another account or of no resource reads nothing.
     */
    @Test
    void storedTagsAreTheTagsOfTheResourceTheArnNamesAndTaggingPutsANewMap() {
        SharedStorageFactory storage = new SharedStorageFactory();
        EcsService first = serviceWithStorage(storage);
        String cluster = first.createCluster("tagged", Map.of("team", "web"), REGION).getClusterArn();
        String td = first.registerTaskDefinition("tagged", List.of(container("app", "nginx:latest")),
                NetworkMode.awsvpc, "256", "512", null, null, List.of("FARGATE"), Map.of("tier", "web"), REGION)
                .getTaskDefinitionArn();
        String instance = first.registerContainerInstance("tagged", null, List.of(), REGION).getContainerInstanceArn();
        Map<String, String> held = first.listTagsForResource(cluster);

        first.tagResource(cluster, Map.of("team", "data"));
        first.untagResource(td, List.of("tier"));
        first.tagResource(instance, Map.of("rack", "a"));

        assertEquals(Map.of("team", "web"), held);
        assertEquals(Map.of("team", "data"), first.storedTags(cluster));
        assertEquals(Map.of(), first.storedTags(td));
        assertEquals(Map.of("rack", "a"), first.storedTags(instance));
        assertEquals(Map.of("team", "data"), serviceWithStorage(storage).storedTags(cluster));
        assertEquals(Map.of(), first.storedTags(cluster.replace(":000000000000:", ":111122223333:")));
        assertEquals(Map.of(), first.storedTags(cluster + "0"));
        assertEquals(Map.of(), first.storedTags("arn:aws:s3:::tagged"));
    }

    /**
     * A resource ECS keeps is held tagged or not, and one of a kind it finds by its ARN is not there where it finds
     * none. Of any other ARN ECS cannot tell: another account's or service's, one of a kind it keeps no tags of, or a
     * service's without its cluster.
     */
    @Test
    void holdsAResourceTheArnNamesAndSaysWhereItCannotTell() {
        EcsService service = serviceWithStorage(new SharedStorageFactory());
        String tagged = service.createCluster("tagged", Map.of("team", "web"), REGION).getClusterArn();
        String untagged = service.createCluster("untagged", Map.of(), REGION).getClusterArn();
        String prefix = untagged.substring(0, untagged.indexOf("cluster/"));

        assertEquals(Optional.of(true), service.holds(tagged));
        assertEquals(Optional.of(true), service.holds(untagged));
        assertTrue(service.storedTags(untagged).isEmpty());
        for (String missing : List.of("cluster/untagged0", "service/untagged/web", "task-definition/web:1",
                "task/untagged/0", "task-set/untagged/web/0", "container-instance/untagged/0",
                "capacity-provider/web")) {
            assertEquals(Optional.of(false), service.holds(prefix + missing), missing);
        }
        for (String unread : List.of("service/web", "task/0", "container-instance/0", "cluster", "cluster/a/b",
                "task-set/untagged/0", "service/untagged/web/0",
                "service-deployment/untagged/web/0", "daemon/untagged/web", "gateway/web/0")) {
            assertEquals(Optional.empty(), service.holds(prefix + unread), unread);
        }
        assertEquals(Optional.empty(), service.holds(untagged.replace(":000000000000:", ":111122223333:")));
        assertEquals(Optional.empty(), service.holds("arn:aws:s3:::untagged"));
        assertEquals(Optional.empty(), service.holds("untagged"));
    }

    /**
     * A cluster saved before storage was account-aware, and a task definition saved before that and before its key
     * named its Region, are read in place for the default account and never migrated; another account's ARN reads
     * nothing.
     */
    @Test
    void storedTagsReadsPreAccountAwareResourcesOfTheDefaultAccountInPlace() {
        InMemoryStorage<String, EcsCluster> rawClusters = new InMemoryStorage<>();
        InMemoryStorage<String, TaskDefinition> rawDefinitions = new InMemoryStorage<>();
        SharedStorageFactory storage = new SharedStorageFactory();
        storage.stores.put("ecs-clusters.json", new AccountAwareStorageBackend<>(rawClusters, null, "000000000000"));
        storage.stores.put("ecs-task-definitions.json",
                new AccountAwareStorageBackend<>(rawDefinitions, null, "000000000000"));
        String clusterArn = "arn:aws:ecs:" + REGION + ":000000000000:cluster/legacy";
        EcsCluster cluster = new EcsCluster();
        cluster.setClusterName("legacy");
        cluster.setClusterArn(clusterArn);
        cluster.setTags(Map.of("team", "data"));
        rawClusters.put(REGION + "::legacy", cluster);
        String definitionArn = "arn:aws:ecs:" + REGION + ":000000000000:task-definition/legacy:1";
        TaskDefinition definition = new TaskDefinition();
        definition.setFamily("legacy");
        definition.setRevision(1);
        definition.setTaskDefinitionArn(definitionArn);
        definition.setTags(Map.of("tier", "web"));
        rawDefinitions.put("legacy:1", definition);
        EcsService service = serviceWithStorage(storage);

        assertEquals(Map.of("team", "data"), service.storedTags(clusterArn));
        assertEquals(Map.of("tier", "web"), service.storedTags(definitionArn));
        assertEquals(Map.of(), service.storedTags(clusterArn.replace(":000000000000:", ":111122223333:")));
        assertTrue(rawClusters.get(REGION + "::legacy").isPresent());
        assertTrue(rawDefinitions.get("legacy:1").isPresent());
    }

    @Test
    void persistedServiceGetsItsTasksBackAfterRestartWithoutAnEcsRequest() {
        SharedStorageFactory storage = new SharedStorageFactory();

        EcsService first = serviceWithStorage(storage);
        first.createCluster("app-cluster", Map.of(), REGION);
        TaskDefinition td = first.registerTaskDefinition("web", List.of(container("app", "nginx:latest")),
                NetworkMode.awsvpc, "256", "512", null, null, List.of("FARGATE"), null, REGION);
        first.createService("app-cluster", "web-svc", td.getTaskDefinitionArn(),
                2, LaunchType.FARGATE, List.of(), awsvpcConfiguration(), Map.of(), REGION);

        // Task state is memory-only, so the restarted process starts with none. What EmulatorLifecycle
        // does at boot is restore the persisted runtime, then the reconciler ticks.
        EcsService restarted = serviceWithStorage(storage);
        restarted.restorePersistedRuntime();
        assertTrue(restarted.listTasks("app-cluster", null, null, "web-svc", REGION).isEmpty());

        restarted.reconcile();

        assertEquals(2, restarted.listTasks("app-cluster", null, null, "web-svc", REGION).size());
    }

    private static ContainerDefinition container(String name, String image) {
        ContainerDefinition cd = new ContainerDefinition();
        cd.setName(name);
        cd.setImage(image);
        return cd;
    }

    /** An awsvpc service needs the subnets its tasks get an ENI in, as it does on AWS. */
    private static NetworkConfiguration awsvpcConfiguration() {
        AwsVpcConfiguration awsvpc = new AwsVpcConfiguration();
        awsvpc.setSubnets(List.of(Ec2Service.defaultSubnetId(REGION, "a", "000000000000")));
        NetworkConfiguration networkConfiguration = new NetworkConfiguration();
        networkConfiguration.setAwsvpcConfiguration(awsvpc);
        return networkConfiguration;
    }

    private static EcsService serviceWithStorage(StorageFactory storage) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(true);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");

        EcsService service = new EcsService(
                new RegionResolver(REGION, "000000000000"),
                mock(EcsContainerManager.class),
                config,
                mock(EcsLoadBalancerRegistrar.class),
                storage,
                null);
        service.initializeStorage();
        return service;
    }

    private static final class SharedStorageFactory extends StorageFactory {
        private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();

        private SharedStorageFactory() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                    String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName, ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
        }
    }
}

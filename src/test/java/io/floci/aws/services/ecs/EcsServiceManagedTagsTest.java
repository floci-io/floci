package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tags {@code enableECSManagedTags} puts on the tasks ECS starts: their cluster's name and their service's. */
class EcsServiceManagedTagsTest {

    private static final String REGION = EcsServiceFixtures.REGION;
    private static final String CLUSTER = "tag-cluster";
    private static final String FAMILY = "tag-fam";

    private EcsService service;

    @BeforeEach
    void setUp() {
        service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        service.registerTaskDefinition(FAMILY, List.of(container), null, null, null, null, null, List.of(), REGION);
    }

    @Test
    void aStandaloneTaskIsTaggedWithItsClusterBesideItsOwnTags() {
        EcsTask task = run(Map.of("team", "core"), true);

        assertEquals(Map.of("team", "core", "aws:ecs:clusterName", CLUSTER), task.getTags());
    }

    @Test
    void aTaskHasNoManagedTagsUnlessTheRequestAsksForThem() {
        assertEquals(Map.of(), run(null, false).getTags());
    }

    @Test
    void managedTagsDoNotCountTowardTheTagLimit() {
        Map<String, String> own = IntStream.range(0, EcsService.MAX_TAGS_PER_RESOURCE).mapToObj(i -> "k" + i)
                .collect(Collectors.toMap(Function.identity(), key -> "v"));

        EcsTask task = run(own, true);

        assertEquals(EcsService.MAX_TAGS_PER_RESOURCE + 1, task.getTags().size());
        assertEquals(CLUSTER, task.getTags().get("aws:ecs:clusterName"));
    }

    @Test
    void aServiceTagsOnlyTheTasksItStartsWhileTheSettingIsOn() {
        CreateServiceRequest create = new CreateServiceRequest();
        create.setCluster(CLUSTER);
        create.setServiceName("web");
        create.setTaskDefinition(FAMILY);
        create.setDesiredCount(1);
        create.setLaunchType(LaunchType.FARGATE);
        create.setPropagateTags(EcsService.PROPAGATE_TAGS_SERVICE);
        create.setTags(Map.of("team", "core"));
        create.setEnableECSManagedTags(true);
        service.createService(create, REGION);
        service.reconcileServices();
        EcsTask tagged = serviceTasks().getFirst();
        Map<String, String> managed =
                Map.of("team", "core", "aws:ecs:clusterName", CLUSTER, "aws:ecs:serviceName", "web");
        assertEquals(managed, tagged.getTags());

        UpdateServiceRequest update = new UpdateServiceRequest();
        update.setCluster(CLUSTER);
        update.setService("web");
        update.setEnableECSManagedTags(false);
        update.setDesiredCount(2);
        service.updateService(update, REGION);
        service.reconcileServices();

        Map<String, Map<String, String>> tagsByTask = serviceTasks().stream()
                .collect(Collectors.toMap(EcsTask::getTaskArn, EcsTask::getTags));
        assertEquals(2, tagsByTask.size());
        assertEquals(managed, tagsByTask.remove(tagged.getTaskArn()));
        assertEquals(List.of(Map.of("team", "core")), List.copyOf(tagsByTask.values()));
    }

    private EcsTask run(Map<String, String> tags, boolean managedTags) {
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster(CLUSTER);
        request.setTaskDefinition(FAMILY);
        request.setCount(1);
        request.setLaunchType(LaunchType.FARGATE);
        request.setTags(tags);
        request.setEnableECSManagedTags(managedTags);
        return service.runTask(request, REGION).getFirst();
    }

    private List<EcsTask> serviceTasks() {
        return service.describeTasks(CLUSTER, service.listTasks(CLUSTER, null, null, "web", REGION), REGION);
    }
}

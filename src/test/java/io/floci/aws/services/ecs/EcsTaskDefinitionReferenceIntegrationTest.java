package io.floci.aws.services.ecs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.ContainerDefinition;
import software.amazon.awssdk.services.ecs.model.InvalidParameterException;
import software.amazon.awssdk.services.ecs.model.Task;
import software.amazon.awssdk.services.ecs.model.TaskDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A task definition reference with no revision, a family alone or an ARN without its revision, names the latest
 * {@code ACTIVE} revision of the family, except where the operation takes a revision only.
 */
@QuarkusTest
class EcsTaskDefinitionReferenceIntegrationTest {

    private EcsClient client;
    private String family;
    private String cluster;
    private final List<String> revisions = new ArrayList<>();
    private boolean serviceCreated;

    @BeforeEach
    void setUp() {
        client = AwsTestClients.create(EcsClient.builder(), "test", Region.US_EAST_1);
        family = "td-reference-" + UUID.randomUUID().toString().substring(0, 8);
        for (int i = 0; i < 2; i++) {
            revisions.add(client.registerTaskDefinition(request -> request.family(family)
                    .containerDefinitions(ContainerDefinition.builder().name("app").image("nginx").memory(128).build()))
                    .taskDefinition().taskDefinitionArn());
        }
        client.deregisterTaskDefinition(request -> request.taskDefinition(revisions.get(1)));
    }

    @AfterEach
    void tearDown() {
        try (EcsClient ignored = client) {
            if (serviceCreated) {
                client.deleteService(request -> request.cluster(cluster).service(family).force(true));
            }
            if (cluster != null) {
                client.deleteCluster(request -> request.cluster(cluster));
            }
            client.deregisterTaskDefinition(request -> request.taskDefinition(revisions.getFirst()));
            client.deleteTaskDefinitions(request -> request.taskDefinitions(revisions));
        }
    }

    @Test
    void describeResolvesAReferenceWithoutARevisionToTheLatestActiveRevision() {
        String revisionless = revisionless(revisions.getFirst());

        for (String reference : List.of(family, revisionless)) {
            TaskDefinition described = client.describeTaskDefinition(request -> request.taskDefinition(reference))
                    .taskDefinition();
            assertEquals(revisions.getFirst(), described.taskDefinitionArn(), reference);
            assertEquals("ACTIVE", described.statusAsString(), reference);
        }
        assertEquals("INACTIVE", client.describeTaskDefinition(request -> request.taskDefinition(revisions.get(1)))
                .taskDefinition().statusAsString());
    }

    @Test
    void runTaskSkipsTheInactiveRevisionForARevisionlessArn() {
        cluster = client.createCluster(request -> request.clusterName(family)).cluster().clusterArn();
        Task task = client.runTask(request -> request.cluster(cluster)
                .taskDefinition(revisionless(revisions.getFirst()))).tasks().getFirst();
        try {
            assertEquals(revisions.getFirst(), task.taskDefinitionArn());
        } finally {
            client.stopTask(request -> request.cluster(cluster).task(task.taskArn()));
        }
    }

    @Test
    void createServiceRunsTheLatestActiveRevisionOfARevisionlessArn() {
        cluster = client.createCluster(request -> request.clusterName(family)).cluster().clusterArn();
        String created = client.createService(request -> request.cluster(cluster).serviceName(family)
                .taskDefinition(revisionless(revisions.getFirst())).desiredCount(0))
                .service().taskDefinition();
        serviceCreated = true;

        assertEquals(revisions.getFirst(), created);
    }

    @Test
    void deregisterRefusesAReferenceWithoutARevision() {
        for (String reference : List.of(family, revisionless(revisions.getFirst()))) {
            InvalidParameterException refused = assertThrows(InvalidParameterException.class,
                    () -> client.deregisterTaskDefinition(request -> request.taskDefinition(reference)), reference);
            assertTrue(refused.awsErrorDetails().errorMessage().contains("revision"), reference);
        }
        assertEquals("ACTIVE", client.describeTaskDefinition(request -> request.taskDefinition(revisions.getFirst()))
                .taskDefinition().statusAsString());
    }

    private static String revisionless(String taskDefinitionArn) {
        return taskDefinitionArn.substring(0, taskDefinitionArn.lastIndexOf(':'));
    }
}

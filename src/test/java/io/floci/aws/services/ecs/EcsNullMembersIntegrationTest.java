package io.floci.aws.services.ecs;

import io.floci.aws.testing.EcsRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EcsRequests.ecs;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A member of an ECS request that is sent as null is one left out. */
@QuarkusTest
class EcsNullMembersIntegrationTest {

    private static final String AUTH = auth("318273645501", "us-east-1", "ecs");
    private static final String TARGET_GROUP =
            "arn:aws:elasticloadbalancing:us-east-1:318273645501:targetgroup/nulls/0123456789abcdef";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"taskDefinition", "desiredCount", "loadBalancers"})
    void anUpdateKeepsTheSettingItGivesAsNull(String member) {
        String cluster = EcsRequests.cluster(cleanup, AUTH);
        Object before = service(cluster).get(member);

        ecs(AUTH, "UpdateService", withNulls(Map.of("cluster", cluster, "service", "web"), member))
                .statusCode(200).body("service." + member, equalTo(before));
    }

    @Test
    void anUpdateRemovesTheLoadBalancersWithAnEmptyList() {
        String cluster = EcsRequests.cluster(cleanup, AUTH);
        service(cluster);

        ecs(AUTH, "UpdateService", Map.of("cluster", cluster, "service", "web", "loadBalancers", List.of()))
                .statusCode(200).body("service", not(hasKey("loadBalancers")));
    }

    @Test
    void aClusterWithANullNameIsTheDefaultOne() {
        ecs(AUTH, "CreateCluster", withNulls(Map.of(), "clusterName")).statusCode(200)
                .body("cluster.clusterName", equalTo("default"));
        cleanup.register(() -> ecs(AUTH, "DeleteCluster", Map.of("cluster", "default")).statusCode(200));

        ecs(AUTH, "DescribeServices", withNulls(Map.of("services", List.of("web")), "cluster")).statusCode(200)
                .body("failures[0].arn", equalTo("arn:aws:ecs:us-east-1:318273645501:service/default/web"));
    }

    @Test
    void aCapacityProviderWithANullNameIsRefusedAsWithoutOne() {
        ecs(AUTH, "CreateCapacityProvider", withNulls(Map.of("autoScalingGroupProvider", Map.of()), "name"))
                .statusCode(400).body("message", equalTo("Capacity provider name is required."));
    }

    @Test
    void aTaskHasNoTextForANullMember() {
        String cluster = EcsRequests.cluster(cleanup, AUTH);
        String taskDefinition = EcsRequests.taskDefinition(cleanup, AUTH, "nulls-run");

        String task = ecs(AUTH, "RunTask", withNulls(Map.of("cluster", cluster, "taskDefinition", taskDefinition),
                "group", "startedBy", "referenceId")).statusCode(200)
                .body("tasks[0].group", equalTo("family:nulls-run"))
                .body("tasks[0]", not(hasKey("startedBy")))
                .extract().path("tasks[0].taskArn");
        cleanup.register(() -> ecs(AUTH, "StopTask", Map.of("cluster", cluster, "task", task)).statusCode(200));

        ecs(AUTH, "ListTasks", withNulls(Map.of("cluster", cluster), "family", "serviceName")).statusCode(200)
                .body("taskArns", equalTo(List.of(task)));
    }

    @Test
    void aTaskDefinitionWithNullsIsTheOneWithoutThem() {
        Map<String, ?> container = Map.of("name", "web", "image", "nginx", "memoryReservation", 64,
                "linuxParameters", Map.of("sharedMemorySize", 64));
        Map<String, Object> containerWithNulls = withNulls(container, "memory", "cpu", "resourceRequirements");
        containerWithNulls.put("linuxParameters", withNulls(Map.of("sharedMemorySize", 64), "initProcessEnabled"));

        assertEquals(registered(Map.of("family", "nulls-plain", "containerDefinitions", List.of(container))),
                registered(withNulls(Map.of("family", "nulls-given", "containerDefinitions",
                        List.of(containerWithNulls)), "cpu", "memory", "proxyConfiguration")));
    }

    /** The answer to the creation of the service {@code web}, with two tasks and a load balancer. */
    private Map<String, Object> service(String cluster) {
        String taskDefinition = EcsRequests.taskDefinition(cleanup, AUTH, "nulls-update");
        Map<String, Object> service = ecs(AUTH, "CreateService", Map.of("cluster", cluster, "serviceName", "web",
                "taskDefinition", taskDefinition, "desiredCount", 2, "loadBalancers", List.of(Map.of(
                        "targetGroupArn", TARGET_GROUP, "containerName", "runner", "containerPort", 8080))))
                .statusCode(200).extract().path("service");
        cleanup.register(() -> ecs(AUTH, "DeleteService",
                Map.of("cluster", cluster, "service", "web", "force", true)).statusCode(200));
        return service;
    }

    /** The answer to a registration, without what differs between two families. */
    private Map<String, Object> registered(Map<String, ?> request) {
        Map<String, Object> answer = ecs(AUTH, "RegisterTaskDefinition", request).statusCode(200)
                .extract().path("taskDefinition");
        Map<String, Object> settings = new HashMap<>(answer);
        Object arn = settings.remove("taskDefinitionArn");
        cleanup.register(() -> ecs(AUTH, "DeregisterTaskDefinition", Map.of("taskDefinition", arn)).statusCode(200));
        settings.remove("family");
        settings.remove("registeredAt");
        return settings;
    }

    private static Map<String, Object> withNulls(Map<String, ?> members, String... nulls) {
        Map<String, Object> request = new HashMap<>(members);
        for (String member : nulls) {
            request.put(member, null);
        }
        return request;
    }
}

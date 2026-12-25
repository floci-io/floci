package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;

/**
 * ECS JSON 1.1 requests over the test's RestAssured port, each with the {@code Authorization} it is given. Callers
 * configure {@link RestAssuredJsonUtils#configureAwsContentTypes()}.
 */
public final class EcsRequests {

    private EcsRequests() {}

    public static ValidatableResponse ecs(String authorization, String action, Map<String, ?> body) {
        return given()
                .header("X-Amz-Target", "AmazonEC2ContainerServiceV20141113." + action)
                .header("Authorization", authorization)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/")
                .then();
    }

    /** The name of a new cluster, which {@code cleanup} deletes. */
    public static String cluster(PartitionCleanup cleanup, String authorization) {
        return cluster(cleanup, authorization, "ecs-" + UUID.randomUUID().toString().substring(0, 8));
    }

    /** Creates the cluster {@code name}, which {@code cleanup} deletes, and returns the name. */
    public static String cluster(PartitionCleanup cleanup, String authorization, String name) {
        ecs(authorization, "CreateCluster", Map.of("clusterName", name)).statusCode(200);
        cleanup.register(() -> ecs(authorization, "DeleteCluster", Map.of("cluster", name)).statusCode(200));
        return name;
    }

    /** The ARN of the cluster {@code name}. */
    public static String clusterArn(String account, String region, String name) {
        return "arn:aws:ecs:" + region + ":" + account + ":cluster/" + name;
    }

    /** Registers a revision of {@code family} with one container, which {@code cleanup} deletes; returns its ARN. */
    public static String taskDefinition(PartitionCleanup cleanup, String authorization, String family) {
        String arn = ecs(authorization, "RegisterTaskDefinition", Map.of("family", family, "containerDefinitions",
                List.of(Map.of("name", "runner", "image", "floci-test/runner:latest", "memory", 128))))
                .statusCode(200).extract().path("taskDefinition.taskDefinitionArn");
        cleanup.register(() -> {
            ecs(authorization, "DeregisterTaskDefinition", Map.of("taskDefinition", arn)).statusCode(200);
            ecs(authorization, "DeleteTaskDefinitions", Map.of("taskDefinitions", List.of(arn))).statusCode(200);
        });
        return arn;
    }
}

package io.floci.aws.services.ecs;

import io.floci.aws.testing.EcsRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

/**
 * A task is found by its id or its whole ARN in the cluster the request names, or the default one, and only there: the
 * same id sent from another account or Region, or with another cluster, names a task that does not exist.
 */
@QuarkusTest
class EcsTaskLookupIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "us-west-2";
    private static final String ACCOUNT = "000000000481";
    private static final String OTHER_ACCOUNT = "000000000482";

    private final Caller owner = new Caller(ACCOUNT, REGION);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void itsClusterFindsItByIdAndByArn() {
        String cluster = cluster(owner, unique());
        String task = run(owner, cluster);

        for (String reference : List.of(id(task), task)) {
            for (String named : List.of(cluster, clusterArn(owner, cluster))) {
                owner.call("DescribeTasks", Map.of("cluster", named, "tasks", List.of(reference))).statusCode(200)
                        .body("tasks.taskArn", contains(task)).body("failures", empty());
                owner.call("UpdateTaskProtection", Map.of("cluster", named, "tasks", List.of(reference),
                        "protectionEnabled", true)).statusCode(200)
                        .body("protectedTasks.taskArn", contains(task)).body("failures", empty());
                owner.call("GetTaskProtection", Map.of("cluster", named, "tasks", List.of(reference))).statusCode(200)
                        .body("protectedTasks.protectionEnabled", contains(true)).body("failures", empty());
            }
        }
        owner.call("StopTask", Map.of("cluster", cluster, "task", id(task))).statusCode(200)
                .body("task.taskArn", equalTo(task)).body("task.desiredStatus", equalTo("STOPPED"));
    }

    @Test
    void anotherClusterDoesNotFindIt() {
        String cluster = cluster(owner, unique());
        String other = cluster(owner, unique());
        String task = run(owner, cluster);

        missed(owner, other, id(task));
        for (String action : List.of("DescribeTasks", "GetTaskProtection")) {
            missing(owner.call(action, Map.of("cluster", other, "tasks", List.of(task))), task);
        }
        refused(owner, other, task, "Invalid identifier: cluster identifiers mismatch");
        refused(owner, unique(), task, "Invalid identifier: cluster identifiers mismatch");
        untouched(cluster, task);
    }

    @Test
    void anArnOfAnotherResourceIsNoTask() {
        String cluster = cluster(owner, unique());

        for (String resource : List.of("service/" + cluster + "/web", "container-instance/" + cluster + "/one")) {
            refused(owner, cluster, "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":" + resource,
                    "Task Identifier is invalid");
        }
    }

    @Test
    void aRequestWithoutAClusterMeansTheDefaultOne() {
        cluster(owner, "default");
        String cluster = cluster(owner, unique());
        String task = run(owner, cluster);
        String inDefault = run(owner, "default");

        missing(owner.call("DescribeTasks", Map.of("tasks", List.of(id(task)))),
                "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task/" + id(task));
        owner.call("StopTask", Map.of("task", id(task))).statusCode(400)
                .body("__type", containsString("InvalidParameterException"))
                .body("message", equalTo("The referenced task was not found"));
        untouched(cluster, task);
        owner.call("StopTask", Map.of("task", id(inDefault))).statusCode(200)
                .body("task.taskArn", equalTo(inDefault));
    }

    /** The other caller has a cluster of the same name, so only the account or the Region tells the tasks apart. */
    @Test
    void anotherAccountOrRegionDoesNotFindIt() {
        String cluster = cluster(owner, unique());
        String task = run(owner, cluster);

        for (Map.Entry<Caller, String> caller : Map.of(new Caller(OTHER_ACCOUNT, REGION), "AccountIDs mismatch",
                new Caller(ACCOUNT, OTHER_REGION), "Invalid Region in ARN").entrySet()) {
            Caller other = caller.getKey();
            cluster(other, cluster);
            missed(other, cluster, id(task));
            missing(other.call("DescribeTasks", Map.of("cluster", cluster, "tasks", List.of(task))), task);
            refused(other, cluster, task, caller.getValue());
            other.call("DescribeTasks", Map.of("cluster", clusterArn(owner, cluster), "tasks", List.of(id(task))))
                    .statusCode(400).body("__type", containsString("InvalidParameterException"))
                    .body("message", equalTo(caller.getValue()));
        }
        untouched(cluster, task);
    }

    @Test
    void aTaskThatDoesNotExistIsMissing() {
        String cluster = cluster(owner, unique());
        String arns = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task/";
        String id = "11111111222233334444555566667777";
        String arn = arns + cluster + "/" + id;

        missed(owner, cluster, id);
        Map<String, Object> request = Map.of("cluster", cluster, "tasks", List.of(arn), "protectionEnabled", true);
        missing(owner.call("DescribeTasks", request), arn);
        missing(owner.call("GetTaskProtection", request), arn);
        missing(owner.call("UpdateTaskProtection", request), arns + id);
    }

    /** Every operation that names a task answers the id as that of a task that does not exist. */
    private static void missed(Caller caller, String cluster, String id) {
        String arn = "arn:aws:ecs:" + caller.region + ":" + caller.account + ":task/" + id;
        for (String action : List.of("DescribeTasks", "GetTaskProtection", "UpdateTaskProtection")) {
            missing(caller.call(action, Map.of("cluster", cluster, "tasks", List.of(id), "protectionEnabled", true)),
                    arn);
        }
        caller.call("StopTask", Map.of("cluster", cluster, "task", id)).statusCode(400)
                .body("__type", containsString("InvalidParameterException"))
                .body("message", equalTo("The referenced task was not found"));
        caller.call("ExecuteCommand", Map.of("cluster", cluster, "task", id, "command", "ls", "interactive", true))
                .statusCode(400).body("__type", containsString("InvalidParameterException"))
                .body("message", equalTo("The specified task was not found. Specify a valid task ID and try again."));
    }

    private static void missing(ValidatableResponse response, String arn) {
        response.statusCode(200).body("failures.arn", contains(arn)).body("failures.reason", contains("MISSING"))
                .body("findAll { it.key != 'failures' }.values().flatten()", empty());
    }

    private static void refused(Caller caller, String cluster, String arn, String message) {
        caller.call("StopTask", Map.of("cluster", cluster, "task", arn)).statusCode(400)
                .body("__type", containsString("InvalidParameterException")).body("message", equalTo(message));
        caller.call("ExecuteCommand", Map.of("cluster", cluster, "task", arn, "command", "ls", "interactive", true))
                .statusCode(400)
                .body("__type", containsString("InvalidParameterException")).body("message", equalTo(message));
        caller.call("UpdateTaskProtection", Map.of("cluster", cluster, "tasks", List.of(arn), "protectionEnabled",
                true)).statusCode(400)
                .body("__type", containsString("InvalidParameterException")).body("message", equalTo(message));
    }

    private void untouched(String cluster, String task) {
        owner.call("DescribeTasks", Map.of("cluster", cluster, "tasks", List.of(task))).statusCode(200)
                .body("tasks.desiredStatus", contains("RUNNING"));
        owner.call("GetTaskProtection", Map.of("cluster", cluster, "tasks", List.of(task))).statusCode(200)
                .body("protectedTasks.protectionEnabled", contains(false));
    }

    private String cluster(Caller caller, String name) {
        return EcsRequests.cluster(cleanup, caller.authorization(), name);
    }

    private String run(Caller caller, String cluster) {
        EcsRequests.taskDefinition(caller.authorization(), "lookup");
        String instance = caller.call("RegisterContainerInstance", Map.of("cluster", cluster)).statusCode(200)
                .extract().path("containerInstance.containerInstanceArn");
        cleanup.register(() -> caller.call("DeregisterContainerInstance",
                Map.of("cluster", cluster, "containerInstance", instance, "force", true)));
        String task = caller.call("RunTask", Map.of("cluster", cluster, "taskDefinition", "lookup")).statusCode(200)
                .extract().path("tasks[0].taskArn");
        cleanup.register(() -> caller.call("StopTask", Map.of("cluster", cluster, "task", task)));
        return task;
    }

    private static String unique() {
        return "lookup-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String id(String arn) {
        return arn.substring(arn.lastIndexOf('/') + 1);
    }

    private static String clusterArn(Caller caller, String name) {
        return "arn:aws:ecs:" + caller.region + ":" + caller.account + ":cluster/" + name;
    }

    private record Caller(String account, String region) {

        private String authorization() {
            return auth(account, region, "ecs");
        }

        private ValidatableResponse call(String action, Map<String, ?> body) {
            return EcsRequests.ecs(authorization(), action, body);
        }
    }
}

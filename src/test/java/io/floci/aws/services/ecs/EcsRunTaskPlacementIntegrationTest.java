package io.floci.aws.services.ecs;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** RunTask places EC2 tasks on the cluster's registered container instances, as ECS's scheduler does. */
@QuarkusTest
class EcsRunTaskPlacementIntegrationTest {

    private static final String TARGET = "AmazonEC2ContainerServiceV20141113.";
    private static final String SUBNET = Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000");

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response call(String action, String body) {
        return call(action, body, 200);
    }

    private static Response call(String action, String body, int expectedStatus) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", TARGET + action)
                .body(body)
                .when().post("/")
                .then().statusCode(expectedStatus)
                .extract().response();
    }

    private static String registerInstance(String cluster, String architecture, int memory) {
        return registerInstance(cluster, architecture, 4096, memory);
    }

    private static String registerInstance(String cluster, String architecture, int cpu, int memory) {
        return call("RegisterContainerInstance", """
                {"cluster": "%s",
                 "attributes": [{"name": "ecs.cpu-architecture", "value": "%s"}],
                 "totalResources": [
                   {"name": "CPU", "type": "INTEGER", "integerValue": %d},
                   {"name": "MEMORY", "type": "INTEGER", "integerValue": %d}]}
                """.formatted(cluster, architecture, cpu, memory))
                .path("containerInstance.containerInstanceArn");
    }

    private static void setUpCluster(String cluster) {
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}");
        call("CreateCapacityProvider", """
                {"name": "%s-capacity", "autoScalingGroupProvider": {"autoScalingGroupArn":
                 "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/%s"}}
                """.formatted(cluster, cluster));
        call("PutClusterCapacityProviders", """
                {"cluster": "%s", "capacityProviders": ["%s-capacity"], "defaultCapacityProviderStrategy": []}
                """.formatted(cluster, cluster));
        call("RegisterTaskDefinition", """
                {"family": "%s", "requiresCompatibilities": ["EC2"], "networkMode": "bridge",
                 "containerDefinitions": [{"name": "app", "image": "app:1", "cpu": 64, "memoryReservation": 128}]}
                """.formatted(cluster));
    }

    private static Response runTask(String cluster, String extra) {
        return call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s", "count": 1,
                 "capacityProviderStrategy": [{"capacityProvider": "%s-capacity", "weight": 1}]%s}
                """.formatted(cluster, cluster, cluster, extra));
    }

    @Test
    void runTaskWithACapacityProviderPlacesOnTheInstanceItsMemberOfConstraintNames() {
        String cluster = "runtask-placement-arch";
        setUpCluster(cluster);
        String x86 = registerInstance(cluster, "x86_64", 8192);
        String arm = registerInstance(cluster, "arm64", 8192);

        Response run = runTask(cluster, """
                , "placementConstraints": [{"type": "memberOf", "expression": "attribute:ecs.cpu-architecture == arm64"}]""");

        run.then().body("tasks", hasSize(1))
                .body("tasks[0].containerInstanceArn", equalTo(arm))
                .body("tasks[0].capacityProviderName", equalTo(cluster + "-capacity"))
                .body("tasks[0].attributes.find { it.name == 'ecs.cpu-architecture' }.value", equalTo("arm64"));
        String taskArn = run.path("tasks[0].taskArn");
        call("DescribeTasks", "{\"cluster\":\"" + cluster + "\",\"tasks\":[\"" + taskArn + "\"]}")
                .then().body("tasks[0].containerInstanceArn", equalTo(arm));
        call("ListTasks", "{\"cluster\":\"" + cluster + "\",\"containerInstance\":\"" + arm + "\"}")
                .then().body("taskArns", equalTo(List.of(taskArn)));
        Response described = call("DescribeContainerInstances",
                "{\"cluster\":\"" + cluster + "\",\"containerInstances\":[\"" + arm + "\",\"" + x86 + "\"]}");
        described.then()
                .body("containerInstances.find { it.containerInstanceArn == '" + arm + "' }.runningTasksCount",
                        equalTo(1))
                .body("containerInstances.find { it.containerInstanceArn == '" + arm + "' }"
                        + ".remainingResources.find { it.name == 'MEMORY' }.integerValue", equalTo(8192 - 128))
                .body("containerInstances.find { it.containerInstanceArn == '" + arm + "' }"
                        + ".remainingResources.find { it.name == 'CPU' }.integerValue", equalTo(4096 - 64))
                .body("containerInstances.find { it.containerInstanceArn == '" + x86 + "' }.runningTasksCount",
                        equalTo(0));
    }

    @Test
    void distinctInstancePlacesEachTaskOfTheGroupOnItsOwnInstance() {
        String cluster = "runtask-placement-distinct";
        setUpCluster(cluster);
        String first = registerInstance(cluster, "arm64", 8192);
        String second = registerInstance(cluster, "arm64", 8192);

        Response run = call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s", "count": 3, "group": "workers",
                 "capacityProviderStrategy": [{"capacityProvider": "%s-capacity", "weight": 1}],
                 "placementConstraints": [{"type": "distinctInstance"}]}
                """.formatted(cluster, cluster, cluster));

        run.then().body("tasks", hasSize(2))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("ATTRIBUTE"))
                .body("failures[0].detail", equalTo("distinctInstance constraint unsatisfied"));
        List<String> placed = run.path("tasks.containerInstanceArn");
        assertEquals(Set.of(first, second), Set.copyOf(placed));
    }

    @Test
    void ec2LaunchTypeRunTaskPlacesOnARegisteredInstance() {
        String cluster = "runtask-placement-ec2";
        setUpCluster(cluster);
        String instance = registerInstance(cluster, "arm64", 8192);

        call("RunTask", "{\"cluster\":\"" + cluster + "\",\"taskDefinition\":\"" + cluster
                + "\",\"launchType\":\"EC2\"}")
                .then().body("tasks.containerInstanceArn", hasItem(instance));
    }

    @Test
    void partialSuccessPlacesWhatFitsAndReportsTheRest() {
        String cluster = "runtask-placement-partial";
        setUpCluster(cluster);
        String first = registerInstance(cluster, "arm64", 64, 128);
        String second = registerInstance(cluster, "arm64", 64, 128);

        Response run = call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s", "count": 3, "launchType": "EC2"}
                """.formatted(cluster, cluster));
        run.then().body("tasks", hasSize(2))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("RESOURCE:CPU"));
        assertEquals(Set.of(first, second), Set.copyOf(run.path("tasks.containerInstanceArn")));

        call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s", "launchType": "EC2"}
                """.formatted(cluster, cluster))
                .then().body("tasks", hasSize(0))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("RESOURCE:CPU"));
        call("ListTasks", "{\"cluster\":\"" + cluster + "\"}")
                .then().body("taskArns", hasSize(2));
    }

    @Test
    void anUnsatisfiedMemberOfConstraintFailsWithoutCreatingATask() {
        String cluster = "runtask-placement-unsatisfied";
        setUpCluster(cluster);
        registerInstance(cluster, "x86_64", 8192);

        runTask(cluster, """
                , "placementConstraints": [{"type": "memberOf", "expression": "attribute:ecs.cpu-architecture == arm64"}]""")
                .then().body("tasks", hasSize(0))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("ATTRIBUTE"))
                .body("failures[0].detail", equalTo("memberOf constraint unsatisfied"));
        call("ListTasks", "{\"cluster\":\"" + cluster + "\"}")
                .then().body("taskArns", hasSize(0));

        runTask(cluster, """
                , "placementConstraints": [{"type": "memberOf", "expression": "task:group == web"}]""")
                .then().body("tasks", hasSize(0))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("ATTRIBUTE"))
                .body("failures[0].detail", equalTo("memberOf constraint unsatisfied"));
    }

    @Test
    void aTaskWhoseArchitectureTheInstanceDoesNotHaveFailsWithoutATask() {
        String cluster = "runtask-placement-arm64";
        setUpCluster(cluster);
        registerInstance(cluster, "x86_64", 8192);
        call("RegisterTaskDefinition", """
                {"family": "%s-arm", "requiresCompatibilities": ["EC2"], "networkMode": "bridge",
                 "runtimePlatform": {"cpuArchitecture": "ARM64", "operatingSystemFamily": "LINUX"},
                 "containerDefinitions": [{"name": "app", "image": "app:1", "cpu": 64, "memoryReservation": 128}]}
                """.formatted(cluster));

        call("RunTask", "{\"cluster\":\"" + cluster + "\",\"taskDefinition\":\"" + cluster
                + "-arm\",\"launchType\":\"EC2\"}")
                .then().body("tasks", hasSize(0))
                .body("failures[0].reason", equalTo("ATTRIBUTE"));
    }

    @Test
    void aDisconnectedInstanceIsNotEligible() {
        String cluster = "runtask-placement-disconnected";
        setUpCluster(cluster);
        String instance = registerInstance(cluster, "arm64", 8192);
        call("DeregisterContainerInstance", "{\"cluster\":\"" + cluster
                + "\",\"containerInstance\":\"" + instance + "\"}");
        call("UpdateContainerInstancesState", "{\"cluster\":\"" + cluster + "\",\"containerInstances\":[\""
                + instance + "\"],\"status\":\"ACTIVE\"}");

        call("RunTask", "{\"cluster\":\"" + cluster + "\",\"taskDefinition\":\"" + cluster
                + "\",\"launchType\":\"EC2\"}")
                .then().body("tasks", hasSize(0))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("AGENT"));
    }

    @Test
    void anUnsupportedMemberOfExpressionIsRefusedOnAPopulatedCluster() {
        String cluster = "runtask-placement-invalid";
        setUpCluster(cluster);
        registerInstance(cluster, "arm64", 8192);

        call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s",
                 "capacityProviderStrategy": [{"capacityProvider": "%s-capacity", "weight": 1}],
                 "placementConstraints": [{"type": "memberOf", "expression": "attribute:x == )"}]}
                """.formatted(cluster, cluster, cluster), 400)
                .then().body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void anEmptyClusterAndFargateKeepTheirHostlessLaunch() {
        String cluster = "runtask-placement-empty";
        setUpCluster(cluster);
        runTask(cluster, """
                , "placementConstraints": [{"type": "memberOf", "expression": "attribute:x == )"}]""")
                .then().body("tasks", hasSize(1))
                .body("tasks[0].lastStatus", equalTo("PENDING"))
                .body("tasks[0].containerInstanceArn", equalTo(null))
                .body("failures", hasSize(0));

        registerInstance(cluster, "arm64", 8192);
        call("RegisterTaskDefinition", """
                {"family": "%s-fargate", "requiresCompatibilities": ["FARGATE"], "networkMode": "awsvpc",
                 "cpu": "256", "memory": "512",
                 "containerDefinitions": [{"name": "app", "image": "app:1"}]}
                """.formatted(cluster));
        call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s-fargate", "launchType": "FARGATE",
                 "networkConfiguration": {"awsvpcConfiguration": {"subnets": ["%s"]}},
                 "placementConstraints": [{"type": "memberOf", "expression": "attribute:x == )"}]}
                """.formatted(cluster, cluster, SUBNET))
                .then().body("tasks", hasSize(1))
                .body("tasks[0].lastStatus", equalTo("PROVISIONING"))
                .body("tasks[0].containerInstanceArn", equalTo(null))
                .body("failures", hasSize(0));
    }

    @Test
    void aMalformedMemberOfExpressionIsStoredAtRegistrationAndRefusedWhenTheTaskIsPlaced() {
        String cluster = "runtask-placement-deferred";
        setUpCluster(cluster);
        registerInstance(cluster, "arm64", 8192);

        call("RegisterTaskDefinition", """
                {"family": "%s-bad-td", "requiresCompatibilities": ["EC2"], "networkMode": "bridge",
                 "placementConstraints": [{"type": "memberOf", "expression": "attribute:x == )"}],
                 "containerDefinitions": [{"name": "app", "image": "app:1"}]}
                """.formatted(cluster))
                .then().statusCode(200);
        call("RunTask", "{\"cluster\":\"" + cluster + "\",\"taskDefinition\":\"" + cluster
                + "-bad-td\",\"launchType\":\"EC2\"}", 400)
                .then().body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void aScalarPlacementConstraintIsOnlyRejectedWhenPlacementApplies() {
        String cluster = "runtask-placement-scalar";
        setUpCluster(cluster);
        call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s", "launchType": "EC2",
                 "placementConstraints": ["invalid"]}
                """.formatted(cluster, cluster))
                .then().statusCode(200)
                .body("tasks", hasSize(1))
                .body("tasks[0].containerInstanceArn", equalTo(null));

        call("RegisterTaskDefinition", """
                {"family": "%s-fargate", "requiresCompatibilities": ["FARGATE"], "networkMode": "awsvpc",
                 "cpu": "256", "memory": "512",
                 "containerDefinitions": [{"name": "app", "image": "app:1"}]}
                """.formatted(cluster)).then().statusCode(200);
        call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s-fargate", "launchType": "FARGATE",
                 "networkConfiguration": {"awsvpcConfiguration": {"subnets": ["%s"]}},
                 "placementConstraints": ["invalid"]}
                """.formatted(cluster, cluster, SUBNET))
                .then().statusCode(200)
                .body("tasks", hasSize(1))
                .body("tasks[0].containerInstanceArn", equalTo(null));

        registerInstance(cluster, "arm64", 8192);
        call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s", "launchType": "EC2",
                 "placementConstraints": ["invalid"]}
                """.formatted(cluster, cluster), 400)
                .then().body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void startTaskKeepsTasksOnNamedInstancesAndReportsMissingInstances() {
        String cluster = "runtask-placement-start-missing";
        setUpCluster(cluster);
        String instance = registerInstance(cluster, "arm64", 64, 128);

        call("StartTask", """
                {"cluster": "%s", "taskDefinition": "%s",
                 "containerInstances": ["%s", "no-such-instance"]}
                """.formatted(cluster, cluster, instance))
                .then().statusCode(200)
                .body("tasks", hasSize(1))
                .body("tasks[0].containerInstanceArn", equalTo(instance))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("MISSING"));
    }

    @Test
    void aMinimalRegistrationGetsAgentCapabilitiesSoAnAwsvpcTaskPlaces() {
        String cluster = "runtask-placement-capabilities";
        setUpCluster(cluster);
        String instance = registerInstance(cluster, "arm64", 8192);
        registerAwsvpcTaskDefinition(cluster);

        call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s-awsvpc", "launchType": "EC2",
                 "networkConfiguration": {"awsvpcConfiguration": {"subnets": ["%s"]}}}
                """.formatted(cluster, cluster, SUBNET))
                .then().statusCode(200)
                .body("tasks", hasSize(1))
                .body("tasks[0].containerInstanceArn", equalTo(instance))
                .body("tasks[0].lastStatus", equalTo("PROVISIONING"));
    }

    @Test
    void explicitCapabilityAdvertisementIsNotAugmentedWithDefaults() {
        String cluster = "runtask-placement-explicit-capabilities";
        setUpCluster(cluster);
        call("RegisterContainerInstance", """
                {"cluster": "%s",
                 "attributes": [{"name": "ecs.cpu-architecture", "value": "arm64"},
                                {"name": "com.amazonaws.ecs.capability.docker-remote-api.1.18"}],
                 "totalResources": [{"name": "CPU", "type": "INTEGER", "integerValue": 8192},
                                    {"name": "MEMORY", "type": "INTEGER", "integerValue": 16384}]}
                """.formatted(cluster)).then().statusCode(200);
        registerAwsvpcTaskDefinition(cluster + "-explicit");

        call("RunTask", """
                {"cluster": "%s", "taskDefinition": "%s-explicit-awsvpc", "launchType": "EC2",
                 "networkConfiguration": {"awsvpcConfiguration": {"subnets": ["%s"]}}}
                """.formatted(cluster, cluster, SUBNET))
                .then().statusCode(200)
                .body("tasks", hasSize(0))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("ATTRIBUTE"));
    }

    private static void registerAwsvpcTaskDefinition(String familyPrefix) {
        call("RegisterTaskDefinition", """
                {"family": "%s-awsvpc", "requiresCompatibilities": ["EC2"], "networkMode": "awsvpc",
                 "taskRoleArn": "arn:aws:iam::000000000000:role/task",
                 "executionRoleArn": "arn:aws:iam::000000000000:role/execution",
                 "runtimePlatform": {"cpuArchitecture": "ARM64", "operatingSystemFamily": "LINUX"},
                 "containerDefinitions": [{"name": "app",
                   "image": "000000000000.dkr.ecr.us-east-1.amazonaws.com/app:1",
                   "cpu": 64, "memoryReservation": 128,
                   "logConfiguration": {"logDriver": "awslogs", "options": {
                     "awslogs-group": "test", "awslogs-region": "us-east-1",
                     "awslogs-stream-prefix": "test"}}}]}
                """.formatted(familyPrefix)).then().statusCode(200);
    }
}

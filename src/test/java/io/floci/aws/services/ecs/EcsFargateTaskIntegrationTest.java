package io.floci.aws.services.ecs;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static io.floci.aws.testing.Ec2Requests.ec2;
import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RunTask and DescribeTasks for the Fargate launch type: the members an SDK client, a waiter or
 * the CLI reads off a task, and the placement rules that decide whether a task runs on FARGATE or
 * FARGATE_SPOT.
 */
@QuarkusTest
class EcsFargateTaskIntegrationTest {

    private static final String TARGET = "AmazonEC2ContainerServiceV20141113.";
    private static final String CT = "application/x-amz-json-1.1";
    private static final String CLUSTER = "fargate-task-cluster";
    private static final String SUBNET = Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000");
    private static final String NETWORK =
            "\"networkConfiguration\":{\"awsvpcConfiguration\":{\"subnets\":[\"" + SUBNET + "\"]}}";

    @Inject
    EcsService ecsService;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response call(String action, String body, int expectedStatus) {
        return given().contentType(CT).header("X-Amz-Target", TARGET + action)
                .body(body)
                .when().post("/")
                .then().statusCode(expectedStatus)
                .extract().response();
    }

    private static String seed(String family) {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);
        call("RegisterTaskDefinition", "{\"family\":\"" + family + "\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}", 200);
        return family;
    }

    private static Response runTask(String family, String extraMembers) {
        return call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family + "\","
                + "\"launchType\":\"FARGATE\"," + NETWORK + extraMembers + "}", 200);
    }

    private static Response describe(String taskArn) {
        return call("DescribeTasks", "{\"cluster\":\"" + CLUSTER + "\",\"tasks\":[\"" + taskArn + "\"]}", 200);
    }

    @Test
    void runTaskReportsThePlatformAndConnectivityMembersOfAFargateTask() {
        String family = seed("fargate-task-platform");
        String taskArn = runTask(family, "").jsonPath().getString("tasks[0].taskArn");
        Response response = awaitLastStatus(() -> describe(taskArn),
                r -> r.jsonPath().getString("tasks[0].lastStatus"), Duration.ofSeconds(10), "RUNNING");

        response.then()
                .body("tasks", hasSize(1))
                .body("tasks[0].launchType", equalTo("FARGATE"))
                .body("tasks[0].platformVersion", equalTo("1.4.0"))
                .body("tasks[0].platformFamily", equalTo("Linux"))
                .body("tasks[0].connectivity", equalTo("CONNECTED"))
                .body("tasks[0].healthStatus", equalTo("UNKNOWN"))
                .body("tasks[0].enableExecuteCommand", equalTo(false))
                .body("tasks[0].ephemeralStorage.sizeInGiB", equalTo(20))
                .body("tasks[0].group", equalTo("family:" + family))
                .body("tasks[0].cpu", equalTo("256"))
                .body("tasks[0].memory", equalTo("512"))
                .body("tasks[0].attributes[0].name", equalTo("ecs.cpu-architecture"));
        assertTrue(response.jsonPath().getLong("tasks[0].version") >= 1, "version must be reported");
        assertTrue(response.jsonPath().getDouble("tasks[0].connectivityAt") > 0,
                "connectivityAt must be reported");
    }

    @Test
    void runTaskGivesAnAwsvpcTaskItsOwnEni() {
        String family = seed("fargate-task-eni");
        String taskArn = runTask(family, "").jsonPath().getString("tasks[0].taskArn");
        Response response = awaitLastStatus(() -> describe(taskArn),
                r -> r.jsonPath().getString("tasks[0].lastStatus"), Duration.ofSeconds(10), "RUNNING");

        // The ENI is what a client waits on to find a Fargate task's address, so it is reported
        // whether or not security-group enforcement is on and whether or not Docker is in play.
        response.then()
                .body("tasks[0].attachments", hasSize(1))
                .body("tasks[0].attachments[0].type", equalTo("ElasticNetworkInterface"))
                .body("tasks[0].attachments[0].status", equalTo("ATTACHED"))
                .body("tasks[0].availabilityZone", equalTo("us-east-1a"));

        String eniId = attachmentDetail(response, "networkInterfaceId");
        String privateIp = attachmentDetail(response, "privateIPv4Address");
        assertTrue(eniId != null && eniId.startsWith("eni-"), "the task must report its ENI id");
        assertTrue(privateIp != null && !privateIp.isBlank(), "the task must report a private address");
        assertEquals(SUBNET, attachmentDetail(response, "subnetId"));

        // The ENI is a real one in EC2, in the subnet the task asked for, and the running task
        // holds it: DescribeNetworkInterfaces reports an interface that is not attached as
        // available and one that is as in-use, and a task's is not free for a caller to take.
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DescribeNetworkInterfaces")
                .formParam("Version", "2016-11-15")
                .formParam("NetworkInterfaceId.1", eniId)
                .when().post("/")
                .then().statusCode(200)
                .body(containsString(SUBNET))
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.status",
                        equalTo("in-use"))
                // No attachment is reported: every member of one names an instance, and a Fargate
                // task has none in the account.
                .body(not(containsString("<attachment>")));

        call("StopTask", "{\"cluster\":\"" + CLUSTER + "\",\"task\":\"" + taskArn + "\"}", 200)
                .then().body("task.attachments[0].status", equalTo("DELETED"));

        // Stopping the task releases the interface rather than leaving it behind in the account.
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DescribeNetworkInterfaces")
                .formParam("Version", "2016-11-15")
                .formParam("NetworkInterfaceId.1", eniId)
                .when().post("/")
                .then().statusCode(400)
                .body(containsString("InvalidNetworkInterfaceID.NotFound"));
    }

    @Test
    void anAwsvpcTasksEniCanBeNeitherAttachedToNorLaunchedWithAnInstance() {
        // AWS: a requester-managed interface cannot be attached, nor specified when launching an
        // instance (EC2 user guide, Requester-managed network interfaces). The guide names no error
        // code; InvalidNetworkInterface.InUse is Floci's existing one for an interface in use.
        String family = seed("fargate-task-eni-taken");
        Response task = runTask(family, "");
        String eniId = attachmentDetail(task, "networkInterfaceId");
        String instanceId = ec2("RunInstances", "test", "us-east-1")
                .formParam("ImageId", "ami-1234567890abcdef0")
                .formParam("InstanceType", "t3.micro")
                .formParam("MinCount", "1")
                .formParam("MaxCount", "1")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        // A mock launch finishes on the next read; AttachNetworkInterface needs it running.
        ec2("DescribeInstances", "test", "us-east-1").formParam("InstanceId.1", instanceId)
                .when().post("/").then().statusCode(200);

        ec2("AttachNetworkInterface", "test", "us-east-1")
                .formParam("NetworkInterfaceId", eniId)
                .formParam("InstanceId", instanceId)
                .formParam("DeviceIndex", "1")
                .when().post("/")
                .then().statusCode(400)
                .body(containsString("InvalidNetworkInterface.InUse"));
        ec2("RunInstances", "test", "us-east-1")
                .formParam("ImageId", "ami-1234567890abcdef0")
                .formParam("InstanceType", "t3.micro")
                .formParam("MinCount", "1")
                .formParam("MaxCount", "1")
                .formParam("NetworkInterface.1.NetworkInterfaceId", eniId)
                .formParam("NetworkInterface.1.DeviceIndex", "0")
                .when().post("/")
                .then().statusCode(400)
                .body(containsString("InvalidNetworkInterface.InUse"));

        // Still the task's: nothing attached it, and stopping the task still releases it.
        ec2("DescribeNetworkInterfaces", "test", "us-east-1").formParam("NetworkInterfaceId.1", eniId)
                .when().post("/")
                .then().statusCode(200)
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.status", equalTo("in-use"))
                .body(not(containsString("<attachment>")));
        call("StopTask", "{\"cluster\":\"" + CLUSTER + "\",\"task\":\""
                + task.jsonPath().getString("tasks[0].taskArn") + "\"}", 200);
        ec2("DescribeNetworkInterfaces", "test", "us-east-1").formParam("NetworkInterfaceId.1", eniId)
                .when().post("/")
                .then().statusCode(400)
                .body(containsString("InvalidNetworkInterfaceID.NotFound"));
        ec2("TerminateInstances", "test", "us-east-1").formParam("InstanceId.1", instanceId)
                .when().post("/").then().statusCode(200);
    }

    private static String attachmentDetail(Response response, String name) {
        List<String> values = response.jsonPath()
                .getList("tasks[0].attachments[0].details.findAll { it.name == '" + name + "' }.value");
        return values.isEmpty() ? null : values.getFirst();
    }

    @Test
    void runTaskRejectsASubnetThatDoesNotExist() {
        String family = seed("fargate-task-bad-subnet");
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\",\"networkConfiguration\":{\"awsvpcConfiguration\":"
                + "{\"subnets\":[\"subnet-does-not-exist\"]}}}", 400)
                .then().body("message", containsString("subnet-does-not-exist"));
    }

    @Test
    void runTaskResolvesTheLatestPlatformVersionToAConcreteOne() {
        String family = seed("fargate-task-latest");
        runTask(family, ",\"platformVersion\":\"LATEST\"").then()
                .body("tasks[0].platformVersion", equalTo("1.4.0"));
        runTask(family, ",\"platformVersion\":\"1.3.0\"").then()
                .body("tasks[0].platformVersion", equalTo("1.3.0"));
    }

    @Test
    void runTaskEchoesTheOverridesItWasGiven() {
        String family = seed("fargate-task-overrides");
        runTask(family, ",\"overrides\":{\"cpu\":\"512\",\"memory\":\"1024\","
                + "\"ephemeralStorage\":{\"sizeInGiB\":40},"
                + "\"containerOverrides\":[{\"name\":\"app\",\"command\":[\"sleep\",\"1\"],"
                + "\"environment\":[{\"name\":\"MODE\",\"value\":\"test\"}]}]}").then()
                .body("tasks[0].cpu", equalTo("512"))
                .body("tasks[0].memory", equalTo("1024"))
                .body("tasks[0].ephemeralStorage.sizeInGiB", equalTo(40))
                .body("tasks[0].overrides.cpu", equalTo("512"))
                .body("tasks[0].overrides.ephemeralStorage.sizeInGiB", equalTo(40))
                .body("tasks[0].overrides.containerOverrides[0].name", equalTo("app"))
                .body("tasks[0].overrides.containerOverrides[0].command[0]", equalTo("sleep"))
                .body("tasks[0].overrides.containerOverrides[0].environment[0].name", equalTo("MODE"));
    }

    @Test
    void runTaskCarriesEnableExecuteCommandAndTags() {
        String family = seed("fargate-task-exec");
        runTask(family, ",\"enableExecuteCommand\":true,\"tags\":[{\"key\":\"owner\",\"value\":\"platform\"}]")
                .then()
                .body("tasks[0].enableExecuteCommand", equalTo(true))
                .body("tasks[0].tags[0].key", equalTo("owner"))
                .body("tasks[0].tags[0].value", equalTo("platform"));
    }

    @Test
    void stopTaskReportsTheStopCodeAndAdvancesTheVersion() {
        String family = seed("fargate-task-stop");
        String taskArn = runTask(family, "").jsonPath().getString("tasks[0].taskArn");
        Response launched = awaitLastStatus(() -> describe(taskArn),
                r -> r.jsonPath().getString("tasks[0].lastStatus"), Duration.ofSeconds(10), "RUNNING");
        long versionWhenRunning = launched.jsonPath().getLong("tasks[0].version");

        call("StopTask", "{\"cluster\":\"" + CLUSTER + "\",\"task\":\"" + taskArn
                + "\",\"reason\":\"done\"}", 200).then()
                .body("task.stopCode", equalTo("UserInitiated"))
                .body("task.stoppedReason", equalTo("done"));

        Response described = call("DescribeTasks", "{\"cluster\":\"" + CLUSTER + "\",\"tasks\":[\""
                + taskArn + "\"]}", 200);
        described.then()
                .body("tasks[0].lastStatus", equalTo("STOPPED"))
                .body("tasks[0].stopCode", equalTo("UserInitiated"));
        assertTrue(described.jsonPath().getLong("tasks[0].version") > versionWhenRunning,
                "stopping a task must advance its version");
        assertTrue(described.jsonPath().getDouble("tasks[0].executionStoppedAt") > 0,
                "executionStoppedAt must be reported once the task has stopped");
    }

    @Test
    void runTaskPlacesThroughACapacityProviderStrategyByBaseThenWeight() {
        String family = seed("fargate-task-strategy");
        Response response = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"count\":5," + NETWORK + ",\"capacityProviderStrategy\":["
                + "{\"capacityProvider\":\"FARGATE\",\"base\":1,\"weight\":1},"
                + "{\"capacityProvider\":\"FARGATE_SPOT\",\"weight\":3}]}", 200);

        List<String> providers = response.jsonPath().getList("tasks.capacityProviderName");
        assertEquals(5, providers.size());
        assertEquals(2, providers.stream().filter("FARGATE"::equals).count(),
                "one task for the base plus its quarter of the remaining four");
        assertEquals(3, providers.stream().filter("FARGATE_SPOT"::equals).count(),
                "three quarters of the remaining four");
        // A task reports both the provider it was placed through and the launch type that
        // provider resolves to, unlike a service, which reports only one of the two.
        response.then().body("tasks[0].launchType", equalTo("FARGATE"));
    }

    @Test
    void runTaskRejectsALaunchTypeAndACapacityProviderStrategyTogether() {
        String family = seed("fargate-task-both");
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\"," + NETWORK + ",\"capacityProviderStrategy\":"
                + "[{\"capacityProvider\":\"FARGATE_SPOT\",\"weight\":1}]}", 400)
                .then().body("message", containsString("cannot specify both"));
    }

    @Test
    void runTaskRejectsAnUnknownCapacityProvider() {
        String family = seed("fargate-task-unknown-provider");
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family + "\","
                + NETWORK + ",\"capacityProviderStrategy\":"
                + "[{\"capacityProvider\":\"NOT_A_PROVIDER\",\"weight\":1}]}", 400)
                .then().body("message", containsString("NOT_A_PROVIDER"));
    }

    @Test
    void runTaskRejectsAnAwsvpcTaskWithNoNetworkConfiguration() {
        String family = seed("fargate-task-no-network");
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\"}", 400)
                .then().body("message", containsString("Network Configuration must be provided"));
    }

    @Test
    void createServiceReportsThePlatformAndExecCommandMembers() {
        String family = seed("fargate-service-members");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"fargate-members-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,\"launchType\":\"FARGATE\","
                + NETWORK + ",\"platformVersion\":\"LATEST\",\"enableExecuteCommand\":true,"
                + "\"enableECSManagedTags\":true,\"propagateTags\":\"SERVICE\","
                + "\"healthCheckGracePeriodSeconds\":30,"
                + "\"deploymentConfiguration\":{\"maximumPercent\":200,\"minimumHealthyPercent\":100}}", 200)
                .then()
                .body("service.platformVersion", equalTo("LATEST"))
                .body("service.platformFamily", equalTo("Linux"))
                .body("service.enableExecuteCommand", equalTo(true))
                .body("service.enableECSManagedTags", equalTo(true))
                .body("service.propagateTags", equalTo("SERVICE"))
                .body("service.healthCheckGracePeriodSeconds", equalTo(30))
                .body("service.deploymentConfiguration.maximumPercent", equalTo(200))
                .body("service.deploymentConfiguration.minimumHealthyPercent", equalTo(100));

        call("DescribeServices", "{\"cluster\":\"" + CLUSTER
                + "\",\"services\":[\"fargate-members-svc\"]}", 200)
                .then()
                .body("services[0].platformVersion", equalTo("LATEST"))
                .body("services[0].enableExecuteCommand", equalTo(true))
                .body("services[0].deploymentConfiguration.minimumHealthyPercent", equalTo(100));
    }

    @Test
    void updateServiceKeepsUnspecifiedDeploymentConfigurationMembers() {
        String family = seed("fargate-config-update");
        String serviceName = "fargate-config-update-svc";
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"" + serviceName + "\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,\"launchType\":\"FARGATE\","
                + NETWORK + ",\"deploymentConfiguration\":{\"maximumPercent\":150,"
                + "\"minimumHealthyPercent\":50,\"deploymentCircuitBreaker\":{\"enable\":true,"
                + "\"rollback\":true},\"alarms\":{\"alarmNames\":[\"deployment-alarm\"],"
                + "\"enable\":true,\"rollback\":false}}}", 200);

        call("UpdateService", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"" + serviceName + "\","
                + "\"deploymentConfiguration\":{\"maximumPercent\":175,\"minimumHealthyPercent\":25}}", 200)
                .then()
                .body("service.deploymentConfiguration.maximumPercent", equalTo(175))
                .body("service.deploymentConfiguration.minimumHealthyPercent", equalTo(25))
                .body("service.deploymentConfiguration.deploymentCircuitBreaker.enable", equalTo(true))
                .body("service.deploymentConfiguration.deploymentCircuitBreaker.rollback", equalTo(true))
                .body("service.deploymentConfiguration.alarms.alarmNames[0]", equalTo("deployment-alarm"));

        call("DescribeServices", "{\"cluster\":\"" + CLUSTER + "\",\"services\":[\"" + serviceName + "\"]}", 200)
                .then()
                .body("services[0].deploymentConfiguration.deploymentCircuitBreaker.enable", equalTo(true))
                .body("services[0].deploymentConfiguration.alarms.enable", equalTo(true));

        call("UpdateService", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"" + serviceName + "\","
                + "\"deploymentConfiguration\":{\"deploymentCircuitBreaker\":{}}}", 200)
                .then()
                .body("service.deploymentConfiguration.deploymentCircuitBreaker", nullValue())
                .body("service.deploymentConfiguration.maximumPercent", equalTo(175))
                .body("service.deploymentConfiguration.alarms.alarmNames[0]", equalTo("deployment-alarm"));
    }

    @Test
    void createServiceOnACapacityProviderStrategyStartsTasksAndReportsTheProvider() {
        String family = seed("fargate-service-strategy");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"fargate-spot-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":2," + NETWORK + ","
                + "\"capacityProviderStrategy\":[{\"capacityProvider\":\"FARGATE_SPOT\",\"weight\":1}]}", 200)
                .then()
                .body("service.capacityProviderStrategy[0].capacityProvider", equalTo("FARGATE_SPOT"))
                .body("service.capacityProviderStrategy[0].weight", equalTo(1))
                .body("service.launchType", nullValue());

        ecsService.reconcileServices();
        ecsService.reconcileServices();
        call("DescribeServices", "{\"cluster\":\"" + CLUSTER
                + "\",\"services\":[\"fargate-spot-svc\"]}", 200)
                .then()
                .body("services[0].runningCount", equalTo(2))
                .body("services[0].pendingCount", equalTo(0))
                .body("services[0].launchType", nullValue());
        List<String> taskArns = call("ListTasks", "{\"cluster\":\"" + CLUSTER
                + "\",\"serviceName\":\"fargate-spot-svc\"}", 200).path("taskArns");
        assertEquals(2, taskArns.size());
        call("DescribeTasks", "{\"cluster\":\"" + CLUSTER + "\",\"tasks\":[\""
                + String.join("\",\"", taskArns) + "\"]}", 200)
                .then()
                .body("tasks.capacityProviderName", equalTo(List.of("FARGATE_SPOT", "FARGATE_SPOT")))
                .body("tasks.launchType", equalTo(List.of("FARGATE", "FARGATE")))
                .body("tasks.lastStatus", equalTo(List.of("RUNNING", "RUNNING")));
    }
}

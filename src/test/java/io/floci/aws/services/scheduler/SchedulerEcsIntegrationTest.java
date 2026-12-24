package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.EcsRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.ROLE_ARN;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.atExpression;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class SchedulerEcsIntegrationTest {

    private static final String ECS_TARGET_PREFIX = "AmazonEC2ContainerServiceV20141113.";
    private static final String DEFAULT_ACCOUNT = "000000000000";

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    EmulatorConfig config;

    @Inject
    EcsService ecsService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private SchedulerTestHarness harness;
    private final List<String> clusters = new ArrayList<>();
    private final List<String> taskDefinitions = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createHarness() {
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
    }

    @AfterEach
    void cleanUp() {
        harness.cleanUp();
        for (String cluster : clusters) {
            for (String taskArn : ecsService.listTasks(cluster, null, null, null, REGION)) {
                ecsService.stopTask(cluster, taskArn, "test teardown", REGION);
            }
            ecsService.deleteCluster(cluster, REGION);
        }
        for (String taskDefinition : taskDefinitions) {
            ecsService.deregisterTaskDefinition(taskDefinition, REGION);
            ecsService.deleteTaskDefinitions(List.of(taskDefinition), REGION);
        }
    }

    @Test
    void runsTheTaskWithTheInputAsOverrides() {
        String cluster = uniqueName("sched-ecs");
        String clusterArn = createCluster(cluster);
        String taskDefinitionArn = registerTaskDefinition(uniqueName("sched-ecs"));
        String scheduleName = uniqueName("ecs-input");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        createEcsSchedule(scheduleName, fireAt, clusterArn, taskDefinitionArn, "batch", """
                {"cpu":"256","containerOverrides":[{"name":"app","command":["echo","hi"],
                 "environment":[{"name":"SCHEDULE","value":"<aws.scheduler.schedule-arn>"}]}]}""");

        harness.dispatcherFor(scheduleName).tick(fireAt);

        String scheduleArn = schedulerService.getSchedule(scheduleName, null, REGION).getArn();
        describeTaskStartedBy(cluster, "chronos-schedule/" + scheduleName)
                .body("tasks[0].group", equalTo("batch"))
                .body("tasks[0].overrides.cpu", equalTo("256"))
                .body("tasks[0].overrides.containerOverrides[0].command", contains("echo", "hi"))
                .body("tasks[0].overrides.containerOverrides[0].environment[0].value", equalTo(scheduleArn));
    }

    @Test
    void runsTheTaskWithoutOverridesWhenThereIsNoInput() {
        String cluster = uniqueName("sched-ecs");
        String clusterArn = createCluster(cluster);
        String family = uniqueName("sched-ecs");
        String taskDefinitionArn = registerTaskDefinition(family);
        String scheduleName = uniqueName("ecs-no-input");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        createEcsSchedule(scheduleName, fireAt, clusterArn, taskDefinitionArn, null, null);

        harness.dispatcherFor(scheduleName).tick(fireAt);

        String startedBy = ("chronos-schedule/" + scheduleName).substring(0, 36);
        describeTaskStartedBy(cluster, startedBy)
                .body("tasks[0].group", equalTo("family:" + family))
                .body("tasks[0].overrides.cpu", nullValue())
                .body("tasks[0].overrides.containerOverrides[0].command", nullValue());
    }

    @Test
    void runsTheTaskInTheSchedulesAccountOnly() {
        String account = "000000000483";
        String authorization = auth(account, REGION, "ecs");
        String cluster = EcsRequests.cluster(cleanup, authorization);
        EcsRequests.taskDefinition(authorization, cluster);

        fireInto(account, cluster, DEFAULT_ACCOUNT);
        EcsRequests.ecs(authorization, "ListTasks", Map.of("cluster", cluster)).statusCode(200)
                .body("taskArns", empty());

        fireInto(account, cluster, account);
        String task = EcsRequests.ecs(authorization, "ListTasks", Map.of("cluster", cluster)).statusCode(200)
                .body("taskArns", hasSize(1)).extract().path("taskArns[0]");
        cleanup.register(() -> EcsRequests.ecs(authorization, "StopTask", Map.of("cluster", cluster, "task", task)));
    }

    /** Fires a schedule of {@code owner} once, whose target is {@code cluster} of {@code account}. */
    private void fireInto(String account, String cluster, String owner) {
        String arns = "arn:aws:ecs:" + REGION + ":" + account + ":";
        String scheduleName = uniqueName("ecs-account");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        requestEcsSchedule(given().header("Authorization", auth(owner, REGION, "scheduler")), scheduleName, fireAt,
                arns + "cluster/" + cluster, arns + "task-definition/" + cluster, null, null).statusCode(200);
        cleanup.register(() -> RequestScopes.runAs(owner, REGION,
                () -> schedulerService.deleteSchedule(scheduleName, null, REGION)));
        RequestScopes.callAs(owner, REGION, () -> harness.dispatcherFor(scheduleName)).tick(fireAt);
    }

    @Test
    void refusesAnInputThatIsNoTaskOverride() {
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

        requestEcsSchedule(given(), uniqueName("ecs-bad-input"), fireAt, "arn:aws:ecs:us-east-1:000000000000:cluster/c",
                "arn:aws:ecs:us-east-1:000000000000:task-definition/t", null, "{\"Cpu\":\"256\"}")
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Unable to convert target input to TaskOverride, JSON syntax error in input: "
                        + "[Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); "
                        + "line: 1, column: 9]"));
    }

    private void createEcsSchedule(String name, Instant fireAt, String clusterArn, String taskDefinitionArn,
                                   String group, String input) {
        requestEcsSchedule(given(), name, fireAt, clusterArn, taskDefinitionArn, group, input).statusCode(200);
        harness.trackSchedule(name);
    }

    private static ValidatableResponse requestEcsSchedule(RequestSpecification caller, String name, Instant fireAt,
                                                          String clusterArn, String taskDefinitionArn, String group,
                                                          String input) {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
        request.put("ScheduleExpression", atExpression(fireAt));
        request.putObject("FlexibleTimeWindow").put("Mode", "OFF");
        ObjectNode target = request.putObject("Target");
        target.put("Arn", clusterArn);
        target.put("RoleArn", ROLE_ARN);
        if (input != null) {
            target.put("Input", input);
        }
        ObjectNode ecsParameters = target.putObject("EcsParameters");
        ecsParameters.put("TaskDefinitionArn", taskDefinitionArn);
        ecsParameters.put("LaunchType", "EC2");
        if (group != null) {
            ecsParameters.put("Group", group);
        }
        return caller.contentType("application/json").body(request.toString())
                .when().post("/schedules/" + name)
                .then();
    }

    private static ValidatableResponse describeTaskStartedBy(String cluster, String startedBy) {
        String taskArn = ecs("ListTasks")
                .body("{\"cluster\":\"" + cluster + "\",\"startedBy\":\"" + startedBy + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("taskArns", hasSize(1))
                .extract().path("taskArns[0]");
        return ecs("DescribeTasks")
                .body("{\"cluster\":\"" + cluster + "\",\"tasks\":[\"" + taskArn + "\"]}")
                .when().post("/")
                .then().statusCode(200)
                .body("tasks[0].startedBy", equalTo(startedBy));
    }

    private String createCluster(String name) {
        clusters.add(name);
        return ecs("CreateCluster")
                .body("{\"clusterName\":\"" + name + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("cluster.clusterArn");
    }

    private String registerTaskDefinition(String family) {
        String taskDefinitionArn = ecs("RegisterTaskDefinition")
                .body("""
                        {"family":"%s","containerDefinitions":[
                         {"name":"app","image":"busybox","memory":128,"essential":true}]}""".formatted(family))
                .when().post("/")
                .then().statusCode(200)
                .extract().path("taskDefinition.taskDefinitionArn");
        taskDefinitions.add(taskDefinitionArn);
        return taskDefinitionArn;
    }

    private static RequestSpecification ecs(String action) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", ECS_TARGET_PREFIX + action);
    }
}

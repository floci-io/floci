package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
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
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.ROLE_ARN;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.atExpression;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
class SchedulerEcsIntegrationTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String DEFAULT_ECS = auth(DEFAULT_ACCOUNT, REGION, "ecs");

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    EmulatorConfig config;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private SchedulerTestHarness harness;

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
    }

    @Test
    void runsTheTaskWithTheInputAsOverrides() {
        String cluster = EcsRequests.cluster(cleanup, DEFAULT_ECS);
        String taskDefinitionArn = EcsRequests.taskDefinition(cleanup, DEFAULT_ECS, uniqueName("sched-ecs"));
        String scheduleName = uniqueName("ecs-input");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        createEcsSchedule(scheduleName, fireAt, cluster, taskDefinitionArn, "batch", """
                {"cpu":"256","containerOverrides":[{"name":"runner","command":["echo","hi"],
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
    void runsTheTaskWithTheTargetsTagsAndSettings() {
        String cluster = EcsRequests.cluster(cleanup, DEFAULT_ECS);
        String taskDefinitionArn = EcsRequests.taskDefinition(cleanup, DEFAULT_ECS, uniqueName("sched-ecs"));
        String scheduleName = uniqueName("ecs-tags");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        ObjectNode request = ecsSchedule(fireAt, EcsRequests.clusterArn(DEFAULT_ACCOUNT, REGION, cluster),
                taskDefinitionArn, ROLE_ARN);
        ObjectNode ecsParameters = (ObjectNode) request.at("/Target/EcsParameters");
        ecsParameters.put("EnableExecuteCommand", true);
        ecsParameters.putArray("Tags").addObject().put("key", "team").put("value", "core");
        requestSchedule(given(), scheduleName, request).statusCode(200);
        harness.trackSchedule(scheduleName);

        harness.dispatcherFor(scheduleName).tick(fireAt);

        describeTaskStartedBy(cluster, "chronos-schedule/" + scheduleName)
                .body("tasks[0].enableExecuteCommand", equalTo(true))
                .body("tasks[0].tags", contains(Map.of("key", "team", "value", "core")));
    }

    @Test
    void refusesATagValueThatIsNotAString() {
        ObjectNode request = ecsSchedule(Instant.now().plus(1, ChronoUnit.DAYS),
                EcsRequests.clusterArn(DEFAULT_ACCOUNT, REGION, "web"), "web:1", ROLE_ARN);
        ((ObjectNode) request.at("/Target/EcsParameters"))
                .putArray("Tags").addObject().put("key", "team").put("value", 1);

        requestSchedule(given(), uniqueName("ecs-tag-type"), request).statusCode(400)
                .header("x-amzn-ErrorType", containsString("SerializationException"));
    }

    @Test
    void runsTheTaskWithoutOverridesWhenThereIsNoInput() {
        String cluster = EcsRequests.cluster(cleanup, DEFAULT_ECS);
        String family = uniqueName("sched-ecs");
        String taskDefinitionArn = EcsRequests.taskDefinition(cleanup, DEFAULT_ECS, family);
        String scheduleName = uniqueName("ecs-no-input");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        createEcsSchedule(scheduleName, fireAt, cluster, taskDefinitionArn, null, null);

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
        String taskDefinitionArn = EcsRequests.taskDefinition(cleanup, authorization, cluster);

        fireInto(account, cluster, taskDefinitionArn, DEFAULT_ACCOUNT);
        EcsRequests.ecs(authorization, "ListTasks", Map.of("cluster", cluster)).statusCode(200)
                .body("taskArns", empty());

        fireInto(account, cluster, taskDefinitionArn, account);
        String task = EcsRequests.ecs(authorization, "ListTasks", Map.of("cluster", cluster)).statusCode(200)
                .body("taskArns", hasSize(1)).extract().path("taskArns[0]");
        cleanup.register(() -> EcsRequests.ecs(authorization, "StopTask", Map.of("cluster", cluster, "task", task)));
    }

    /** Fires a schedule of {@code owner} once, whose target is {@code cluster} of {@code account}. */
    private void fireInto(String account, String cluster, String taskDefinitionArn, String owner) {
        String scheduleName = uniqueName("ecs-account");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        requestEcsSchedule(given().header("Authorization", auth(owner, REGION, "scheduler")), scheduleName, fireAt,
                EcsRequests.clusterArn(account, REGION, cluster), taskDefinitionArn, null, null,
                ROLE_ARN.replace(DEFAULT_ACCOUNT, owner)).statusCode(200);
        cleanup.register(() -> RequestScopes.runAs(owner, REGION,
                () -> schedulerService.deleteSchedule(scheduleName, null, REGION)));
        RequestScopes.callAs(owner, REGION, () -> harness.dispatcherFor(scheduleName)).tick(fireAt);
    }

    @Test
    void refusesAnInputThatIsNoTaskOverride() {
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

        requestEcsSchedule(given(), uniqueName("ecs-bad-input"), fireAt, "arn:aws:ecs:us-east-1:000000000000:cluster/c",
                "arn:aws:ecs:us-east-1:000000000000:task-definition/t", null, "{\"Cpu\":\"256\"}", ROLE_ARN)
                .statusCode(400)
                .header("x-amzn-ErrorType", startsWith("ValidationException:"))
                .body("Message", equalTo("Unable to convert target input to TaskOverride, JSON syntax error in input: "
                        + "[Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); "
                        + "line: 1, column: 9]"));
    }

    private void createEcsSchedule(String name, Instant fireAt, String cluster, String taskDefinitionArn,
                                   String group, String input) {
        requestEcsSchedule(given(), name, fireAt, EcsRequests.clusterArn(DEFAULT_ACCOUNT, REGION, cluster),
                taskDefinitionArn, group, input, ROLE_ARN).statusCode(200);
        harness.trackSchedule(name);
    }

    private static ValidatableResponse requestEcsSchedule(RequestSpecification caller, String name, Instant fireAt,
                                                          String clusterArn, String taskDefinitionArn, String group,
                                                          String input, String roleArn) {
        ObjectNode request = ecsSchedule(fireAt, clusterArn, taskDefinitionArn, roleArn);
        if (input != null) {
            ((ObjectNode) request.get("Target")).put("Input", input);
        }
        if (group != null) {
            ((ObjectNode) request.at("/Target/EcsParameters")).put("Group", group);
        }
        return requestSchedule(caller, name, request);
    }

    /** A CreateSchedule request that runs {@code taskDefinitionArn} on the cluster at {@code fireAt}. */
    private static ObjectNode ecsSchedule(Instant fireAt, String clusterArn, String taskDefinitionArn, String roleArn) {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
        request.put("ScheduleExpression", atExpression(fireAt));
        request.putObject("FlexibleTimeWindow").put("Mode", "OFF");
        ObjectNode target = request.putObject("Target");
        target.put("Arn", clusterArn);
        target.put("RoleArn", roleArn);
        ObjectNode ecsParameters = target.putObject("EcsParameters");
        ecsParameters.put("TaskDefinitionArn", taskDefinitionArn);
        ecsParameters.put("LaunchType", "EC2");
        return request;
    }

    private static ValidatableResponse requestSchedule(RequestSpecification caller, String name, ObjectNode request) {
        return caller.contentType("application/json").body(request.toString())
                .when().post("/schedules/" + name)
                .then();
    }

    private ValidatableResponse describeTaskStartedBy(String cluster, String startedBy) {
        String task = EcsRequests.ecs(DEFAULT_ECS, "ListTasks", Map.of("cluster", cluster, "startedBy", startedBy))
                .statusCode(200).body("taskArns", hasSize(1)).extract().path("taskArns[0]");
        cleanup.register(() -> EcsRequests.ecs(DEFAULT_ECS, "StopTask", Map.of("cluster", cluster, "task", task)));
        return EcsRequests.ecs(DEFAULT_ECS, "DescribeTasks",
                Map.of("cluster", cluster, "tasks", List.of(task), "include", List.of("TAGS")))
                .statusCode(200).body("tasks[0].startedBy", equalTo(startedBy));
    }
}

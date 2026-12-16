package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.scheduler.model.DeadLetterConfig;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.FlexibleTimeWindow;
import io.floci.aws.services.scheduler.model.RetryPolicy;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.DescribeTasksResponse;
import software.amazon.awssdk.services.iam.IamClient;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.atExpression;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.queueArn;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SchedulerEcsExecutionRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private static IamClient iam;
    private static EcsClient ecs;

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

    @BeforeEach
    void openClients() {
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
        if (iam != null) {
            return;
        }
        iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.AWS_GLOBAL);
        ecs = AwsTestClients.create(EcsClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void cleanUpSchedules() {
        harness.cleanUp();
    }

    @AfterAll
    static void closeClients() {
        iam.close();
        ecs.close();
    }

    private record Scenario(String cluster, String taskDefinitionArn, String taskRoleArn, String roleName,
                            String scheduleName, String dlqUrl, Instant fireAt) {
    }

    @Test
    void roleWithoutRunTaskOrPassRole_namesRunTaskFirst() {
        Scenario scenario = start(false, false);

        fire(scenario);

        Message record = deadLetter(scenario);
        assertEquals("AccessDeniedException", attribute(record, "ERROR_CODE"));
        assertEquals(denied(scenario, "ecs:RunTask", scenario.taskDefinitionArn()),
                attribute(record, "ERROR_MESSAGE"));
        assertEquals(0, startedTasks(scenario));
    }

    @Test
    void roleWithRunTaskButNoPassRole_namesPassRole() {
        Scenario scenario = start(true, false);

        fire(scenario);

        Message record = deadLetter(scenario);
        assertEquals("AccessDeniedException", attribute(record, "ERROR_CODE"));
        assertEquals(denied(scenario, "iam:PassRole", scenario.taskRoleArn()), attribute(record, "ERROR_MESSAGE"));
        assertEquals(0, startedTasks(scenario));
    }

    @Test
    void roleWithRunTaskAndPassRole_runsTheTask() {
        Scenario scenario = start(true, true);

        fire(scenario);

        DescribeTasksResponse tasks = ecs.describeTasks(r -> r.cluster(scenario.cluster()).tasks(
                ecs.listTasks(l -> l.cluster(scenario.cluster())).taskArns()));
        assertEquals(1, tasks.tasks().size());
        assertEquals(scenario.taskRoleArn(), tasks.tasks().getFirst().overrides().taskRoleArn());
    }

    private Scenario start(boolean allowRunTask, boolean allowPassRole) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String cluster = "sched-role-" + suffix;
        String clusterArn = ecs.createCluster(r -> r.clusterName(cluster)).cluster().clusterArn();
        cleanup.register(() -> ecs.deleteCluster(r -> r.cluster(cluster)));
        cleanup.register(() -> {
            for (String taskArn : ecs.listTasks(r -> r.cluster(cluster)).taskArns()) {
                ecs.stopTask(r -> r.cluster(cluster).task(taskArn));
            }
        });
        String taskDefinitionArn = ecs.registerTaskDefinition(r -> r.family("sched-role-" + suffix)
                .containerDefinitions(c -> c.name("app").image("busybox").memory(128).essential(true)))
                .taskDefinition().taskDefinitionArn();
        cleanup.register(() -> ecs.deleteTaskDefinitions(r -> r.taskDefinitions(taskDefinitionArn)));
        cleanup.register(() -> ecs.deregisterTaskDefinition(r -> r.taskDefinition(taskDefinitionArn)));

        String taskRoleName = "sched-task-" + suffix;
        String taskRoleArn = iam.createRole(r -> r.roleName(taskRoleName)
                .assumeRolePolicyDocument(trust("ecs-tasks.amazonaws.com"))).role().arn();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(taskRoleName)));

        String roleName = "sched-role-" + suffix;
        String roleArn = iam.createRole(r -> r.roleName(roleName)
                .assumeRolePolicyDocument(trust("scheduler.amazonaws.com"))).role().arn();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(roleName)));
        String statements = "{\"Effect\":\"Allow\",\"Action\":\"sqs:SendMessage\",\"Resource\":\"*\"}";
        if (allowRunTask) {
            statements += ",{\"Effect\":\"Allow\",\"Action\":\"ecs:RunTask\",\"Resource\":\"*\"}";
        }
        if (allowPassRole) {
            statements += ",{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":\""
                    + taskRoleArn + "\"}";
        }
        String document = "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
        iam.putRolePolicy(r -> r.roleName(roleName).policyName("run").policyDocument(document));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("run")));

        String dlqName = uniqueName("sched-role-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        String scheduleName = uniqueName("sched-role");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn(taskDefinitionArn);
        ecsParameters.setLaunchType("EC2");
        Target target = new Target();
        target.setArn(clusterArn);
        target.setRoleArn(roleArn);
        target.setInput("{\"taskRoleArn\":\"" + taskRoleArn + "\"}");
        target.setEcsParameters(ecsParameters);
        target.setRetryPolicy(new RetryPolicy(3600, 0));
        target.setDeadLetterConfig(new DeadLetterConfig(queueArn(dlqName)));
        ScheduleRequest request = new ScheduleRequest();
        request.setName(scheduleName);
        request.setScheduleExpression(atExpression(fireAt));
        request.setFlexibleTimeWindow(new FlexibleTimeWindow("OFF", null));
        request.setTarget(target);
        schedulerService.createSchedule(request, REGION);
        harness.trackSchedule(scheduleName);
        return new Scenario(cluster, taskDefinitionArn, taskRoleArn, roleName, scheduleName, dlqUrl, fireAt);
    }

    private static String trust(String service) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":"
                + "{\"Service\":\"" + service + "\"},\"Action\":\"sts:AssumeRole\"}]}";
    }

    private void fire(Scenario scenario) {
        harness.dispatcherFor(scenario.scheduleName()).tick(scenario.fireAt());
    }

    private Message deadLetter(Scenario scenario) {
        List<Message> messages = sqsService.receiveMessage(scenario.dlqUrl(), 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        return messages.getFirst();
    }

    private static String attribute(Message message, String name) {
        return message.getMessageAttributes().get(name).getStringValue();
    }

    private static String denied(Scenario scenario, String action, String resource) {
        return "User: arn:aws:sts::" + ACCOUNT + ":assumed-role/" + scenario.roleName() + " is not authorized to "
                + "perform: " + action + " on resource: " + resource + " because no identity-based policy allows "
                + "the " + action + " action";
    }

    private int startedTasks(Scenario scenario) {
        return ecs.listTasks(r -> r.cluster(scenario.cluster())).taskArns().size();
    }
}

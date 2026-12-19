package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.scheduler.model.DeadLetterConfig;
import io.floci.aws.services.scheduler.model.FlexibleTimeWindow;
import io.floci.aws.services.scheduler.model.RetryPolicy;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sqs.SqsService;
import io.restassured.response.Response;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Creates schedules through the REST API and drives them with a dispatcher scoped to one schedule,
 * then deletes and stops what it created. An integration test builds one per test and calls
 * {@link #cleanUp()} after it.
 */
final class SchedulerTestHarness {

    static final String REGION = "us-east-1";
    static final String ROLE_ARN = "arn:aws:iam::000000000000:role/scheduler-role";

    private static final String ACCOUNT = "000000000000";
    private static final String SFN_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final DateTimeFormatter SCHEDULE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final SchedulerService schedulerService;
    private final ScheduleInvoker scheduleInvoker;
    private final SqsService sqsService;
    private final EmulatorConfig config;
    private final List<String> scheduleNames = new ArrayList<>();
    private final List<ScheduleDispatcher> dispatchers = new ArrayList<>();
    private final List<String> stateMachineArns = new ArrayList<>();
    private final List<String> queueUrls = new ArrayList<>();

    SchedulerTestHarness(SchedulerService schedulerService, ScheduleInvoker scheduleInvoker,
                         SqsService sqsService, EmulatorConfig config) {
        this.schedulerService = schedulerService;
        this.scheduleInvoker = scheduleInvoker;
        this.sqsService = sqsService;
        this.config = config;
    }

    static String uniqueName(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** The access denied message of a call the schedule's role may not make, naming the session it is assumed in. */
    static String deniedPattern(String roleName, String action, String resource) {
        return Pattern.quote("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleName + "/") + "[0-9a-f]{32}"
                + Pattern.quote(" is not authorized to perform: " + action + " on resource: " + resource
                + " because no identity-based policy allows the " + action + " action");
    }

    /** The one-time expression that fires at {@code time}, to the second. */
    static String atExpression(Instant time) {
        return "at(" + SCHEDULE_TIME.format(time) + ")";
    }

    void createSchedule(String name, String expression, String state, String targetArn, String input) {
        postSchedule(name, scheduleRequest(expression, state, targetArn, input));
    }

    /**
     * Creates an enabled recurring schedule that starts a day from now, and returns that start, its
     * first occurrence. The application's own dispatcher keeps ticking while a test runs, so a
     * schedule that is already due could fire there as well as on the test's dispatcher.
     */
    Instant createRecurringSchedule(String name, String expression, String targetArn, String input) {
        Instant startDate = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        ObjectNode request = scheduleRequest(expression, "ENABLED", targetArn, input);
        request.put("StartDate", startDate.getEpochSecond());
        postSchedule(name, request);
        return startDate;
    }

    private static ObjectNode scheduleRequest(String expression, String state, String targetArn, String input) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ScheduleExpression", expression);
        request.putObject("FlexibleTimeWindow").put("Mode", "OFF");
        request.put("State", state);
        ObjectNode target = request.putObject("Target");
        target.put("Arn", targetArn);
        target.put("RoleArn", ROLE_ARN);
        target.put("Input", input);
        return request;
    }

    private void postSchedule(String name, ObjectNode request) {
        given()
                .contentType("application/json")
                .body(request.toString())
                .when()
                .post("/schedules/" + name)
                .then()
                .statusCode(200);
        scheduleNames.add(name);
    }

    String fireOnce(String targetArn, String input) {
        return fireOnce(targetArn, input, null);
    }

    /**
     * Creates an enabled one-time schedule a day ahead and fires it on its own dispatcher. With
     * {@code dlqName}, the target also has that dead-letter queue and two retries left.
     */
    String fireOnce(String targetArn, String input, String dlqName) {
        String scheduleName = uniqueName("once");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        createSchedule(scheduleName, atExpression(fireAt), "ENABLED", targetArn, input);
        return fire(scheduleName, fireAt, dlqName);
    }

    /**
     * As {@link #fireOnce(String, String, String)}, with the target's role {@code roleArn}. The schedule is
     * created through the service, as the REST API of a test with IAM enforcement on needs a signed request.
     */
    String fireOnce(String targetArn, String roleArn, String input, String dlqName) {
        String scheduleName = uniqueName("once");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Target target = new Target();
        target.setArn(targetArn);
        target.setRoleArn(roleArn);
        target.setInput(input);
        ScheduleRequest request = new ScheduleRequest();
        request.setName(scheduleName);
        request.setScheduleExpression(atExpression(fireAt));
        request.setFlexibleTimeWindow(new FlexibleTimeWindow("OFF", null));
        request.setTarget(target);
        schedulerService.createSchedule(request, REGION);
        scheduleNames.add(scheduleName);
        return fire(scheduleName, fireAt, dlqName);
    }

    private String fire(String scheduleName, Instant fireAt, String dlqName) {
        if (dlqName != null) {
            Target target = schedulerService.getSchedule(scheduleName, null, REGION).getTarget();
            target.setDeadLetterConfig(new DeadLetterConfig(queueArn(dlqName)));
            target.setRetryPolicy(new RetryPolicy(3600, 2));
        }
        dispatcherFor(scheduleName).tick(fireAt.plusSeconds(5));
        return scheduleName;
    }

    /** Registers a schedule created another way, so {@link #cleanUp()} deletes it too. */
    void trackSchedule(String name) {
        scheduleNames.add(name);
    }

    /** A dispatcher that sees only the named schedule, so other tests' schedules never fire. */
    ScheduleDispatcher dispatcherFor(String scheduleName) {
        return track(new ScheduleDispatcher(scopedTo(scheduleName), scheduleInvoker, sqsService, config,
                new RegionResolver(config)));
    }

    /**
     * Like {@link #dispatcherFor(String)}, but each of the first {@code failures} attempts fails with
     * a 5xx error before it reaches the target, so the occurrence is retried.
     */
    ScheduleDispatcher dispatcherFor(String scheduleName, int failures) {
        ScheduleInvoker failingInvoker = mock(ScheduleInvoker.class);
        AtomicInteger failuresLeft = new AtomicInteger(failures);
        when(failingInvoker.materializeRequest(any(), any(), any(), anyInt())).thenAnswer(call ->
                scheduleInvoker.materializeRequest(call.getArgument(0), call.getArgument(1),
                        call.getArgument(2), call.getArgument(3)));
        when(failingInvoker.invoke(any(), any(), any(), anyInt())).thenAnswer(call -> {
            if (failuresLeft.getAndDecrement() > 0) {
                throw new AwsException("InternalFailure", "The target is unavailable.", 500);
            }
            return scheduleInvoker.invoke(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3));
        });
        return track(new ScheduleDispatcher(scopedTo(scheduleName), failingInvoker, sqsService, config,
                new RegionResolver(config)));
    }

    private SchedulerService scopedTo(String scheduleName) {
        Schedule schedule = schedulerService.getSchedule(scheduleName, null, REGION);
        SchedulerService scopedSchedulerService = mock(SchedulerService.class);
        when(scopedSchedulerService.listAllSchedules()).thenReturn(List.of(schedule));
        return scopedSchedulerService;
    }

    /** A dispatcher over every schedule the service holds. */
    ScheduleDispatcher unscopedDispatcher() {
        return track(new ScheduleDispatcher(schedulerService, scheduleInvoker, sqsService, config,
                new RegionResolver(config)));
    }

    String createQueue(String queueName) {
        return createQueue(queueName, Map.of());
    }

    String createQueue(String queueName, Map<String, String> attributes) {
        String queueUrl = sqsService.createQueue(queueName, attributes, REGION).getQueueUrl();
        queueUrls.add(queueUrl);
        return queueUrl;
    }

    static String queueArn(String queueName) {
        return "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + queueName;
    }

    String createStateMachine(String name, String definition) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("name", name);
        request.put("definition", definition);
        request.put("roleArn", ROLE_ARN);

        Response response = given()
                .header("X-Amz-Target", "AWSStepFunctions.CreateStateMachine")
                .contentType(SFN_CONTENT_TYPE)
                .body(request.toString())
                .when()
                .post("/");
        response.then().statusCode(200);
        String stateMachineArn = response.jsonPath().getString("stateMachineArn");
        stateMachineArns.add(stateMachineArn);
        return stateMachineArn;
    }

    String startExecution(String stateMachineArn) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("stateMachineArn", stateMachineArn);
        request.put("input", "{}");
        Response response = given()
                .header("X-Amz-Target", "AWSStepFunctions.StartExecution")
                .contentType(SFN_CONTENT_TYPE)
                .body(request.toString())
                .when()
                .post("/");
        response.then().statusCode(200);
        return response.jsonPath().getString("executionArn");
    }

    List<Map<String, Object>> listExecutions(String stateMachineArn) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("stateMachineArn", stateMachineArn);
        Response response = given()
                .header("X-Amz-Target", "AWSStepFunctions.ListExecutions")
                .contentType(SFN_CONTENT_TYPE)
                .body(request.toString())
                .when()
                .post("/");
        response.then().statusCode(200);
        return response.jsonPath().getList("executions");
    }

    Response waitForTerminalExecution(String executionArn) {
        await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> !"RUNNING".equals(describeExecution(executionArn).jsonPath().getString("status")));
        return describeExecution(executionArn);
    }

    private Response describeExecution(String executionArn) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("executionArn", executionArn);
        Response response = given()
                .header("X-Amz-Target", "AWSStepFunctions.DescribeExecution")
                .contentType(SFN_CONTENT_TYPE)
                .body(request.toString())
                .when()
                .post("/");
        response.then().statusCode(200);
        return response;
    }

    void cleanUp() {
        for (String scheduleName : scheduleNames) {
            try {
                schedulerService.deleteSchedule(scheduleName, null, REGION);
            } catch (AwsException expected) {
                // The test, or ActionAfterCompletion=DELETE, may have deleted it already.
            }
        }
        for (ScheduleDispatcher dispatcher : dispatchers) {
            dispatcher.onStop(null);
        }
        for (String stateMachineArn : stateMachineArns) {
            given().header("X-Amz-Target", "AWSStepFunctions.DeleteStateMachine")
                    .contentType(SFN_CONTENT_TYPE).body(Map.of("stateMachineArn", stateMachineArn))
                    .when().post("/").then().statusCode(200);
        }
        for (String queueUrl : queueUrls) {
            sqsService.deleteQueue(queueUrl, REGION);
        }
    }

    private ScheduleDispatcher track(ScheduleDispatcher dispatcher) {
        dispatchers.add(dispatcher);
        return dispatcher;
    }
}

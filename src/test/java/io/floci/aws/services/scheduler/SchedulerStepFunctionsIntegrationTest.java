package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.RoutingConfiguration;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.ROLE_ARN;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.atExpression;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.attribute;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SchedulerStepFunctionsIntegrationTest {

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    StepFunctionsService stepFunctionsService;

    @Inject
    EmulatorConfig config;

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
    void oneTimeScheduleStartsStateMachineWithExactInput() {
        String stateMachineArn = createPassStateMachine();
        String scheduleName = uniqueName("sfn-at");
        String input = "{\"order\":{\"id\":42},\"items\":[\"a\",\"b\"]}";
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        harness.createSchedule(scheduleName, atExpression(fireAt), "ENABLED", stateMachineArn, input);

        harness.dispatcherFor(scheduleName).tick(fireAt);

        Response execution = onlyExecution(stateMachineArn);
        assertEquals("SUCCEEDED", execution.jsonPath().getString("status"));
        assertEquals(input, execution.jsonPath().getString("input"));
        assertEquals(input, execution.jsonPath().getString("output"));
    }

    @Test
    void scheduleStartsTheVersionItsTargetNames() {
        String stateMachineArn = createPassStateMachine();
        String versionArn = publishVersion(stateMachineArn);

        harness.fireOnce(versionArn, "{\"to\":\"version\"}");

        Response execution = onlyExecution(stateMachineArn);
        assertEquals("{\"to\":\"version\"}", execution.jsonPath().getString("input"));
        assertEquals(versionArn, execution.jsonPath().getString("stateMachineVersionArn"));
    }

    @Test
    void scheduleStartsTheVersionTheAliasOfItsTargetRoutesTo() {
        String stateMachineArn = createPassStateMachine();
        String versionArn = publishVersion(stateMachineArn);
        String aliasArn = stepFunctionsService.createStateMachineAlias("PROD", null,
                List.of(new RoutingConfiguration(versionArn, 100))).getStateMachineAliasArn();

        harness.fireOnce(aliasArn, "{\"to\":\"alias\"}");

        Response execution = onlyExecution(stateMachineArn);
        assertEquals("{\"to\":\"alias\"}", execution.jsonPath().getString("input"));
        assertEquals(versionArn, execution.jsonPath().getString("stateMachineVersionArn"));
        assertEquals(aliasArn, execution.jsonPath().getString("stateMachineAliasArn"));
    }

    @Test
    void executionIsNamedWithTheExecutionId() {
        String stateMachineArn = createPassStateMachine();
        String scheduleName = uniqueName("sfn-name");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        harness.createSchedule(scheduleName, atExpression(fireAt), "ENABLED", stateMachineArn,
                "{\"id\":\"<aws.scheduler.execution-id>\"}");

        harness.dispatcherFor(scheduleName).tick(fireAt);

        Response execution = onlyExecution(stateMachineArn);
        String name = execution.jsonPath().getString("name");
        assertTrue(name.matches(UUID_PATTERN), name);
        assertEquals("{\"id\":\"" + name + "\"}", execution.jsonPath().getString("input"));
    }

    @Test
    void universalStartExecutionStartsTheNamedExecutionWithTheInput() {
        String stateMachineArn = createPassStateMachine();
        String name = uniqueName("uni-run");
        String executionInput = "{\"order\":{\"id\":7}}";

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:sfn:startExecution",
                "{\"StateMachineArn\":\"" + stateMachineArn + "\",\"Name\":\"" + name
                        + "\",\"Input\":\"{\\\"order\\\":{\\\"id\\\":7}}\"}");

        Response execution = onlyExecution(stateMachineArn);
        assertEquals(name, execution.jsonPath().getString("name"));
        assertEquals("SUCCEEDED", execution.jsonPath().getString("status"));
        assertEquals(executionInput, execution.jsonPath().getString("input"));
    }

    @Test
    void universalStartExecutionWithoutNameAndInputUsesAUuidName() {
        String stateMachineArn = createPassStateMachine();

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:sfn:startExecution",
                "{\"StateMachineArn\":\"" + stateMachineArn + "\"}");

        Response execution = onlyExecution(stateMachineArn);
        assertTrue(execution.jsonPath().getString("name").matches(UUID_PATTERN));
        assertEquals("SUCCEEDED", execution.jsonPath().getString("status"));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', value = {
            "bad name, InvalidName, Invalid Name: 'bad name'",
            "\"\", ValidationException, 1 validation error detected: Value '' at 'name' failed to satisfy constraint:"
                    + " Member must have length greater than or equal to 1"})
    void aRefusedUniversalExecutionNameGoesToTheDeadLetterQueue(String name, String code, String message) {
        String stateMachineArn = createPassStateMachine();
        String dlqName = uniqueName("uni-name-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:sfn:startExecution",
                "{\"StateMachineArn\":\"" + stateMachineArn + "\",\"Name\":\"" + name + "\"}", dlqName);

        Message dead = harness.deadLetter(dlqUrl);
        assertEquals(code, attribute(dead, "ERROR_CODE"));
        assertEquals(message, attribute(dead, "ERROR_MESSAGE"));
        assertEquals(0, harness.listExecutions(stateMachineArn).size());
    }

    @Test
    void aBlankInputGoesToTheDeadLetterQueueAndSeveralValuesStartAnExecution() {
        String stateMachineArn = createPassStateMachine();
        String dlqName = uniqueName("blank-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce(stateMachineArn, " ", dlqName);

        Message dead = harness.deadLetter(dlqUrl);
        assertEquals("InvalidExecutionInput", attribute(dead, "ERROR_CODE"));
        assertEquals("Invalid State Machine Execution Input: 'Invalid execution input.'",
                attribute(dead, "ERROR_MESSAGE"));
        assertEquals(0, harness.listExecutions(stateMachineArn).size());

        harness.fireOnce(stateMachineArn, "{} {}", dlqName);

        assertEquals(1, harness.listExecutions(stateMachineArn).size());
    }

    @Test
    void recurringScheduleStartsOneExecutionPerOccurrence() {
        String stateMachineArn = createPassStateMachine();
        String scheduleName = uniqueName("sfn-rate");
        Instant firstFire = harness.createRecurringSchedule(scheduleName, "rate(1 minute)", stateMachineArn,
                "{\"kind\":\"recurring\"}");
        ScheduleDispatcher dispatcher = harness.dispatcherFor(scheduleName);

        dispatcher.tick(firstFire);
        dispatcher.tick(firstFire.plus(61, ChronoUnit.SECONDS));

        assertEquals(2, harness.listExecutions(stateMachineArn).size());
    }

    @Test
    void disabledScheduleDoesNotStartStateMachine() {
        String stateMachineArn = createPassStateMachine();
        String scheduleName = uniqueName("sfn-disabled");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        harness.createSchedule(scheduleName, atExpression(fireAt), "DISABLED", stateMachineArn, "{\"disabled\":true}");

        harness.dispatcherFor(scheduleName).tick(fireAt);

        assertEquals(0, harness.listExecutions(stateMachineArn).size());
    }

    @Test
    void stepFunctionsDeleteScheduleStopsFutureOccurrence() {
        String targetStateMachineArn = createPassStateMachine();
        String scheduleName = uniqueName("sfn-delete");
        Instant fireAt = harness.createRecurringSchedule(scheduleName, "rate(1 minute)",
                targetStateMachineArn, "{\"deleted\":false}");
        String deleterStateMachineArn = harness.createStateMachine(uniqueName("schedule-deleter"), """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Delete",
                  "States": {
                    "Delete": {
                      "Type": "Task",
                      "Resource": "arn:aws:states:::aws-sdk:scheduler:deleteSchedule",
                      "Arguments": {"Name": "SCHEDULE_NAME"},
                      "End": true
                    }
                  }
                }
                """.replace("SCHEDULE_NAME", scheduleName));

        Response deletion = harness.waitForTerminalExecution(harness.startExecution(deleterStateMachineArn));
        assertEquals("SUCCEEDED", deletion.jsonPath().getString("status"));

        harness.unscopedDispatcher().tick(fireAt);

        assertEquals(0, harness.listExecutions(targetStateMachineArn).size());
    }

    @Test
    void sdkTaskStructuredInputReachesDueStateMachineTarget() {
        String targetStateMachineArn = createPassStateMachine();
        String scheduleName = uniqueName("sfn-sdk-input");
        String expectedInput = "{\"scheduleId\":\"schedule-123\",\"nested\":{\"quote\":\"a\\\"b\"}}";
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String creatorStateMachineArn = harness.createStateMachine(uniqueName("schedule-creator"), """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Create",
                  "States": {
                    "Create": {
                      "Type": "Task",
                      "Resource": "arn:aws:states:::aws-sdk:scheduler:createSchedule",
                      "Arguments": {
                        "Name": "SCHEDULE_NAME",
                        "ScheduleExpression": "SCHEDULE_EXPRESSION",
                        "FlexibleTimeWindow": {"Mode": "OFF"},
                        "Target": {
                          "Arn": "TARGET_ARN",
                          "RoleArn": "ROLE",
                          "Input": {
                            "scheduleId": "schedule-123",
                            "nested": {"quote": "a\\\"b"}
                          }
                        }
                      },
                      "End": true
                    }
                  }
                }
                """
                .replace("SCHEDULE_NAME", scheduleName)
                .replace("SCHEDULE_EXPRESSION", atExpression(fireAt))
                .replace("TARGET_ARN", targetStateMachineArn)
                .replace("ROLE", ROLE_ARN));

        Response creation = harness.waitForTerminalExecution(harness.startExecution(creatorStateMachineArn));
        assertEquals("SUCCEEDED", creation.jsonPath().getString("status"));
        harness.trackSchedule(scheduleName);
        Schedule schedule = schedulerService.getSchedule(scheduleName, null, REGION);
        assertEquals(expectedInput, schedule.getTarget().getInput());

        harness.dispatcherFor(scheduleName).tick(fireAt);

        Response targetExecution = onlyExecution(targetStateMachineArn);
        assertEquals("SUCCEEDED", targetExecution.jsonPath().getString("status"));
        assertEquals(expectedInput, targetExecution.jsonPath().getString("input"));
        assertEquals(expectedInput, targetExecution.jsonPath().getString("output"));
    }

    private Response onlyExecution(String stateMachineArn) {
        List<Map<String, Object>> executions = harness.listExecutions(stateMachineArn);
        assertEquals(1, executions.size());
        return harness.waitForTerminalExecution((String) executions.getFirst().get("executionArn"));
    }

    private String publishVersion(String stateMachineArn) {
        return stepFunctionsService.publishStateMachineVersion(stateMachineArn).getStateMachineVersionArn();
    }

    private String createPassStateMachine() {
        String name = uniqueName("scheduled-workflow");
        String definition = "{\"StartAt\":\"Pass\",\"States\":{\"Pass\":{\"Type\":\"Pass\",\"End\":true}}}";
        return harness.createStateMachine(name, definition);
    }

}

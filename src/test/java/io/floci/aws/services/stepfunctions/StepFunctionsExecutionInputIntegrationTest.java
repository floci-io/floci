package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.InvalidExecutionInputException;
import software.amazon.awssdk.services.sfn.model.SfnException;
import software.amazon.awssdk.services.sfn.model.StartSyncExecutionResponse;
import software.amazon.awssdk.services.sfn.model.StateMachineType;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class StepFunctionsExecutionInputIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/sfn-execution-input";
    private static final String DEFINITION =
            "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final String MISSING = "arn:aws:states:us-east-1:000000000000:stateMachine:execution-input-missing";
    private static final List<String> NOT_JSON = List.of("notjson", "", " ", "{\"a\":", "{'a':1}", "[1,]");
    private static final List<String> JSON = List.of("{}", "{\"a\":1}", "[1]", "\"text\"", "42", "null", " {} ",
            "{} garbage", "{} {}", "{\"a\":1,\"a\":2}");
    private static final Map<String, String> PROBLEMS = Map.of(
            "x", "Unrecognized token 'x': was expecting (JSON String, Number, Array, Object or token 'null', 'true' or"
                    + " 'false')",
            "", "Invalid execution input.",
            " \n", "Invalid execution input.",
            "-", "Unexpected end-of-inputNo digit following sign",
            "{\"a\":1,}", "Unexpected character ('}' (code 125)): was expecting double-quote to start field name",
            "[".repeat(1001) + "]".repeat(1001), "Invalid execution input.",
            "{\"" + "k".repeat(50001) + "\":1}", "Invalid execution input.");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private SfnClient sfn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void client() {
        sfn = AwsTestClients.create(SfnClient.builder().overrideConfiguration(config -> config.putAdvancedOption(
                SdkAdvancedClientOption.DISABLE_HOST_PREFIX_INJECTION, true)), "000000000000", Region.US_EAST_1);
        cleanup.register(sfn::close);
    }

    @Test
    void startExecutionRefusesAnInputThatIsNotJson() {
        String machine = createMachine(StateMachineType.STANDARD);

        for (String input : NOT_JSON) {
            InvalidExecutionInputException refused = assertThrows(InvalidExecutionInputException.class,
                    () -> sfn.startExecution(request -> request.stateMachineArn(machine).input(input)), input);
            assertEquals(400, refused.statusCode(), input);
            assertEquals("InvalidExecutionInput", refused.awsErrorDetails().errorCode(), input);
        }
        assertEquals(0, sfn.listExecutions(request -> request.stateMachineArn(machine)).executions().size());
    }

    @Test
    void startExecutionAcceptsAnyJsonValue() {
        String machine = createMachine(StateMachineType.STANDARD);

        for (String input : JSON) {
            assertNotNull(sfn.startExecution(request -> request.stateMachineArn(machine).input(input))
                    .executionArn(), input);
        }
    }

    @Test
    void startSyncExecutionRefusesAnInputThatIsNotJson() {
        String machine = createMachine(StateMachineType.EXPRESS);

        for (String input : NOT_JSON) {
            InvalidExecutionInputException refused = assertThrows(InvalidExecutionInputException.class,
                    () -> sfn.startSyncExecution(request -> request.stateMachineArn(machine).input(input)), input);
            assertEquals(400, refused.statusCode(), input);
            assertEquals("InvalidExecutionInput", refused.awsErrorDetails().errorCode(), input);
        }
    }

    @Test
    void startSyncExecutionAcceptsAnyJsonValue() {
        String machine = createMachine(StateMachineType.EXPRESS);

        for (String input : JSON) {
            assertEquals("SUCCEEDED", sfn.startSyncExecution(request -> request.stateMachineArn(machine)
                    .input(input)).statusAsString(), input);
        }
    }

    @Test
    void aRefusalQuotesWhyTheInputCannotBeRead() {
        String standard = createMachine(StateMachineType.STANDARD);
        String express = createMachine(StateMachineType.EXPRESS);

        PROBLEMS.forEach((input, problem) -> {
            String message = "Invalid State Machine Execution Input: '" + problem + "'";
            assertRefused("InvalidExecutionInput", message, () -> start(standard, null, input));
            assertRefused("InvalidExecutionInput", message, () -> startSync(express, null, input));
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"StartExecution", "StartSyncExecution"})
    void anUnpairedSurrogateIsQuotedAsAQuestionMark(String action) {
        String machine = createMachine(
                "StartExecution".equals(action) ? StateMachineType.STANDARD : StateMachineType.EXPRESS);

        RestAssuredJsonUtils.awsAction("AWSStepFunctions", action,
                        "{\"stateMachineArn\":\"" + machine + "\",\"input\":\"\\ud800\"}", "application/x-amz-json-1.0")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidExecutionInput"))
                .body("message", equalTo("Invalid State Machine Execution Input: 'Unexpected character ('?'"
                        + " (code 55296 / 0xd800)): expected a valid value (JSON String, Number, Array, Object or token"
                        + " 'null', 'true' or 'false')'"));
    }

    @Test
    void startExecutionReadsTheInputAfterTheStateMachineAndTheNameButBeforeItsVersion() {
        String machine = createMachine(StateMachineType.STANDARD);

        assertRefused("StateMachineDoesNotExist", null, () -> start(MISSING, null, "x"));
        assertRefused("InvalidName", null, () -> start(machine, "bad name", "x"));
        for (String qualified : List.of(machine + ":7", machine + ":LIVE")) {
            assertRefused("InvalidExecutionInput", null, () -> start(qualified, null, "x"));
            assertRefused("StateMachineDoesNotExist", null, () -> start(qualified, null, "{} x"));
        }
    }

    @Test
    void startSyncExecutionReadsTheInputAfterTheNameButBeforeTheStateMachine() {
        String standard = createMachine(StateMachineType.STANDARD);

        assertRefused("InvalidArn", null, () -> startSync("not-an-arn", null, "x"));
        assertRefused("InvalidName", null, () -> startSync(MISSING, "bad name", "x"));
        assertRefused("InvalidExecutionInput", null, () -> startSync(MISSING, null, "x"));
        assertRefused("InvalidExecutionInput", null, () -> startSync(standard, null, "x"));
    }

    @Test
    void anInputWithinJackson2sLimitsIsRead() {
        for (String input : List.of("[".repeat(1000) + "]".repeat(1000), "{\"" + "k".repeat(50000) + "\":1}",
                "1".repeat(1000))) {
            assertRefused("StateMachineDoesNotExist", null, () -> startSync(MISSING, null, input));
        }
    }

    @Test
    void anAbsentInputIsAnEmptyObject() {
        String standard = createMachine(StateMachineType.STANDARD);
        String express = createMachine(StateMachineType.EXPRESS);

        String execution = sfn.startExecution(request -> request.stateMachineArn(standard)).executionArn();
        assertEquals("{}", sfn.describeExecution(request -> request.executionArn(execution)).input());
        assertEquals("{}", sfn.getExecutionHistory(request -> request.executionArn(execution)).events().get(0)
                .executionStartedEventDetails().input());
        assertEquals("{}", sfn.startSyncExecution(request -> request.stateMachineArn(express)).input());
    }

    @Test
    void aStateReadsTheFirstValueOfAnInputWithTrailingTokens() {
        String machine = createMachine(StateMachineType.EXPRESS,
                "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"Parameters\":{\"v.$\":\"$\"},"
                        + "\"End\":true}}}");

        StartSyncExecutionResponse response = startSync(machine, null, "{\"a\":1} x");
        assertEquals("{\"a\":1} x", response.input());
        assertEquals("{\"v\":{\"a\":1}}", response.output());
    }

    private static void assertRefused(String code, String message, Executable call) {
        SfnException refused = assertThrows(SfnException.class, call, message);
        assertEquals(400, refused.statusCode());
        assertEquals(code, refused.awsErrorDetails().errorCode());
        if (message != null) {
            assertEquals(message, refused.awsErrorDetails().errorMessage());
        }
    }

    private String start(String machine, String name, String input) {
        return sfn.startExecution(request -> request.stateMachineArn(machine).name(name).input(input)).executionArn();
    }

    private StartSyncExecutionResponse startSync(String machine, String name, String input) {
        return sfn.startSyncExecution(request -> request.stateMachineArn(machine).name(name).input(input));
    }

    private String createMachine(StateMachineType type) {
        return createMachine(type, DEFINITION);
    }

    private String createMachine(StateMachineType type, String definition) {
        String machine = sfn.createStateMachine(request -> request.name("execution-input-" + UUID.randomUUID())
                .type(type).definition(definition).roleArn(ROLE)).stateMachineArn();
        cleanup.register(() -> sfn.deleteStateMachine(request -> request.stateMachineArn(machine)));
        return machine;
    }
}

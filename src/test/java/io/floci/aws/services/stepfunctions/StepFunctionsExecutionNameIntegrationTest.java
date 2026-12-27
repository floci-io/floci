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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.SfnException;
import software.amazon.awssdk.services.sfn.model.StartSyncExecutionResponse;
import software.amazon.awssdk.services.sfn.model.StateMachineType;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class StepFunctionsExecutionNameIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/sfn-execution-name";
    private static final String MISSING = "arn:aws:states:us-east-1:000000000000:stateMachine:execution-name-missing";
    private static final String PASS =
            "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final List<String> REFUSED = Stream.concat(
            "<>{}[]?*\"#%\\^|~`$&,;:/ ".codePoints().mapToObj(Character::toString),
            IntStream.concat(IntStream.range(0x00, 0x20), IntStream.range(0x7F, 0xA0)).mapToObj(Character::toString))
            .toList();
    private static final List<String> ACCEPTED = List.of(".", "-", "_", "!'()+=@", "\u00a0", "\u2028", "\u3000",
            "\u540d\u524d", "\ud83d\ude00".repeat(80), "\udbff\udfff");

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
    void startExecutionRefusesInvalidCharacters() {
        String machine = createMachine(StateMachineType.STANDARD, PASS);

        for (String character : Stream.concat(REFUSED.stream(), Stream.of("\ufffe", "\uffff")).toList()) {
            String name = "a" + character + "b";
            assertRefused("InvalidName", "Invalid Name: '" + name + "'", () -> start(machine, name, "{}"));
        }
        assertRefused("InvalidName", "Invalid Name: ' '", () -> start(machine, " ", "{}"));
        assertEquals(0, sfn.listExecutions(request -> request.stateMachineArn(machine)).executions().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\ud83d", "\\ude00"})
    void startExecutionRefusesAnUnpairedSurrogate(String escape) {
        String machine = createMachine(StateMachineType.STANDARD, PASS);

        RestAssuredJsonUtils.awsAction("AWSStepFunctions", "StartExecution",
                        "{\"stateMachineArn\":\"" + machine + "\",\"name\":\"a" + escape + "b\"}", "application/x-amz-json-1.0")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidName"))
                .body("message", equalTo("Invalid Name: 'a?b'"));
    }

    @Test
    void startExecutionAcceptsOtherCharacters() {
        String machine = createMachine(StateMachineType.STANDARD, PASS);

        for (String name : ACCEPTED) {
            assertTrue(start(machine, name, "{}").endsWith(":" + name), name);
        }
    }

    @Test
    void startSyncExecutionRefusesInvalidCharacters() {
        String machine = createMachine(StateMachineType.EXPRESS, PASS);

        for (String character : REFUSED) {
            String name = "a" + character + "b";
            assertRefused("InvalidName", "Invalid Name: '" + name + "'", () -> startSync(machine, name, "{}"));
        }
    }

    @Test
    void startSyncExecutionAcceptsOtherCharacters() {
        String machine = createMachine(StateMachineType.EXPRESS, PASS);

        for (String name : Stream.concat(ACCEPTED.stream(), Stream.of("a\ufffeb", "a\uffffb")).toList()) {
            assertEquals(name, startSync(machine, name, "{}").name());
        }
    }

    @Test
    void aNameOutsideItsLengthIsRefusedBeforeTheStateMachineIsRead() {
        String tooLong = "a b".repeat(27);
        for (String arn : List.of("not-an-arn", MISSING)) {
            for (Executable empty : List.<Executable>of(
                    () -> start(arn, "", "x"), () -> startSync(arn, "", "x"))) {
                assertRefused("ValidationException", "1 validation error detected: Value '' at 'name' failed to"
                        + " satisfy constraint: Member must have length greater than or equal to 1", empty);
            }
            for (Executable longName : List.<Executable>of(
                    () -> start(arn, tooLong, "x"), () -> startSync(arn, tooLong, "x"))) {
                assertRefused("ValidationException", "1 validation error detected: Value '" + tooLong + "' at 'name'"
                        + " failed to satisfy constraint: Member must have length less than or equal to 80", longName);
            }
        }
    }

    @Test
    void aStateMachineArnOutsideItsLengthIsRefusedWithTheName() {
        String tooLong = qualified(createMachine(StateMachineType.STANDARD, PASS), 257);
        String arnViolation = "Value '" + tooLong + "' at 'stateMachineArn' failed to satisfy constraint:"
                + " Member must have length less than or equal to 256";
        String emptyName = "Value '' at 'name' failed to satisfy constraint: Member must have length greater than or"
                + " equal to 1";
        String emptyArn = "Value '' at 'stateMachineArn' failed to satisfy constraint: Member must have length"
                + " greater than or equal to 1";

        for (String arn : List.of(tooLong, "")) {
            String violation = arn.isEmpty() ? emptyArn : arnViolation;
            for (Executable badName : List.<Executable>of(
                    () -> start(arn, "bad name", "{}"), () -> startSync(arn, "bad name", "{}"))) {
                assertRefused("ValidationException", "1 validation error detected: " + violation, badName);
            }
            for (Executable empty : List.<Executable>of(() -> start(arn, "", "{}"), () -> startSync(arn, "", "{}"))) {
                assertRefused("ValidationException",
                        "2 validation errors detected: " + emptyName + "; " + violation, empty);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"StartExecution", "StartSyncExecution"})
    void aMissingStateMachineArnIsRefusedWithTheName(String action) {
        String missing = "Value null at 'stateMachineArn' failed to satisfy constraint: Member must not be null";
        for (String body : List.of("{\"name\":\"bad name\"}", "{\"stateMachineArn\":null,\"name\":\"bad name\"}")) {
            refuse(action, body, "1 validation error detected: " + missing);
        }
        refuse(action, "{\"name\":\"\"}", "2 validation errors detected: Value '' at 'name' failed to satisfy"
                + " constraint: Member must have length greater than or equal to 1; " + missing);
    }

    @Test
    void startExecutionReadsTheStateMachineBeforeTheCharacters() {
        String machine = createMachine(StateMachineType.STANDARD, PASS);

        assertRefused("InvalidArn", null, () -> start("not-an-arn", "bad name", "{}"));
        assertRefused("StateMachineDoesNotExist", null, () -> start(MISSING, "bad name", "{}"));
        assertRefused("StateMachineDoesNotExist", null, () -> start(MISSING + ":1", "bad name", "{}"));
        assertRefused("StateMachineDoesNotExist", null, () -> start(qualified(MISSING, 256), "bad name", "{}"));
        for (String arn : List.of(machine, machine + ":7", machine + ":LIVE", machine + ":a b")) {
            assertRefused("InvalidName", "Invalid Name: 'bad name'", () -> start(arn, "bad name", "x"));
        }
    }

    @Test
    void startSyncExecutionReadsTheCharactersBeforeTheStateMachine() {
        assertRefused("InvalidArn", null, () -> startSync("not-an-arn", "bad name", "{}"));
        for (String arn : List.of(MISSING, MISSING + ":LIVE", qualified(MISSING, 256))) {
            assertRefused("InvalidName", "Invalid Name: 'bad name'", () -> startSync(arn, "bad name", "x"));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "states:startExecution, StepFunctions, STANDARD",
            "aws-sdk:sfn:startExecution, Sfn, STANDARD",
            "aws-sdk:sfn:startSyncExecution, Sfn, EXPRESS"})
    void aTaskFailsWithTheRefusalOfItsName(String resource, String prefix, StateMachineType childType) {
        String child = createMachine(childType, PASS);
        String parent = createMachine(StateMachineType.EXPRESS,
                "{\"StartAt\":\"T\",\"States\":{\"T\":{\"Type\":\"Task\",\"Resource\":\"arn:aws:states:::" + resource
                        + "\",\"Parameters\":{\"StateMachineArn\":\"" + child
                        + "\",\"Input\":{},\"Name.$\":\"$.name\"},\"End\":true}}}");

        assertEquals(prefix + ".InvalidNameException", startSync(parent, "run", "{\"name\":\"bad name\"}").error());
        assertEquals(prefix + ".InvalidNameException", startSync(parent, "run", "{\"name\":\" \"}").error());
        assertEquals(prefix + ".ValidationException", startSync(parent, "run", "{\"name\":\"\"}").error());
        assertEquals("SUCCEEDED", startSync(parent, "run", "{\"name\":null}").statusAsString());
    }

    private static void assertRefused(String code, String message, Executable call) {
        SfnException refused = assertThrows(SfnException.class, call, message);
        assertEquals(400, refused.statusCode());
        assertEquals(code, refused.awsErrorDetails().errorCode());
        if (message != null) {
            assertEquals(message, refused.awsErrorDetails().errorMessage());
        }
    }

    private static void refuse(String action, String body, String message) {
        RestAssuredJsonUtils.awsAction("AWSStepFunctions", action, body, "application/x-amz-json-1.0")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(message));
    }

    private static String qualified(String arn, int length) {
        return arn + ":" + "a".repeat(length - arn.length() - 1);
    }

    private String start(String machine, String name, String input) {
        return sfn.startExecution(request -> request.stateMachineArn(machine).name(name).input(input)).executionArn();
    }

    private StartSyncExecutionResponse startSync(String machine, String name, String input) {
        return sfn.startSyncExecution(request -> request.stateMachineArn(machine).name(name).input(input));
    }

    private String createMachine(StateMachineType type, String definition) {
        String machine = sfn.createStateMachine(request -> request.name("execution-name-" + UUID.randomUUID())
                .type(type).definition(definition).roleArn(ROLE)).stateMachineArn();
        cleanup.register(() -> sfn.deleteStateMachine(request -> request.stateMachineArn(machine)));
        return machine;
    }
}

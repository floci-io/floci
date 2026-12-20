package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.InvalidExecutionInputException;
import software.amazon.awssdk.services.sfn.model.StateMachineType;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class StepFunctionsExecutionInputIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/sfn-execution-input";
    private static final String DEFINITION =
            "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final List<String> NOT_JSON = List.of("notjson", "", " ", "{} garbage", "{} {}", "{\"a\":", "{'a':1}", "[1,]");
    private static final List<String> JSON = List.of("{}", "{\"a\":1}", "[1]", "\"text\"", "42", "null", " {} ");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private SfnClient sfn;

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

    private String createMachine(StateMachineType type) {
        String machine = sfn.createStateMachine(request -> request.name("execution-input-" + UUID.randomUUID())
                .type(type).definition(DEFINITION).roleArn(ROLE)).stateMachineArn();
        cleanup.register(() -> sfn.deleteStateMachine(request -> request.stateMachineArn(machine)));
        return machine;
    }
}

package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.ExecutionRedriveFilter;
import software.amazon.awssdk.services.sfn.model.InvalidArnException;
import software.amazon.awssdk.services.sfn.model.StateMachineDoesNotExistException;
import software.amazon.awssdk.services.sfn.model.StateMachineType;
import software.amazon.awssdk.services.sfn.model.StateMachineTypeNotSupportedException;
import software.amazon.awssdk.services.sfn.model.ValidationException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class StepFunctionsListExecutionsMissingMachineIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/sfn-list-executions";
    private static final String DEFINITION =
            "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}}";

    private SfnClient sfn;

    @BeforeEach
    void client() {
        sfn = AwsTestClients.create(SfnClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        sfn.close();
    }

    @Test
    void listExecutionsRefusesAStateMachineThatDoesNotExist() {
        String missing = "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:missing-" + UUID.randomUUID();

        StateMachineDoesNotExistException refused = assertThrows(StateMachineDoesNotExistException.class,
                () -> sfn.listExecutions(request -> request.stateMachineArn(missing)));
        assertEquals(400, refused.statusCode());
        assertEquals("StateMachineDoesNotExist", refused.awsErrorDetails().errorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-an-arn"})
    void listExecutionsRefusesAMalformedStateMachineArn(String arn) {
        InvalidArnException refused = assertThrows(InvalidArnException.class,
                () -> sfn.listExecutions(request -> request.stateMachineArn(arn)));
        assertEquals(400, refused.statusCode());
        assertEquals("InvalidArn", refused.awsErrorDetails().errorCode());
    }

    @Test
    void listExecutionsAnswersAnEmptyListForAStateMachineWithNoExecutions() {
        String machine = createMachine(StateMachineType.STANDARD);
        try {
            assertEquals(0, sfn.listExecutions(request -> request.stateMachineArn(machine)).executions().size());
        } finally {
            sfn.deleteStateMachine(request -> request.stateMachineArn(machine));
        }
    }

    @Test
    void listExecutionsRefusesAnExpressStateMachine() {
        String machine = createMachine(StateMachineType.EXPRESS);
        try {
            StateMachineTypeNotSupportedException refused = assertThrows(StateMachineTypeNotSupportedException.class,
                    () -> sfn.listExecutions(request -> request.stateMachineArn(machine)));
            assertEquals(400, refused.statusCode());
            assertEquals("StateMachineTypeNotSupported", refused.awsErrorDetails().errorCode());
            assertEquals("This operation is not supported by this type of state machine",
                    refused.awsErrorDetails().errorMessage());
        } finally {
            sfn.deleteStateMachine(request -> request.stateMachineArn(machine));
        }
    }

    @ParameterizedTest
    @CsvSource({"STANDARD, NOT_REDRIVEN", "EXPRESS, NOT_REDRIVEN", "STANDARD, REDRIVEN", "EXPRESS, REDRIVEN"})
    void listExecutionsRefusesRedriveFilterWithStateMachineArn(StateMachineType type, ExecutionRedriveFilter filter) {
        String machine = createMachine(type);
        try {
            ValidationException refused = assertThrows(ValidationException.class,
                    () -> sfn.listExecutions(request -> request.stateMachineArn(machine).redriveFilter(filter)));
            assertEquals(400, refused.statusCode());
            assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
            assertEquals("RedriveFilter cannot be applied to ListExecutions call with StateMachine ARN",
                    refused.awsErrorDetails().errorMessage());
        } finally {
            sfn.deleteStateMachine(request -> request.stateMachineArn(machine));
        }
    }

    private String createMachine(StateMachineType type) {
        return sfn.createStateMachine(request -> request.name("list-executions-" + UUID.randomUUID())
                .definition(DEFINITION).roleArn(ROLE).type(type)).stateMachineArn();
    }

    @Test
    void listExecutionsByMapRunArnAloneStillAnswersAList() {
        String mapRun = "arn:aws:states:us-east-1:" + ACCOUNT + ":mapRun:map-" + UUID.randomUUID() + "/run:" + UUID.randomUUID();

        assertEquals(0, sfn.listExecutions(request -> request.mapRunArn(mapRun)).executions().size());
        assertEquals(0, sfn.listExecutions(request -> request.mapRunArn(mapRun)
                .redriveFilter(ExecutionRedriveFilter.NOT_REDRIVEN)).executions().size());
    }
}

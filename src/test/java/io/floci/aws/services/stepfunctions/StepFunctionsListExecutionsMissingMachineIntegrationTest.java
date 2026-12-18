package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.InvalidArnException;
import software.amazon.awssdk.services.sfn.model.StateMachineDoesNotExistException;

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

    @Test
    void listExecutionsRefusesAMalformedStateMachineArn() {
        InvalidArnException refused = assertThrows(InvalidArnException.class,
                () -> sfn.listExecutions(request -> request.stateMachineArn("not-an-arn")));
        assertEquals(400, refused.statusCode());
        assertEquals("InvalidArn", refused.awsErrorDetails().errorCode());
    }

    @Test
    void listExecutionsAnswersAnEmptyListForAStateMachineWithNoExecutions() {
        String machine = sfn.createStateMachine(request -> request
                .name("list-executions-" + UUID.randomUUID()).definition(DEFINITION).roleArn(ROLE))
                .stateMachineArn();
        try {
            assertEquals(0, sfn.listExecutions(request -> request.stateMachineArn(machine)).executions().size());
        } finally {
            sfn.deleteStateMachine(request -> request.stateMachineArn(machine));
        }
    }

    @Test
    void listExecutionsByMapRunArnAloneStillAnswersAList() {
        String mapRun = "arn:aws:states:us-east-1:" + ACCOUNT + ":mapRun:map-" + UUID.randomUUID() + "/run:" + UUID.randomUUID();

        assertEquals(0, sfn.listExecutions(request -> request.mapRunArn(mapRun)).executions().size());
    }
}

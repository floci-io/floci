package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.CreateStateMachineResponse;
import software.amazon.awssdk.services.sfn.model.DescribeStateMachineForExecutionResponse;
import software.amazon.awssdk.services.sfn.model.DescribeStateMachineResponse;
import software.amazon.awssdk.services.sfn.model.ExecutionDoesNotExistException;
import software.amazon.awssdk.services.sfn.model.IncludedData;
import software.amazon.awssdk.services.sfn.model.SfnException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class StepFunctionsDescribeStateMachineForExecutionIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/sfn-for-execution";
    private static final String FIRST = definition("first");
    private static final String SECOND = definition("second");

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
    void answersTheConfigurationTheExecutionStartedWith() {
        CreateStateMachineResponse created = sfn.createStateMachine(request -> request
                .name("for-execution-" + UUID.randomUUID()).definition(FIRST).roleArn(ROLE));
        String machine = created.stateMachineArn();
        DescribeStateMachineResponse before = sfn.describeStateMachine(request -> request.stateMachineArn(machine));
        String execution = sfn.startExecution(request -> request.stateMachineArn(machine)).executionArn();

        sfn.updateStateMachine(request -> request.stateMachineArn(machine)
                .definition(SECOND).roleArn(ROLE + "-updated"));

        DescribeStateMachineForExecutionResponse described = sfn.describeStateMachineForExecution(
                request -> request.executionArn(execution));
        assertEquals(machine, described.stateMachineArn());
        assertEquals(before.name(), described.name());
        assertEquals(FIRST, described.definition());
        assertEquals(ROLE, described.roleArn());
        assertEquals(created.creationDate(), described.updateDate());
        assertEquals(before.revisionId(), described.revisionId());
        assertEquals(before.loggingConfiguration(), described.loggingConfiguration());
        assertEquals(before.tracingConfiguration(), described.tracingConfiguration());
        assertEquals(before.encryptionConfiguration(), described.encryptionConfiguration());
    }

    @Test
    void anExecutionStartedAfterAnUpdateCarriesTheUpdate() {
        String machine = sfn.createStateMachine(request -> request
                .name("for-execution-" + UUID.randomUUID()).definition(FIRST).roleArn(ROLE)).stateMachineArn();
        sfn.updateStateMachine(request -> request.stateMachineArn(machine).definition(SECOND));
        DescribeStateMachineResponse updated = sfn.describeStateMachine(request -> request.stateMachineArn(machine));
        String execution = sfn.startExecution(request -> request.stateMachineArn(machine)).executionArn();

        DescribeStateMachineForExecutionResponse described = sfn.describeStateMachineForExecution(
                request -> request.executionArn(execution));
        assertEquals(SECOND, described.definition());
        assertEquals(updated.revisionId(), described.revisionId());
    }

    @Test
    void aVersionExecutionNamesTheStateMachineAndTheVersionDefinition() {
        String machine = sfn.createStateMachine(request -> request
                .name("for-execution-" + UUID.randomUUID()).definition(FIRST).roleArn(ROLE)
                .publish(true)).stateMachineArn();
        String version = sfn.updateStateMachine(request -> request.stateMachineArn(machine)
                .definition(SECOND).publish(true)).stateMachineVersionArn();
        sfn.updateStateMachine(request -> request.stateMachineArn(machine).definition(definition("third")));
        String execution = sfn.startExecution(request -> request.stateMachineArn(version)).executionArn();

        DescribeStateMachineForExecutionResponse described = sfn.describeStateMachineForExecution(
                request -> request.executionArn(execution));
        assertEquals(machine, described.stateMachineArn());
        assertEquals(SECOND, described.definition());
    }

    @Test
    void metadataOnlyLeavesTheDefinitionOut() {
        String machine = sfn.createStateMachine(request -> request
                .name("for-execution-" + UUID.randomUUID()).definition(FIRST).roleArn(ROLE)).stateMachineArn();
        String execution = sfn.startExecution(request -> request.stateMachineArn(machine)).executionArn();

        DescribeStateMachineForExecutionResponse described = sfn.describeStateMachineForExecution(
                request -> request.executionArn(execution).includedData(IncludedData.METADATA_ONLY));
        assertEquals("{}", described.definition());
        assertEquals(ROLE, described.roleArn());

        SfnException invalid = assertThrows(SfnException.class, () -> sfn.describeStateMachineForExecution(
                request -> request.executionArn(execution).includedData("SOME_DATA")));
        assertEquals("ValidationException", invalid.awsErrorDetails().errorCode());
    }

    @Test
    void anUnknownExecutionDoesNotExist() {
        String missing = "arn:aws:states:us-east-1:000000000000:execution:no-such-machine:" + UUID.randomUUID();
        assertThrows(ExecutionDoesNotExistException.class, () -> sfn.describeStateMachineForExecution(
                request -> request.executionArn(missing)));
    }

    private static String definition(String result) {
        return "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"Result\":\"" + result + "\",\"End\":true}}}";
    }
}

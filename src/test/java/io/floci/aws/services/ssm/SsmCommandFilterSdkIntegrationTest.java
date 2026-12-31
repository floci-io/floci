package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.Command;
import software.amazon.awssdk.services.ssm.model.CommandFilter;
import software.amazon.awssdk.services.ssm.model.CommandFilterKey;
import software.amazon.awssdk.services.ssm.model.CommandInvocation;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class SsmCommandFilterSdkIntegrationTest extends SsmCommandIntegrationFixture {

    private static final String ACCOUNT = "000000000000";

    @Test
    void listCommandsAndInvocationsApplyEveryFilter() {
        String instanceId = "mi-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String cancelled = send(ssm, instanceId);
            ssm.cancelCommand(r -> r.commandId(cancelled));
            String running = send(ssm, instanceId);
            String future = Instant.now().plus(1, ChronoUnit.HOURS).toString();

            assertEquals(List.of(cancelled), commandIds(ssm, instanceId, filter(CommandFilterKey.STATUS, "Cancelled")));
            assertEquals(List.of(running),
                    commandIds(ssm, instanceId, filter(CommandFilterKey.EXECUTION_STAGE, "Executing")));
            assertEquals(List.of(cancelled),
                    commandIds(ssm, instanceId, filter(CommandFilterKey.EXECUTION_STAGE, "Complete")));
            assertEquals(List.of(), commandIds(ssm, instanceId,
                    filter(CommandFilterKey.DOCUMENT_NAME, "AWS-RunPowerShellScript")));
            assertEquals(2, commandIds(ssm, instanceId,
                    filter(CommandFilterKey.DOCUMENT_NAME, "AWS-RunShellScript")).size());
            assertEquals(List.of(), commandIds(ssm, instanceId, filter(CommandFilterKey.INVOKED_AFTER, future)));
            assertEquals(2, commandIds(ssm, instanceId, filter(CommandFilterKey.INVOKED_BEFORE, future)).size());
            assertEquals(List.of(), commandIds(ssm, instanceId, filter(CommandFilterKey.STATUS, "Cancelled"),
                    filter(CommandFilterKey.EXECUTION_STAGE, "Executing")));

            assertEquals(List.of(cancelled), invocationCommandIds(ssm, instanceId,
                    filter(CommandFilterKey.STATUS, "Cancelled")));
            assertEquals(List.of(), invocationCommandIds(ssm, instanceId,
                    filter(CommandFilterKey.INVOKED_AFTER, future)));
        } finally {
            cleanupCommands(ACCOUNT, Region.US_EAST_1.id(), instanceId);
        }
    }

    @Test
    void listCommandInvocationsRefusesExecutionStage() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            SsmException error = assertThrows(SsmException.class, () -> ssm.listCommandInvocations(r -> r
                    .filters(filter(CommandFilterKey.EXECUTION_STAGE, "Complete"))));
            assertAll(() -> assertEquals("InvalidFilterKey", error.awsErrorDetails().errorCode()),
                    () -> assertEquals("The specified key isn't valid.", error.awsErrorDetails().errorMessage()),
                    () -> assertEquals(400, error.statusCode()));
        }
    }

    @Test
    void listCommandsRefusesAnUnknownFilterKey() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            SsmException error = assertThrows(SsmException.class, () -> ssm.listCommands(r -> r
                    .filters(CommandFilter.builder().key("Bogus").value("x").build())));
            assertAll(() -> assertEquals("InvalidFilterKey", error.awsErrorDetails().errorCode()),
                    () -> assertEquals("The specified key isn't valid.", error.awsErrorDetails().errorMessage()),
                    () -> assertEquals(400, error.statusCode()));
        }
    }

    private static String send(SsmClient ssm, String instanceId) {
        return ssm.sendCommand(r -> r.documentName("AWS-RunShellScript").instanceIds(instanceId)
                .parameters(Map.of("commands", List.of("echo filters")))).command().commandId();
    }

    private static CommandFilter filter(CommandFilterKey key, String value) {
        return CommandFilter.builder().key(key).value(value).build();
    }

    private static List<String> commandIds(SsmClient ssm, String instanceId, CommandFilter... filters) {
        return ssm.listCommands(r -> r.instanceId(instanceId).filters(filters)).commands().stream()
                .map(Command::commandId).toList();
    }

    private static List<String> invocationCommandIds(SsmClient ssm, String instanceId, CommandFilter... filters) {
        return ssm.listCommandInvocations(r -> r.instanceId(instanceId).filters(filters)).commandInvocations()
                .stream().map(CommandInvocation::commandId).toList();
    }
}

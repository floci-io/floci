package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ssm.model.AssociationExecution;
import io.floci.aws.services.ssm.model.AssociationExecutionTarget;
import io.floci.aws.services.ssm.model.InstanceInformation;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SsmStateManagerServiceTest {

    private static final String REGION = "us-east-1";
    private static final Instant START = Instant.parse("2026-12-11T10:00:00.250Z");

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private SsmService ssmService;
    private SsmCommandService commandService;
    private Ec2Service ec2Service;
    private StorageBackend<String, AssociationExecution> executionStore;
    private StorageBackend<String, AssociationExecutionTarget> targetStore;
    private SsmStateManagerService stateManager;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        ssmService = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), 100);
        commandService = mock(SsmCommandService.class);
        ec2Service = mock(Ec2Service.class);
        executionStore = new InMemoryStorage<>();
        targetStore = new InMemoryStorage<>();
        clock = new MutableClock(START);
        stateManager = new SsmStateManagerService(
                executionStore,
                targetStore,
                ssmService,
                commandService,
                ec2Service,
                objectMapper,
                clock,
                false);
    }

    @Test
    void updateSsmAgentUpgradesEnforcesAllowDowngradeAndRejectsInvalidVersions() {
        InstanceInformation instance = managedInstance("i-0123456789abcdef0", "3.1.0.0");
        when(commandService.describeInstanceInformation(REGION)).thenReturn(List.of(instance));

        SsmAssociation assoc = ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "agent-update",
                null,
                null,
                List.of(new SsmAssociation.Target("InstanceIds", List.of("*"))),
                null,
                "rate(1 day)",
                null,
                null,
                "MEDIUM",
                false,
                Map.of(),
                REGION);
        stateManager.onAssociationCreated(assoc, REGION);

        assertEquals(SsmStateManagerService.LATEST_SSM_AGENT_VERSION, instance.getAgentVersion());
        assertEquals("Success", assoc.getOverview().getStatus());
        assertEquals(START, assoc.getLastSuccessfulExecutionDate());

        // Malformed version that starts with a higher leading number must fail and not overwrite agentVersion.
        clock.advance(Duration.ofMinutes(2));
        SsmAssociation badVersion = ssmService.updateAssociation(
                assoc.getAssociationId(), null, null, null,
                Map.of("version", List.of("4.invalid"), "allowDowngrade", List.of("true")),
                null, null, null, null, null, REGION);
        stateManager.onAssociationUpdated(badVersion, REGION);
        assertEquals(SsmStateManagerService.LATEST_SSM_AGENT_VERSION, instance.getAgentVersion());
        assertEquals("Failed", badVersion.getOverview().getStatus());

        // Attempt downgrade without allowDowngrade=true -> Failed and agent version unchanged.
        clock.advance(Duration.ofMinutes(5));
        SsmAssociation updated = ssmService.updateAssociation(
                assoc.getAssociationId(), null, null, null,
                Map.of("version", List.of("3.0.0.0"), "allowDowngrade", List.of("false")),
                null, null, null, "HIGH", null, REGION);
        stateManager.onAssociationUpdated(updated, REGION);

        assertEquals(SsmStateManagerService.LATEST_SSM_AGENT_VERSION, instance.getAgentVersion());
        assertEquals("Failed", updated.getOverview().getStatus());
        assertEquals(START, instance.getLastSuccessfulAssociationExecutionDate());
        List<AssociationExecution> executions = stateManager
                .describeAssociationExecutions(assoc.getAssociationId(), List.of(), null, null, REGION).items();
        assertEquals(3, executions.size());
        assertEquals("Failed", executions.get(0).getStatus());

        List<AssociationExecutionTarget> targets = stateManager
                .describeAssociationExecutionTargets(assoc.getAssociationId(), executions.get(0).getExecutionId(),
                        List.of(), null, null, REGION).items();
        assertEquals(1, targets.size());
        assertEquals("InvalidParameters", targets.get(0).getErrorCode());

        // Allow downgrade -> Success and agent version downgraded.
        clock.advance(Duration.ofMinutes(5));
        SsmAssociation allowed = ssmService.updateAssociation(
                assoc.getAssociationId(), null, null, null,
                Map.of("version", List.of("3.0.0.0"), "allowDowngrade", List.of("true")),
                null, null, null, null, null, REGION);
        stateManager.onAssociationUpdated(allowed, REGION);

        assertEquals("3.0.0.0", instance.getAgentVersion());
        assertEquals("Success", allowed.getOverview().getStatus());
    }

    @Test
    void firstFailedRunDoesNotClaimLastSuccessfulExecutionDate() {
        InstanceInformation instance = managedInstance("i-0firstfail00000001", "3.3.0.0");
        when(commandService.describeInstanceInformation(REGION)).thenReturn(List.of(instance));

        SsmAssociation assoc = ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "first-fail",
                null,
                instance.getInstanceId(),
                null,
                Map.of("version", List.of("3.0.0.0"), "allowDowngrade", List.of("false")),
                null,
                null,
                null,
                "HIGH",
                false,
                Map.of(),
                REGION);
        stateManager.onAssociationCreated(assoc, REGION);

        assertEquals("Failed", assoc.getOverview().getStatus());
        assertNull(assoc.getLastSuccessfulExecutionDate());
    }

    @Test
    void nonSimulatedDocumentDoesNotFabricateTargetsOrCompliance() {
        InstanceInformation instance = managedInstance("i-0nonsim0000000001", "3.1.0.0");
        when(commandService.describeInstanceInformation(REGION)).thenReturn(List.of(instance));
        ssmService.createDocument("custom-doc", "{\"schemaVersion\":\"2.2\",\"mainSteps\":[]}",
                "Command", Map.of(), REGION);

        SsmAssociation assoc = ssmService.createAssociation(
                "custom-doc",
                "custom-assoc",
                null,
                instance.getInstanceId(),
                null,
                null,
                "rate(30 minutes)",
                null,
                null,
                null,
                false,
                Map.of(),
                REGION);
        stateManager.onAssociationCreated(assoc, REGION);

        assertTrue(stateManager.describeAssociationExecutions(
                assoc.getAssociationId(), List.of(), null, null, REGION).items().isEmpty());
        assertTrue(stateManager.listComplianceItems(
                List.of(), List.of(instance.getInstanceId()), List.of(), null, null, REGION).items().isEmpty());
        assertNull(instance.getAssociationStatus());
    }

    @Test
    void maxErrorsStopsSubsequentTargetUpdates() {
        InstanceInformation first = managedInstance("i-0000000000000001", "3.3.0.0");
        InstanceInformation second = managedInstance("i-0000000000000002", "3.0.0.0");
        when(commandService.describeInstanceInformation(REGION)).thenReturn(List.of(first, second));

        // First node (3.3.0.0 -> 3.1.0.0) fails disallowed downgrade; with MaxErrors=0, second node must not run.
        SsmAssociation assoc = ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "max-errors-zero",
                null,
                null,
                List.of(new SsmAssociation.Target("InstanceIds", List.of("*"))),
                Map.of("version", List.of("3.1.0.0"), "allowDowngrade", List.of("false")),
                null,
                "0",
                "1",
                "HIGH",
                false,
                Map.of(),
                REGION);
        stateManager.onAssociationCreated(assoc, REGION);

        assertEquals("3.3.0.0", first.getAgentVersion());
        assertEquals("3.0.0.0", second.getAgentVersion());
        assertNull(second.getAssociationStatus());
        List<AssociationExecution> executions = stateManager
                .describeAssociationExecutions(assoc.getAssociationId(), List.of(), null, null, REGION).items();
        List<AssociationExecutionTarget> targets = stateManager
                .describeAssociationExecutionTargets(assoc.getAssociationId(), executions.get(0).getExecutionId(),
                        List.of(), null, null, REGION).items();
        assertEquals(1, targets.size());
        assertEquals(first.getInstanceId(), targets.get(0).getResourceId());
    }

    @Test
    void cronAndRateSchedulesSurviveRestartWithoutReRegistering() {
        InstanceInformation instance = managedInstance("i-0abcdef1234567890", "3.1.50.0");
        when(commandService.describeInstanceInformation(REGION)).thenReturn(List.of(instance));
        when(ec2Service.describeInstances(eq(REGION), any(), any())).thenReturn(List.of());

        // ApplyOnlyAtCronInterval with rate(...) is rejected with InvalidSchedule.
        AwsException badSchedule = assertThrows(AwsException.class, () -> ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "invalid-rate-cron",
                null,
                null,
                List.of(new SsmAssociation.Target("InstanceIds", List.of("*"))),
                null,
                "rate(30 minutes)",
                null,
                null,
                null,
                true,
                Map.of(),
                REGION));
        assertEquals("InvalidSchedule", badSchedule.getErrorCode());

        SsmAssociation cronAssoc = ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "cron-agent",
                null,
                null,
                List.of(new SsmAssociation.Target("InstanceIds", List.of("*"))),
                null,
                "cron(0/30 * * * ? *)",
                null,
                null,
                null,
                true,
                Map.of(),
                REGION);
        cronAssoc.setCreatedDate(START);
        ssmService.saveAssociation(cronAssoc, REGION);
        stateManager.onAssociationCreated(cronAssoc, REGION);

        assertEquals("Pending", cronAssoc.getStatus().getName());
        assertTrue(stateManager.describeAssociationExecutions(
                cronAssoc.getAssociationId(), List.of(), null, null, REGION).items().isEmpty());

        // Simulate a restart: fresh SsmStateManagerService reading from the same stores.
        SsmStateManagerService restarted = new SsmStateManagerService(
                executionStore, targetStore, ssmService, commandService, ec2Service, objectMapper, clock, false);

        clock.advance(Duration.ofMinutes(15));
        assertEquals(0, restarted.runDueScheduledAssociations(clock.instant()));

        clock.advance(Duration.ofMinutes(15));
        assertEquals(1, restarted.runDueScheduledAssociations(clock.instant()));
        assertEquals(SsmStateManagerService.LATEST_SSM_AGENT_VERSION, instance.getAgentVersion());
        assertEquals(1, restarted.describeAssociationExecutions(
                cronAssoc.getAssociationId(), List.of(), null, null, REGION).items().size());
    }

    @Test
    void deletingFailedAssociationRecomputesInstanceAssociationStatus() {
        InstanceInformation instance = managedInstance("i-0deletecheck00001", "3.3.0.0");
        when(commandService.describeInstanceInformation(REGION)).thenReturn(List.of(instance));

        SsmAssociation passing = ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "passing",
                null,
                null,
                List.of(new SsmAssociation.Target("InstanceIds", List.of(instance.getInstanceId()))),
                null,
                null,
                null,
                null,
                null,
                false,
                Map.of(),
                REGION);
        stateManager.onAssociationCreated(passing, REGION);
        assertEquals("Success", instance.getAssociationStatus());

        SsmAssociation failing = ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "failing",
                null,
                instance.getInstanceId(),
                null,
                Map.of("version", List.of("3.0.0.0"), "allowDowngrade", List.of("false")),
                null,
                null,
                null,
                null,
                false,
                Map.of(),
                REGION);
        stateManager.onAssociationCreated(failing, REGION);
        assertEquals("Failed", instance.getAssociationStatus());

        stateManager.deleteAssociation(failing.getAssociationId(), null, null, REGION);
        assertEquals("Success", instance.getAssociationStatus());
        assertEquals(Map.of("Success", 1), instance.getAssociationOverview());

        stateManager.deleteAssociation(passing.getAssociationId(), null, null, REGION);
        assertNull(instance.getAssociationStatus());
        assertNull(instance.getAssociationOverview());
    }

    @Test
    void executionFiltersPreserveFractionalCreatedTimeAndRejectMalformedFilters() {
        InstanceInformation instance = managedInstance("i-0filter0000000001", "3.1.0.0");
        when(commandService.describeInstanceInformation(REGION)).thenReturn(List.of(instance));

        SsmAssociation assoc = ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "filter-test",
                null,
                instance.getInstanceId(),
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                Map.of(),
                REGION);
        stateManager.onAssociationCreated(assoc, REGION);

        // Exact fractional epoch seconds matches the execution created at START (.250s).
        String fractionalSeconds = START.getEpochSecond() + ".250";
        List<AssociationExecution> matched = stateManager.describeAssociationExecutions(
                assoc.getAssociationId(),
                List.of(new SsmStateManagerService.ExecutionFilter("CreatedTime", fractionalSeconds, "EQUAL")),
                null, null, REGION).items();
        assertEquals(1, matched.size());

        // Malformed CreatedTime or unknown filter key throws ValidationException with Smithy wording.
        assertEquals("ValidationException", assertThrows(AwsException.class, () ->
                stateManager.describeAssociationExecutions(
                        assoc.getAssociationId(),
                        List.of(new SsmStateManagerService.ExecutionFilter("CreatedTime", "not-a-date", "EQUAL")),
                        null, null, REGION)).getErrorCode());
        AwsException unknownKey = assertThrows(AwsException.class, () ->
                stateManager.describeAssociationExecutions(
                        assoc.getAssociationId(),
                        List.of(new SsmStateManagerService.ExecutionFilter("UnknownKey", "foo", "EQUAL")),
                        null, null, REGION));
        assertEquals("ValidationException", unknownKey.getErrorCode());
        assertTrue(unknownKey.getMessage().contains("Member must satisfy enum value set: [ExecutionId, Status, CreatedTime]"));

        AwsException nullKey = assertThrows(AwsException.class, () ->
                stateManager.describeAssociationExecutions(
                        assoc.getAssociationId(),
                        List.of(new SsmStateManagerService.ExecutionFilter(null, "foo", "EQUAL")),
                        null, null, REGION));
        assertEquals("ValidationException", nullKey.getErrorCode());
        assertTrue(nullKey.getMessage().contains("Value null at 'filters.1.member.key' failed to satisfy constraint: Member must not be null"));

        AwsException emptyValue = assertThrows(AwsException.class, () ->
                stateManager.describeAssociationExecutions(
                        assoc.getAssociationId(),
                        List.of(new SsmStateManagerService.ExecutionFilter("Status", "", "EQUAL")),
                        null, null, REGION));
        assertEquals("ValidationException", emptyValue.getErrorCode());
        assertTrue(emptyValue.getMessage().contains("Member must have length greater than or equal to 1"));

        AwsException badType = assertThrows(AwsException.class, () ->
                stateManager.describeAssociationExecutions(
                        assoc.getAssociationId(),
                        List.of(new SsmStateManagerService.ExecutionFilter("Status", "Success", "BAD")),
                        null, null, REGION));
        assertEquals("ValidationException", badType.getErrorCode());
        assertTrue(badType.getMessage().contains("Member must satisfy enum value set: [EQUAL, LESS_THAN, GREATER_THAN]"));

        // Values longer than 2048 characters are accepted (model sets min 1 and no maximum).
        String longValue = "x".repeat(2500);
        assertTrue(stateManager.describeAssociationExecutions(
                assoc.getAssociationId(),
                List.of(new SsmStateManagerService.ExecutionFilter("ExecutionId", longValue, "EQUAL")),
                null, null, REGION).items().isEmpty());
    }

    @Test
    void scheduledRunsPauseInBeforeResetAndResumeInAfterReset() {
        InstanceInformation instance = managedInstance("i-0reset00000000001", "3.1.50.0");
        when(commandService.describeInstanceInformation(REGION)).thenReturn(List.of(instance));

        SsmAssociation assoc = ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "reset-paused",
                null,
                null,
                List.of(new SsmAssociation.Target("InstanceIds", List.of("*"))),
                null,
                "rate(30 minutes)",
                null,
                null,
                null,
                false,
                Map.of(),
                REGION);
        assoc.setCreatedDate(START);
        assoc.setLastExecutionDate(START);
        ssmService.saveAssociation(assoc, REGION);

        clock.advance(Duration.ofMinutes(30));
        stateManager.beforeReset();
        assertEquals(0, stateManager.runDueScheduledAssociations(clock.instant()));

        stateManager.afterReset();
        assertEquals(1, stateManager.runDueScheduledAssociations(clock.instant()));
    }

    private static InstanceInformation managedInstance(String instanceId, String agentVersion) {
        InstanceInformation info = new InstanceInformation();
        info.setInstanceId(instanceId);
        info.setAgentVersion(agentVersion);
        info.setPingStatus("Online");
        info.setPlatformType("Linux");
        info.setResourceType("EC2Instance");
        info.setRegion(REGION);
        return info;
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}

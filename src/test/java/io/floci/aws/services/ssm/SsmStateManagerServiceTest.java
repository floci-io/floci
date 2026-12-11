package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ssm.model.AssociationExecution;
import io.floci.aws.services.ssm.model.AssociationExecutionTarget;
import io.floci.aws.services.ssm.model.InstanceInformation;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.core.storage.InMemoryStorage;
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
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SsmStateManagerServiceTest {

    private static final String REGION = "us-east-1";
    private static final Instant START = Instant.parse("2026-12-11T10:00:00Z");

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private SsmService ssmService;
    private SsmCommandService commandService;
    private Ec2Service ec2Service;
    private SsmStateManagerService stateManager;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        ssmService = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), 100);
        commandService = mock(SsmCommandService.class);
        ec2Service = mock(Ec2Service.class);
        clock = new MutableClock(START);
        stateManager = new SsmStateManagerService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                ssmService,
                commandService,
                ec2Service,
                new RegionResolver(REGION, "000000000000"),
                objectMapper,
                clock,
                false);
    }

    @Test
    void parseScheduleIntervalHandlesValidAndInvalidRateExpressions() {
        assertEquals(Optional.of(Duration.ofMinutes(1)), SsmStateManagerService.parseScheduleInterval("rate(1 minute)"));
        assertEquals(Optional.of(Duration.ofMinutes(30)), SsmStateManagerService.parseScheduleInterval("rate(30 minutes)"));
        assertEquals(Optional.of(Duration.ofHours(2)), SsmStateManagerService.parseScheduleInterval("rate(2 hours)"));
        assertEquals(Optional.of(Duration.ofDays(1)), SsmStateManagerService.parseScheduleInterval("rate(1 day)"));
        assertTrue(SsmStateManagerService.parseScheduleInterval("rate(0 minutes)").isEmpty());
        assertTrue(SsmStateManagerService.parseScheduleInterval("cron(0 2 ? * SUN *)").isEmpty());
        assertTrue(SsmStateManagerService.parseScheduleInterval(null).isEmpty());
    }

    @Test
    void updateSsmAgentUpgradesAndEnforcesAllowDowngrade() {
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

        // Attempt downgrade without allowDowngrade=true -> Failed and agent version unchanged.
        clock.advance(Duration.ofMinutes(5));
        SsmAssociation updated = ssmService.updateAssociation(
                assoc.getAssociationId(), null, null, null,
                Map.of("version", List.of("3.0.0.0"), "allowDowngrade", List.of("false")),
                null, null, null, "HIGH", null, REGION);
        stateManager.onAssociationUpdated(updated, REGION);

        assertEquals(SsmStateManagerService.LATEST_SSM_AGENT_VERSION, instance.getAgentVersion());
        assertEquals("Failed", updated.getOverview().getStatus());
        List<AssociationExecution> executions = stateManager
                .describeAssociationExecutions(assoc.getAssociationId(), List.of(), null, null, REGION).items();
        assertEquals(2, executions.size());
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
    void scheduledAssociationWithApplyOnlyAtCronIntervalWaitsUntilDue() {
        InstanceInformation instance = managedInstance("i-0abcdef1234567890", "3.1.50.0");
        when(commandService.describeInstanceInformation(REGION)).thenReturn(List.of(instance));
        when(ec2Service.describeInstances(eq(REGION), any(), any())).thenReturn(List.of());

        SsmAssociation assoc = ssmService.createAssociation(
                SsmStateManagerService.UPDATE_SSM_AGENT_DOCUMENT,
                "scheduled-agent",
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
                REGION);
        stateManager.onAssociationCreated(assoc, REGION);

        assertEquals("Pending", assoc.getStatus().getName());
        assertTrue(stateManager.describeAssociationExecutions(
                assoc.getAssociationId(), List.of(), null, null, REGION).items().isEmpty());
        assertEquals("3.1.50.0", instance.getAgentVersion());

        // Before 30 minutes elapse, nothing runs.
        clock.advance(Duration.ofMinutes(15));
        assertEquals(0, stateManager.runDueScheduledAssociations(clock.instant()));

        // At 30 minutes, scheduled run executes.
        clock.advance(Duration.ofMinutes(15));
        assertEquals(1, stateManager.runDueScheduledAssociations(clock.instant()));
        assertEquals(SsmStateManagerService.LATEST_SSM_AGENT_VERSION, instance.getAgentVersion());
        assertEquals(1, stateManager.describeAssociationExecutions(
                assoc.getAssociationId(), List.of(), null, null, REGION).items().size());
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

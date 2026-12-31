package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.Target;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class SchedulerExecutionRoleTest {

    @Test
    void assumeRefusalNamesTheScheduleGroupInTheSchedulesPartition() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config,
                mock(RoleResourceAccessAuthorizer.class), serviceRoles, mock(PassedRoleLookups.class));
        Target target = new Target();
        target.setRoleArn("arn:aws-cn:iam::000000000000:role/run");
        Schedule schedule = new Schedule();
        schedule.setArn("arn:aws-cn:scheduler:xx-custom-1:000000000000:schedule/team/nightly");
        schedule.setGroupName("team");
        schedule.setTarget(target);

        executionRole.assumeRefusal(schedule);

        verify(serviceRoles).refusal("arn:aws-cn:iam::000000000000:role/run", "000000000000",
                ServicePrincipals.of("scheduler"),
                "arn:aws-cn:scheduler:xx-custom-1:000000000000:schedule-group/team", List.of());
    }

    @Test
    void refusalNamesTheSessionTheRoleIsAssumedIn() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        String roleArn = "arn:aws:iam::000000000000:role/run";
        String session = RoleResourceAccessAuthorizer.sessionArn(roleArn);
        when(roleAccess.requestRefusal(eq(roleArn), eq("sns:Publish"), any(SentRequest.class), anyString(),
                anyString(), anyString(), any(PassedRoleLookups.class)))
                .thenReturn(Optional.of("User: " + session + " is not authorized to perform: sns:Publish"));
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config, roleAccess,
                mock(ServiceRoleAuthorizer.class), mock(PassedRoleLookups.class));
        Target target = new Target();
        target.setRoleArn(roleArn);
        Schedule schedule = new Schedule();
        schedule.setArn("arn:aws:scheduler:us-east-1:000000000000:schedule/default/nightly");
        schedule.setTarget(target);

        String message = executionRole.refusal(schedule, "sns:Publish", new SentRequest(null, Map.of()), "us-east-1")
                .orElseThrow();

        assertTrue(message.matches(Pattern.quote("User: " + session + "/")
                + "[0-9a-f]{32} is not authorized to perform: sns:Publish"), message);
    }
}

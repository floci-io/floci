package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.Target;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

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
}

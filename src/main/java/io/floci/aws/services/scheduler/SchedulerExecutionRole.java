package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.scheduler.model.Schedule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class SchedulerExecutionRole {

    private final EmulatorConfig config;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ServiceRoleAuthorizer serviceRoles;
    private final PassedRoleLookups passedRoles;

    @Inject
    public SchedulerExecutionRole(EmulatorConfig config, RoleResourceAccessAuthorizer roleAccess,
                                  ServiceRoleAuthorizer serviceRoles, PassedRoleLookups passedRoles) {
        this.config = config;
        this.roleAccess = roleAccess;
        this.serviceRoles = serviceRoles;
        this.passedRoles = passedRoles;
    }

    /** Scheduler gives {@code aws:SourceArn} the schedule group's ARN when it assumes the role. */
    Optional<String> assumeRefusal(Schedule schedule) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        String groupArn = new AwsArnUtils.Arn(owner.partition(), "scheduler", owner.region(), owner.accountId(),
                "schedule-group/" + schedule.getGroupName()).toString();
        return serviceRoles.refusal(schedule.getTarget().getRoleArn(), owner.accountId(),
                ServicePrincipals.of("scheduler"), groupArn, List.of());
    }

    Optional<String> refusal(Schedule schedule, String operation, SentRequest request, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        String roleArn = schedule.getTarget().getRoleArn();
        return roleAccess.requestRefusal(roleArn, operation, request, owner.partition(), region, owner.accountId(),
                passedRoles).map(message -> AccessDeniedMessages.withCaller(message, sessionArn(roleArn)));
    }

    // AWS names the session Scheduler assumes the role in.
    private static String sessionArn(String roleArn) {
        return RoleResourceAccessAuthorizer.sessionArn(roleArn) + "/" + UUID.randomUUID().toString().replace("-", "");
    }
}

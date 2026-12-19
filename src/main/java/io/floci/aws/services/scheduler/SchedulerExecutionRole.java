package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.scheduler.model.Schedule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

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

    /**
     * Why the role may not make {@code request}, the target's call for {@code operation}, or nothing when it may: the
     * same request made directly in the schedule's account and in {@code region}. It is checked in that account and
     * Region, which is where a resource the request names by name is found (a Redshift Serverless workgroup), as the
     * call itself then runs there; the dispatcher's own thread serves no request of the schedule's account.
     */
    Optional<String> refusal(Schedule schedule, String operation, JsonNode request, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        String roleArn = schedule.getTarget().getRoleArn();
        return RequestScopes.callAs(owner.accountId(), region, () -> ScheduleInvoker.LAMBDA_INVOKE.equals(operation)
                ? invokeRefusal(roleArn, operation, request, owner, region)
                : roleAccess.requestRefusal(roleArn, operation, request, owner.partition(), region, owner.accountId(),
                        passedRoles));
    }

    /**
     * {@link #refusal} for a Lambda Invoke of the function {@code request} names by its ARN: Lambda runs the function
     * an ARN names in that ARN's own account and Region ({@code LambdaService#resolveInvokeTarget}), so the call is
     * checked on that function alone. The request-resource table also checks an ARN of another account as the
     * caller's resource of that name, for a handler that might act on that one, which Lambda's Invoke never does.
     */
    private Optional<String> invokeRefusal(String roleArn, String operation, JsonNode request, AwsArnUtils.Arn owner,
                                           String region) {
        String functionArn = JsonNodes.asText(request.path("FunctionName"), null);
        return roleAccess.requestRefusalAs(operation, SentRequest.json(request), owner.partition(), region,
                owner.accountId(), (check, context) -> namesAnotherCopy(check.resource(), functionArn)
                        ? Optional.empty()
                        : roleAccess.refusal(roleArn, check.action(), check.resource(), region, context, request));
    }

    /** Whether {@code resource} is the function {@code functionArn} names, but in another account or Region. */
    private static boolean namesAnotherCopy(String resource, String functionArn) {
        if (functionArn == null || !AwsArnUtils.isArn(functionArn) || !AwsArnUtils.isArn(resource)
                || resource.equals(functionArn)) {
            return false;
        }
        AwsArnUtils.Arn checked = AwsArnUtils.parse(resource);
        AwsArnUtils.Arn invoked = AwsArnUtils.parse(functionArn);
        return checked.partition().equals(invoked.partition()) && checked.service().equals(invoked.service())
                && checked.resource().equals(invoked.resource());
    }
}

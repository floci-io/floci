package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.scheduler.model.Schedule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The role a schedule's target is called with. What its trust policy sees of EventBridge Scheduler comes from
 * {@code aws/scheduler-role-trust.json}, which {@code tools/aws/fetch_scheduler_role_trust.py} vendors from the
 * Scheduler User Guide.
 */
@ApplicationScoped
public class SchedulerExecutionRole {

    static final String RESOURCE = "aws/scheduler-role-trust.json";
    private static final JsonNode TRUST = VendoredResources.read(RESOURCE, "Scheduler role trust",
            input -> JacksonConfig.jsonMapper().readTree(input));
    /** What the guide marks as replaceable: in the resource of the source ARN, the schedule group's name. */
    private static final Pattern REPLACEABLE = Pattern.compile("\\$\\{[^}]+}");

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

    /**
     * Why Scheduler may not assume the schedule's role: it calls for the schedule's group, whose ARN is the
     * {@code aws:SourceArn} the guide has a trust policy name.
     */
    Optional<String> assumeRefusal(Schedule schedule) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        AwsArnUtils.Arn source = AwsArnUtils.parse(given(TRUST.path("conditions"),
                IamGlobalConditionKeys.key(ValueSource.SOURCE_ARN)));
        String groupArn = new AwsArnUtils.Arn(owner.partition(), source.service(), owner.region(), owner.accountId(),
                REPLACEABLE.matcher(source.resource()).replaceAll(Matcher.quoteReplacement(schedule.getGroupName())))
                .toString();
        return serviceRoles.refusal(schedule.getTarget().getRoleArn(), owner.accountId(), given(TRUST, "principal"),
                groupArn, List.of());
    }

    private static String given(JsonNode node, String name) {
        String value = node.path(name).asString("");
        if (value.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " carries no " + name);
        }
        return value;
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

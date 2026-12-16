package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.scheduler.model.Schedule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Optional;

@ApplicationScoped
public class SchedulerExecutionRole {

    private final EmulatorConfig config;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final RegionResolver regionResolver;

    @Inject
    public SchedulerExecutionRole(EmulatorConfig config, RoleResourceAccessAuthorizer roleAccess,
                                  RegionResolver regionResolver) {
        this.config = config;
        this.roleAccess = roleAccess;
        this.regionResolver = regionResolver;
    }

    Optional<String> refusal(Schedule schedule, String operation, JsonNode request, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        String accountId = regionResolver.getDefaultAccountId();
        String partition = AwsRegions.partitionFor(region);
        if (schedule.getArn() != null && AwsArnUtils.isArn(schedule.getArn())) {
            AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
            accountId = owner.accountId();
            partition = owner.partition();
        }
        return roleAccess.requestRefusal(schedule.getTarget().getRoleArn(), operation, request, partition, region,
                accountId);
    }
}

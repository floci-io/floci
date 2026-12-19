package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The execution role's check of a target's call is made in the schedule's account and in the call's Region, where the
 * call then runs: a resource the request names by name, such as a Redshift Serverless workgroup, is the one of that
 * name there. The dispatcher's thread serves no request of the schedule's account.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SchedulerExecutionRoleScopeIntegrationTest {

    @Inject
    SchedulerExecutionRole executionRole;

    @Inject
    RegionResolver regionResolver;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @InjectMock
    RoleResourceAccessAuthorizer roleAccess;

    @Test
    void aTargetsCallIsCheckedInTheSchedulesAccountAndTheCallsRegion() throws Exception {
        List<String> seen = new ArrayList<>();
        when(roleAccess.requestRefusal(anyString(), anyString(), any(JsonNode.class), anyString(), anyString(),
                anyString(), any())).thenAnswer(call -> {
                    seen.add(regionResolver.getAccountId() + "/" + regionResolver.getRegion());
                    return Optional.empty();
                });
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:executeStatement");
        target.setRoleArn("arn:aws:iam::111122223333:role/statements");
        Schedule schedule = new Schedule();
        schedule.setName("nightly");
        schedule.setGroupName("default");
        schedule.setArn("arn:aws:scheduler:us-east-1:111122223333:schedule/default/nightly");
        schedule.setTarget(target);

        executionRole.refusal(schedule, "redshift-data:ExecuteStatement", mapper.readTree("""
                {"WorkgroupName":"wg-1","Database":"dev","Sql":"select 1"}
                """), "eu-west-1");

        assertEquals(List.of("111122223333/eu-west-1"), seen);
    }
}

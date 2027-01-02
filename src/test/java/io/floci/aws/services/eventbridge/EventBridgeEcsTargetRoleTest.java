package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A rule's Amazon ECS target, reached as the role in its RoleArn: the RunTask it makes is decided as the same request
 * signed by the role, and a refused one runs no task and is refused as ECS refuses a caller.
 */
// The invoker builds its API destination client; the class opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventBridgeEcsTargetRoleTest {

    private static final String ACCOUNT = "111111111111";
    private static final String RULE = "arn:aws:events:us-west-2:" + ACCOUNT + ":rule/orders";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/delivery";
    private static final String CLUSTER = "arn:aws:ecs:us-west-2:" + ACCOUNT + ":cluster/orders";
    private static final String TASK = "arn:aws:ecs:us-west-2:" + ACCOUNT + ":task-definition/orders:3";

    private EcsService ecsService;
    private RuleTargetRoles targetRoles;
    private EventBridgeInvoker invoker;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ecsService = mock(EcsService.class);
        ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        targetRoles = mock(RuleTargetRoles.class);
        when(targetRoles.targetRefusal(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        when(targetRoles.sentRefusal(anyString(), anyString(), any(JsonNode.class), anyString(), anyString()))
                .thenReturn(Optional.empty());
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(ACCOUNT);
        invoker = new EventBridgeInvoker(null, null, null, null, null, null, null, ecsService,
                new EcsJsonHandler(ecsService, JacksonConfig.jsonMapper(), new HostVolumePolicy(config)), null,
                mock(RedshiftDataService.class), null, mock(ServiceRegistry.class), resolver,
                JacksonConfig.jsonMapper(), config, null, null, serviceRoles, targetRoles);
    }

    // Catches: the role asked only to be trusted, so a role refused RunTask still runs the target's tasks.
    @Test
    void aRunTaskTheRoleIsRefusedRunsNoTask() {
        when(targetRoles.sentRefusal(eq(ROLE), eq(CLUSTER), any(JsonNode.class), eq("us-west-2"), eq(ACCOUNT)))
                .thenReturn(Optional.of("not allowed"));

        AwsException refusal = assertThrows(AwsException.class,
                () -> invoker.invokeTarget(target(), "{\"detail\":{}}", "us-west-2", RULE));

        assertEquals("AccessDeniedException", refusal.getErrorCode());
        assertEquals("not allowed", refusal.getMessage());
        verify(ecsService, never()).runTask(any(), anyString());
    }

    // Catches: the request decided without the task definition or cluster the guide's statement names.
    @Test
    void theRunTaskDecidedIsTheOneTheTargetMakes() {
        invoker.invokeTarget(target(), "{\"detail\":{}}", "us-west-2", RULE);

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(targetRoles).sentRefusal(eq(ROLE), eq(CLUSTER), request.capture(), eq("us-west-2"), eq(ACCOUNT));
        assertEquals(CLUSTER, request.getValue().path("cluster").asString());
        assertEquals(TASK, request.getValue().path("taskDefinition").asString());
        verify(ecsService).runTask(any(), eq("us-west-2"));
    }

    // Catches: a managed rule's target, which only the service could set, asked for the account's role.
    @Test
    void aManagedRulesTargetIsNotDecidedAsARole() {
        invoker.invokeManagedTarget(target(), "{\"detail\":{}}", "us-west-2", RULE);

        verify(targetRoles, never()).sentRefusal(anyString(), anyString(), any(JsonNode.class), anyString(),
                anyString());
        verify(ecsService).runTask(any(), eq("us-west-2"));
    }

    @Test
    void theTableReachesAClusterThroughRunTask() {
        assertEquals("ecs:RunTask", IamAuthorizedActions.ruleTargets().neededFor(CLUSTER).get(0).call());
    }

    private static Target target() {
        Target target = new Target("t-1", CLUSTER, null, null);
        target.setRoleArn(ROLE);
        EcsParameters ecs = new EcsParameters();
        ecs.setTaskDefinitionArn(TASK);
        target.setEcsParameters(ecs);
        return target;
    }
}

package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What the role of a rule's target is asked for beside its trust, as the generated table gives what the EventBridge
 * user guide's roles page says a target of each type needs.
 */
class RuleTargetRolesTest {

    private static final String ACCOUNT = "111111111111";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/delivery";
    private static final String STREAM = "arn:aws:kinesis:us-west-2:" + ACCOUNT + ":stream/orders";
    private static final String BUS = "arn:aws:events:us-west-2:" + ACCOUNT + ":event-bus/central";
    private static final String QUEUE = "arn:aws:sqs:us-west-2:" + ACCOUNT + ":orders";
    private static final String CLUSTER = "arn:aws:ecs:us-west-2:" + ACCOUNT + ":cluster/orders";

    private EmulatorConfig config;
    private RoleResourceAccessAuthorizer roleAccess;
    private PassedRoleLookups passedRoles;
    private RuleTargetRoles roles;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        roleAccess = mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.resourceRefusal(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        passedRoles = mock(PassedRoleLookups.class);
        roles = new RuleTargetRoles(config, roleAccess, passedRoles);
    }

    // Catches: the role asked for an action of its own choosing, or on a resource other than the target.
    @Test
    void aTargetsRoleIsAskedForEachActionTheTableGivesItsTypeOnTheTargetInItsRegion() {
        when(roleAccess.resourceRefusal(ROLE, IamAuthorizedActions.ruleTargets().actionsOn(STREAM).get(0), STREAM,
                "us-west-2")).thenReturn(Optional.of("not allowed"));

        assertEquals(Optional.of("not allowed"), roles.targetRefusal(ROLE, STREAM, "us-west-2"));
        roles.targetRefusal(ROLE, BUS, "us-west-2");

        for (String action : IamAuthorizedActions.ruleTargets().actionsOn(BUS)) {
            verify(roleAccess).resourceRefusal(ROLE, action, BUS, "us-west-2");
        }
    }

    // Catches: a role asked for something on a target the guide reaches through its resource-based policy.
    @Test
    void aTargetTheTableGivesNoRoleActionAsksNothing() {
        assertEquals(Optional.empty(), roles.targetRefusal(ROLE, QUEUE, "us-west-2"));

        verifyNoInteractions(roleAccess);
    }

    // Catches: a cluster target's RunTask decided on the cluster alone, not as the request it makes, whose task
    // definition, cluster and passed roles the guide's statements name.
    @Test
    void aClusterTargetsRequestIsDecidedAsTheSameRequestMadeDirectly() {
        JsonNode request = JacksonConfig.jsonMapper().createObjectNode().put("cluster", CLUSTER);
        when(roleAccess.requestRefusal(anyString(), anyString(), any(SentRequest.class), anyString(), anyString(),
                anyString(), any(PassedRoleLookups.class))).thenReturn(Optional.of("not allowed"));

        assertEquals(Optional.of("not allowed"), roles.sentRefusal(ROLE, CLUSTER, request, "us-west-2", ACCOUNT));

        ArgumentCaptor<SentRequest> sent = ArgumentCaptor.forClass(SentRequest.class);
        String call = IamAuthorizedActions.ruleTargets().neededFor(CLUSTER).get(0).call();
        verify(roleAccess).requestRefusal(eq(ROLE), eq(call), sent.capture(), eq("aws"), eq("us-west-2"), eq(ACCOUNT),
                eq(passedRoles));
        assertEquals(request, sent.getValue().body());
    }

    // Catches: a rule's PutEvents onto a bus checked as a direct publish, whose events:eventBusInvocation is false,
    // where the guide says "A forwarded event is one that a rule or subscriber delivers to the bus, under a role that
    // you supplied".
    @Test
    void aBusTargetsPutEventsIsDecidedAsAForwardedEvent() {
        JsonNode request = JacksonConfig.jsonMapper().createObjectNode().put("EventBusName", BUS);
        String call = IamAuthorizedActions.ruleTargets().neededFor(BUS).get(0).call();
        assertTrue(IamConditionContextResolver.forwardsEvent(call), call);
        when(roleAccess.forwardedEventRefusal(anyString(), anyString(), any(), anyString(), anyString(), anyString(),
                any(PassedRoleLookups.class))).thenReturn(Optional.of("not allowed"));

        assertEquals(Optional.of("not allowed"), roles.sentRefusal(ROLE, BUS, request, "us-west-2", ACCOUNT));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, SentRequest>> forms = ArgumentCaptor.forClass(Map.class);
        verify(roleAccess).forwardedEventRefusal(eq(ROLE), eq(call), forms.capture(), eq("aws"), eq("us-west-2"),
                eq(ACCOUNT), eq(passedRoles));
        assertEquals(request, forms.getValue().get(call).body());
        verify(roleAccess, never()).requestRefusal(anyString(), anyString(), any(SentRequest.class), anyString(),
                anyString(), anyString(), any(PassedRoleLookups.class));
    }

    @Test
    void nothingIsAskedWithEnforcementOff() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertEquals(Optional.empty(), roles.targetRefusal(ROLE, STREAM, "us-west-2"));
        assertEquals(Optional.empty(), roles.sentRefusal(ROLE, CLUSTER,
                JacksonConfig.jsonMapper().createObjectNode(), "us-west-2", ACCOUNT));

        verifyNoInteractions(roleAccess);
    }

    @Test
    void theTableGivesAStreamAndAClusterWhatTheGuideAsks() {
        assertEquals(List.of("kinesis:PutRecord"), IamAuthorizedActions.ruleTargets().actionsOn(STREAM));
        assertEquals("ecs:RunTask", IamAuthorizedActions.ruleTargets().neededFor(CLUSTER).get(0).call());
    }
}

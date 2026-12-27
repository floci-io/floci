package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ApsResourcePolicyProviderTest {

    private static final String OWNER = "111122223333";
    private static final String CALLER = "444455556666";
    private static final String WORKSPACE_ID = "ws-1a2b3c4d-0000-4000-8000-000000000000";
    private static final String WORKSPACE_ARN = "arn:aws:aps:us-east-1:" + OWNER + ":workspace/" + WORKSPACE_ID;
    /** The ARN a Prometheus-compatible request of {@link #CALLER} gives the workspace it names by its id alone. */
    private static final String AS_CALLED = "arn:aws:aps:us-east-1:" + CALLER + ":workspace/" + WORKSPACE_ID;
    private static final String WITH_RESOURCE = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"AWS\":\"444455556666\"},\"Action\":\"aps:QueryMetrics\",\"Resource\":\""
            + WORKSPACE_ARN + "\"}]}";
    private static final String WITHOUT_RESOURCE = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"AWS\":\"444455556666\"},\"Action\":\"aps:QueryMetrics\"}]}";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private ApsService workspaces;
    private ApsResourcePolicyProvider provider;

    @BeforeEach
    void setUp() {
        workspaces = mock(ApsService.class);
        provider = new ApsResourcePolicyProvider(workspaces, objectMapper);
        when(workspaces.resourcePolicyOf(any())).thenReturn(Optional.empty());
    }

    @Test
    void aWorkspaceComesWithItsPolicyAndTheAccountInItsArn() {
        when(workspaces.resourcePolicyOf(WORKSPACE_ARN)).thenReturn(Optional.of(WITH_RESOURCE));

        assertEquals(List.of(new ResourcePolicy(WITH_RESOURCE, OWNER)), provider.getResourcePolicies("aps",
                WORKSPACE_ARN));
    }

    @Test
    void aWorkspaceWithNoPolicyOrThatIsNotThereStillHasItsOwner() {
        assertEquals(List.of(new ResourcePolicy(null, OWNER)), provider.getResourcePolicies("aps", WORKSPACE_ARN));
    }

    @Test
    void aStatementWithNoResourceIsAttachedToTheWorkspace() throws Exception {
        when(workspaces.resourcePolicyOf(WORKSPACE_ARN)).thenReturn(Optional.of(WITHOUT_RESOURCE));

        String policy = provider.getResourcePolicies("aps", WORKSPACE_ARN).getFirst().policyDocument();

        JsonNode statement = objectMapper.readTree(policy).path("Statement").get(0);
        assertEquals(WORKSPACE_ARN, statement.path("Resource").asString());
        assertEquals("aps:QueryMetrics", statement.path("Action").asString());
    }

    // Catches: a Prometheus-compatible request of another account, which names the workspace by its id alone, decided
    // on a workspace of the caller's account that is not there, so the owner's policy never grants it.
    @Test
    void aPrometheusCompatibleActionReachesTheWorkspaceOfThatIdInTheAccountHoldingIt() {
        when(workspaces.heldInAnyAccount("us-east-1", WORKSPACE_ID)).thenReturn(Optional.of(workspace()));

        assertEquals(WORKSPACE_ARN, provider.resolveResourceArn(CALLER, "aps:QueryMetrics", AS_CALLED));
        assertEquals(WORKSPACE_ARN, provider.resolveResourceArn(CALLER, "aps:RemoteWrite", AS_CALLED));
    }

    // Catches: a caller's own workspace of that id replaced by another account's, or an action no workspace policy
    // gives (the vendored requirements leave DescribeWorkspace out), a call without one, an open id or an id no
    // account holds resolved to another account's workspace.
    @Test
    void anythingElseKeepsTheArnItWasCheckedOn() {
        when(workspaces.heldInAnyAccount("us-east-1", WORKSPACE_ID)).thenReturn(Optional.of(workspace()));
        when(workspaces.workspaceExists(AS_CALLED)).thenReturn(true);
        assertEquals(AS_CALLED, provider.resolveResourceArn(CALLER, "aps:QueryMetrics", AS_CALLED));

        when(workspaces.workspaceExists(AS_CALLED)).thenReturn(false);
        assertEquals(AS_CALLED, provider.resolveResourceArn(CALLER, "aps:DescribeWorkspace", AS_CALLED));
        assertEquals(AS_CALLED, provider.resolveResourceArn(CALLER, null, AS_CALLED));
        String open = "arn:aws:aps:us-east-1:" + CALLER + ":workspace/*";
        assertEquals(open, provider.resolveResourceArn(CALLER, "aps:QueryMetrics", open));

        when(workspaces.heldInAnyAccount("us-east-1", WORKSPACE_ID)).thenReturn(Optional.empty());
        assertEquals(AS_CALLED, provider.resolveResourceArn(CALLER, "aps:QueryMetrics", AS_CALLED));
        verify(workspaces, never()).heldInAnyAccount(anyString(), eq("*"));
    }

    @Test
    void onlyAWorkspaceNamedByItsIdTakesAPolicy() {
        for (String arn : List.of("arn:aws:aps:us-east-1:" + OWNER + ":workspace/*",
                "arn:aws:aps:us-east-1:" + OWNER + ":rulegroupsnamespace/ws-1/rules",
                "arn:aws:aps:us-east-1:" + OWNER + ":scraper/s-1",
                "arn:aws:s3:::bucket", "*")) {
            assertEquals(List.of(), provider.getResourcePolicies("aps", arn), arn);
        }
        verifyNoInteractions(workspaces);
    }

    private static PrometheusWorkspace workspace() {
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(WORKSPACE_ID);
        workspace.setArn(WORKSPACE_ARN);
        return workspace;
    }
}

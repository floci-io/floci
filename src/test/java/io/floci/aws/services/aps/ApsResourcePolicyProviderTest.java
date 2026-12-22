package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ApsResourcePolicyProviderTest {

    private static final String OWNER = "111122223333";
    private static final String WORKSPACE_ARN = "arn:aws:aps:us-east-1:" + OWNER
            + ":workspace/ws-1a2b3c4d-0000-4000-8000-000000000000";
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
}

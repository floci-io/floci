package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.Role;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.amplifygen3.model.Gen3IntegrationConnection;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrock.BedrockService.InferenceProfileView;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Gen3SessionPoliciesTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ENVIRONMENT = "arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/preview";
    private static final String CLUSTER = "arn:aws:dsql:us-east-1:000000000000:cluster/abc";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Gen3ConnectStore connect = new Gen3ConnectStore(AccountAwareStorageBackend.inMemory(ACCOUNT),
            AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT));
    private final BedrockService bedrock = mock(BedrockService.class);
    private final Gen3SessionPolicies policies = new Gen3SessionPolicies(connect, bedrock);

    @Test
    void scopedServersMayDoWhatTheirIntegrationsNeedOnTheirResources() {
        when(bedrock.heldProfile(any(), any())).thenReturn(Optional.empty());
        connect("aws:s3:bucket", "{\"S3\":{\"BucketArn\":\"arn:aws:s3:::files\"}}");
        connect("aws:dsql:cluster", "{\"Dsql\":{\"ClusterArn\":\"" + CLUSTER + "\"}}");
        connect("aws:bedrock:model", "{\"Bedrock\":{\"RegionName\":\"us-west-2\",\"ModelId\":\"m\"}}");

        assertEquals(json("""
                [{"Effect":"Allow","Action":["s3:GetObject","s3:PutObject","s3:DeleteObject","s3:ListBucket"],
                  "Resource":["arn:aws:s3:::files","arn:aws:s3:::files/*"]},
                 {"Effect":"Allow","Action":["dsql:DbConnectAdmin"],"Resource":["%s"]},
                 {"Effect":"Allow","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream",
                  "bedrock:GetInferenceProfile"],"Resource":["arn:aws:bedrock:us-west-2::foundation-model/m"]},
                 {"Effect":"Allow","Action":["bedrock:ListFoundationModels","bedrock:GetFoundationModel",
                  "bedrock:GetFoundationModelAvailability","bedrock:ListInferenceProfiles"],"Resource":["*"]}]"""
                .formatted(CLUSTER)), statements(false));
    }

    @Test
    void anotherDatabaseUserAndAProfileHaveTheirOwnGrants() {
        String profile = "arn:aws:bedrock:us-east-1:000000000000:inference-profile/us.m";
        when(bedrock.heldProfile("us.m", REGION)).thenReturn(Optional.of(new InferenceProfileView("us.m", profile, "p",
                null, List.of("east", "west"), Instant.EPOCH, Instant.EPOCH, "SYSTEM_DEFINED")));
        connect("aws:dsql:cluster",
                "{\"Dsql\":{\"ClusterArn\":\"" + CLUSTER + "\",\"DatabaseUser\":\"app\"}}");
        connect("aws:bedrock:model", "{\"Bedrock\":{\"RegionName\":\"us-east-1\",\"ModelId\":\"us.m\"}}");

        JsonNode statements = statements(false);

        assertEquals(json("[\"dsql:DbConnect\"]"), statements.get(0).get("Action"));
        assertEquals(json("[\"" + profile + "\",\"east\",\"west\"]"), statements.get(1).get("Resource"));
    }

    @Test
    void serversOfAnAppWithABackendReachTheBranchesOfTheirEnvironment() {
        assertEquals(json("""
                [{"Effect":"Allow","Action":["amplifygen3:Connect"],"Resource":["%s/branch/*"]},
                 {"Effect":"Allow","Action":["signin:CreateOAuth2Token"],
                  "Resource":["arn:aws:signin:*:*:service-principal/amplifygen3.amazonaws.com"]}]"""
                .formatted(ENVIRONMENT)), statements(true));
    }

    @Test
    void onlyTheRoleLimitsTheServersOfTheFullMode() {
        connect("custom", null);
        assertEquals(new Role("role", ENVIRONMENT, null), policies.roleOf(environment("FULL"), true, REGION));
        // A custom integration that stayed connected as the mode was changed gives nothing.
        assertEquals(json("[]"), statements(false));
    }

    @Test
    void policyMayHaveUpTo2048Bytes() {
        assertNull(policies.roleOf(environment("FULL"), false, REGION).sessionPolicy());
        assertFalse(Gen3SessionPolicies.tooLarge(new Role("role", ENVIRONMENT, null)));
        assertFalse(Gen3SessionPolicies.tooLarge(new Role("role", ENVIRONMENT, "x".repeat(2048))));
        assertTrue(Gen3SessionPolicies.tooLarge(new Role("role", ENVIRONMENT, "x".repeat(2049))));
    }

    private JsonNode statements(boolean backend) {
        return json(policies.roleOf(environment("SCOPED"), backend, REGION).sessionPolicy()).get("Statement");
    }

    private static Gen3Environment environment(String mode) {
        return new Gen3Environment("preview", ENVIRONMENT, "PREVIEW", 1, 1, json("{\"EnvironmentRoleArn\":\"role\","
                + "\"EnvironmentRolePermissionMode\":\"" + mode + "\"}").asObject(), Map.of(), Map.of());
    }

    private void connect(String type, String resource) {
        int number = connect.connections(REGION).size();
        String name = "i" + number;
        connect.put(new Gen3Integration(REGION, name, name, type, resource == null ? null : json(resource).asObject(),
                Map.of(), 1, null, Map.of()));
        connect.put(new Gen3IntegrationConnection(REGION, name, name, name, ENVIRONMENT, number));
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}

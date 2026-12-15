package io.floci.aws.services.lambda;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LambdaResourcePolicyProviderTest {

    private static final String OWNER = "111122223333";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:" + OWNER + ":function:my-function";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private LambdaService lambdaService;
    private LambdaLayerPolicyService layerPolicies;
    private LambdaResourcePolicyProvider provider;

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        when(lambdaService.policyStatements(OWNER, "us-east-1", "my-function")).thenReturn(List.of());
        layerPolicies = mock(LambdaLayerPolicyService.class);
        provider = new LambdaResourcePolicyProvider(lambdaService, layerPolicies, objectMapper);
    }

    /**
     * A layer version's policy is the statements its owner added, owned by the account in its ARN, so a call from
     * another account is judged against them: "the owner of that account must grant your account permission in a
     * resource-based policy". A version with none still names its owner.
     */
    @Test
    void aLayerVersionsPolicyIsItsOwnersStatements() throws Exception {
        String layerVersion = "arn:aws:lambda:us-east-1:" + OWNER + ":layer:shared:3";
        Map<String, Object> grant = Map.of("Sid", "share", "Effect", "Allow",
                "Principal", Map.of("AWS", "arn:aws:iam::444455556666:root"),
                "Action", "lambda:GetLayerVersion", "Resource", layerVersion);
        when(layerPolicies.policyStatements(layerVersion)).thenReturn(List.of(grant));
        when(layerPolicies.policyStatements("arn:aws:lambda:us-east-1:" + OWNER + ":layer:shared:4"))
                .thenReturn(List.of());

        List<ResourcePolicy> policies = provider.getResourcePolicies("lambda", layerVersion);

        JsonNode statements = objectMapper.readTree(policies.getFirst().policyDocument()).get("Statement");
        assertEquals("share", statements.get(0).get("Sid").asString());
        assertEquals(OWNER, policies.getFirst().ownerAccountId());
        List<ResourcePolicy> unshared = provider.getResourcePolicies("lambda",
                "arn:aws:lambda:us-east-1:" + OWNER + ":layer:shared:4");
        assertNull(unshared.getFirst().policyDocument());
        assertEquals(OWNER, unshared.getFirst().ownerAccountId());
    }

    @Test
    void theOwnerComesFromTheArnEvenWithoutAPolicy() {
        List<ResourcePolicy> policies = provider.getResourcePolicies("lambda", FUNCTION_ARN);

        assertEquals(1, policies.size());
        assertNull(policies.getFirst().policyDocument());
        assertEquals(OWNER, policies.getFirst().ownerAccountId());
    }

    @Test
    void everyStatementOnTheFunctionComesBackForAQualifiedArn() throws Exception {
        Map<String, Object> functionGrant = Map.of("Sid", "fn", "Effect", "Allow",
                "Principal", Map.of("AWS", "arn:aws:iam::444455556666:root"),
                "Action", "lambda:InvokeFunction", "Resource", FUNCTION_ARN);
        Map<String, Object> aliasGrant = Map.of("Sid", "alias", "Effect", "Allow",
                "Principal", Map.of("AWS", "arn:aws:iam::444455556666:root"),
                "Action", "lambda:InvokeFunction", "Resource", FUNCTION_ARN + ":live");
        when(lambdaService.policyStatements(OWNER, "us-east-1", "my-function"))
                .thenReturn(List.of(functionGrant, aliasGrant));

        List<ResourcePolicy> policies = provider.getResourcePolicies("lambda", FUNCTION_ARN + ":live");

        JsonNode statements = objectMapper.readTree(policies.getFirst().policyDocument()).get("Statement");
        assertEquals(2, statements.size());
        assertEquals(FUNCTION_ARN, statements.get(0).get("Resource").asString());
        assertEquals(FUNCTION_ARN + ":live", statements.get(1).get("Resource").asString());
        assertEquals(OWNER, policies.getFirst().ownerAccountId());
    }

    @Test
    void aFunctionCheckedUnderAnotherServicesScopeIsStillSupplied() {
        List<ResourcePolicy> policies = provider.getResourcePolicies("secretsmanager", FUNCTION_ARN);

        assertEquals(OWNER, policies.getFirst().ownerAccountId());
    }

    /**
     * A layer version has a policy of its own ({@link #aLayerVersionsPolicyIsItsOwnersStatements}); a layer does not.
     */
    @Test
    void resourcesThatAreNotFunctionsOrLayerVersionsAreLeftToOtherProviders() {
        assertTrue(provider.getResourcePolicies("lambda", "*").isEmpty());
        assertTrue(provider.getResourcePolicies("lambda", "arn:aws:lambda:us-east-1:" + OWNER + ":layer:my-layer")
                .isEmpty());
        assertTrue(provider.getResourcePolicies("lambda",
                "arn:aws:lambda:us-east-1:" + OWNER + ":event-source-mapping:fa123456-14a1-4fd2-9fec-83de64ad683d").isEmpty());
        assertTrue(provider.getResourcePolicies("s3", "arn:aws:s3:::bucket/key").isEmpty());
    }
}

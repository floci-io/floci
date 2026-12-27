package io.floci.aws.services.msk;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.MskClusterPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MskResourcePolicyProviderTest {

    private static final String OWNER = "111122223333";
    private static final String CLUSTER_ARN = "arn:aws:kafka:us-east-1:" + OWNER
            + ":cluster/demo/5f6b1d2e-0000-4000-8000-000000000000-1";
    /** A statement denying the owner's own account a read of the policy, naming no resource. */
    private static final String DENY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Principal\":{\"AWS\":\"" + OWNER + "\"},\"Action\":\"kafka:GetClusterPolicy\"}]}";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private MskService clusters;
    private MskResourcePolicyProvider provider;

    @BeforeEach
    void setUp() {
        clusters = mock(MskService.class);
        provider = new MskResourcePolicyProvider(clusters, objectMapper);
        when(clusters.getClusterForAccount(any(), any())).thenReturn(Optional.empty());
        when(clusters.clusterPolicyForAccount(any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void aClusterComesWithItsPolicyAttachedToItAndTheAccountInItsArn() throws Exception {
        when(clusters.getClusterForAccount(OWNER, CLUSTER_ARN)).thenReturn(Optional.of(new MskCluster()));
        when(clusters.clusterPolicyForAccount(OWNER, CLUSTER_ARN))
                .thenReturn(Optional.of(new MskClusterPolicy(DENY, "K0000000000001")));

        List<ResourcePolicy> policies = provider.getResourcePolicies("kafka", CLUSTER_ARN);

        assertEquals(1, policies.size());
        assertEquals(OWNER, policies.getFirst().ownerAccountId());
        JsonNode statement = objectMapper.readTree(policies.getFirst().policyDocument()).path("Statement").get(0);
        assertEquals("Deny", statement.path("Effect").asString());
        assertEquals(CLUSTER_ARN, statement.path("Resource").asString());
    }

    // Catches: a topic or group of a cluster decided without the cluster's policy, which the AMP user guide has grant
    // the scraper's role actions on them, a group whose ID holds a * taken for a pattern, or a statement naming no
    // resource taken to name the topic.
    @Test
    void aTopicOrAGroupComesWithItsClustersPolicyAttachedToTheCluster() throws Exception {
        when(clusters.getClusterForAccount(OWNER, CLUSTER_ARN)).thenReturn(Optional.of(new MskCluster()));
        when(clusters.clusterPolicyForAccount(OWNER, CLUSTER_ARN))
                .thenReturn(Optional.of(new MskClusterPolicy(DENY, "K0000000000001")));

        for (String arn : List.of(CLUSTER_ARN.replace(":cluster/", ":topic/") + "/orders",
                CLUSTER_ARN.replace(":cluster/", ":group/") + "/payments-g1",
                CLUSTER_ARN.replace(":cluster/", ":group/") + "/jobs-*")) {
            List<ResourcePolicy> policies = provider.getResourcePolicies("kafka-cluster", arn);

            assertEquals(1, policies.size(), arn);
            assertEquals(OWNER, policies.getFirst().ownerAccountId());
            JsonNode statement = objectMapper.readTree(policies.getFirst().policyDocument()).path("Statement").get(0);
            assertEquals(CLUSTER_ARN, statement.path("Resource").asString(), arn);
        }
    }

    @Test
    void aClusterWithNoPolicyIsStillItsAccounts() {
        when(clusters.getClusterForAccount(OWNER, CLUSTER_ARN)).thenReturn(Optional.of(new MskCluster()));

        assertEquals(List.of(new ResourcePolicy(null, OWNER)), provider.getResourcePolicies("kafka", CLUSTER_ARN));
    }

    @Test
    void anArnNamingNoClusterGetsNothing() {
        for (String arn : List.of(CLUSTER_ARN, "arn:aws:kafka:us-east-1:" + OWNER + ":cluster/demo/*",
                "arn:aws:kafka:us-east-1:" + OWNER + ":group/demo/*/payments",
                "arn:aws:kafka:us-east-1:" + OWNER + ":configuration/settings/5f6b1d2e-1",
                "arn:aws:s3:::bucket", "*")) {
            assertEquals(List.of(), provider.getResourcePolicies("kafka", arn), arn);
        }
        verify(clusters, never()).clusterPolicyForAccount(any(), any());
    }
}

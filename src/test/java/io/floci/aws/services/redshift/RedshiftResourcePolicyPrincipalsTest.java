package io.floci.aws.services.redshift;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A cluster's resource policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class RedshiftResourcePolicyPrincipalsTest {

    private static final String CLUSTER_ARN = "arn:aws:redshift:" + REGION + ":" + ACCOUNT + ":cluster:kept";

    @TempDir
    Path dir;

    @Test
    void aClusterPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        Cluster cluster = new Cluster();
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.setClusterResourcePolicy(eq(CLUSTER_ARN), anyString(), any())).thenAnswer(call -> {
            cluster.setResourcePolicy(call.getArgument(1));
            cluster.setResourcePolicyPrincipalIds(call.<Map<String, String>>getArgument(2));
            return Optional.of(cluster);
        });
        when(redshift.findClusterByArn(CLUSTER_ARN)).thenReturn(Optional.of(cluster));
        RedshiftResourcePolicies policies = new RedshiftResourcePolicies(redshift,
                mock(RedshiftServerlessService.class), fixture.regionResolver(), JacksonConfig.jsonMapper(),
                fixture.iam());
        String put = policies.put(CLUSTER_ARN,
                KeptPrincipalFixture.policy("redshift:CreateInboundIntegration", CLUSTER_ARN)).policy();
        assertTrue(put.contains(KeptPrincipalFixture.ROLE_ARN), put);
        assertEquals(put, policies.get(CLUSTER_ARN).policy());

        fixture.recreateRole("");
        assertEquals(put.replace(KeptPrincipalFixture.ROLE_ARN, fixture.roleId()), policies.get(CLUSTER_ARN).policy());
    }
}

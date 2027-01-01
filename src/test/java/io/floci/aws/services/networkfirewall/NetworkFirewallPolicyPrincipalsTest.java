package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A rule group's resource policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class NetworkFirewallPolicyPrincipalsTest {

    private static final String RULE_GROUP_ARN = "arn:aws:network-firewall:" + REGION + ":" + ACCOUNT
            + ":stateful-rulegroup/kept";

    @TempDir
    Path dir;

    @Test
    void aResourcePolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        NetworkFirewallResourcePolicies policies = new NetworkFirewallResourcePolicies(new InMemoryStorage<>(),
                new InMemoryStorage<>(), JacksonConfig.jsonMapper(), fixture.iam());
        String policy = KeptPrincipalFixture.policy("network-firewall:ListRuleGroups", RULE_GROUP_ARN);
        policies.put(RULE_GROUP_ARN, policy);

        assertEquals(Optional.of(policy), policies.get(RULE_GROUP_ARN));

        String kept = fixture.recreateRole(policy);
        assertEquals(Optional.of(kept), policies.get(RULE_GROUP_ARN));

        policies.delete(RULE_GROUP_ARN);
        assertEquals(Optional.empty(), policies.get(RULE_GROUP_ARN));
    }
}

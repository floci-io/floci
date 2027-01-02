package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.wafv2.model.RuleGroup;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A rule group's permission policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class WafV2PermissionPolicyPrincipalsTest {

    @TempDir
    Path dir;

    @Test
    void aPermissionPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        WafV2Service service = new WafV2Service(new InMemoryStorageFactory(ACCOUNT), fixture.regionResolver(),
                JacksonConfig.jsonMapper(), fixture.iam());
        String arn = service.createRuleGroup(new RuleGroup(), "REGIONAL", "kept", REGION).getArn();
        String policy = KeptPrincipalFixture.policy("wafv2:GetRuleGroup", arn);
        service.putPermissionPolicy(arn, policy);
        assertEquals(policy, service.getPermissionPolicy(arn));

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.getPermissionPolicy(arn));
        assertEquals(Optional.of(kept), service.storedPermissionPolicy(arn));
    }
}

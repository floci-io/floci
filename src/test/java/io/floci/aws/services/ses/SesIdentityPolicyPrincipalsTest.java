package io.floci.aws.services.ses;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A sending authorization policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class SesIdentityPolicyPrincipalsTest {

    private static final String IDENTITY = "sender@example.com";
    private static final String IDENTITY_ARN = "arn:aws:ses:" + REGION + ":" + ACCOUNT + ":identity/" + IDENTITY;

    @TempDir
    Path dir;

    @Test
    void anIdentityPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        SesPolicyService service = new SesPolicyService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                JacksonConfig.jsonMapper(), fixture.iam());
        String policy = KeptPrincipalFixture.policy("ses:SendEmail", IDENTITY_ARN);
        service.putIdentityPolicy(IDENTITY, "send", policy, REGION);

        assertEquals(List.of(policy), service.storedIdentityPolicies(IDENTITY_ARN));

        String kept = fixture.recreateRole(policy);
        assertEquals(List.of(kept), service.storedIdentityPolicies(IDENTITY_ARN));
        assertEquals(Map.of("send", kept), service.getIdentityPolicies(IDENTITY, List.of("send"), REGION));
        assertEquals(Map.of("send", kept), service.listAllPolicies(IDENTITY, REGION));

        service.updateEmailIdentityPolicy(IDENTITY, "send", policy, REGION);
        assertEquals(List.of(policy), service.storedIdentityPolicies(IDENTITY_ARN));
    }
}

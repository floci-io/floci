package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A runtime's resource policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class BedrockAgentCoreResourcePolicyPrincipalsTest {

    private static final String RUNTIME_ARN = "arn:aws:bedrock-agentcore:" + REGION + ":" + ACCOUNT
            + ":runtime/kept-a1b2c3d4e5";

    @TempDir
    Path dir;

    @Test
    void aResourcePolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        BedrockAgentCoreResourcePolicyService service = new BedrockAgentCoreResourcePolicyService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), fixture.iam());
        String policy = KeptPrincipalFixture.policy("bedrock-agentcore:InvokeAgentRuntime", RUNTIME_ARN);
        assertEquals(policy, service.put(RUNTIME_ARN, policy));
        assertEquals(policy, service.get(RUNTIME_ARN));

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.get(RUNTIME_ARN));
        assertEquals(Optional.of(kept), service.stored(RUNTIME_ARN));
    }
}

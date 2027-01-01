package io.floci.aws.services.oam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.oam.model.OamSink;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A sink policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class OamSinkPolicyPrincipalsTest {

    @TempDir
    Path dir;

    @Test
    void aSinkPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        OamService service = new OamService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), fixture.regionResolver(), JacksonConfig.jsonMapper(),
                null, fixture.iam());
        String arn = service.createSink("kept", Map.of(), REGION).getArn();
        String policy = KeptPrincipalFixture.policy("oam:CreateLink", "*");
        service.putSinkPolicy(arn, policy);
        assertEquals(policy, service.policyAsKept(service.getSink(arn)));

        String kept = fixture.recreateRole(policy);
        OamSink sink = service.getSink(arn);
        assertEquals(kept, service.policyAsKept(sink));
        assertEquals(Optional.of(kept), service.storedSinkPolicy(arn));
    }
}

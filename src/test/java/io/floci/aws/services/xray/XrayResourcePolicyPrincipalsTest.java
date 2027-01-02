package io.floci.aws.services.xray;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** An X-Ray resource policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class XrayResourcePolicyPrincipalsTest {

    @TempDir
    Path dir;

    @Test
    void aResourcePolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        XrayResourcePolicyService service = new XrayResourcePolicyService(new InMemoryStorageFactory(ACCOUNT), null,
                null, fixture.regionResolver(), mapper, Clock.systemUTC(), fixture.iam());
        String policy = KeptPrincipalFixture.policy("xray:PutTraceSegments", "*");
        assertEquals(policy, service.put("PutResourcePolicy", mapper.createObjectNode().put("PolicyName", "kept")
                .put("PolicyDocument", policy).put("BypassPolicyLockoutCheck", true), REGION).document());

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.list(mapper.createObjectNode(), REGION).getFirst().document());
    }
}

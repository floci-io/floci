package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An event bus policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class EventBridgeBusPolicyPrincipalsTest {

    private static final String BUS_ARN = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":event-bus/default";

    @TempDir
    Path dir;

    @Test
    void aBusPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        EventBridgeService service = EventBridgeTargetLookupFixtures.service(new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), fixture.regionResolver());
        service.useIamService(fixture.iam());
        String policy = KeptPrincipalFixture.policy("events:PutEvents", BUS_ARN);
        service.putPermission("default", null, null, null, null, policy, REGION);

        assertEquals(Optional.of(policy), service.findBusPolicy(BUS_ARN));

        String kept = fixture.recreateRole(policy);
        assertEquals(Optional.of(kept), service.findBusPolicy(BUS_ARN));

        // A statement added since keeps the deleted role's statement as its id, not the role now under its name.
        service.putPermission("default", "events:PutEvents", "111122223333", "other", null, null, REGION);
        String edited = service.findBusPolicy(BUS_ARN).orElseThrow();
        assertTrue(edited.contains("\"" + fixture.roleId() + "\""), edited);
        assertTrue(edited.contains("\"other\""), edited);
    }
}

package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A destination's access policy and a resource policy keep each role or user they name by unique id
 * ({@link KeptPrincipalFixture}).
 */
class CloudWatchLogsPolicyPrincipalsTest {

    private static final String DESTINATION_ARN = "arn:aws:logs:" + REGION + ":" + ACCOUNT + ":destination:kept";

    @TempDir
    Path dir;

    @Test
    void aDestinationAccessPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        CloudWatchLogsCrossAccountService service = new CloudWatchLogsCrossAccountService(new InMemoryStorage<>(),
                new InMemoryStorage<>(), fixture.regionResolver(), JacksonConfig.jsonMapper());
        service.useIamService(fixture.iam());
        service.putDestination("kept", "arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/target",
                KeptPrincipalFixture.ROLE_ARN, Map.of(), REGION);
        String policy = KeptPrincipalFixture.policy("logs:PutSubscriptionFilter", DESTINATION_ARN);
        service.putDestinationPolicy("kept", policy, REGION);

        assertEquals(Optional.of(policy), service.storedDestinationPolicy(DESTINATION_ARN));

        String kept = fixture.recreateRole(policy);
        assertEquals(Optional.of(kept), service.storedDestinationPolicy(DESTINATION_ARN));
    }

    @Test
    void aResourcePolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        CloudWatchLogsService service = new CloudWatchLogsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), 10_000,
                fixture.regionResolver());
        service.useIamService(fixture.iam());
        String policy = KeptPrincipalFixture.policy("logs:PutLogEvents", "*");
        service.putResourcePolicy("kept", policy, null, null, REGION);

        assertEquals(policy, service.policyAsKept(service.describeResourcePolicies(false, null, REGION).getFirst()));

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.policyAsKept(service.describeResourcePolicies(false, null, REGION).getFirst()));
    }
}

package io.floci.aws.services.kinesis;

import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stream's and a consumer's resource policy keep each role or user they name by unique id. */
class KinesisResourcePolicyPrincipalsTest {

    @TempDir
    Path dir;

    @Test
    void streamAndConsumerPoliciesKeepTheirPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        KinesisService service = new KinesisService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                fixture.regionResolver());
        service.useIamService(fixture.iam());
        String streamArn = service.createStream("kept", 1, REGION).getStreamArn();
        String consumerArn = service.registerStreamConsumer(streamArn, "reader", REGION).getConsumerArn();
        String streamPolicy = KeptPrincipalFixture.policy("kinesis:GetRecords", streamArn);
        String consumerPolicy = KeptPrincipalFixture.policy("kinesis:SubscribeToShard", consumerArn);
        service.putResourcePolicy(streamArn, streamPolicy, REGION);
        service.putResourcePolicy(consumerArn, consumerPolicy, REGION);

        assertEquals(streamPolicy, service.getResourcePolicy(streamArn, REGION));

        String keptStream = fixture.recreateRole(streamPolicy);
        assertEquals(keptStream, service.getResourcePolicy(streamArn, REGION));
        assertEquals(consumerPolicy.replace(KeptPrincipalFixture.ROLE_ARN, fixture.roleId()),
                service.getResourcePolicy(consumerArn, REGION));
    }
}

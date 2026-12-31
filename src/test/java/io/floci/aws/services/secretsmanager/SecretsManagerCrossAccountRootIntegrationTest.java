package io.floci.aws.services.secretsmanager;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.SecretsManagerException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An account root reaches a secret of another account only as that account's resource policy allows it: "AWS allows
 * the request only if both account policy evaluations allow the request" (IAM's cross-account policy evaluation
 * logic). A secret with no resource policy grants another account nothing, so the other account's root is refused,
 * and a policy naming that account lets it read the secret.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SecretsManagerCrossAccountRootIntegrationTest {

    private static final String OWNER = "000000000961";
    private static final String OTHER = "000000000962";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anotherAccountsRootReadsASecretOnlyAsItsPolicyAllows() {
        String name = "cross-root-" + UUID.randomUUID().toString().substring(0, 8);
        try (SecretsManagerClient owner = client(OWNER); SecretsManagerClient other = client(OTHER)) {
            String arn = owner.createSecret(request -> request.name(name).secretString("shared")).arn();
            cleanup.register(() -> {
                try (SecretsManagerClient admin = client(OWNER)) {
                    admin.deleteSecret(request -> request.secretId(name).forceDeleteWithoutRecovery(true));
                }
            });

            SecretsManagerException denied = assertThrows(SecretsManagerException.class,
                    () -> other.getSecretValue(request -> request.secretId(arn)));
            assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());

            owner.putResourcePolicy(request -> request.secretId(name).resourcePolicy("""
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                    "Principal":{"AWS":"arn:aws:iam::%s:root"},\
                    "Action":"secretsmanager:GetSecretValue","Resource":"*"}]}""".formatted(OTHER)));
            assertEquals("shared", other.getSecretValue(request -> request.secretId(arn)).secretString());
        }
    }

    private static SecretsManagerClient client(String accountId) {
        return AwsTestClients.create(SecretsManagerClient.builder(), accountId, Region.US_EAST_1, baseUri);
    }
}

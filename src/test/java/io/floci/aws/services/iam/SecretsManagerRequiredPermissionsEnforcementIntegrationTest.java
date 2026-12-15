package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.FilterNameStringType;
import software.amazon.awssdk.services.secretsmanager.model.SecretsManagerException;

import java.net.URI;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Secrets Manager request is checked for the actions the API reference's required permissions say it needs beside
 * its own: "If you use filters, you must also have secretsmanager:ListSecrets" (BatchGetSecretValue), "To add replica
 * Regions, you must also have secretsmanager:ReplicateSecretToRegions" (CreateSecret), and "Required permissions:
 * secretsmanager:ValidateResourcePolicy and secretsmanager:PutResourcePolicy" (ValidateResourcePolicy, with or without
 * a secret named). A request that does not do what a clause says needs nothing more than its own action.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SecretsManagerRequiredPermissionsEnforcementIntegrationTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":"*","Resource":"*"}}""";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aBatchReadUsingFiltersNeedsListSecrets() {
        String name = createSecret();
        try (SecretsManagerClient reading = userAllowed("secretsmanager:BatchGetSecretValue",
                "secretsmanager:GetSecretValue");
             SecretsManagerClient listing = userAllowed("secretsmanager:BatchGetSecretValue",
                     "secretsmanager:GetSecretValue", "secretsmanager:ListSecrets")) {
            refused("secretsmanager:ListSecrets", () -> reading.batchGetSecretValue(r -> r.filters(
                    filter -> filter.key(FilterNameStringType.NAME).values(name))));
            assertEquals(1, listing.batchGetSecretValue(r -> r.filters(
                    filter -> filter.key(FilterNameStringType.NAME).values(name))).secretValues().size());
            assertEquals(1, reading.batchGetSecretValue(r -> r.secretIdList(name)).secretValues().size());
        }
    }

    @Test
    void aCreateAddingReplicaRegionsNeedsReplicateSecretToRegions() {
        String replicated = "replicated-" + UUID.randomUUID().toString().substring(0, 8);
        String plain = "plain-" + UUID.randomUUID().toString().substring(0, 8);
        try (SecretsManagerClient creating = userAllowed("secretsmanager:CreateSecret");
             SecretsManagerClient replicating = userAllowed("secretsmanager:CreateSecret",
                     "secretsmanager:ReplicateSecretToRegions")) {
            refused("secretsmanager:ReplicateSecretToRegions", () -> creating.createSecret(r -> r.name(replicated)
                    .secretString("v").addReplicaRegions(region -> region.region("eu-west-1"))));
            replicating.createSecret(r -> r.name(replicated).secretString("v")
                    .addReplicaRegions(region -> region.region("eu-west-1")));
            deleteLater(replicated);
            creating.createSecret(r -> r.name(plain).secretString("v"));
            deleteLater(plain);
        }
    }

    @Test
    void validatingAResourcePolicyNeedsPutResourcePolicyWithOrWithoutASecret() {
        String name = createSecret();
        try (SecretsManagerClient validating = userAllowed("secretsmanager:ValidateResourcePolicy");
             SecretsManagerClient putting = userAllowed("secretsmanager:ValidateResourcePolicy",
                     "secretsmanager:PutResourcePolicy")) {
            refused("secretsmanager:PutResourcePolicy",
                    () -> validating.validateResourcePolicy(r -> r.secretId(name).resourcePolicy(POLICY)));
            assertTrue(putting.validateResourcePolicy(r -> r.secretId(name).resourcePolicy(POLICY))
                    .policyValidationPassed());
            // Naming no secret, it needs both where its own action is checked: on every resource.
            refused("secretsmanager:PutResourcePolicy",
                    () -> validating.validateResourcePolicy(r -> r.resourcePolicy(POLICY)));
            assertTrue(putting.validateResourcePolicy(r -> r.resourcePolicy(POLICY)).policyValidationPassed());
        }
    }

    private static void refused(String action, Runnable call) {
        SecretsManagerException denied = assertThrows(SecretsManagerException.class, call::run);
        assertEquals(400, denied.statusCode());
        assertTrue(denied.awsErrorDetails().errorMessage().contains(action), denied.awsErrorDetails().errorMessage());
    }

    private String createSecret() {
        String name = "required-" + UUID.randomUUID().toString().substring(0, 8);
        try (SecretsManagerClient admin = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT_ID,
                Region.US_EAST_1, baseUri)) {
            admin.createSecret(r -> r.name(name).secretString("v"));
        }
        deleteLater(name);
        return name;
    }

    private void deleteLater(String name) {
        cleanup.register(() -> {
            try (SecretsManagerClient admin = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT_ID,
                    Region.US_EAST_1, baseUri)) {
                admin.deleteSecret(r -> r.secretId(name).forceDeleteWithoutRecovery(true));
            }
        });
    }

    private SecretsManagerClient userAllowed(String... actions) {
        String userName = "secrets-" + UUID.randomUUID().toString().substring(0, 8);
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT_ID, "iam"),
                userName);
        String listed = Arrays.stream(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(","));
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "only",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[" + listed
                        + "],\"Resource\":\"*\"}]}");
        return AwsTestClients.create(SecretsManagerClient.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1, baseUri);
    }
}

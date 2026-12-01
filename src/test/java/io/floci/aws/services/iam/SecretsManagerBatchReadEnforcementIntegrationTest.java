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
import software.amazon.awssdk.services.secretsmanager.model.APIErrorType;
import software.amazon.awssdk.services.secretsmanager.model.BatchGetSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.FilterNameStringType;
import software.amazon.awssdk.services.secretsmanager.model.SecretValueEntry;
import software.amazon.awssdk.services.secretsmanager.model.SecretsManagerException;

import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Secrets Manager batch read needs {@code secretsmanager:GetSecretValue} on each secret it reads ("you must have
 * secretsmanager:GetSecretValue for each secret"), and answers a secret the caller may not read in {@code Errors}
 * while it returns the others, as AWS's own fidelity check records it
 * ({@code check_batch_get_secret_value_returns_partial_results_with_a_per_secret_error_for_a_denied_secret}): the
 * entry names the secret as it was requested, with {@code AccessDeniedException} and the denial's sentence.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SecretsManagerBatchReadEnforcementIntegrationTest {

    private static final String ACCOUNT_ID = "000000000000";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aSecretItsCallerIsDeniedIsAnErrorEntryAndTheOthersAreRead() {
        List<String> arns = List.of(createSecret("alpha"), createSecret("bravo"), createSecret("charlie"));
        String denied = arns.get(1);
        try (SecretsManagerClient reader = userAllowed("*", denied)) {
            SecretsManagerException single = assertThrows(SecretsManagerException.class,
                    () -> reader.getSecretValue(r -> r.secretId(denied)));
            assertEquals("AccessDeniedException", single.awsErrorDetails().errorCode());
            BatchGetSecretValueResponse read = reader.batchGetSecretValue(r -> r.secretIdList(arns));

            assertEquals(Set.of(arns.get(0), arns.get(2)), read.secretValues().stream().map(SecretValueEntry::arn)
                    .collect(Collectors.toSet()));
            assertEquals(1, read.errors().size(), read.errors().toString());
            APIErrorType error = read.errors().getFirst();
            assertEquals(denied, error.secretId());
            assertEquals("AccessDeniedException", error.errorCode());
            assertTrue(error.message().contains("is not authorized to perform: secretsmanager:GetSecretValue"),
                    error.message());
        }
    }

    @Test
    void aSecretTheCallersPolicyDoesNotAllowReadingIsAnErrorEntry() {
        String allowed = createSecret("readable");
        String other = createSecret("unreadable");
        try (SecretsManagerClient reader = userAllowed(allowed)) {
            BatchGetSecretValueResponse read = reader.batchGetSecretValue(r -> r.secretIdList(allowed, other));

            assertEquals(List.of(allowed), read.secretValues().stream().map(SecretValueEntry::arn).toList());
            assertEquals(List.of(other), read.errors().stream().map(APIErrorType::secretId).toList());
            assertEquals("AccessDeniedException", read.errors().getFirst().errorCode());
        }
    }

    @Test
    void aFilteredReadAnswersASecretItMayNotReadInErrorsByItsArn() {
        String prefix = "filtered-" + UUID.randomUUID().toString().substring(0, 8);
        String allowed = createSecret(prefix + "-readable");
        String other = createSecret(prefix + "-unreadable");
        try (SecretsManagerClient reader = userAllowed(allowed)) {
            BatchGetSecretValueResponse read = reader.batchGetSecretValue(r -> r.filters(
                    filter -> filter.key(FilterNameStringType.NAME).values(prefix)));

            assertEquals(List.of(allowed), read.secretValues().stream().map(SecretValueEntry::arn).toList());
            assertEquals(List.of(other), read.errors().stream().map(APIErrorType::secretId).toList());
            assertEquals("AccessDeniedException", read.errors().getFirst().errorCode());
        }
    }

    /**
     * Each secret is checked with the condition keys of its own tags, as a read of it alone is: a grant scoped to
     * {@code aws:ResourceTag/Environment} returns the secrets it matches and answers the others in {@code Errors}, and
     * a deny scoped to it answers the secrets it matches there, by {@code SecretIdList} and by {@code Filters}.
     */
    @Test
    void eachSecretIsCheckedWithItsOwnTags() {
        String prefix = "tagged-" + UUID.randomUUID().toString().substring(0, 8);
        String prod = createTaggedSecret(prefix + "-prod", "prod");
        String dev = createTaggedSecret(prefix + "-dev", "dev");
        String condition = "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/Environment\":\"%s\"}}";
        try (SecretsManagerClient granted = userWithPolicy("""
                {"Effect":"Allow","Action":"secretsmanager:GetSecretValue","Resource":"*",%s}"""
                .formatted(condition.formatted("prod")));
             SecretsManagerClient denied = userWithPolicy("""
                {"Effect":"Allow","Action":"secretsmanager:GetSecretValue","Resource":"*"},
                {"Effect":"Deny","Action":"secretsmanager:GetSecretValue","Resource":"*",%s}"""
                .formatted(condition.formatted("dev")))) {
            for (SecretsManagerClient reader : List.of(granted, denied)) {
                BatchGetSecretValueResponse byId = reader.batchGetSecretValue(r -> r.secretIdList(prod, dev));
                assertEquals(List.of(prod), byId.secretValues().stream().map(SecretValueEntry::arn).toList());
                assertEquals(List.of(dev), byId.errors().stream().map(APIErrorType::secretId).toList());
                BatchGetSecretValueResponse byFilter = reader.batchGetSecretValue(r -> r.filters(
                        filter -> filter.key(FilterNameStringType.NAME).values(prefix)));
                assertEquals(List.of(prod), byFilter.secretValues().stream().map(SecretValueEntry::arn).toList());
                assertEquals(List.of(dev), byFilter.errors().stream().map(APIErrorType::secretId).toList());
            }
        }
    }

    private String createTaggedSecret(String name, String environment) {
        String arn;
        try (SecretsManagerClient admin = admin()) {
            arn = admin.createSecret(r -> r.name(name).secretString("value").tags(
                    tag -> tag.key("Environment").value(environment))).arn();
        }
        cleanup.register(() -> {
            try (SecretsManagerClient admin = admin()) {
                admin.deleteSecret(r -> r.secretId(name).forceDeleteWithoutRecovery(true));
            }
        });
        return arn;
    }

    /** A user allowed the batch read and ListSecrets, and given {@code statements} beside them. */
    private SecretsManagerClient userWithPolicy(String statements) {
        String userName = "batch-" + UUID.randomUUID().toString().substring(0, 8);
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT_ID, "iam"),
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "batch", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["secretsmanager:BatchGetSecretValue","secretsmanager:ListSecrets"],
                   "Resource":"*"},%s]}""".formatted(statements));
        return AwsTestClients.create(SecretsManagerClient.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1, baseUri);
    }

    private SecretsManagerClient admin() {
        return AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT_ID, Region.US_EAST_1, baseUri);
    }

    private String createSecret(String label) {
        String name = label.startsWith("filtered-") ? label
                : "batch-" + label + "-" + UUID.randomUUID().toString().substring(0, 8);
        String arn;
        try (SecretsManagerClient admin = admin()) {
            arn = admin.createSecret(r -> r.name(name).secretString("value-" + label)).arn();
        }
        cleanup.register(() -> {
            try (SecretsManagerClient admin = admin()) {
                admin.deleteSecret(r -> r.secretId(name).forceDeleteWithoutRecovery(true));
            }
        });
        return arn;
    }

    private SecretsManagerClient userAllowed(String readable) {
        return userAllowed(readable, null);
    }

    /**
     * A user allowed the batch read, ListSecrets and GetSecretValue on {@code readable} alone ({@code *} for every
     * secret), and denied GetSecretValue on {@code denied} where it names one.
     */
    private SecretsManagerClient userAllowed(String readable, String denied) {
        String userName = "batch-" + UUID.randomUUID().toString().substring(0, 8);
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT_ID, "iam"),
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "batch", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["secretsmanager:BatchGetSecretValue","secretsmanager:ListSecrets"],
                   "Resource":"*"},
                  {"Effect":"Allow","Action":"secretsmanager:GetSecretValue","Resource":"%s"},
                  {"Effect":"Deny","Action":"secretsmanager:GetSecretValue","Resource":"%s"}]}"""
                .formatted(readable, denied == null ? "arn:aws:secretsmanager:*:*:secret:none" : denied));
        return AwsTestClients.create(SecretsManagerClient.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1, baseUri);
    }
}

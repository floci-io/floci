package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

/**
 * Reads a Secrets Manager secret the way a service does when it assumes a customer's role to read one: Redshift
 * for a federated query's {@code SECRET_ARN}, DMS for an endpoint's {@code SecretsManagerSecretId}. A secret named
 * by its name or a partial ARN is first resolved to its full ARN, against which the role's
 * {@code secretsmanager:GetSecretValue} permission is checked before the value is read. A failure carries its
 * {@link Failure} so each caller reports it in its own terms.
 */
@ApplicationScoped
public class RoleSecretReader {

    /** Why a secret could not be read. */
    public enum Failure {
        /** The role may not assume or may not read the secret. */
        ACCESS_DENIED,
        /** Secrets Manager could not find or return the secret. */
        UNREADABLE,
        /** The secret's value is not a JSON object. */
        NOT_A_JSON_OBJECT,
        /** The secret's JSON object has no username and password. */
        NO_CREDENTIALS
    }

    /** The secret could not be read; the message says why, in words a caller can pass on. */
    public static final class SecretReadException extends RuntimeException {
        private final Failure failure;

        public SecretReadException(Failure failure, String message) {
            super(message);
            this.failure = failure;
        }

        public Failure failure() {
            return failure;
        }
    }

    /** A secret read as a role: its full ARN and its value. */
    public record RoleSecret(String arn, JsonNode value) {

        /**
         * The {@code username} (or {@code user}) and {@code password} the secret holds.
         *
         * @throws SecretReadException with {@link Failure#NO_CREDENTIALS} when it holds no such pair
         */
        public DatabaseSecretCredentials credentials() {
            return DatabaseSecretCredentials.parse(value)
                    .orElseThrow(() -> new SecretReadException(Failure.NO_CREDENTIALS,
                            "Secret '" + arn + "' does not contain username and password"));
        }

        @Override
        public String toString() {
            return "RoleSecret[arn=" + arn + "]";
        }
    }

    private final SecretsManagerService secretsManager;
    private final ServiceRoleAuthorizer authorizer;
    private final ObjectMapper mapper;

    @Inject
    public RoleSecretReader(SecretsManagerService secretsManager, ServiceRoleAuthorizer authorizer,
                            ObjectMapper mapper) {
        this.secretsManager = secretsManager;
        this.authorizer = authorizer;
        this.mapper = mapper;
    }

    /**
     * The Region a secret is read in: the one its ARN names, else {@code fallbackRegion}.
     */
    public static String regionOf(String secretId, String fallbackRegion) {
        if (secretId != null && AwsArnUtils.isArn(secretId)) {
            try {
                String region = AwsArnUtils.parse(secretId).region();
                if (region != null && !region.isBlank()) {
                    return region;
                }
            } catch (IllegalArgumentException malformed) {
                // A malformed ARN names no Region; Secrets Manager reports it when it is looked up.
                return fallbackRegion;
            }
        }
        return fallbackRegion;
    }

    /**
     * Reads {@code secretId} in {@code accountId} as {@code roleArn}, assumed by {@code servicePrincipal}, in the
     * Region {@link #regionOf} gives for it.
     *
     * @throws SecretReadException when the role may not read it, it cannot be found, or it is not a JSON object
     */
    public RoleSecret read(String roleArn, String accountId, String servicePrincipal, String secretId,
                           String fallbackRegion) {
        String region = regionOf(secretId, fallbackRegion);
        String secretArn;
        SecretVersion version;
        try {
            secretArn = RequestScopes.callAsService(accountId, region,
                    () -> secretsManager.describeSecret(secretId, region).getArn());
            Optional<String> refusal = authorizer.refusal(roleArn, accountId, servicePrincipal, null,
                    List.of(new Permission("secretsmanager:GetSecretValue", secretArn)));
            if (refusal.isPresent()) {
                throw new SecretReadException(Failure.ACCESS_DENIED, refusal.get());
            }
            version = RequestScopes.callAsService(accountId, region,
                    () -> secretsManager.getSecretValue(secretArn, null, null, region));
        } catch (AwsException e) {
            throw new SecretReadException(Failure.UNREADABLE,
                    "Failed to read secret '" + secretId + "': " + e.getMessage());
        }
        JsonNode value;
        try {
            value = version.getSecretString() == null ? null : mapper.readTree(version.getSecretString());
        } catch (JacksonException notJson) {
            // Reported below in the same words as a secret that is JSON but not an object.
            value = null;
        }
        if (value == null || !value.isObject()) {
            throw new SecretReadException(Failure.NOT_A_JSON_OBJECT,
                    "Secret '" + secretArn + "' is not a JSON object");
        }
        return new RoleSecret(secretArn, value);
    }
}

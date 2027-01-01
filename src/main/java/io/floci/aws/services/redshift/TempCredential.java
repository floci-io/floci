package io.floci.aws.services.redshift;

import java.time.Instant;
import java.util.List;

/**
 * @param callerAccessKeyId the access key of the IAM user or role session the credential was issued to as itself, whose
 *                          S3 permissions {@code IAM_ROLE 'SESSION'} uses; null when the caller named the database user
 */
public record TempCredential(
        String dbUser,
        String password,
        Instant expiresAt,
        List<String> dbGroups,
        String databaseRole,
        boolean autoCreate,
        String callerAccessKeyId) {
    public TempCredential(String dbUser, String password, Instant expiresAt, List<String> dbGroups) {
        this(dbUser, password, expiresAt, dbGroups, dbUser, true, null);
    }
}

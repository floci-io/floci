package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Builds Redshift {@code COPY} statements for staged DMS CSV objects and redacts temporary credentials from any
 * error message that leaves the loader.
 */
public final class RedshiftCopySqlBuilder {

    private static final Pattern BUCKET = Pattern.compile("[^/'\"\\s]+");
    private static final Pattern OBJECT_KEY = Pattern.compile("[^'\"\\s]*");
    private static final Pattern CREDENTIAL_VALUE = Pattern.compile("[A-Za-z0-9+/=_.-]+");
    private static final String DMS_PRINCIPAL = ServicePrincipals.of("dms");

    private RedshiftCopySqlBuilder() {
    }

    /**
     * Builds a {@code COPY} statement for {@code targetSchema.targetTable} from {@code s3://bucket/key}.
     *
     * @param credentials temporary credentials of the service access role, or {@code null} when none were minted
     */
    public static String build(String targetSchema, String targetTable, List<String> columns, String bucket,
                               String key, RedshiftEndpointOptions options,
                               RedshiftRoleAccess.RoleSession credentials) {
        if (bucket == null || !BUCKET.matcher(bucket).matches()
                || key == null || !OBJECT_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("The staged object s3://" + bucket + "/" + key
                    + " has a name the COPY emulation cannot read: keys must not contain whitespace or quotes.");
        }
        StringBuilder sql = new StringBuilder("COPY ")
                .append(PostgresWire.quoteIdentifier(targetSchema))
                .append('.')
                .append(PostgresWire.quoteIdentifier(targetTable));
        if (columns != null && !columns.isEmpty()) {
            sql.append(" (");
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append(PostgresWire.quoteIdentifier(columns.get(i)));
            }
            sql.append(')');
        }
        sql.append(" FROM 's3://").append(bucket).append('/').append(key).append('\'');
        if (credentials != null) {
            sql.append(" CREDENTIALS '").append(credentialsClause(credentials)).append('\'');
        }
        sql.append(" CSV");
        if (options.compressCsvFiles()) {
            sql.append(" GZIP");
        }
        if (options.emptyAsNull()) {
            sql.append(" EMPTYASNULL");
        }
        if (options.truncateColumns()) {
            sql.append(" TRUNCATECOLUMNS");
        }
        if (options.trimBlanks()) {
            sql.append(" TRIMBLANKS");
        }
        if (options.acceptAnyDate()) {
            sql.append(" ACCEPTANYDATE");
        }
        if (options.dateFormat() != null) {
            sql.append(" DATEFORMAT '").append(escapeSingleQuotes(options.dateFormat())).append('\'');
        }
        if (options.timeFormat() != null) {
            sql.append(" TIMEFORMAT '").append(escapeSingleQuotes(options.timeFormat())).append('\'');
        }
        return sql.toString();
    }

    private static String escapeSingleQuotes(String value) {
        return value.replace("'", "''");
    }

    /** Replaces the secret and token of {@code credentials} in {@code text}, for anything that leaves the process. */
    public static String redact(String text, RedshiftRoleAccess.RoleSession credentials) {
        if (text == null || credentials == null) {
            return text;
        }
        return text.replace(credentials.secretAccessKey(), "***").replace(credentials.sessionToken(), "***");
    }

    static void requireS3Access(ServiceRoleAuthorizer roleAuthorizer, String roleArn, String accountId,
                                String taskArn, String action, String bucket, String key, String step) {
        String role = roleArn == null ? "" : roleArn;
        List<Permission> permissions;
        if (!AwsArnUtils.isArn(role)) {
            permissions = List.of();
        } else {
            String resourceArn = key == null
                    ? RedshiftRoleAccess.bucketArn(role, bucket)
                    : RedshiftRoleAccess.objectArn(role, bucket, key);
            permissions = List.of(new Permission(action, resourceArn));
        }
        Optional<String> refusal = roleAuthorizer.refusal(role, accountId, DMS_PRINCIPAL, taskArn, permissions);
        if (refusal.isPresent()) {
            String target = key == null ? "s3://" + bucket : "s3://" + bucket + "/" + key;
            throw new IllegalStateException("DMS cannot " + step + " " + target + ": " + refusal.get());
        }
    }

    private static String credentialsClause(RedshiftRoleAccess.RoleSession credentials) {
        for (String value : List.of(credentials.accessKeyId(), credentials.secretAccessKey(),
                credentials.sessionToken())) {
            if (value == null || !CREDENTIAL_VALUE.matcher(value).matches()) {
                throw new IllegalArgumentException("The temporary credentials for the COPY contain a character "
                        + "that cannot be placed in a CREDENTIALS clause.");
            }
        }
        return "aws_access_key_id=" + credentials.accessKeyId()
                + ";aws_secret_access_key=" + credentials.secretAccessKey()
                + ";token=" + credentials.sessionToken();
    }
}

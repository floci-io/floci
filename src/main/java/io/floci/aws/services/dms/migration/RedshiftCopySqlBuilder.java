package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.redshift.proxy.RedshiftCopyFromS3;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;

import java.util.List;
import java.util.Optional;

/**
 * Builds Redshift {@code COPY} statements for staged DMS CSV objects and redacts temporary credentials from any
 * error message that leaves the loader.
 */
public final class RedshiftCopySqlBuilder {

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
        String fromClause = RedshiftCopyFromS3.fromClause(bucket, key, credentials);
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
        sql.append(' ').append(fromClause);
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
        return RedshiftCopyFromS3.redact(text, credentials);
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
}

package io.floci.aws.services.redshift.proxy;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Shared {@code FROM 's3://...'} and {@code CREDENTIALS '...'} clause formatting, key safety validation,
 * and credential redaction for Redshift {@code COPY} callers.
 */
public final class RedshiftCopyFromS3 {

    private static final Pattern BUCKET = Pattern.compile("[^/'\"\\s]+");
    private static final Pattern OBJECT_KEY = Pattern.compile("[^'\"\\s]*");
    private static final Pattern CREDENTIAL_VALUE = Pattern.compile("[A-Za-z0-9+/=_.-]+");

    private RedshiftCopyFromS3() {
    }

    /**
     * Renders {@code FROM 's3://bucket/key'} followed by {@code CREDENTIALS '...'} when {@code credentials} is
     * non-null. Rejects bucket names or keys containing whitespace or quotes, and rejects credentials containing
     * characters that cannot be safely placed inside a SQL string literal.
     */
    public static String fromClause(String bucket, String key, RedshiftRoleAccess.RoleSession credentials) {
        if (bucket == null || !BUCKET.matcher(bucket).matches()
                || key == null || !OBJECT_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("The staged object s3://" + bucket + "/" + key
                    + " has a name the COPY emulation cannot read: keys must not contain whitespace or quotes.");
        }
        StringBuilder clause = new StringBuilder("FROM 's3://").append(bucket).append('/').append(key).append('\'');
        if (credentials != null) {
            clause.append(" CREDENTIALS '").append(credentialsClause(credentials)).append('\'');
        }
        return clause.toString();
    }

    /** Replaces the secret and token of {@code credentials} in {@code text}, for anything that leaves the process. */
    public static String redact(String text, RedshiftRoleAccess.RoleSession credentials) {
        if (text == null || credentials == null) {
            return text;
        }
        return text.replace(credentials.secretAccessKey(), "***").replace(credentials.sessionToken(), "***");
    }

    /** The message never echoes a value: a credential that cannot be quoted safely must not reach a log either. */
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

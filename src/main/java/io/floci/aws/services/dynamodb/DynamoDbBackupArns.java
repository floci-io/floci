package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Backup, export and import ARNs: {@code <table ARN>/<kind>/<14-digit epoch millis>-<8 hex digits>}.
 */
final class DynamoDbBackupArns {

    private static final Pattern RESOURCE =
            Pattern.compile("table/([a-zA-Z0-9_.\\-]{3,255})/(backup|export|import)/([^/]{3,})");
    private static final Pattern BACKUP_ID = Pattern.compile("\\d{14}-[0-9a-fA-F]{8}");

    enum Kind {
        BACKUP("Backup"), EXPORT("Export"), IMPORT("Import");

        private final String label;

        Kind(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }

        String segment() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private DynamoDbBackupArns() {}

    record BackupArn(String arn, String partition, String service, String region, String accountId,
                     String tableName, String backupId) {

        /** AWS answers "Invalid Request: BackupArn is not valid", or its export or import form, when this fails. */
        boolean isValid(String regionPartition) {
            return "dynamodb".equals(service) && regionPartition.equals(partition) && !accountId.isEmpty()
                    && BACKUP_ID.matcher(backupId).matches();
        }

        long creationMillis() {
            return Long.parseLong(backupId.substring(0, 14));
        }
    }

    /**
     * AWS answers "Invalid Backup ARN", "Invalid Export ARN" or "Invalid Import ARN" when it cannot split
     * the input into the ARN fields. It checks the account right after this, before the rest of the ARN.
     */
    static AwsArnUtils.Arn split(String input, Kind kind) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(input);
        } catch (IllegalArgumentException e) {
            throw invalidArn(kind);
        }
        if (arn.partition().isEmpty() || arn.service().isEmpty() || arn.resource().isEmpty()) {
            throw invalidArn(kind);
        }
        return arn;
    }

    static BackupArn parse(String input) {
        return parse(input, Kind.BACKUP);
    }

    /** AWS gives the same answer as in {@link #split} when the resource is not a table and an id of that kind. */
    static BackupArn parse(String input, Kind kind) {
        AwsArnUtils.Arn arn = split(input, kind);
        Matcher resource = RESOURCE.matcher(arn.resource());
        if (!resource.matches() || !kind.segment().equals(resource.group(2))) {
            throw invalidArn(kind);
        }
        return new BackupArn(input, arn.partition(), arn.service(), arn.region(), arn.accountId(),
                resource.group(1), resource.group(3));
    }

    static String mint(String tableArn, Instant creationDateTime) {
        return tableArn + "/backup/" + timedId(creationDateTime);
    }

    /** AWS ids a backup, an export and an import by their time in milliseconds and 8 random hex digits. */
    static String timedId(Instant time) {
        return String.format("%014d", time.toEpochMilli()) + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** AWS ends the id of a system backup with zeros instead of random hex digits. */
    static String mintSystem(String tableArn, Instant creationDateTime) {
        return tableArn + "/backup/" + String.format("%014d", creationDateTime.toEpochMilli()) + "-00000000";
    }

    private static AwsException invalidArn(Kind kind) {
        return new AwsException("ValidationException", "Invalid " + kind.label() + " ARN", 400);
    }
}

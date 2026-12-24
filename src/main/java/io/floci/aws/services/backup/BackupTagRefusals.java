package io.floci.aws.services.backup;

/**
 * How TagResource and UntagResource refuse a malformed request, on a vault, a backup plan, a framework and a report
 * plan alike, as AWS was probed to. Each refusal carries the {@code Code} AWS gives it; the two operations differ
 * only in that code. They share the error body of the Audit Manager operations, so they are built as
 * {@link BackupAuditException}s.
 */
final class BackupTagRefusals {

    /** TagResource's codes for a missing {@code Tags} and for one that names no tag. */
    static final String TAG_MISSING = "ERROR_4903";
    static final String TAG_EMPTY = "ERROR_3903";
    /** UntagResource's codes for a missing {@code TagKeyList} and for one that names no tag key. */
    static final String UNTAG_MISSING = "ERROR_4905";
    static final String UNTAG_EMPTY = "ERROR_3908";

    private BackupTagRefusals() {
    }

    /** No {@code Tags} or {@code TagKeyList}, or a JSON null there. */
    static BackupAuditException missing(String code) {
        return BackupAuditException.withCode("MissingParameterValueException", "Tags is null", code);
    }

    /** A {@code Tags} or {@code TagKeyList} that names no tag. */
    static BackupAuditException empty(String code) {
        return BackupAuditException.withCode("InvalidParameterValueException", "At least one tag must be specified",
                code);
    }

    /** A null value in {@code Tags}. */
    static BackupAuditException nullValue() {
        return BackupAuditException.withCode("InvalidParameterValueException",
                "Invalid tag value, tag values must be non-null", "ERROR_3028");
    }

    /** A value over 256 characters in {@code Tags}, as probed on a restore testing plan. */
    static BackupAuditException valueTooLong() {
        return BackupAuditException.withCode("InvalidParameterValueException",
                "Invalid tag value, tag values can be up to 256 characters", "ERROR_3030");
    }

    /** A null key in {@code TagKeyList}. */
    static BackupAuditException nullKey() {
        return BackupAuditException.withCode("InvalidParameterValueException",
                "Invalid tag key, tag keys must be non-null", "ERROR_3027");
    }
}

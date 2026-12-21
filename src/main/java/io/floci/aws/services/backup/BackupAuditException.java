package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsException;

/**
 * An error of the Backup Audit Manager operations (frameworks and report plans). AWS answers these with
 * {@code {"Code":null,"Context":null,"Message":...,"Type":null}}, and an {@code AlreadyExistsException} adds
 * {@code Arn} and {@code CreatorRequestId}, both null: every member null but {@code Message}. The tagging
 * operations' refusals use the same body, with a {@code Code}, on every Backup resource.
 */
public class BackupAuditException extends AwsException {

    private final String code;

    BackupAuditException(String errorCode, String message) {
        this(errorCode, message, null);
    }

    private BackupAuditException(String errorCode, String message, String code) {
        super(errorCode, message, 400);
        this.code = code;
    }

    static BackupAuditException invalid(String message) {
        return new BackupAuditException("InvalidParameterValueException", message);
    }

    static BackupAuditException missing(String message) {
        return new BackupAuditException("MissingParameterValueException", message);
    }

    static BackupAuditException alreadyExists(String message) {
        return new BackupAuditException("AlreadyExistsException", message);
    }

    static BackupAuditException notFound(String message) {
        return new BackupAuditException("ResourceNotFoundException", message);
    }

    /** What the tagging operations answer for a framework or report plan ARN that names nothing. */
    static BackupAuditException cannotFindResource() {
        return new BackupAuditException("ResourceNotFoundException", "Cannot find resource", "ERROR_2902");
    }

    /** A tagging operation's refusal of a request on any Backup resource, which AWS gives a {@code Code}. */
    static BackupAuditException tagging(String errorCode, String message, String code) {
        return new BackupAuditException(errorCode, message, code);
    }

    /** The body's {@code Code} member: null but for the tagging operations' refusals. */
    String code() {
        return code;
    }

    boolean namesAResource() {
        return "AlreadyExistsException".equals(getErrorCode());
    }
}

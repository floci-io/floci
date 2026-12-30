package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsException;

/**
 * An error of the restore testing operations. AWS answers these with {@code {"Code":...,"Message":...}}, without the
 * null members a {@link BackupAuditException} carries.
 */
public class BackupRestoreTestingException extends AwsException {

    private final String code;

    BackupRestoreTestingException(String errorCode, String message, String code) {
        this(errorCode, message, code, 400);
    }

    private BackupRestoreTestingException(String errorCode, String message, String code, int status) {
        super(errorCode, message, status);
        this.code = code;
    }

    static BackupRestoreTestingException planHoldsSelections(String name) {
        return new BackupRestoreTestingException("InvalidRequestException", "Related restore testing selections must "
                + "be deleted prior to deleting restore testing plan [" + name + "].", "ERROR_RT_7000");
    }

    /** What AWS answers a selection whose {@code IamRoleArn} is no role ARN. It has no {@code Code}. */
    static BackupRestoreTestingException accessDenied() {
        return new BackupRestoreTestingException("AccessDeniedException",
                "Insufficient privileges to perform this action.", null, 403);
    }

    static BackupRestoreTestingException planExists(String name, String accountId) {
        return new BackupRestoreTestingException("AlreadyExistsException",
                "Restore testing plan [" + name + "] already exists in account [" + accountId + "].", "ERROR_RT_3000");
    }

    static BackupRestoreTestingException selectionExists(String plan, String name, String accountId) {
        return new BackupRestoreTestingException("AlreadyExistsException", "Restore testing plan [" + plan
                + "] in account [" + accountId + "] already contains selection [" + name + "].", "ERROR_RT_3001");
    }

    static BackupRestoreTestingException planNotFound() {
        return new BackupRestoreTestingException("ResourceNotFoundException",
                "Restore testing plan does not exist.", "ERROR_RT_5000");
    }

    static BackupRestoreTestingException selectionNotFound() {
        return new BackupRestoreTestingException("ResourceNotFoundException",
                "Restore testing selection does not exist.", "ERROR_RT_5001");
    }

    /** The body's {@code Code}, or null for an error that carries a null {@code Context} in its place. */
    String code() {
        return code;
    }
}

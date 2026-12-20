package io.floci.aws.services.backup;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Backup of the resources a request names: the tags Backup holds on a backup vault, a backup plan, a
 * framework or a report plan, which an {@code aws:ResourceTag} condition reads.
 */
@ApplicationScoped
public class BackupStoredResourceArns implements StoredResourceArns {

    private final BackupService backup;
    private final BackupAuditService audit;

    @Inject
    public BackupStoredResourceArns(BackupService backup, BackupAuditService audit) {
        this.backup = backup;
        this.audit = audit;
    }

    @Override
    public String namespace() {
        return "backup";
    }

    /** Backup stores no resource a request names but by its ARN or its format's variables: a plan's id it mints. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return BackupAuditService.isAuditArn(arn) ? audit.storedTags(arn) : backup.storedTags(arn);
    }
}

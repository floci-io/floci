package io.floci.aws.services.backup;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Backup of the resources a request names: the ARN a framework, a report plan or a restore testing
 * plan of a name is stored under, and the tags Backup holds on any of those, a backup vault or a backup plan, which an
 * {@code aws:ResourceTag} condition reads.
 */
@ApplicationScoped
public class BackupStoredResourceArns implements StoredResourceArns {

    private final BackupService backup;
    private final BackupAuditService audit;
    private final BackupRestoreTestingService restoreTesting;

    @Inject
    public BackupStoredResourceArns(BackupService backup, BackupAuditService audit,
                                    BackupRestoreTestingService restoreTesting) {
        this.backup = backup;
        this.audit = audit;
        this.restoreTesting = restoreTesting;
    }

    @Override
    public String namespace() {
        return "backup";
    }

    /**
     * The ARN a framework, report plan or restore testing plan of a name is stored under, whose id Backup minted:
     * its other operations name one by its name alone. Backup stores no other resource a request names but by its ARN or its
     * format's variables (a plan's id it mints is in the request).
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (names.size() != 1 || names.getFirst() == null) {
            return Optional.empty();
        }
        return switch (type) {
            case "framework" -> audit.frameworkArn(names.getFirst(), region);
            case "reportPlan" -> audit.reportPlanArn(names.getFirst(), region);
            case "restoreTestingPlan" -> restoreTesting.planArn(names.getFirst(), region);
            default -> Optional.empty();
        };
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (BackupRestoreTestingService.isPlanArn(arn)) {
            return restoreTesting.storedTags(arn);
        }
        return BackupAuditService.isAuditArn(arn) ? audit.storedTags(arn) : backup.storedTags(arn);
    }
}

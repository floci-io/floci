package io.floci.aws.services.backup;

import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

@ApplicationScoped
public class BackupTagHandler implements TagHandler {

    private final BackupService service;
    private final BackupAuditService audit;
    private final BackupRestoreTestingService restoreTesting;

    @Inject
    public BackupTagHandler(BackupService service, BackupAuditService audit,
                            BackupRestoreTestingService restoreTesting) {
        this.service = service;
        this.audit = audit;
        this.restoreTesting = restoreTesting;
    }

    @Override
    public String serviceKey() {
        return "backup";
    }

    @Override
    public String tagsBodyKey() {
        return "Tags";
    }

    /** A successful TagResource answers 200 with an empty body on every Backup resource, as AWS does (probed). */
    @Override
    public int tagResourceSuccessStatus() {
        return 200;
    }

    /**
     * A Backup resource's tags are checked as AWS checked them on a vault, a backup plan, a framework and a report
     * plan alike (probed): a member of the wrong JSON type first, as its deserializer refuses it, then a missing or
     * null {@code Tags}, a null value, or no tag at all.
     */
    @Override
    public void checkTagRequest(String arn, JsonNode request) {
        BackupRequestShapes.check("TagResource", request);
        JsonNode tags = request.path("Tags");
        if (tags.isMissingNode() || tags.isNull()) {
            throw BackupTagRefusals.missing(BackupTagRefusals.TAG_MISSING);
        }
        if (tags.properties().stream().anyMatch(entry -> entry.getValue().isNull())) {
            throw BackupTagRefusals.nullValue();
        }
        if (tags.isEmpty()) {
            throw BackupTagRefusals.empty(BackupTagRefusals.TAG_EMPTY);
        }
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        if (BackupRestoreTestingService.isPlanArn(arn)) {
            return restoreTesting.listTags(arn);
        }
        return BackupAuditService.isAuditArn(arn) ? audit.listTags(arn) : service.listTags(arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        if (BackupAuditService.isAuditArn(arn)) {
            audit.tagResource(arn, tags);
        } else if (BackupRestoreTestingService.isPlanArn(arn)) {
            restoreTesting.tagResource(arn, tags);
        } else {
            service.tagResource(arn, tags);
        }
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        if (BackupAuditService.isAuditArn(arn)) {
            audit.untagResource(arn, tagKeys);
        } else if (BackupRestoreTestingService.isPlanArn(arn)) {
            restoreTesting.untagResource(arn, tagKeys);
        } else {
            service.untagResource(arn, tagKeys);
        }
    }
}

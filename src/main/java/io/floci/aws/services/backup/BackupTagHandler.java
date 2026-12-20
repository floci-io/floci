package io.floci.aws.services.backup;

import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

@ApplicationScoped
public class BackupTagHandler implements TagHandler {

    private final BackupService service;
    private final BackupAuditService audit;

    @Inject
    public BackupTagHandler(BackupService service, BackupAuditService audit) {
        this.service = service;
        this.audit = audit;
    }

    @Override
    public String serviceKey() {
        return "backup";
    }

    @Override
    public String tagsBodyKey() {
        return "Tags";
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return BackupAuditService.isAuditArn(arn) ? audit.listTags(arn) : service.listTags(arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        if (BackupAuditService.isAuditArn(arn)) {
            audit.tagResource(arn, tags);
        } else {
            service.tagResource(arn, tags);
        }
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        if (BackupAuditService.isAuditArn(arn)) {
            audit.untagResource(arn, tagKeys);
        } else {
            service.untagResource(arn, tagKeys);
        }
    }
}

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
            throw BackupAuditException.tagging("MissingParameterValueException", "Tags is null", "ERROR_4903");
        }
        if (tags.properties().stream().anyMatch(entry -> entry.getValue().isNull())) {
            throw BackupAuditException.tagging("InvalidParameterValueException",
                    "Invalid tag value, tag values must be non-null", "ERROR_3028");
        }
        if (tags.isEmpty()) {
            throw BackupAuditException.tagging("InvalidParameterValueException",
                    "At least one tag must be specified", "ERROR_3903");
        }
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

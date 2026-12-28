package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/** AWS Security Hub CSPM tagging on the shared REST /tags/{ResourceArn} path. */
@ApplicationScoped
public class SecurityHubTagHandler implements TagHandler {
    private final SecurityHubService service;
    private final AutomationRuleService automationRules;

    @Inject
    public SecurityHubTagHandler(SecurityHubService service, AutomationRuleService automationRules) {
        this.service = service;
        this.automationRules = automationRules;
    }

    @Override
    public String serviceKey() {
        return "securityhub";
    }

    @Override
    public String tagsBodyKey() {
        return "Tags";
    }

    @Override
    public boolean strictTagValidation() {
        return true;
    }

    @Override
    public int tagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public int untagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return AutomationRuleService.isRule(arn) ? automationRules.tags(region, arn)
                : service.tagsForResource(region, arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        if (AutomationRuleService.isRule(arn)) {
            automationRules.tag(region, arn, tags);
        } else {
            service.tagResource(region, arn, tags);
        }
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        if (AutomationRuleService.isRule(arn)) {
            automationRules.untag(region, arn, tagKeys);
        } else {
            service.untagResource(region, arn, tagKeys);
        }
    }
}

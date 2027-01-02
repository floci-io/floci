package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Security Hub of the resources a request names: the tags of a hub, a configuration policy or an
 * automation rule, which an {@code aws:ResourceTag} condition reads.
 */
@ApplicationScoped
public class SecurityHubStoredResourceArns implements StoredResourceArns {

    private final SecurityHubService securityHubService;
    private final AutomationRuleService automationRuleService;

    @Inject
    public SecurityHubStoredResourceArns(SecurityHubService securityHubService,
                                         AutomationRuleService automationRuleService) {
        this.securityHubService = securityHubService;
        this.automationRuleService = automationRuleService;
    }

    @Override
    public String namespace() {
        return "securityhub";
    }

    /**
     * A request names its hub by the Region it is signed for, and a configuration policy or an automation rule by what
     * Security Hub minted, which its ARN ends in: nothing to find.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return AutomationRuleService.isRule(arn) ? automationRuleService.storedTags(arn)
                : securityHubService.storedTags(arn);
    }
}

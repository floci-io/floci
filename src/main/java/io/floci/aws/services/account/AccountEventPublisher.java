package io.floci.aws.services.account;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridge.EventBridgeService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

/**
 * Sends the {@code Region Opt-In Status Change} events of the Account Management user guide to the default bus of the
 * calling account, in the Region its partition's global services are in.
 */
@ApplicationScoped
class AccountEventPublisher {

    private static final String SOURCE = "aws.account";
    private static final String REGION_STATUS_CHANGE = "Region Opt-In Status Change";

    private final EventBridgeService eventBridgeService;
    private final ObjectMapper objectMapper;

    @Inject
    AccountEventPublisher(EventBridgeService eventBridgeService, ObjectMapper objectMapper) {
        this.eventBridgeService = eventBridgeService;
        this.objectMapper = objectMapper;
    }

    void regionStatusChanged(String callerAccountId, String accountId, String partition, String regionName,
                             String status) {
        String eventRegion = AwsRegions.globalRegionFor(regionName);
        String arn = AwsArnUtils.Arn.global(partition, "account", accountId, "account").toString();
        String detail = objectMapper.createObjectNode().put("accountId", accountId).put("regionName", regionName)
                .put("status", status).toString();
        RequestScopes.runAs(callerAccountId, eventRegion, () -> eventBridgeService.publishServiceEvent(
                SOURCE, REGION_STATUS_CHANGE, detail, arn, eventRegion));
    }
}

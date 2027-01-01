package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DelegationOwnerPermissionsTest {

    private static final String OWNER = "arn:aws:iam::222233334444:user/alice";
    private static final String REQUEST = "arn:aws:iam::222233334444:delegation-request/d-1";

    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
    private final String policy = DelegationOwnerPermissions.table().policy(List.of(REQUEST), OWNER);

    private Decision decide(String action, String resource, Map<String, List<String>> context) {
        return evaluator.evaluate(CallerContext.of(List.of(policy)), null, "iam:" + action, resource, context);
    }

    @Test
    void anOwnerManagesTheirOwnRequestAloneAndDoesNotApproveIt() {
        for (String action : List.of("AssociateDelegationRequest", "GetDelegationRequest", "GetHumanReadableSummary",
                "RejectDelegationRequest", "SendDelegationToken", "UpdateDelegationRequest")) {
            assertEquals(Decision.ALLOW, decide(action, REQUEST, Map.of()), action);
            assertEquals(Decision.DENY, decide(action, REQUEST + "2", Map.of()), action);
        }
        assertEquals(Decision.DENY, decide("AcceptDelegationRequest", REQUEST, Map.of()));
    }

    @Test
    void anOwnerListsTheRequestsTheyOwnAlone() {
        String key = "iam:DelegationRequestOwner";
        assertEquals(Decision.ALLOW, decide("ListDelegationRequests", "*", Map.of(key, List.of(OWNER))));
        assertEquals(Decision.DENY, decide("ListDelegationRequests", "*", Map.of(key, List.of(OWNER + "2"))));
        assertEquals(Decision.DENY, decide("ListDelegationRequests", "*", Map.of()));
    }

    /** "root users can only approve delegation requests with a duration of 4 hours or less." */
    @Test
    void theRootUserApprovesADelegationOfFourHoursAtMost() {
        assertEquals(4 * 3600, DelegationOwnerPermissions.table().rootApprovalMaximum());
    }
}

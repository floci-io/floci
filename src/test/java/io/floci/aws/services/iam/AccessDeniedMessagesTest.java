package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.IamPolicyEvaluator.DecisionRecord;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulationDecision;
import io.floci.aws.services.iam.IamService.HeldPolicies;
import io.floci.aws.services.iam.IamService.HeldPolicy;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AccessDeniedMessagesTest {

    private static final String ACTION = "lambda:PassNetworkConnector";
    private static final String CONNECTOR = "arn:aws:lambda:us-east-1:111111111111:network-connector:nc-1";
    private static final String MANAGED = "arn:aws:iam::111111111111:policy/deny";
    private static final String BOUNDARY = "arn:aws:iam::111111111111:policy/boundary";
    private static final String NO_IDENTITY_ALLOW =
            "because no identity-based policy allows the lambda:PassNetworkConnector action";

    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

    @Test
    void eachPolicyTypeIsWordedAsAwsWordsIt() {
        assertEquals("with an explicit deny in a service control policy", PolicyType.SERVICE_CONTROL_POLICY.explicitDeny());
        assertEquals("with an explicit deny in the role trust policy", PolicyType.ROLE_TRUST_POLICY.explicitDeny());
        assertEquals("with an explicit deny in an identity-based policy: " + MANAGED,
                PolicyType.IDENTITY_BASED_POLICY.explicitDeny(MANAGED));
        assertEquals("because no resource-based policy allows the s3:GetObject action",
                PolicyType.RESOURCE_BASED_POLICY.noAllow("s3:GetObject"));
        assertEquals("because no session policy allows the s3:GetObject action",
                PolicyType.SESSION_POLICY.refusal(SimulationDecision.IMPLICIT_DENY, "s3:GetObject", MANAGED));
        assertEquals("because no VPC endpoint policy allows the s3:GetObject action",
                PolicyType.VPC_ENDPOINT_POLICY.noAllow("s3:GetObject"));
        assertEquals("with an explicit deny in a VPC endpoint policy",
                PolicyType.VPC_ENDPOINT_POLICY.explicitDeny(MANAGED));
        assertEquals("User: arn:aws:iam::111111111111:root is not authorized to perform: sts:AssumeRole on resource: r",
                AccessDeniedMessages.notAuthorized("arn:aws:iam::111111111111:root", "sts:AssumeRole", "r", null));
    }

    /**
     * The S3 user guide's 403 page gives the reason a setting refusing a call itself ends its denial with, and words the
     * denials IgnorePublicAcls and RestrictPublicBuckets cause as a resource-based policy's, which give none here.
     */
    @Test
    void aBlockPublicAccessSettingRefusingACallEndsItsDenialWithTheReasonTheS3GuideGives() {
        assertEquals(Optional.of("because public ACLs are prevented by the BlockPublicAcls setting in S3 Block Public "
                + "Access."), AccessDeniedMessages.blockPublicAccessReason("BlockPublicAcls"));
        assertEquals(Optional.of("because public policies are prevented by the BlockPublicPolicy setting in S3 Block "
                + "Public Access."), AccessDeniedMessages.blockPublicAccessReason("BlockPublicPolicy"));
        assertEquals(Optional.empty(), AccessDeniedMessages.blockPublicAccessReason("IgnorePublicAcls"));
        assertEquals(Optional.empty(), AccessDeniedMessages.blockPublicAccessReason("RestrictPublicBuckets"));
    }

    /**
     * The S3 user guide's 403 page's example of a BlockPublicAcls refusal is a CopyObject naming s3:CopyObject, so a
     * refused copy names it; another call names the action IAM authorizes it as, which the page does not give.
     */
    @Test
    void aBlockPublicAccessRefusalNamesTheActionTheS3GuidesExampleOfTheSameCallNames() {
        assertEquals(Optional.of("s3:CopyObject"),
                AccessDeniedMessages.blockPublicAccessAction("BlockPublicAcls", "CopyObject"));
        assertEquals(Optional.empty(), AccessDeniedMessages.blockPublicAccessAction("BlockPublicAcls", "PutObject"));
        assertEquals(Optional.empty(), AccessDeniedMessages.blockPublicAccessAction("BlockPublicAcls", null));
        assertEquals(Optional.empty(), AccessDeniedMessages.blockPublicAccessAction("IgnorePublicAcls", "GetObject"));
    }

    @Test
    void withCallerNamesAnotherCallerAndLeavesOtherMessagesAlone() {
        String message = AccessDeniedMessages.notAuthorized("arn:aws:sts::111111111111:assumed-role/r", ACTION,
                CONNECTOR, NO_IDENTITY_ALLOW);

        assertEquals(AccessDeniedMessages.notAuthorized("arn:aws:sts::111111111111:assumed-role/r/s", ACTION,
                CONNECTOR, NO_IDENTITY_ALLOW), AccessDeniedMessages.withCaller(message,
                "arn:aws:sts::111111111111:assumed-role/r/s"));
        assertEquals("the generated IAM tables read no x:Y request",
                AccessDeniedMessages.withCaller("the generated IAM tables read no x:Y request", "c"));
    }

    @Test
    void withActionRespellsEveryOccurrenceOfTheActionAndLeavesOtherMessagesAlone() {
        String message = AccessDeniedMessages.notAuthorized("arn:aws:sts::111111111111:assumed-role/r", "sns:Publish",
                "arn:aws:sns:us-east-1:111111111111:t", "because no identity-based policy allows the sns:Publish action");

        assertEquals(AccessDeniedMessages.notAuthorized("arn:aws:sts::111111111111:assumed-role/r", "SNS:Publish",
                "arn:aws:sns:us-east-1:111111111111:t", "because no identity-based policy allows the SNS:Publish action"),
                AccessDeniedMessages.withAction(message, action -> "SNS" + action.substring(3)));
        assertEquals("no action here sns:Publish",
                AccessDeniedMessages.withAction("no action here sns:Publish", action -> "X"));
    }

    @Test
    void theVersionArnAsGivenHasToBeAllowed() {
        assertNull(refusal(policy(allow(CONNECTOR + ":1")), CONNECTOR + ":1"));
        assertEquals(NO_IDENTITY_ALLOW, refusal(policy(allow(CONNECTOR + ":1")), CONNECTOR + ":2"));
        assertEquals(NO_IDENTITY_ALLOW, refusal(policy(allow(CONNECTOR)), CONNECTOR + ":1"));
        assertNull(refusal(policy(allow(CONNECTOR + ":*")), CONNECTOR + ":1"));
    }

    @Test
    void anExplicitDenyNamesTheManagedPolicyThatHoldsIt() {
        HeldPolicies held = new HeldPolicies(List.of(new HeldPolicy(null, policy(allow("*"))),
                new HeldPolicy(MANAGED, policy(deny("*")))), null);
        assertEquals("with an explicit deny in an identity-based policy: " + MANAGED,
                reason(caller(held, null, null), held, CONNECTOR));

        HeldPolicies inlineFirst = new HeldPolicies(List.of(new HeldPolicy(null, policy(allow("*"), deny("*"))),
                new HeldPolicy(MANAGED, policy(deny("*")))), null);
        assertEquals("with an explicit deny in an identity-based policy",
                reason(caller(inlineFirst, null, null), inlineFirst, CONNECTOR));
        assertEquals("with an explicit deny in an identity-based policy", reason(caller(held, null, null), null,
                CONNECTOR));
    }

    @Test
    void anInlinePolicyAndAManagedOneWithTheSameDocumentAreToldApartByPosition() {
        String denying = policy(deny("*"));
        HeldPolicies held = new HeldPolicies(List.of(new HeldPolicy(null, policy(allow("*"))),
                new HeldPolicy(MANAGED, denying), new HeldPolicy(null, denying)), null);

        assertEquals("with an explicit deny in an identity-based policy: " + MANAGED,
                reason(caller(held, null, null), held, CONNECTOR));
    }

    @Test
    void aDenyingDocumentAtAnotherPositionThanItsHeldPolicyIsFoundByItsText() {
        String denying = policy(deny("*"));
        HeldPolicies held = new HeldPolicies(List.of(new HeldPolicy(MANAGED, denying)), null);
        CallerContext caller = CallerContext.of(List.of(policy(allow("*")), denying));

        assertEquals("with an explicit deny in an identity-based policy: " + MANAGED, reason(caller, held, CONNECTOR));
    }

    @Test
    void theIdentityPoliciesThenTheBoundaryThenTheSessionPolicyNameTheReason() {
        String allowAll = policy(allow("*"));
        String denyAll = policy(allow("*"), deny("*"));
        String allowNothing = policy(allowCreate());

        assertEquals(NO_IDENTITY_ALLOW, refusal(allowNothing, denyAll, denyAll));
        assertEquals("because no permissions boundary allows the lambda:PassNetworkConnector action",
                refusal(allowAll, allowNothing, denyAll));
        assertEquals("with an explicit deny in a permissions boundary: " + BOUNDARY, refusal(allowAll, denyAll, allowNothing));
        assertEquals("because no session policy allows the lambda:PassNetworkConnector action",
                refusal(allowAll, allowAll, allowNothing));
        assertEquals("with an explicit deny in a session policy", refusal(allowAll, null, denyAll));
        assertNull(refusal(allowAll, allowAll, allowAll));
    }

    @Test
    void serviceControlPoliciesComeFirstAndAnEmptyLevelIsSkipped() {
        CallerContext caller = CallerContext.of(List.of(policy(allowCreate())));
        assertEquals("with an explicit deny in a service control policy", reason(
                caller.withScpLevels(List.of(List.of(), List.of(policy(allow("*"), deny("*"))))), null, CONNECTOR));
        assertEquals("because no service control policy allows the lambda:PassNetworkConnector action",
                reason(caller.withScpLevels(List.of(List.of(policy(allowCreate())))), null, CONNECTOR));
    }

    @Test
    void theFirstLevelThatRefusesNamesTheReasonEvenBeforeAnExplicitDenyBelowIt() {
        CallerContext caller = CallerContext.of(List.of(policy(allow("*")))).withScpLevels(List.of(
                List.of(policy(allowCreate())), List.of(policy(allow("*"), deny("*")))));

        assertEquals("because no service control policy allows the lambda:PassNetworkConnector action",
                reason(caller, null, CONNECTOR));
    }

    @Test
    void aResourcePolicysExplicitDenyIsNamedFirstAndItsMissingAllowAcrossAccountsLast() {
        CallerContext allowed = CallerContext.of(List.of(policy(allow("*"))));
        CallerContext unallowed = CallerContext.of(List.of(policy(allowCreate())));

        assertEquals("with an explicit deny in a resource-based policy", reason(evaluator.explain(unallowed,
                ResourcePolicyDecision.EXPLICIT_DENY,
                ResourceAccountRelationship.SAME_ACCOUNT, ACTION, CONNECTOR, Map.of()), unallowed));
        assertEquals("because no resource-based policy allows the lambda:PassNetworkConnector action",
                reason(evaluator.explain(allowed, ResourcePolicyDecision.NEUTRAL,
                        ResourceAccountRelationship.CROSS_ACCOUNT, ACTION, CONNECTOR, Map.of()),
                        allowed));
        assertEquals(NO_IDENTITY_ALLOW, reason(evaluator.explain(unallowed,
                ResourcePolicyDecision.ALLOW,
                ResourceAccountRelationship.CROSS_ACCOUNT, ACTION, CONNECTOR, Map.of()), unallowed));
    }

    @Test
    void identityPoliciesWithNoAllowAreNamedEvenWhereAResourcePolicyGrantsWithinTheAccount() {
        CallerContext caller = new CallerContext(List.of(policy(allowCreate())), null, policy(allowCreate()));

        assertEquals(NO_IDENTITY_ALLOW,
                reason(evaluator.explain(caller, ResourcePolicyDecision.ALLOW,
                        ResourceAccountRelationship.SAME_ACCOUNT, ACTION, CONNECTOR, Map.of()),
                        caller));
        assertNull(evaluator.explain(caller, ResourcePolicyDecision.ALLOW_DIRECT,
                ResourceAccountRelationship.SAME_ACCOUNT, ACTION, CONNECTOR, Map.of()).refusal());
    }

    @Test
    void aGrantToTheSessionItselfIsCappedByNeitherTheBoundaryNorTheSessionPolicyWhileOneToTheRoleIs() {
        CallerContext caller = new CallerContext(List.of(policy(allow("*"))), policy(allowCreate()),
                policy(allowCreate()));

        assertNull(evaluator.explain(caller, ResourcePolicyDecision.ALLOW_DIRECT,
                ResourceAccountRelationship.SAME_ACCOUNT, ACTION, CONNECTOR, Map.of()).refusal());
        assertEquals("because no permissions boundary allows the lambda:PassNetworkConnector action",
                reason(evaluator.explain(caller, ResourcePolicyDecision.ALLOW,
                        ResourceAccountRelationship.SAME_ACCOUNT, ACTION, CONNECTOR, Map.of()),
                        caller));
    }

    @Test
    void aGrantToTheSessionItselfNamesTheExplicitDenyThatRefusesItRatherThanTheIdentityPoliciesMissingAllow() {
        CallerContext caller = new CallerContext(List.of(), policy(deny("*")), null);

        assertEquals("with an explicit deny in a session policy",
                reason(evaluator.explain(caller, ResourcePolicyDecision.ALLOW_DIRECT,
                        ResourceAccountRelationship.SAME_ACCOUNT, ACTION, CONNECTOR, Map.of()), caller));
        assertEquals(NO_IDENTITY_ALLOW, reason(evaluator.explain(caller, ResourcePolicyDecision.ALLOW,
                ResourceAccountRelationship.SAME_ACCOUNT, ACTION, CONNECTOR, Map.of()), caller));
    }

    @Test
    void anIdentityPolicysExplicitDenyIsNamedBeforeTheBoundarysAndASessionDenyNeedsNoAllowBesideIt() {
        String allowAndDeny = policy(allow("*"), deny("*"));
        String denyOnly = policy(deny("*"));

        assertEquals("with an explicit deny in an identity-based policy", refusal(allowAndDeny, allowAndDeny, null));
        assertEquals("with an explicit deny in a session policy", refusal(policy(allow("*")), null, denyOnly));
    }

    @Test
    void acrossAccountsTheCallersOwnPoliciesAreNamedBeforeTheResourcePolicysMissingAllow() {
        CallerContext noIdentityAllow = new CallerContext(List.of(policy(allowCreate())), policy(allowCreate()),
                null);
        CallerContext noSessionAllow = new CallerContext(List.of(policy(allow("*"))), policy(allowCreate()), null);

        assertEquals(NO_IDENTITY_ALLOW, reason(evaluator.explain(noIdentityAllow,
                ResourcePolicyDecision.ALLOW,
                ResourceAccountRelationship.CROSS_ACCOUNT, ACTION, CONNECTOR, Map.of()),
                noIdentityAllow));
        assertEquals("because no session policy allows the lambda:PassNetworkConnector action",
                reason(evaluator.explain(noSessionAllow, ResourcePolicyDecision.NEUTRAL,
                        ResourceAccountRelationship.CROSS_ACCOUNT, ACTION, CONNECTOR, Map.of()),
                        noSessionAllow));
    }

    @Test
    void anAllowedRequestHasNoRefusal() {
        assertNull(evaluator.explain(CallerContext.of(List.of(policy(allow("*")))), ACTION, CONNECTOR, Map.of())
                .refusal());
    }

    private String refusal(String identity, String resource) {
        return reason(CallerContext.of(List.of(identity)), null, resource);
    }

    private String refusal(String identity, String boundary, String session) {
        HeldPolicies held = new HeldPolicies(List.of(new HeldPolicy(null, identity)), boundary == null ? null : BOUNDARY);
        return reason(caller(held, boundary, session), held, CONNECTOR);
    }

    /** The reason the decision record names for {@link #ACTION} on {@code resource}, a resource with no policy. */
    private String reason(CallerContext caller, HeldPolicies held, String resource) {
        return AccessDeniedMessages.reason(evaluator.explain(caller, ACTION, resource, Map.of()).refusal(), caller,
                held, ACTION);
    }

    private static String reason(DecisionRecord decided, CallerContext caller) {
        return AccessDeniedMessages.reason(decided.refusal(), caller, null, ACTION);
    }

    private static CallerContext caller(HeldPolicies held, String boundary, String session) {
        return new CallerContext(held.identity().stream().map(HeldPolicy::document).toList(), session, boundary);
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String allow(String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + ACTION + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String deny(String resource) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + ACTION + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String allowCreate() {
        return "{\"Effect\":\"Allow\",\"Action\":\"lambda:CreateWebFunctionRevision\",\"Resource\":\"*\"}";
    }
}

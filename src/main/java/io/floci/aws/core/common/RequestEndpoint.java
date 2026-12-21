package io.floci.aws.core.common;

import io.floci.aws.core.common.IamGlobalConditionKeys.EndpointValue;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Outcome;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.RequestPrincipal;

import java.util.List;
import java.util.Map;

/**
 * The VPC endpoint a request was made through, as the IAM global condition keys that take a value from one read it
 * ({@link IamGlobalConditionKeys#endpointKeys}), and its policy, which "does not override or replace identity-based
 * policies or resource-based policies" (AWS PrivateLink guide, "Control access to VPC endpoints using endpoint
 * policies").
 *
 * @param endpointId            the endpoint's identifier
 * @param vpcId                 the VPC the endpoint is attached to
 * @param vpcArn                that VPC's ARN
 * @param requesterAddress      the address the request was made from in the VPC, as the service sees it through the
 *                              endpoint: "the source IPv4 or IPv6 addresses from instances in your affected subnets as
 *                              received by Amazon S3 change from public addresses to the private addresses in your
 *                              VPC"
 * @param ownerAccountId        the account that owns the endpoint
 * @param ownerOrganizationId   the organization that account belongs to, or null for none
 * @param ownerOrganizationPath that account's path in its organization, or null for none
 * @param policyDocument        the endpoint's policy, or null for one created with none
 */
public record RequestEndpoint(String endpointId, String vpcId, String vpcArn, String requesterAddress,
                              String ownerAccountId, String ownerOrganizationId, String ownerOrganizationPath,
                              String policyDocument) {

    /** The value the endpoint gives a key that takes {@code value} from it, or null when it gives none. */
    public String value(EndpointValue value) {
        return switch (value) {
            case ID -> endpointId;
            case VPC -> vpcId;
            case VPC_ARN -> vpcArn;
            case REQUESTER_ADDRESS -> requesterAddress;
            case OWNER -> ownerAccountId;
            case OWNER_ORGANIZATION -> ownerOrganizationId;
            case OWNER_ORGANIZATION_PATH -> ownerOrganizationPath;
        };
    }

    /**
     * The endpoint's policy: its own, or, for one created with none, the one the AWS PrivateLink guide says it is
     * given ({@link IamGlobalConditionKeys#defaultEndpointPolicy}).
     */
    public String policy() {
        return policyDocument == null || policyDocument.isBlank()
                ? IamGlobalConditionKeys.defaultEndpointPolicy() : policyDocument;
    }

    /**
     * How the endpoint's policy refuses a request by {@code principal} for {@code action} on {@code resource} with
     * {@code context}, as a resource-based policy decides it: by an explicit deny, or by the allow it lacks; null when
     * it allows it. It decides beside the others: "An endpoint policy does not override or replace identity-based
     * policies or resource-based policies" (AWS PrivateLink guide, "Control access to VPC endpoints using endpoint
     * policies").
     */
    public Outcome refusal(IamPolicyEvaluator evaluator, RequestPrincipal principal, String action, String resource,
                           Map<String, List<String>> context) {
        ResourcePolicyDecision decided = evaluator.evaluateResourcePolicyFor(List.of(policy()), principal, action,
                resource, context);
        return decided == ResourcePolicyDecision.EXPLICIT_DENY ? Outcome.EXPLICIT_DENY
                : decided == ResourcePolicyDecision.NEUTRAL ? Outcome.IMPLICIT_DENY : null;
    }

    /** This endpoint, its owner a member of the organization {@code organizationId} at {@code path}. */
    public RequestEndpoint inOrganization(String organizationId, String path) {
        return new RequestEndpoint(endpointId, vpcId, vpcArn, requesterAddress, ownerAccountId, organizationId, path,
                policyDocument);
    }
}

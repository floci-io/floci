package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The check a REST API with a resource policy makes before it runs a method, with IAM enforcement on:
 * {@code execute-api:Invoke} on the method's ARN, which names the stage, the request's verb and its path, with the
 * caller's address as {@code aws:SourceIp}. On an {@code AWS_IAM} method the signing caller's own policies and the
 * API's decide together, as for any resource of the caller's account or another's; a method that authenticates
 * nobody is called by an anonymous principal, which only the API's policy can allow. An API without a policy checks
 * nothing here, and nothing is checked with IAM enforcement off.
 *
 * <p>A refusal is worded as API Gateway words it: the caller, the action and the method's ARN with all but the last
 * four digits of its account masked, then the policy type that refused it.
 */
@ApplicationScoped
public class ExecuteApiResourcePolicy {

    private static final Logger LOG = Logger.getLogger(ExecuteApiResourcePolicy.class);
    private static final String INVOKE = "execute-api:Invoke";
    private static final String ANONYMOUS = "anonymous";
    private static final String ACCOUNT_MASK = "********";
    private static final int ACCOUNT_DIGITS_SHOWN = 4;

    private final IamEnforcementFilter iamEnforcement;
    private final ApiGatewayService apiGatewayService;

    @Inject
    public ExecuteApiResourcePolicy(IamEnforcementFilter iamEnforcement, ApiGatewayService apiGatewayService) {
        this.iamEnforcement = iamEnforcement;
        this.apiGatewayService = apiGatewayService;
    }

    /**
     * The message the call to {@code methodArn} is refused with, or null when it may run. {@code verifiedCaller} is
     * the credential the method's signature check verified, as {@link IamEnforcementFilter#requestAuthorization}
     * words one ({@code AWS4-HMAC-SHA256 Credential=...}), and null for a method that authenticates nobody, whose
     * caller is anonymous, signed or not. It is the caller checked: the request may name another in a header no
     * signature covers. {@code sourceIp} is the address the request was made from, and null when its connection
     * names none: the check then has no {@code aws:SourceIp}, which no condition on an address is met by. A failure
     * inside Floci is thrown rather than taken for a refusal.
     */
    public String refusal(String methodArn, String verifiedCaller, String sourceIp) {
        if (!iamEnforcement.enforces()) {
            return null;
        }
        AwsArnUtils.Arn method = AwsArnUtils.parse(methodArn);
        String apiId = method.resource().split("/", 2)[0];
        if (apiGatewayService.findRestApiPolicy(method.accountId(), method.region(), apiId).isEmpty()) {
            return null;
        }
        Map<String, List<String>> conditions = sourceIp == null ? Map.of()
                : Map.of("aws:SourceIp", List.of(sourceIp));
        if (verifiedCaller == null) {
            ResourcePolicyDecision decision = iamEnforcement.anonymousCallerDecision(INVOKE, methodArn, conditions);
            if (decision == ResourcePolicyDecision.ALLOW) {
                return null;
            }
            return AccessDeniedMessages.notAuthorized(ANONYMOUS, INVOKE, masked(method),
                    decision == ResourcePolicyDecision.EXPLICIT_DENY ? PolicyType.RESOURCE_BASED_POLICY.explicitDeny()
                            : PolicyType.RESOURCE_BASED_POLICY.noAllow(INVOKE));
        }
        Optional<CallerRefusal> refused;
        try {
            refused = iamEnforcement.signedCallerRefusal(verifiedCaller, INVOKE, methodArn, conditions);
        } catch (AwsException e) {
            if (e.getHttpStatus() >= 500) {
                throw e;
            }
            LOG.debugv("REST API {0} could not check the caller of {1}: {2}", apiId, methodArn, e.getErrorCode());
            return e.getMessage();
        }
        return refused.map(refusal -> AccessDeniedMessages.notAuthorized(refusal.callerArn(), INVOKE, masked(method),
                refusal.reason())).orElse(null);
    }

    /** The ARN as API Gateway shows it to a refused caller, the last four digits of its account alone readable. */
    private static String masked(AwsArnUtils.Arn arn) {
        String account = arn.accountId();
        String shown = account.substring(Math.max(0, account.length() - ACCOUNT_DIGITS_SHOWN));
        return new AwsArnUtils.Arn(arn.partition(), arn.service(), arn.region(), ACCOUNT_MASK + shown, arn.resource())
                .toString();
    }
}

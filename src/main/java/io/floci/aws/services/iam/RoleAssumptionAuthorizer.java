package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator.TrustDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.ResourceGrant;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides a role a service acts as assuming another role, as a service does for one of its resources: Step Functions
 * the execution role assuming a task's {@code Credentials} role, an AMP scraper the role it scrapes as assuming the
 * role it writes as, Amazon Redshift each role of a chain assuming the next. The service gives the request the keys its
 * guide's trust policies condition, with the ARN of its resource.
 */
@ApplicationScoped
public class RoleAssumptionAuthorizer {

    private static final Logger LOG = Logger.getLogger(RoleAssumptionAuthorizer.class);

    private final IamService iamService;
    private final IamPolicyEvaluator evaluator;
    private final AssumeRolePolicyEvaluator trustEvaluator;

    @Inject
    public RoleAssumptionAuthorizer(IamService iamService, IamPolicyEvaluator evaluator,
                                    AssumeRolePolicyEvaluator trustEvaluator) {
        this.iamService = iamService;
        this.evaluator = evaluator;
        this.trustEvaluator = trustEvaluator;
    }

    /**
     * Returns why the role {@code callerRoleArn} may not assume {@code roleArn} with {@code action}, as STS's access
     * denied message words it, or nothing when it may. The role's trust policy has to allow the caller, whatever the
     * caller's own policies allow, and the caller's own policies, boundary and SCPs have to allow {@code action} on the
     * role too when the role is in another account or the trust policy names only the caller's account. The request
     * holds {@code requestKeys}, the global keys of a request called in {@code region}, and the role's tags as
     * {@code aws:ResourceTag}, which the trust policy reads as the role's own.
     */
    public Optional<String> refusal(String callerRoleArn, String action, String roleArn, String region,
                                    Map<String, List<String>> requestKeys) {
        Optional<IamRole> callerRole = RoleResourceAccessAuthorizer.role(callerRoleArn, iamService);
        if (callerRole.isEmpty()) {
            LOG.infov("Role {0} names no existing role, so it cannot assume {1}", callerRoleArn, roleArn);
            return Optional.of(RoleResourceAccessAuthorizer.denied(callerRoleArn, action, roleArn,
                    PolicyType.IDENTITY_BASED_POLICY.noAllow(action)));
        }
        String callerArn = callerRole.get().getArn();
        Optional<IamRole> target = RoleResourceAccessAuthorizer.role(roleArn, iamService);
        if (target.isEmpty()) {
            // STS refuses a role that does not exist as it refuses one the caller may not assume,
            // and no policy of the role took part, so the message names none.
            LOG.infov("Role {0} to be assumed by {1} does not exist", roleArn, callerArn);
            return Optional.of(RoleResourceAccessAuthorizer.denied(callerArn, action, roleArn, null));
        }
        String targetRoleArn = target.get().getArn();
        CallerContext caller = iamService.resolvePrincipalContext(callerArn);
        AwsArnUtils.Arn callerId = AwsArnUtils.parse(callerArn);
        String roleAccount = AwsArnUtils.parse(targetRoleArn).accountId();
        List<List<String>> scpLevels = iamService.effectiveScpLevels(callerId.accountId());
        Map<String, List<String>> context = new LinkedHashMap<>(IamConditionContextResolver.withResourceTags(
                IamConditionContextResolver.withGlobalContext(new LinkedHashMap<>(requestKeys),
                        targetRoleArn, region, callerId.accountId(), roleAccount),
                IamConditionContextResolver.resourceTagKeys(targetRoleArn, target.get().getTags())));

        // The service assumes the caller role on its resource's behalf, so the caller is the session of
        // it every service's call as a role is checked as. Its keys are in the one request context,
        // which the role's own policies, boundary and SCPs read as the trust policy does.
        CallerArns trustCaller = RoleResourceAccessAuthorizer.serviceSession(callerRole.get(), iamService);
        trustCaller.putPrincipalKeys(context);
        TrustDecision trust = trustEvaluator.decide(iamService.decidedTrustPolicy(target.get()), trustCaller,
                callerId.accountId(), context);
        ResourceAccountRelationship relationship = RoleResourceAccessAuthorizer.relationship(callerId.accountId(),
                roleAccount);
        // A grant to the caller's account delegates to that account, so within it the role's own
        // policies have to allow the call too, as they do across accounts anyway.
        ResourcePolicyDecision trustGrant = switch (trust) {
            case ALLOW -> ResourcePolicyDecision.ALLOW;
            case ALLOW_ACCOUNT -> ResourcePolicyDecision.ALLOW_ACCOUNT;
            case EXPLICIT_DENY -> ResourcePolicyDecision.EXPLICIT_DENY;
            case NEUTRAL -> ResourcePolicyDecision.NEUTRAL;
        };
        ResourceGrant grant = ResourceGrant.of(trust);
        Decision decision = grant.allows()
                ? evaluator.evaluateResolvedResourcePolicy(caller.withScpLevels(scpLevels), trustGrant, relationship,
                        action, targetRoleArn, context)
                : Decision.DENY;
        if (decision == Decision.ALLOW) {
            return Optional.empty();
        }
        return Optional.of(RoleResourceAccessAuthorizer.denied(callerArn, action, roleArn,
                RoleResourceAccessAuthorizer.reason(evaluator, caller, scpLevels, action, targetRoleArn, context,
                        relationship, grant)));
    }
}

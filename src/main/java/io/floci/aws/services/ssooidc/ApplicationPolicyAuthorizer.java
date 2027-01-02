package io.floci.aws.services.ssooidc;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Whether an application's policy lets the caller create tokens for it: the resource-based policy that "defines which
 * IAM principals are authorized to call IAM authentication method API actions such as CreateTokenWithIAM" (IAM Identity
 * Center User Guide). It decides whether or not IAM enforcement is on, which checks the caller's own policies.
 */
@ApplicationScoped
class ApplicationPolicyAuthorizer {

    private final SsoAdminService applications;
    private final IamPolicyEvaluator evaluator;
    private final RequestCallerResolver callers;
    private final RequestContext requestContext;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    ApplicationPolicyAuthorizer(SsoAdminService applications, IamPolicyEvaluator evaluator,
                                RequestCallerResolver callers, RequestContext requestContext,
                                CurrentVertxRequest currentVertxRequest) {
        this.applications = applications;
        this.evaluator = evaluator;
        this.callers = callers;
        this.requestContext = requestContext;
        this.currentVertxRequest = currentVertxRequest;
    }

    /**
     * Whether the policy of {@code applicationArn} allows the caller of the current request {@code operation}, read with
     * the keys of the caller, of the request and of the connection it arrived on ({@code aws:SourceIp}).
     */
    boolean allows(String applicationArn, String operation) {
        Optional<String> policy = applications.iamActorPolicy(applicationArn);
        if (policy.isEmpty()) {
            return false;
        }
        String action = IamAuthorizedActions.actionFor("sso-oauth", operation);
        CallerArns caller = callers.caller();
        Map<String, List<String>> callerKeys = new HashMap<>();
        caller.putPrincipalKeys(callerKeys);
        String accountId = requestContext.getAccountId();
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(callerKeys, applicationArn,
                requestContext.getRegion(), accountId, accountId);
        IamConditionContextResolver.putConnectionKeys(context, RequestConnection.ofCurrent(currentVertxRequest), action);
        return switch (evaluator.evaluateResourcePolicyFor(List.of(policy.get()), RequestPrincipal.caller(caller),
                action, applicationArn, context)) {
            case ALLOW, ALLOW_DIRECT, ALLOW_ACCOUNT, GRANT -> true;
            case EXPLICIT_DENY, NEUTRAL, MISSING_REQUIRED_ALLOW -> false;
        };
    }
}

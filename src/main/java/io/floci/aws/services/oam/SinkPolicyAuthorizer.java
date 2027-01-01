package io.floci.aws.services.oam;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.oam.model.OamSink;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a sink's policy decides for a source account linking to it: "The sink policy must permit the source account to
 * link to it. You can grant permission to source accounts by granting permission to an entire organization or to
 * individual accounts" (CreateLink, CloudWatch Observability Access Manager API Reference). It decides whether or not
 * IAM enforcement is on, which checks the caller's own policies.
 */
@ApplicationScoped
class SinkPolicyAuthorizer {

    private final IamPolicyEvaluator evaluator;
    private final RequestCallerResolver callers;
    private final IamConditionContextResolver conditions;
    private final CurrentVertxRequest currentVertxRequest;
    private final ObjectMapper objectMapper;

    @Inject
    SinkPolicyAuthorizer(IamPolicyEvaluator evaluator, RequestCallerResolver callers,
                         IamConditionContextResolver conditions, CurrentVertxRequest currentVertxRequest,
                         ObjectMapper objectMapper) {
        this.evaluator = evaluator;
        this.callers = callers;
        this.conditions = conditions;
        this.currentVertxRequest = currentVertxRequest;
        this.objectMapper = objectMapper;
    }

    /** The action {@code operation} is authorized as. */
    static String action(String operation) {
        return IamAuthorizedActions.actionFor("oam", operation);
    }

    /**
     * What {@code policy}, that of {@code sink} as it is decided, decides for the caller of the current request, making
     * {@code operation} on {@code callerAccount} in {@code region} with {@code resourceTypes} and the {@code tags} it
     * gives the link, null for none, read with the keys of the caller, of the request and of the connection it arrived
     * on. A sink without a policy allows no account.
     */
    ResourcePolicyDecision decide(OamSink sink, String policy, String callerAccount, String region, String operation,
                                  List<String> resourceTypes, Map<String, String> tags) {
        if (policy == null || policy.isBlank()) {
            return ResourcePolicyDecision.NEUTRAL;
        }
        String action = action(operation);
        CallerArns caller = callers.caller();
        Map<String, List<String>> requested = conditions.jsonRequestConditions(action,
                objectMapper.valueToTree(Map.of("ResourceTypes", resourceTypes)), region, callerAccount);
        Map<String, List<String>> keys = new HashMap<>(Objects.requireNonNullElse(requested, Map.of()));
        keys.putAll(IamConditionContextResolver.requestTagKeys(tags));
        caller.putPrincipalKeys(keys);
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(keys, sink.getArn(), region,
                callerAccount, sink.getOwnerAccountId(), action);
        IamConditionContextResolver.putConnectionKeys(context, RequestConnection.ofCurrent(currentVertxRequest),
                action);
        return evaluator.evaluateResourcePolicyFor(List.of(policy), RequestPrincipal.caller(caller), action,
                sink.getArn(), context);
    }
}

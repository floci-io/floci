package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator.TrustDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulationDecision;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Decides whether a role may perform an action on a resource, the way a service that calls another as that role is
 * judged: the role's identity policies, permissions boundary and its account's service control policies, together
 * with the resource's own policy. A caller who was issued a token, a CodeArtifact authorization token, is judged so
 * on each use of it ({@link #creatorRefusal}). Within one account, the role's policies or the resource's policy can
 * allow the call; across accounts, both have to (IAM User Guide, cross-account policy evaluation logic). An explicit
 * Deny in any of them refuses it. A refusal carries the access denied message AWS words for the policy that refused.
 *
 * <p>Whether IAM is enforced at all is the caller's decision; this class always evaluates.
 */
@ApplicationScoped
public class RoleResourceAccessAuthorizer {

    private static final Logger LOG = Logger.getLogger(RoleResourceAccessAuthorizer.class);
    private static final String ANY_RESOURCE = "*";

    private final IamService iamService;
    private final IamPolicyEvaluator evaluator;
    private final Instance<ResourcePolicyProvider> resourcePolicies;
    private final Instance<ScpProvider> scpProvider;
    private final ResourceArnBuilder resourceArns;
    private final IamConditionContextResolver conditionContext;

    @Inject
    public RoleResourceAccessAuthorizer(IamService iamService, IamPolicyEvaluator evaluator,
                                        Instance<ResourcePolicyProvider> resourcePolicies,
                                        Instance<ScpProvider> scpProvider, ResourceArnBuilder resourceArns,
                                        IamConditionContextResolver conditionContext) {
        this.iamService = iamService;
        this.evaluator = evaluator;
        this.resourcePolicies = resourcePolicies;
        this.scpProvider = scpProvider;
        this.resourceArns = resourceArns;
        this.conditionContext = conditionContext;
    }

    /**
     * Returns why {@code roleArn} may not make the request for {@code operation}, as {@code <namespace>:<Operation>},
     * a JSON request or a Query request's form, that a service sends as the role in the partition, Region and account
     * given, or nothing when it may: each check the same request made directly needs
     * ({@link ResourceArnBuilder#requestChecks}), with the condition keys the request and its resource give it as they
     * do a direct request ({@link #checksRefusal}), decided as {@link #refusal} decides it. The action, the resources
     * and their keys come from the generated tables, so a regeneration moves the call and the direct request together.
     * An operation the tables do not read is refused, since nothing says what it may act on. The role also needs what
     * the same request made directly has its service ask of another as the caller ({@link #roleRefusal}).
     */
    public Optional<String> requestRefusal(String roleArn, String operation, SentRequest request, String partition,
                                           String region, String accountId) {
        return roleRefusal(roleArn, operation, request, region, accountId,
                resourceArns.requestChecks(operation, request, partition, region, accountId, null));
    }

    /**
     * Returns why the request for {@code operation}, a JSON request or a Query request's form, may not be made, as
     * {@code decision} decides each check the same request made directly needs
     * ({@link ResourceArnBuilder#requestChecks}) with the condition keys the request and its resource give it
     * ({@link #checksRefusal}), then as {@code held} decides each request the operation has its service make to
     * another as the caller on what the records of the checks' resources hold ({@link #heldRefusalAs}), then each
     * service-linked role the request has its service create where the account has none yet
     * ({@link #createdRolesRefusal}), or nothing when every check passes: the order a direct request is decided in. An
     * operation the tables do not read is refused, since nothing says what it may act on.
     */
    public Optional<String> requestRefusalAs(String operation, SentRequest request, String partition, String region,
                                             String accountId, CheckDecision decision, HeldDecision held) {
        return requestRefusal(operation, request, region, accountId,
                resourceArns.requestChecks(operation, request, partition, region, accountId, null), decision, held,
                accountId);
    }

    /**
     * As {@link #requestRefusal(String, String, SentRequest, String, String, String)}, for an event a rule or
     * subscriber forwards to a bus as the role: the request is the event's form for {@code operation} among
     * {@code forms}, by action, and each check takes, over the keys that form carries, those the request condition key
     * table gives a forwarded event ({@link IamConditionContextResolver#forwardedEventConditions}), such as
     * {@code events:eventBusInvocation}, {@code true} where a direct publish gives {@code false}; {@code roles} finds
     * the roles the request passes, as {@link #requestRefusal(String, String, SentRequest, String, String, String,
     * PassedRoleLookups)} does, and none is looked up where it is null.
     */
    public Optional<String> forwardedEventRefusal(String roleArn, String operation, Map<String, SentRequest> forms,
                                                  String partition, String region, String accountId,
                                                  PassedRoleLookups roles) {
        SentRequest request = forms.get(operation);
        CheckDecision decision = (check, context) -> {
            Map<String, List<String>> forwarded = new LinkedHashMap<>(context);
            forwarded.putAll(conditionContext.forwardedEventConditions(check.action(), forms, region, accountId));
            return refusal(roleArn, check.action(), check.resource(), region, forwarded, request.body());
        };
        return requestRefusal(operation, request, region, accountId,
                resourceArns.requestChecks(operation, request, partition, region, accountId, roles), decision,
                heldDecision(roleArn), AwsArnUtils.parse(roleArn).accountId());
    }

    /**
     * As {@link #requestRefusal(String, String, SentRequest, String, String, String)}, with {@code roles} finding the
     * roles the request passes, a task definition's among them.
     */
    public Optional<String> requestRefusal(String roleArn, String operation, SentRequest request, String partition,
                                           String region, String accountId, PassedRoleLookups roles) {
        return roleRefusal(roleArn, operation, request, region, accountId,
                resourceArns.requestChecks(operation, request, partition, region, accountId, roles));
    }

    /**
     * Why {@code roleArn} may not make {@code request} for {@code operation} needing {@code checks}: the first check
     * it is refused ({@link #checksRefusal}), then the requests the operation has its service make to another as the
     * role, on what the records of the checks' resources hold ({@link #heldRefusal}), then the service-linked roles it
     * has its service create as the role ({@link #createdRoleRefusal}), as a direct request is decided in that order:
     * the filter decides its checks and held requests, and DynamoDB the roles it creates before the operation runs.
     */
    private Optional<String> roleRefusal(String roleArn, String operation, SentRequest request, String region,
                                         String accountId, List<RequestChecks.Check> checks) {
        CheckDecision decision = (check, context) ->
                refusal(roleArn, check.action(), check.resource(), region, context, request.body());
        return requestRefusal(operation, request, region, accountId, checks, decision, heldDecision(roleArn),
                AwsArnUtils.parse(roleArn).accountId());
    }

    /**
     * The first refusal of {@code request} for {@code operation} needing {@code checks}: of a check
     * ({@link #checksRefusal}), then of a request the operation has its service make to another as the caller on what
     * the records of the checks' resources hold, for a caller of {@code heldAccount} ({@link #heldRefusalAs}), then of
     * a service-linked role it has its service create ({@link #createdRolesRefusal}), as a direct request is decided
     * in that order: the filter decides its checks and held requests, and DynamoDB the roles it creates before the
     * operation runs.
     */
    private Optional<String> requestRefusal(String operation, SentRequest request, String region, String accountId,
                                            List<RequestChecks.Check> checks, CheckDecision decision,
                                            HeldDecision held, String heldAccount) {
        return checksRefusal(operation, request, region, accountId, checks, decision)
                .or(() -> heldRefusalAs(operation, checks.stream().map(RequestChecks.Check::resource).toList(),
                        heldAccount, held))
                .or(() -> createdRolesRefusal(operation, request, region, accountId, decision));
    }

    /**
     * Why {@code roleArn} may not have the requests {@code operation} has its service make to another as the role, on
     * what the records of {@code resources} hold ({@link IamAuthorizedActions#heldUses}), decided as
     * {@link #heldUseRefusal} decides each: DynamoDB's {@code kms:Decrypt} on the customer managed key of a table the
     * operation reads or writes. A resource that is not an ARN holds nothing. Empty when it may, or for no operation.
     */
    public Optional<String> heldRefusal(String roleArn, String operation, Collection<String> resources) {
        return heldRefusalAs(operation, resources, AwsArnUtils.parse(roleArn).accountId(), heldDecision(roleArn));
    }

    /**
     * Why the requests {@code operation} has its service make to another as its caller, of {@code callerAccount}, on
     * what the records of {@code resources} hold ({@link IamAuthorizedActions#heldUses}) may not be made, as
     * {@code decision} decides each ({@link #heldUseRefusalAs}): DynamoDB's {@code kms:Decrypt} on the customer
     * managed key of a table the operation reads or writes. A resource that is not an ARN holds nothing. Empty when
     * each may be, or for no operation.
     */
    public Optional<String> heldRefusalAs(String operation, Collection<String> resources, String callerAccount,
                                          HeldDecision decision) {
        if (operation == null) {
            return Optional.empty();
        }
        List<String> arns = resources.stream().filter(AwsArnUtils::isArn).distinct().toList();
        for (IamAuthorizedActions.HeldUse held : IamAuthorizedActions.heldUses(operation)) {
            for (String resource : arns) {
                Optional<String> refusal = heldUseRefusalAs(held, resource, callerAccount, decision);
                if (refusal.isPresent()) {
                    return refusal;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Why {@code roleArn} may not have the service of {@code operation} create each service-linked role
     * {@code request} has it create where the account has none yet ({@link CreatedServiceLinkedRoles#due}), decided
     * as {@link #refusal} decides it in {@code region}: the request the service makes to IAM as the role
     * ({@code iam:CreateServiceLinkedRole}), with the keys {@link #createdRoleCheck} gives it. Empty when it may, or
     * for no operation or request.
     */
    public Optional<String> createdRoleRefusal(String roleArn, String operation, JsonNode request, String region) {
        if (operation == null || request == null) {
            return Optional.empty();
        }
        return createdRolesRefusal(operation, SentRequest.json(request), region,
                AwsArnUtils.parse(roleArn).accountId(),
                (check, context) -> refusal(roleArn, check.action(), check.resource(), region, context, request));
    }

    /**
     * The first service-linked role {@code request} has the service of {@code operation} create where the account has
     * none yet that {@code decision} refuses ({@link #createdRoleCheck}), walked as the filter walks them for the
     * signer of a request ({@link CreatedServiceLinkedRoles#firstRefusal}). Empty for a request with no JSON body.
     */
    private Optional<String> createdRolesRefusal(String operation, SentRequest request, String region,
                                                 String accountId, CheckDecision decision) {
        if (operation == null || request.body() == null) {
            return Optional.empty();
        }
        return CreatedServiceLinkedRoles.firstRefusal(iamService, operation, request.body(), (created, roleArn) ->
                checkRefusal(operation, request, region, accountId, createdRoleCheck(created, roleArn), decision));
    }

    /**
     * The check of a service-linked role a request has its service create where the account has none yet:
     * {@code iam:CreateServiceLinkedRole} on the role's ARN, with the condition keys of that request
     * ({@link IamConditionContextResolver#createdRoleConditions}), as the filter decides the same role for the signer
     * of a request ({@code IamEnforcementFilter#createdRoleRefusal}).
     */
    private RequestChecks.Check createdRoleCheck(IamAuthorizedActions.CreatedRole created, String roleArn) {
        return new RequestChecks.Check(created.action(), roleArn,
                Map.copyOf(conditionContext.createdRoleConditions(created)));
    }

    /**
     * The first of {@code checks} {@code decision} refuses ({@link #checkRefusal}). The checks of actions any one of
     * which will do ({@link RequestChecks.Check#anyAction}) are passed where every check of any one of them passes,
     * as the filter decides a create whose tags need either of two tagging actions, and refused as the first action
     * is otherwise.
     */
    private Optional<String> checksRefusal(String operation, SentRequest request, String region, String accountId,
                                           List<RequestChecks.Check> checks, CheckDecision decision) {
        if (checks.isEmpty()) {
            return Optional.of("the generated IAM tables read no " + operation + " request");
        }
        Map<String, List<RequestChecks.Check>> anyAction = new LinkedHashMap<>();
        for (RequestChecks.Check check : checks) {
            if (check.anyAction()) {
                anyAction.computeIfAbsent(check.action(), action -> new ArrayList<>()).add(check);
                continue;
            }
            Optional<String> refused = checkRefusal(operation, request, region, accountId, check, decision);
            if (refused.isPresent()) {
                return refused;
            }
        }
        Optional<String> first = Optional.empty();
        for (List<RequestChecks.Check> each : anyAction.values()) {
            Optional<String> refused = each.stream()
                    .map(check -> checkRefusal(operation, request, region, accountId, check, decision))
                    .flatMap(Optional::stream).findFirst();
            if (refused.isEmpty()) {
                return Optional.empty();
            }
            if (first.isEmpty()) {
                first = refused;
            }
        }
        return first;
    }

    /**
     * Why {@code decision} refuses {@code check}, decided with each set of condition keys a direct request's check has
     * ({@link #checkContexts}) and those its resource gives it: its record's (a network interface's {@code ec2:Vpc})
     * and, for a Resource Groups Tagging API write, each set of tags the resource may have, every one of which
     * {@code decision} must pass ({@link IamConditionContextResolver#withTaggingApiResourceContext}), as the direct
     * request's check of it has them ({@link io.floci.aws.core.common.IamEnforcementFilter#entryRefusal}).
     */
    private Optional<String> checkRefusal(String operation, SentRequest request, String region, String accountId,
                                          RequestChecks.Check check, CheckDecision decision) {
        boolean taggingApiWrite = RequestChecks.taggingApiWrite(operation);
        for (Map<String, List<String>> requestKeys : checkContexts(operation, request, region, accountId, check)) {
            List<Map<String, List<String>>> contexts = taggingApiWrite
                    ? conditionContext.withTaggingApiResourceContext(requestKeys, check.action(), check.resource(),
                            region, accountId)
                    : List.of(conditionContext.withResourceContext(requestKeys, check.action(), check.resource()));
            for (Map<String, List<String>> context : contexts) {
                Optional<String> refused = decision.refusal(check, context);
                if (refused.isPresent()) {
                    return refused;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The sets of condition keys {@code check}, one of the checks of {@code request} for {@code operation}, has as a
     * direct request's check has them, its resource's aside: those {@code request} carries for the action the check
     * takes them of ({@link RequestChecks#requestKeysOf}), one set for each the request gives
     * ({@link IamConditionContextResolver#requestContexts}), such as {@code ecs:cluster} or
     * {@code dynamodb:LeadingKeys}; those its part of the request gives it, where it checks one
     * ({@link IamConditionContextResolver#jsonPartConditions}); and the check's own. {@code accountId} is the
     * caller's, whose resources a name in the request names. At least one set, the check's own where the request
     * carries none.
     */
    public List<Map<String, List<String>>> checkContexts(String operation, SentRequest request, String region,
                                                         String accountId, RequestChecks.Check check) {
        List<Map<String, List<String>>> carried = RequestChecks.requestKeysOf(operation, check)
                .map(keysOf -> conditionContext.requestContexts(keysOf, request, check.resource(), region,
                        accountId))
                .orElse(List.of());
        if (carried.isEmpty()) {
            carried = List.of(Map.of());
        }
        Map<String, List<String>> partKeys = conditionContext.jsonPartConditions(check.action(), operation,
                check.part(), request.body(), region, accountId);
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        for (Map<String, List<String>> each : carried) {
            Map<String, List<String>> requestKeys = new LinkedHashMap<>(each);
            if (partKeys != null) {
                requestKeys.putAll(partKeys);
            }
            requestKeys.putAll(check.context());
            contexts.add(requestKeys);
        }
        return contexts;
    }

    /** Why one check of a request is refused, given the condition keys its resource gives it, or nothing. */
    @FunctionalInterface
    public interface CheckDecision {
        Optional<String> refusal(RequestChecks.Check check, Map<String, List<String>> context);
    }

    /** Why a request an operation has its service make to another as its caller is refused, or nothing. */
    @FunctionalInterface
    public interface HeldDecision {
        Optional<String> refusal(HeldRequest held);

        /**
         * The decision of a held request asked of a caller passed through or of the target's resource policy:
         * {@code onUsable} on a target its service acts on, and on one it no longer acts on a refusal whatever the
         * policies say, in the words the filter refuses one with for a direct request
         * ({@link IamEnforcementFilter#accessDeniedMessage}).
         */
        static HeldDecision unlessUnusable(HeldDecision onUsable) {
            return held -> held.usable() ? onUsable.refusal(held)
                    : Optional.of(IamEnforcementFilter.accessDeniedMessage(held.use().action()));
        }
    }

    /**
     * A request an operation has its service make to another as its caller ({@link IamAuthorizedActions#heldUses}):
     * {@code use}'s action on {@code target}, a resource of {@code account} in {@code region}, with the condition keys
     * {@code context} and the JSON body {@code request}. {@code usable} is false for a target the action's service
     * holds but no longer acts on (a disabled key, or one pending deletion), which that service refuses whatever the
     * policies say; its context is then empty.
     */
    public record HeldRequest(IamAuthorizedActions.Forwarded use, String target, String account, String region,
                              Map<String, List<String>> context, JsonNode request, boolean usable) {}

    /**
     * Returns why {@code roleArn} may not make {@code request}, the JSON body of a request for {@code action}, on the
     * resource of {@code type} its service holds under {@code name} in the account and Region given, or nothing when
     * it may: decided as {@link #refusal} decides it, on the resource's ARN, with the condition keys the request
     * carries and those its resource gives it. A name the service holds nothing under is not decided. An AWS managed
     * key is decided as any other: its policy lets its account use it through a service, and the role makes this
     * request itself.
     */
    public Optional<String> namedResourceRefusal(String roleArn, String action, String type, String name,
                                                 String account, String region, JsonNode request) {
        return heldResourceRefusal(roleArn, action, type, name, account, region, request, target -> {
            Map<String, List<String>> carried = request == null ? null
                    : conditionContext.jsonRequestConditions(action, request, region,
                            AwsArnUtils.parse(roleArn).accountId());
            return conditionContext.withResourceContext(carried == null ? Map.of() : carried, action, target);
        });
    }

    /**
     * Returns why the request {@code use} gives may not be made for {@code roleArn}, whose own request a service is
     * serving, on the resource the service holds under {@code name} in the account and Region given, or nothing when
     * it may: what {@link io.floci.aws.core.common.IamEnforcementFilter#forwardedRefusal} decides for the signer of a
     * request, with the same condition keys, for a role no request is signed by. An AWS managed key is decided as any
     * other, by its key policy, which lets the principals of its account use it through its service.
     *
     * @param request the JSON body of the forwarded request, or null for one whose body no condition key reads
     */
    public Optional<String> forwardedRefusal(String roleArn, IamAuthorizedActions.Forwarded use, String name,
                                             String account, String region, JsonNode request) {
        return heldResourceRefusal(roleArn, use.action(), use.type(), name, account, region, request,
                target -> conditionContext.forwardedConditions(use, target, region,
                        AwsArnUtils.parse(target).partition(), AwsArnUtils.parse(roleArn).accountId(), request));
    }

    /**
     * The check of each request a service makes to another as {@code roleArn} while an operation it serves for the
     * role runs, in {@code region}, as {@link IamEnforcementFilter#callerRequestCheck} checks the signer of a request:
     * {@link #refusal} with the keys every call a service makes for its principal holds
     * ({@link IamConditionContextResolver#putForwardedCallValues}), the service making it, which it is called via
     * ({@link IamConditionContextResolver#putForwardingService}), and those its resource gives it. A DynamoDB import an
     * API Gateway integration or a Step Functions task starts as its role reads the source bucket as that role.
     */
    public IamEnforcementFilter.CallerRequestCheck requestCheck(String roleArn, String region) {
        return (endpoint, action, resource) -> {
            Map<String, List<String>> keys = new HashMap<>();
            IamConditionContextResolver.putForwardedCallValues(keys);
            IamConditionContextResolver.putForwardingService(keys, endpoint);
            return refusal(roleArn, action, resource, region,
                    conditionContext.withResourceContext(keys, action, resource));
        };
    }

    /**
     * The check of each request a service makes to another as {@code roleArn}, at the request of the service that
     * serves the role's operation, as {@link IamEnforcementFilter#forwardedRequestCheck} checks the signer of a
     * request: on what the action's service holds by the name given, found in the account given (the role's where
     * null), with the keys of the request ({@link IamConditionContextResolver#forwardedConditions}) called via the
     * service asking first and then the one making it ({@link IamConditionContextResolver#putForwardingServices}).
     * Nothing is checked for a name its service holds nothing under, and one it holds but no longer acts on (a
     * disabled key) is refused whatever the role's policies say. S3's {@code kms:Decrypt} for an object a DynamoDB
     * import reads as the role is one.
     */
    public IamEnforcementFilter.ForwardedRequestCheck forwardedRequestCheck(String roleArn) {
        String roleAccount = AwsArnUtils.parse(roleArn).accountId();
        return (calledVia, use, name, account, region, request) -> {
            StoredResourceArns service = resourceArns.forwardedService(use);
            if (service == null || name == null || name.isBlank()) {
                return Optional.empty();
            }
            Optional<String> target = service.findInAccount(use.type(), List.of(name),
                    account != null ? account : roleAccount, region);
            if (target.isEmpty()) {
                return Optional.empty();
            }
            if (!service.usable(target.get())) {
                LOG.infov("Role {0} may not have {1} made on {2}, which its service does not act on", roleArn,
                        use.action(), target.get());
                return Optional.of(denied(roleArn, use.action(), target.get(), null));
            }
            Map<String, List<String>> context = new HashMap<>(conditionContext.forwardedConditions(use, target.get(),
                    region, AwsArnUtils.parse(target.get()).partition(), roleAccount, request));
            if (calledVia != null) {
                IamConditionContextResolver.putForwardingServices(context, List.of(calledVia, use.endpoint()));
            }
            return refusal(roleArn, use.action(), target.get(), region, context, request);
        };
    }

    /**
     * What a service checks again of {@code roleArn} while an operation it serves for the role runs, in
     * {@code region}, as {@link IamEnforcementFilter#operationRecheck} asks it of the signer of a request: the
     * operation's action on a resource ({@link #resourceRefusal}), and a request the operation makes to another
     * service on what a resource holds ({@link #heldUseRefusal}, a table's customer managed key).
     */
    public IamEnforcementFilter.OperationRecheck operationRecheck(String roleArn, String region) {
        return new IamEnforcementFilter.OperationRecheck() {
            @Override
            public Optional<String> action(String action, String resource) {
                return resourceRefusal(roleArn, action, resource, region);
            }

            @Override
            public Optional<String> held(IamAuthorizedActions.HeldUse held, String resource) {
                return heldUseRefusal(roleArn, held, resource);
            }
        };
    }

    /**
     * Returns why the request {@code held} gives an operation may not be made for {@code roleArn}, whose call on
     * {@code resource} a service is serving: the request that service makes to another as the role, on what the record
     * of the resource {@code resource} is or lies in holds (DynamoDB's {@code kms:Decrypt} on the customer managed key
     * a table is encrypted with), decided as {@link #forwardedRefusal} decides it in that resource's account and
     * Region. Nothing is decided where that service holds no target there ({@link ResourceArnBuilder#heldTarget}); a
     * target it holds but no longer acts on (a disabled key, or one pending deletion) is refused, as IAM enforcement
     * refuses it for the signer of a request, in that service's own words where the operation has errors of its own for
     * it ({@link ResourceArnBuilder#heldRefusal}), as is one it holds no longer.
     */
    public Optional<String> heldUseRefusal(String roleArn, IamAuthorizedActions.HeldUse held, String resource) {
        return heldUseRefusalAs(held, resource, AwsArnUtils.parse(roleArn).accountId(), heldDecision(roleArn));
    }

    /**
     * Why the request {@code held} gives an operation, made on what the record of the resource {@code resource} is or
     * lies in holds by the operation's service as its caller, of {@code callerAccount}, may not be made, as
     * {@code decision} decides it ({@link HeldRequest}) in that resource's account and Region, with the condition keys
     * that request has ({@link IamConditionContextResolver#forwardedConditions}). Nothing is decided where that
     * service holds no target there ({@link ResourceArnBuilder#heldTarget}). A target it holds but no longer acts on
     * (a disabled key, or one pending deletion) is the decision's to refuse, and one it holds no longer is refused in
     * the operation's own words where it has errors of its own for it ({@link ResourceArnBuilder#heldRefusal}).
     */
    private Optional<String> heldUseRefusalAs(IamAuthorizedActions.HeldUse held, String resource,
                                              String callerAccount, HeldDecision decision) {
        Optional<RequestResources.Within> holder = RequestResources.within(resource, held.of());
        Optional<AwsException> refused = holder.flatMap(within -> resourceArns.heldRefusal(held, within));
        if (refused.isPresent()) {
            return refused.map(AwsException::getMessage);
        }
        Optional<String> target = holder.flatMap(within -> resourceArns.heldTarget(held, within));
        if (target.isEmpty()) {
            return Optional.empty();
        }
        IamAuthorizedActions.Forwarded use = held.use();
        AwsArnUtils.Arn arn = AwsArnUtils.parse(holder.get().arn());
        JsonNode request = held.request(holder.get());
        boolean usable = resourceArns.forwardedService(use).usable(target.get());
        Map<String, List<String>> context = !usable ? Map.of() : conditionContext.forwardedConditions(use,
                target.get(), arn.region(), AwsArnUtils.parse(target.get()).partition(), callerAccount, request);
        return decision.refusal(new HeldRequest(use, target.get(), arn.accountId(), arn.region(),
                context == null ? Map.of() : context, request, usable));
    }

    /**
     * The decision of a held request as {@code roleArn}: on a target its service acts on, {@link #refusal} with the
     * request's keys and body, and on one it no longer acts on a refusal whatever the role's policies say.
     */
    public HeldDecision heldDecision(String roleArn) {
        return held -> {
            if (!held.usable()) {
                LOG.infov("Role {0} may not have {1} made on {2}, which its service does not act on", roleArn,
                        held.use().action(), held.target());
                return Optional.of(denied(roleArn, held.use().action(), held.target(), null));
            }
            return refusal(roleArn, held.use().action(), held.target(), held.region(), held.context(),
                    held.request());
        };
    }

    /**
     * {@link #refusal} on the resource of {@code type} the action's service holds under {@code name}, if any, for the
     * request whose JSON body is {@code request}.
     */
    private Optional<String> heldResourceRefusal(String roleArn, String action, String type, String name,
                                                 String account, String region, JsonNode request,
                                                 Function<String, Map<String, List<String>>> conditions) {
        StoredResourceArns service = resourceArns.storedResourceArns(action.substring(0, action.indexOf(':')));
        return service == null ? Optional.empty() : service.findInAccount(type, List.of(name), account, region)
                .flatMap(target -> refusal(roleArn, action, target, region, conditions.apply(target), request));
    }

    /**
     * Returns why {@code roleArn} may not perform {@code action} on {@code resourceArn}, as the service that owns
     * the resource words its access denied message, or nothing when it may.
     *
     * @param resourceArn     the resource, or {@code *} for an action with no resource-level permissions
     * @param requestedRegion the Region the call is made in, for the {@code aws:RequestedRegion} condition key
     * @param conditionKeys   the condition keys the called service adds to the global ones
     */
    public Optional<String> refusal(String roleArn, String action, String resourceArn, String requestedRegion,
                                    Map<String, List<String>> conditionKeys) {
        return refusal(roleArn, action, resourceArn, requestedRegion, conditionKeys, null);
    }

    /**
     * As {@link #refusal(String, String, String, String, Map)}, with the condition keys the resource gives the action
     * ({@link IamConditionContextResolver#withResourceContext}), such as its tags as {@code aws:ResourceTag}, as a
     * signed request's check of that resource has them.
     */
    public Optional<String> resourceRefusal(String roleArn, String action, String resourceArn, String requestedRegion) {
        return resourceRefusal(roleArn, action, resourceArn, requestedRegion, Map.of());
    }

    /**
     * As {@link #resourceRefusal(String, String, String, String)}, with {@code requestKeys}, the keys the request gives
     * beside the resource's.
     */
    public Optional<String> resourceRefusal(String roleArn, String action, String resourceArn, String requestedRegion,
                                            Map<String, List<String>> requestKeys) {
        return refusal(roleArn, action, resourceArn, requestedRegion,
                conditionContext.withResourceContext(requestKeys, action, resourceArn));
    }

    /**
     * As {@link #refusal(String, String, String, String, Map)}, for the request whose JSON body is {@code request},
     * which a grant allowing the call may need to read ({@link ResourcePolicyProvider#grantees}); null when not known.
     */
    public Optional<String> refusal(String roleArn, String action, String resourceArn, String requestedRegion,
                                    Map<String, List<String>> conditionKeys, JsonNode request) {
        AwsArnUtils.Arn resource = ANY_RESOURCE.equals(resourceArn) ? null : AwsArnUtils.parse(resourceArn);
        Optional<IamRole> invokingRole = role(roleArn);
        if (invokingRole.isEmpty()) {
            LOG.infov("Role {0} names no existing role, so it cannot invoke {1}", roleArn, resourceArn);
            return Optional.of(denied(roleArn, action, resourceArn, PolicyType.IDENTITY_BASED_POLICY.noAllow(action)));
        }
        // The role is evaluated as itself, under the ARN IAM holds for it, whichever form names it.
        String invokingRoleArn = invokingRole.get().getArn();
        String sessionArn = sessionArn(invokingRoleArn);
        Map<String, List<String>> serviceContext = new LinkedHashMap<>(conditionKeys);
        serviceSession(invokingRole.get()).putPrincipalKeys(serviceContext);
        return principalRefusal(iamService.resolvePrincipalContext(invokingRoleArn), invokingRoleArn,
                RequestPrincipal.roleSession(sessionArn, invokingRoleArn), sessionArn, action, resourceArn,
                requestedRegion, serviceContext, request);
    }

    /**
     * The session of {@code role} a service makes a request as, with the principal keys such a session carries. It is
     * "a principal using an IAM role with attached tags", which carries them as {@code aws:PrincipalTag}, and a service
     * that assumes the role passes no session tags. To the principal key values it is an {@code AssumedRole} whose
     * {@code aws:userid} is role-id:caller-specified-role-name, the name being the service's own, which
     * {@link #sessionArn} leaves out, so a role IAM holds no id for has no {@code aws:userid}. The organization of the
     * role's account names it as it names any caller.
     */
    public IamService.CallerArns serviceSession(IamRole role) {
        return serviceSession(role, iamService);
    }

    /** {@link #serviceSession(IamRole)} for a caller that holds no authorizer. */
    static IamService.CallerArns serviceSession(IamRole role, IamService iamService) {
        String roleArn = role.getArn();
        String roleId = role.getRoleId();
        return new IamService.CallerArns(sessionArn(roleArn), roleArn, IamService.CallerArns.TYPE_ASSUMED_ROLE,
                roleId == null || roleId.isBlank() ? null : roleId + ":", null, false, role.getTags())
                .withOrganization(iamService.organizationContextOf(AwsArnUtils.parse(roleArn).accountId())
                        .orElse(null));
    }

    /**
     * Returns why the caller who was issued a token ({@code creator}) may not use it to perform {@code action} on
     * {@code resourceArn}, or nothing when it may: decided as {@link #refusal} decides a role's call, on the caller as
     * IAM holds it now ({@link IamService#tokenCreatorNow}), its policies, principal keys and its account's service
     * control policies, beside the resource's own policy. A caller IAM no longer holds is refused before any policy is
     * read, as the CodeArtifact user guide revokes a token: "modify the user's policy to deny access, or delete the IAM
     * user". A caller enforcement lets act unchecked is not decided.
     */
    public Optional<String> creatorRefusal(TokenCreator creator, String action, String resourceArn,
                                           String requestedRegion, Map<String, List<String>> conditionKeys) {
        if (creator.isUnchecked()) {
            return Optional.empty();
        }
        Optional<IamService.TokenCreatorNow> now = iamService.tokenCreatorNow(creator);
        if (now.isEmpty()) {
            return Optional.of(AccessDeniedMessages.notAuthorized(creator.caller().callerArn(), action, resourceArn,
                    PolicyType.IDENTITY_BASED_POLICY.noAllow(action)));
        }
        IamService.CallerArns caller = now.get().caller();
        Map<String, List<String>> serviceContext = new LinkedHashMap<>(conditionKeys);
        caller.putPrincipalKeys(serviceContext);
        return principalRefusal(now.get().context(), caller.principalArn(), RequestPrincipal.caller(caller),
                caller.callerArn(), action, resourceArn, requestedRegion, serviceContext, null);
    }

    /**
     * Why {@code principal}, the identity of {@code principalArn} that {@code requestPrincipal} is to a resource policy
     * and {@code callerArn} to an access denied message, may not perform {@code action} on {@code resourceArn}, or
     * nothing when it may: its policies and its account's service control policies together with the resource's own
     * policy and the grants on the resource that allow the call, read from the JSON body {@code request} where they
     * need it and it is known, with the global condition keys added to {@code serviceContext}.
     */
    private Optional<String> principalRefusal(CallerContext principal, String principalArn,
                                              RequestPrincipal requestPrincipal, String callerArn, String action,
                                              String resourceArn, String requestedRegion,
                                              Map<String, List<String>> serviceContext, JsonNode request) {
        AwsArnUtils.Arn resource = ANY_RESOURCE.equals(resourceArn) ? null : AwsArnUtils.parse(resourceArn);
        String principalAccount = AwsArnUtils.parse(principalArn).accountId();
        List<List<String>> scpLevels = scpLevels(principalAccount);

        List<ResourcePolicy> policies = resource == null ? List.of()
                : ResourcePolicyProviders.policiesFor(resourcePolicies, resource.service(), action, resourceArn);
        String ownerAccount = ResourcePolicyProviders.ownerAccount(policies, resourceArn);
        List<String> documents = policies.stream()
                .map(ResourcePolicy::policyDocument)
                .filter(document -> document != null && !document.isBlank())
                .toList();
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(
                serviceContext, resourceArn, requestedRegion, principalAccount, ownerAccount, action);

        ResourcePolicyDecision resourcePolicy = ResourcePolicyProviders.withGrants(resourcePolicies, evaluator,
                IamPolicyEvaluator.withRequirement(evaluator.evaluateResourcePolicyFor(
                        documents.isEmpty() ? null : documents, requestPrincipal, action, resourceArn, context),
                        !documents.isEmpty(), action, resourceArn),
                requestPrincipal, action, resourceArn, context, request == null ? null : () -> request);
        ResourceAccountRelationship relationship = relationship(principalAccount, ownerAccount);
        Decision decision = evaluator.evaluateResolvedResourcePolicy(
                principal.withScpLevels(scpLevels), resourcePolicy, relationship, action, resourceArn, context);
        if (decision == Decision.ALLOW) {
            return Optional.empty();
        }
        return Optional.of(AccessDeniedMessages.notAuthorized(callerArn, action, resourceArn, reason(principal,
                scpLevels, action, resourceArn, context, relationship, ResourceGrant.of(resourcePolicy))));
    }

    /**
     * The role {@code roleArn} names, matched as STS {@code AssumeRole} matches a role ARN
     * ({@link IamService#roleArnMatches}). A role ARN that names no role, or names one under
     * another path, is not that role, and a grant written for the ARN must not admit it.
     */
    public Optional<IamRole> role(String roleArn) {
        return role(roleArn, iamService);
    }

    /** {@link #role(String)} for a caller that holds no authorizer. */
    static Optional<IamRole> role(String roleArn, IamService iamService) {
        if (!AwsArnUtils.isArn(roleArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(roleArn);
        String roleName = arn.resourceId();
        return iamService.findRole(arn.accountId(), roleName)
                .filter(role -> IamService.roleArnMatches(roleArn, role));
    }

    public List<List<String>> scpLevels(String accountId) {
        return scpProvider.isResolvable() ? scpProvider.get().effectiveScpLevels(accountId) : null;
    }

    /**
     * A resource whose account is unknown, an action on {@code *} or an S3 ARN of a bucket S3 does
     * not hold, is judged within the caller's account: nothing says it belongs to another.
     */
    public static ResourceAccountRelationship relationship(String callerAccount, String resourceAccount) {
        return resourceAccount == null || resourceAccount.isBlank() || callerAccount.equals(resourceAccount)
                ? ResourceAccountRelationship.SAME_ACCOUNT : ResourceAccountRelationship.CROSS_ACCOUNT;
    }

    /**
     * The context that ends the access denied message (IAM User Guide, "Access denied error message
     * examples"): the first policy type that refuses the call, explicit denials before implicit ones,
     * each in the order AWS evaluates the types: service control policies, the resource's policy,
     * identity-based policies, the permissions boundary, then a session's policy.
     */
    public String reason(CallerContext role, List<List<String>> scpLevels, String action, String resource,
                         Map<String, List<String>> context, ResourceAccountRelationship relationship,
                         ResourceGrant grant) {
        return reason(evaluator, role, scpLevels, action, resource, context, relationship, grant);
    }

    /** The same reason, as {@code evaluator} decides it, for a caller that holds no authorizer. */
    static String reason(IamPolicyEvaluator evaluator, CallerContext role, List<List<String>> scpLevels,
                         String action, String resource, Map<String, List<String>> context,
                         ResourceAccountRelationship relationship, ResourceGrant grant) {
        // Each kind of policy is decided alone, in the place the evaluator reads that kind from, so a policy that is
        // not identity-based keeps an incomplete ARN as it wrote it (IamIncompleteArns): the others sit beside an
        // identity allowing everything, as the account root's does.
        List<SimulationDecision> scps = scpLevels == null ? List.of() : scpLevels.stream()
                .filter(level -> !level.isEmpty())
                .map(level -> simulate(evaluator, CallerContext.accountRoot().withScpLevels(List.of(level)),
                        action, resource, context))
                .toList();
        SimulationDecision identity = simulate(evaluator, CallerContext.of(role.identityPolicies()), action, resource,
                context);
        SimulationDecision boundary = role.boundaryPolicyDocument() == null
                ? SimulationDecision.ALLOWED
                : simulate(evaluator, CallerContext.accountRoot().withBoundaryPolicy(role.boundaryPolicyDocument()),
                        action, resource, context);
        SimulationDecision session = role.sessionPolicyDocuments().isEmpty()
                ? SimulationDecision.ALLOWED
                : simulate(evaluator, new CallerContext(CallerContext.accountRoot().identityPolicies(),
                        role.sessionPolicyDocument(), null, null, null, null, role.managedSessionPolicyDocuments()),
                        action, resource, context);
        boolean crossAccount = relationship == ResourceAccountRelationship.CROSS_ACCOUNT;

        if (scps.contains(SimulationDecision.EXPLICIT_DENY)) {
            return PolicyType.SERVICE_CONTROL_POLICY.explicitDeny();
        }
        if (grant.explicitDeny()) {
            return grant.type().explicitDeny();
        }
        if (identity == SimulationDecision.EXPLICIT_DENY) {
            return PolicyType.IDENTITY_BASED_POLICY.explicitDeny();
        }
        if (boundary == SimulationDecision.EXPLICIT_DENY) {
            return PolicyType.PERMISSIONS_BOUNDARY.explicitDeny();
        }
        if (session == SimulationDecision.EXPLICIT_DENY) {
            return PolicyType.SESSION_POLICY.explicitDeny();
        }
        if (scps.contains(SimulationDecision.IMPLICIT_DENY)) {
            return PolicyType.SERVICE_CONTROL_POLICY.noAllow(action);
        }
        if ((grant.required() || crossAccount) && !grant.allows()) {
            return grant.type().noAllow(action);
        }
        if (identity != SimulationDecision.ALLOWED && (crossAccount || !grant.sufficient())) {
            return PolicyType.IDENTITY_BASED_POLICY.noAllow(action);
        }
        if (boundary == SimulationDecision.ALLOWED && session != SimulationDecision.ALLOWED) {
            return PolicyType.SESSION_POLICY.noAllow(action);
        }
        return PolicyType.PERMISSIONS_BOUNDARY.noAllow(action);
    }

    private static SimulationDecision simulate(IamPolicyEvaluator evaluator, CallerContext policies, String action,
                                               String resource, Map<String, List<String>> context) {
        return evaluator.simulatePrincipalPolicy(policies, action, resource, context);
    }

    public static String denied(String roleArn, String action, String resource, String reason) {
        return AccessDeniedMessages.notAuthorized(sessionArn(roleArn), action, resource, reason);
    }

    /**
     * The role's session, which makes the call, as an access denied message writes it:
     * {@code arn:aws:sts::account-id:assumed-role/role-name}.
     */
    public static String sessionArn(String roleArn) {
        try {
            AwsArnUtils.Arn role = AwsArnUtils.parse(roleArn);
            String roleName = role.resourceId();
            return AwsArnUtils.Arn.global(role.partition(), "sts", role.accountId(), "assumed-role/" + roleName)
                    .toString();
        } catch (IllegalArgumentException ignored) {
            // A role ARN that does not parse names no session, so the message names the ARN as given.
            return roleArn;
        }
    }

    /**
     * What the resource's own policy said about a call, and how the access denied message names it.
     *
     * @param allows     whether it allows the call at all
     * @param sufficient whether, within one account, that allow grants the call without the
     *                   caller's identity-based policies
     * @param required   whether the call needs it to allow even within one account, as a role's
     *                   trust policy does
     * @param type       the policy type, as the access denied message names it
     */
    public record ResourceGrant(boolean explicitDeny, boolean allows, boolean sufficient, boolean required,
                                PolicyType type) {

        public static ResourceGrant of(ResourcePolicyDecision resourcePolicy) {
            boolean sufficient = resourcePolicy == ResourcePolicyDecision.ALLOW
                    || resourcePolicy == ResourcePolicyDecision.ALLOW_DIRECT
                    || resourcePolicy == ResourcePolicyDecision.GRANT;
            return new ResourceGrant(resourcePolicy == ResourcePolicyDecision.EXPLICIT_DENY,
                    sufficient || resourcePolicy == ResourcePolicyDecision.ALLOW_ACCOUNT, sufficient,
                    resourcePolicy == ResourcePolicyDecision.MISSING_REQUIRED_ALLOW, PolicyType.RESOURCE_BASED_POLICY);
        }

        public static ResourceGrant of(TrustDecision trust) {
            return new ResourceGrant(trust == TrustDecision.EXPLICIT_DENY,
                    trust == TrustDecision.ALLOW || trust == TrustDecision.ALLOW_ACCOUNT,
                    trust == TrustDecision.ALLOW, true, PolicyType.ROLE_TRUST_POLICY);
        }
    }
}

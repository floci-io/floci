package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator.TrustDecision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ResourcePolicyProviders;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.ResourceGrant;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides a Lambda Task's call to its function. The task calls Invoke as its role: the state
 * machine's execution role (Step Functions Developer Guide, "I can't invoke a Lambda function from
 * another account": the role "must have the right permissions to invoke cross-account Lambda
 * functions"), or the role its {@code Credentials} name, which the execution role must assume
 * first (Developer Guide, Task state "Credentials"). Within one account, the role's policies or the
 * resource's policy can allow a call; across accounts, both have to (IAM User Guide, cross-account
 * policy evaluation logic). The role's permissions boundary and its account's service control
 * policies limit it, and an explicit Deny in any of them refuses it.
 *
 * <p>{@link #authorize} is the same decision for any other integration's call, ahead of which it
 * requires the execution role to exist and to trust Step Functions.
 */
@ApplicationScoped
public class LambdaTaskAuthorizer {

    private static final Logger LOG = Logger.getLogger(LambdaTaskAuthorizer.class);
    // The actions the IAM table authorizes the calls a Lambda task makes as: Lambda's Invoke, which it makes as its
    // role, and STS's AssumeRole, which takes the execution role to the role its Credentials name.
    private static final String INVOKE = IamAuthorizedActions.actionFor("lambda", "Invoke");
    private static final String ASSUME_ROLE = IamAuthorizedActions.stepFunctionsAssumeRoleAction();
    private static final String ANY_RESOURCE = "*";

    private final IamService iamService;
    private final IamPolicyEvaluator evaluator;
    private final AssumeRolePolicyEvaluator trustEvaluator;
    private final Instance<ResourcePolicyProvider> resourcePolicies;
    private final RoleResourceAccessAuthorizer access;

    @Inject
    public LambdaTaskAuthorizer(IamService iamService, IamPolicyEvaluator evaluator,
                                AssumeRolePolicyEvaluator trustEvaluator,
                                Instance<ResourcePolicyProvider> resourcePolicies,
                                RoleResourceAccessAuthorizer access) {
        this.iamService = iamService;
        this.evaluator = evaluator;
        this.trustEvaluator = trustEvaluator;
        this.resourcePolicies = resourcePolicies;
        this.access = access;
    }

    /**
     * One IAM action a task's call needs.
     *
     * @param action        the IAM action, such as {@code sqs:SendMessage}
     * @param resourceArn   the resource it acts on, or {@code *} for an action with no resource-level
     *                      permissions. An S3 ARN carries no account: the bucket's owner comes from S3
     * @param conditionKeys the condition keys the integrated service adds to the global ones
     */
    public record Permission(String action, String resourceArn, Map<String, List<String>> conditionKeys) {

        public Permission(String action, String resourceArn) {
            this(action, resourceArn, Map.of());
        }
    }

    /**
     * Decides a task's call to its integrated service, throwing the failure the task records. The
     * execution role has to exist and to trust Step Functions, then to assume the role the task's
     * {@code Credentials} name, if any, and the role the task ends up with has to be allowed every
     * permission.
     *
     * @param credentialsRoleArn the role the task's {@code Credentials} resolved to, or null
     * @param deniedError        the error a refused permission fails with, such as {@code SQS.AccessDeniedException}
     * @throws AslExecutor.FailStateException {@code States.Permissions} for the execution role,
     *         {@code States.TaskFailed} for a refused assumption, and {@code deniedError} for a refused permission
     */
    void authorize(StateMachine machine, String credentialsRoleArn, String deniedError, List<Permission> permissions) {
        authorize(machine, credentialsRoleArn, deniedError, permissions, true);
    }

    /**
     * As {@link #authorize(StateMachine, String, String, List)}.
     *
     * @param checkExecutionRole false for an integration whose tasks do not refuse an execution role for not existing
     *                           or not trusting Step Functions: a nested execution, which only needs the permissions
     */
    void authorize(StateMachine machine, String credentialsRoleArn, String deniedError, List<Permission> permissions,
                   boolean checkExecutionRole) {
        decide(machine, credentialsRoleArn, deniedError, permissions, checkExecutionRole);
    }

    /**
     * Decides the calls a Distributed Map makes as its execution role, which have no error prefix of their own: a
     * refused permission fails the state with the error given, the one its reader or writer fails with on any other S3
     * failure, or the one a run its role may not start fails with.
     * The execution role has to exist and to trust Step Functions, as for a task, and is refused with
     * {@code States.Permissions}. A Map has no {@code Credentials} to assume.
     *
     * @param refusedError the error a refused permission fails with
     * @throws AslExecutor.FailStateException {@code States.Permissions} for the execution role, and
     *         {@code refusedError} for a refused permission
     */
    void authorizeMap(StateMachine machine, String refusedError, List<Permission> permissions) {
        decide(machine, null, refusedError, permissions, true);
    }

    private void decide(StateMachine machine, String credentialsRoleArn, String refusedError,
                        List<Permission> permissions, boolean checkExecutionRole) {
        AwsArnUtils.Arn owner = AwsArnUtils.parse(machine.getStateMachineArn());
        if (checkExecutionRole) {
            IamRole executionRole = access.role(machine.getRoleArn()).orElseThrow(
                    () -> new AslExecutor.FailStateException("States.Permissions",
                            "The execution role " + machine.getRoleArn() + " does not exist."));
            if (!trustEvaluator.allowsService(executionRole,
                    ServicePrincipals.of("states"), machine.getStateMachineArn(), owner.accountId())) {
                throw new AslExecutor.FailStateException("States.Permissions",
                        "The execution role " + machine.getRoleArn() + " does not trust Step Functions.");
            }
        }
        Optional<TaskRoleRefusal> refusal = taskRoleRefusal(machine, credentialsRoleArn, permissions);
        if (refusal.isPresent()) {
            throw refusal.get().assumption() ? NestedTaskCredentials.assumptionDenied(machine, credentialsRoleArn)
                    : new AslExecutor.FailStateException(refusedError, refusal.get().reason());
        }
    }

    /**
     * Why the role a task's calls run as, its {@code Credentials} role or else the execution role, may not make a call
     * needing {@code permissions}, as the call cancelling a {@code .sync} task's job, decided as a task's own call is
     * ({@link #taskRoleRefusal}). Empty when it may.
     */
    Optional<String> cancelRefusal(StateMachine machine, String credentialsRoleArn, List<Permission> permissions) {
        return taskRoleRefusal(machine, credentialsRoleArn, permissions).map(TaskRoleRefusal::reason);
    }

    /**
     * Why the role a task's calls run as may not make calls needing {@code permissions}: the execution role refused the
     * assumption of the {@code Credentials} role, when there is one, or else the role the calls run as, that one or the
     * execution role, refused the first permission. Empty when it may.
     */
    private Optional<TaskRoleRefusal> taskRoleRefusal(StateMachine machine, String credentialsRoleArn,
                                                      List<Permission> permissions) {
        String effectiveRoleArn = machine.getRoleArn();
        if (credentialsRoleArn != null) {
            Optional<String> assumption = assumeRefusal(machine.getRoleArn(), credentialsRoleArn,
                    machine.getStateMachineArn());
            if (assumption.isPresent()) {
                return Optional.of(new TaskRoleRefusal(true, assumption.get()));
            }
            effectiveRoleArn = credentialsRoleArn;
        }
        return firstRefusal(effectiveRoleArn, AwsArnUtils.parse(machine.getStateMachineArn()).region(), permissions)
                .map(reason -> new TaskRoleRefusal(false, reason));
    }

    /** A refusal of the role a task's calls run as, and whether it is the assumption of its Credentials role. */
    private record TaskRoleRefusal(boolean assumption, String reason) {
    }

    private Optional<String> firstRefusal(String roleArn, String region, List<Permission> permissions) {
        for (Permission permission : permissions) {
            Optional<String> refusal = refusal(roleArn, permission.action(), evaluatedOn(permission.resourceArn()),
                    region, permission.conditionKeys());
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return Optional.empty();
    }

    /**
     * The ARN a permission is evaluated on, the one a direct request is: S3's global bucket namespace reaches a
     * bucket in another partition, whose ARN is in the bucket's partition and not the state machine's.
     */
    private String evaluatedOn(String resourceArn) {
        return ANY_RESOURCE.equals(resourceArn) ? resourceArn : ResourcePolicyProviders.resolveResourceArn(
                resourcePolicies, AwsArnUtils.parse(resourceArn).service(), resourceArn);
    }

    /**
     * The sets of condition keys the same JSON request for {@code operation} made directly gives {@code check}, one of
     * its checks, its resource's aside ({@link RoleResourceAccessAuthorizer#checkContexts}): such as
     * {@code ecs:cluster} on an {@code ecs:RunTask}, read in {@code region} of {@code accountId}.
     */
    List<Map<String, List<String>>> checkContexts(String operation, JsonNode request, String region, String accountId,
                                                  RequestChecks.Check check) {
        return access.checkContexts(operation, SentRequest.json(request), region, accountId, check);
    }

    /**
     * Returns why {@code roleArn} may not invoke {@code functionArn}, as Lambda's access denied
     * message words it, or nothing when it may.
     *
     * @param functionArn the function, version or alias the task invokes, qualified as it names it
     */
    public Optional<String> refusal(String roleArn, String functionArn) {
        return refusal(roleArn, INVOKE, functionArn);
    }

    /** Applies the task role's identity policies, boundary and SCPs to the requested action. */
    public Optional<String> refusal(String roleArn, String action, String resourceArn) {
        return refusal(roleArn, action, resourceArn, AwsArnUtils.regionOrDefault(resourceArn, null), Map.of());
    }

    private Optional<String> refusal(String roleArn, String action, String resourceArn, String requestedRegion,
                                     Map<String, List<String>> conditionKeys) {
        return access.refusal(roleArn, action, resourceArn, requestedRegion, conditionKeys);
    }

    /**
     * Returns why the execution role {@code executionRoleArn} may not assume {@code roleArn}, the
     * role a task's {@code Credentials} name, as STS's access denied message words it, or nothing
     * when it may. The role's trust policy has to allow the execution role, and the execution
     * role's own policies have to allow {@code sts:AssumeRole} on it when the role is in another
     * account or the trust policy names only the execution role's account. Step Functions gives the
     * request each key the Developer Guide's trust policies condition, with the ARN of the resource
     * it names ({@link IamAuthorizedActions#stepFunctionsAssumeRoleKeys}): "The sts:ExternalId field
     * further controls who can assume the role", the state machine's.
     */
    public Optional<String> assumeRefusal(String executionRoleArn, String roleArn, String stateMachineArn) {
        Optional<IamRole> executionRole = access.role(executionRoleArn);
        if (executionRole.isEmpty()) {
            LOG.infov("Execution role {0} names no existing role, so it cannot assume {1}", executionRoleArn, roleArn);
            return Optional.of(RoleResourceAccessAuthorizer.denied(executionRoleArn, ASSUME_ROLE, roleArn,
                    PolicyType.IDENTITY_BASED_POLICY.noAllow(ASSUME_ROLE)));
        }
        String callerRoleArn = executionRole.get().getArn();
        Optional<IamRole> target = access.role(roleArn);
        if (target.isEmpty()) {
            // STS refuses a role that does not exist as it refuses one the caller may not assume,
            // and no policy of the role took part, so the message names none.
            LOG.infov("Role {0} named by a task''s Credentials does not exist", roleArn);
            return Optional.of(RoleResourceAccessAuthorizer.denied(callerRoleArn, ASSUME_ROLE, roleArn, null));
        }
        String targetRoleArn = target.get().getArn();
        CallerContext caller = iamService.resolvePrincipalContext(callerRoleArn);
        AwsArnUtils.Arn callerId = AwsArnUtils.parse(callerRoleArn);
        String roleAccount = AwsArnUtils.parse(targetRoleArn).accountId();
        List<List<String>> scpLevels = access.scpLevels(callerId.accountId());
        Map<String, List<String>> given = new LinkedHashMap<>();
        IamAuthorizedActions.stepFunctionsAssumeRoleKeys().forEach((key, arn) -> {
            if (RequestResources.isOfType(arn.namespace(), arn.type(), stateMachineArn)) {
                given.put(key, List.of(stateMachineArn));
            }
        });
        Map<String, List<String>> context = new LinkedHashMap<>(IamConditionContextResolver.withResourceTags(
                IamConditionContextResolver.withGlobalContext(given,
                        targetRoleArn, AwsArnUtils.parse(stateMachineArn).region(), callerId.accountId(), roleAccount),
                IamConditionContextResolver.resourceTagKeys(targetRoleArn, target.get().getTags())));

        // Step Functions assumes the execution role on the state machine's behalf, so the caller
        // is the session of it every service's call as a role is checked as. Its keys are in the one
        // request context, which the role's own policies, boundary and SCPs read as the trust policy does.
        CallerArns trustCaller = access.serviceSession(executionRole.get());
        trustCaller.putPrincipalKeys(context);
        TrustDecision trust = trustEvaluator.decide(target.get().getAssumeRolePolicyDocument(), trustCaller,
                callerId.accountId(), context);
        ResourceAccountRelationship relationship = RoleResourceAccessAuthorizer.relationship(callerId.accountId(), roleAccount);
        // A grant to the execution role's account delegates to that account, so within it the
        // role's own policies have to allow the call too, as they do across accounts anyway.
        ResourcePolicyDecision trustGrant = switch (trust) {
            case ALLOW -> ResourcePolicyDecision.ALLOW;
            case ALLOW_ACCOUNT -> ResourcePolicyDecision.ALLOW_ACCOUNT;
            case EXPLICIT_DENY -> ResourcePolicyDecision.EXPLICIT_DENY;
            case NEUTRAL -> ResourcePolicyDecision.NEUTRAL;
        };
        ResourceGrant grant = ResourceGrant.of(trust);
        Decision decision = grant.allows()
                ? evaluator.evaluateResolvedResourcePolicy(caller.withScpLevels(scpLevels), trustGrant, relationship,
                        ASSUME_ROLE, targetRoleArn, context)
                : Decision.DENY;
        if (decision == Decision.ALLOW) {
            return Optional.empty();
        }
        return Optional.of(RoleResourceAccessAuthorizer.denied(callerRoleArn, ASSUME_ROLE, roleArn,
                access.reason(caller, scpLevels, ASSUME_ROLE, targetRoleArn, context, relationship, grant)));
    }
}

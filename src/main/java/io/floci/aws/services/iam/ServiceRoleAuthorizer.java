package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides whether a customer's service role may be assumed by an AWS service to perform actions on
 * their behalf, such as EventBridge submitting statements to Redshift Data API or Redshift Serverless
 * taking scheduled snapshots. The role is the one IAM holds in its own account; it has to trust the
 * service principal (with optional conditions such as {@code aws:SourceArn} and {@code aws:SourceAccount}),
 * and its identity policies, permissions boundary and SCPs must allow every required action. A role of
 * another account is refused where a service refuses it, when it is passed
 * ({@code CrossAccountPassRoles}), not here.
 *
 * <p>Only active with IAM enforcement on. With it off, every role is allowed.
 */
@ApplicationScoped
public class ServiceRoleAuthorizer {

    /** One IAM action the role needs, on the resource it acts on. */
    public record Permission(String action, String resourceArn) {
    }

    private final EmulatorConfig config;
    private final IamService iamService;
    private final IamPolicyEvaluator evaluator;
    private final AssumeRolePolicyEvaluator trustEvaluator;
    private final Instance<ScpProvider> scpProvider;

    @Inject
    public ServiceRoleAuthorizer(EmulatorConfig config, IamService iamService,
                                 IamPolicyEvaluator evaluator,
                                 AssumeRolePolicyEvaluator trustEvaluator,
                                 Instance<ScpProvider> scpProvider) {
        this.config = config;
        this.iamService = iamService;
        this.evaluator = evaluator;
        this.trustEvaluator = trustEvaluator;
        this.scpProvider = scpProvider;
    }

    /** Whether roles are checked at all: IAM enforcement is on. */
    public boolean enforces() {
        return config.services().iam().enforcementEnabled();
    }

    /**
     * Returns why {@code roleArn} may not be used by {@code servicePrincipal}, or empty when it may.
     *
     * @param roleArn the IAM role the service assumes
     * @param accountId the account that owns the resource, whose service assumes the role
     * @param servicePrincipal the AWS service principal that assumes the role (e.g. {@code events.amazonaws.com})
     * @param sourceArn optional ARN of the trigger or resource, checked against {@code aws:SourceArn} trust conditions
     * @param permissions the actions and resource ARNs the service needs to execute
     */
    public Optional<String> refusal(String roleArn, String accountId, String servicePrincipal,
                                    String sourceArn, List<Permission> permissions) {
        return refusal(roleArn, accountId, ServiceCaller.of(servicePrincipal, sourceArn, accountId), permissions);
    }

    /** As {@link #refusal(String, String, String, String, List)}, for a service whose call says more of itself. */
    public Optional<String> refusal(String roleArn, String accountId, ServiceCaller caller,
                                    List<Permission> permissions) {
        if (!enforces()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(roleArn);
        } catch (IllegalArgumentException e) {
            return Optional.of("The role " + roleArn + " is not a valid ARN.");
        }
        Optional<String> roleName = AwsArnShapes.roleName(parsed);
        if (roleName.isEmpty()) {
            return Optional.of("The role " + roleArn + " is not an IAM role.");
        }
        String roleAccount = parsed.accountId();
        Optional<IamRole> role = iamService.findRole(roleAccount, roleName.get())
                .filter(found -> IamService.roleArnMatches(roleArn, found));
        if (role.isEmpty()) {
            return Optional.of("The role " + roleArn + " does not exist.");
        }
        if (!trustEvaluator.allowsService(role.get(), caller)) {
            return Optional.of("The role " + roleArn + " does not trust " + caller.description() + ".");
        }
        if (permissions.isEmpty()) {
            return Optional.empty();
        }
        CallerContext roleContext = iamService.resolvePrincipalContext(role.get().getArn());
        List<List<String>> scpLevels = scpProvider.isResolvable()
                ? scpProvider.get().effectiveScpLevels(roleAccount) : null;
        if (scpLevels != null) {
            roleContext = roleContext.withScpLevels(scpLevels);
        }
        for (Permission permission : permissions) {
            if (evaluate(roleContext, role.get().getArn(), roleAccount, permission) != Decision.ALLOW) {
                return Optional.of("The role " + roleArn + " is not authorized to perform "
                        + permission.action() + " on " + permission.resourceArn() + ".");
            }
        }
        return Optional.empty();
    }

    private Decision evaluate(CallerContext caller, String roleArn, String accountId, Permission permission) {
        AwsArnUtils.Arn resource = AwsArnUtils.isArn(permission.resourceArn())
                ? AwsArnUtils.parse(permission.resourceArn()) : null;
        String region = resource != null ? resource.region() : null;
        String resourceAccount = resource != null ? resource.accountId() : accountId;
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(
                Map.of(IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ARN), List.of(roleArn)),
                permission.resourceArn(), region, accountId, resourceAccount, permission.action());
        return evaluator.evaluate(caller, List.of(), permission.action(), permission.resourceArn(), context);
    }
}

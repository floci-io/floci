package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ResourcePolicyProviders;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decides a call one AWS service makes to another's resource on its own behalf, such as SES
 * publishing an event notification to an SNS topic. These calls never pass through
 * {@link IamEnforcementFilter}: no IAM principal makes them, so no identity policy, session policy,
 * boundary or SCP applies, and the target's resource policy decides alone. It has to allow the
 * calling service principal, under the conditions the guides tell owners to write against the
 * confused deputy problem: {@code aws:SourceArn} and {@code aws:SourceAccount}, the resource whose
 * configuration triggered the call.
 *
 * <p>The principal is {@code ServicePrincipals.of(service)}, except where the target is in another
 * Region than the source and the service's guide gives a Regional service principal for the source's
 * Region ({@link #principalOf}): AMP's alert manager in af-south-1 publishes to a topic in us-east-1
 * as {@code af-south-1.aps.amazonaws.com}.
 *
 * <p>The policy comes from the same {@link ResourcePolicyProvider}s the filter reads, picked by the
 * target ARN's service. A target no provider knows has no policy, and a policy that says nothing
 * denies, as on AWS. The grants on a target whose grants allow their grantees, a KMS key, count as
 * they do for any caller ({@link ResourcePolicyProviders#withGrants}): a grant naming the service
 * allows what the policy does not, and an explicit Deny in the policy still refuses it.
 *
 * <p>Only active with IAM enforcement on. With it off, every call is allowed, as every API call is.
 * The decision is returned rather than thrown, because what a refusal means is the caller's to
 * decide: a notification that is not delivered, a delivery that is retried, or an error.
 */
@Startup
@ApplicationScoped
public class ServiceCallAuthorizer {

    private static final Logger LOG = Logger.getLogger(ServiceCallAuthorizer.class);

    private final EmulatorConfig config;
    private final IamPolicyEvaluator evaluator;
    private final Instance<ResourcePolicyProvider> resourcePolicyProviders;

    @Inject
    public ServiceCallAuthorizer(EmulatorConfig config, IamPolicyEvaluator evaluator,
                                 Instance<ResourcePolicyProvider> resourcePolicyProviders) {
        this.config = config;
        this.evaluator = evaluator;
        this.resourcePolicyProviders = resourcePolicyProviders;
    }

    /**
     * Decides whether {@code service} may perform {@code action} on {@code resourceArn}.
     *
     * @param service       the calling service, such as {@code ses}; its principal is the one
     *                      {@link #principalOf} gives
     * @param action        the IAM action, such as {@code sns:Publish}
     * @param resourceArn   the target resource
     * @param sourceArn     the resource whose configuration triggered the call, or null
     * @param sourceAccount the account that owns it, or null
     */
    public Decision authorize(String service, String action, String resourceArn,
                              String sourceArn, String sourceAccount) {
        return authorize(service, action, resourceArn, sourceArn, sourceAccount, Map.of());
    }

    /**
     * Whether IAM enforcement is on, so a call can be refused at all: a caller with keys of its own to work out for
     * {@link #authorize} can skip them when it is off.
     */
    public boolean enforces() {
        return config.services().iam().enforcementEnabled();
    }

    /**
     * As {@link #authorize(String, String, String, String, String)}, with the keys the target
     * service adds for the request, such as {@code s3:versionid} for an object version.
     */
    public Decision authorize(String service, String action, String resourceArn, String sourceArn,
                              String sourceAccount, Map<String, List<String>> requestKeys) {
        if (!enforces()) {
            return Decision.ALLOW;
        }
        String servicePrincipal = principalOf(service, sourceArn, resourceArn);
        TargetPolicies target = targetPolicies(resourceArn);
        Map<String, List<String>> context = IamConditionContextResolver.serviceCallContext(
                servicePrincipal, resourceArn, target.ownerAccountId(), sourceArn, sourceAccount, action);
        context.putAll(requestKeys);
        RequestPrincipal principal = RequestPrincipal.service(servicePrincipal, AwsArnUtils.isArn(resourceArn)
                ? IamAuthorizedActions.optInServicePrincipals(service, AwsArnUtils.parse(resourceArn).service())
                : Set.of());
        ResourcePolicyDecision onResource = ResourcePolicyProviders.withGrants(resourcePolicyProviders, evaluator,
                evaluator.evaluateResourcePolicyFor(target.documents(), principal, action, resourceArn, context),
                principal, action, resourceArn, context, null);
        Decision decision = onResource == ResourcePolicyDecision.ALLOW || onResource == ResourcePolicyDecision.GRANT
                ? Decision.ALLOW : Decision.DENY;
        if (decision == Decision.DENY) {
            LOG.infov("IAM enforcement DENY: service={0} action={1} resource={2} source={3}",
                    servicePrincipal, action, resourceArn, sourceArn);
        }
        return decision;
    }

    /**
     * The principal {@code service} calls {@code resourceArn} as for {@code sourceArn}: the one its guide gives it for
     * the source's opt-in Region wherever the resource is, as Redshift's for the bucket a cluster logs to ({@code
     * redshift.af-south-1.amazonaws.com}); else, where the two are in different Regions, the Regional service principal
     * the service's guide gives for the source's Region, as AMP's for its opt-in Regions ("To use an SNS topic from a
     * non-opt-in Region (such as us-east-1) with an opt-in Region (such as af-south-1), you need to use the Regional
     * service principal format", {@code af-south-1.aps.amazonaws.com}); {@code ServicePrincipals.of(service)}
     * otherwise, and wherever either ARN names no Region.
     */
    public static String principalOf(String service, String sourceArn, String resourceArn) {
        String sourceRegion = AwsArnUtils.regionOrDefault(sourceArn, null);
        if (sourceRegion != null && AwsArnUtils.isArn(resourceArn)) {
            Optional<String> optIn = IamAuthorizedActions.optInServicePrincipal(service,
                    AwsArnUtils.parse(resourceArn).service(), sourceRegion);
            if (optIn.isPresent()) {
                return optIn.get();
            }
        }
        String targetRegion = AwsArnUtils.regionOrDefault(resourceArn, null);
        if (sourceRegion == null || targetRegion == null || sourceRegion.equals(targetRegion)) {
            return ServicePrincipals.of(service);
        }
        return IamAuthorizedActions.regionalServicePrincipal(service, sourceRegion)
                .orElseGet(() -> ServicePrincipals.of(service));
    }

    /**
     * Decides whether a service acting as an account of its own, {@code principalArn}, may perform {@code action} on
     * {@code resourceArn}, as Elastic Load Balancing writes access logs as its Region's ELB account where a bucket
     * policy grants that account. The target's resource policy decides alone, as for a service principal: an Allow
     * that names the account, by its root ARN or its ID, allows, since the account belongs to AWS and never to the
     * resource's owner.
     */
    public Decision authorizeAccount(String principalArn, String action, String resourceArn, String sourceArn,
                                     String sourceAccount) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        TargetPolicies target = targetPolicies(resourceArn);
        Map<String, List<String>> context = IamConditionContextResolver.accountCallContext(
                principalArn, resourceArn, target.ownerAccountId(), sourceArn, sourceAccount, action);
        Decision decision = switch (evaluator.evaluateResourcePolicy(
                target.documents(), principalArn, action, resourceArn, context)) {
            case ALLOW, ALLOW_ACCOUNT, ALLOW_DIRECT, GRANT -> Decision.ALLOW;
            case EXPLICIT_DENY, NEUTRAL, MISSING_REQUIRED_ALLOW -> Decision.DENY;
        };
        if (decision == Decision.DENY) {
            LOG.infov("IAM enforcement DENY: principal={0} action={1} resource={2} source={3}",
                    principalArn, action, resourceArn, sourceArn);
        }
        return decision;
    }

    // The resource policies on the target and the account that owns it; documents is null when it has none.
    private record TargetPolicies(String ownerAccountId, List<String> documents) {
    }

    private TargetPolicies targetPolicies(String resourceArn) {
        String targetService = AwsArnUtils.isArn(resourceArn) ? AwsArnUtils.parse(resourceArn).service() : null;
        List<ResourcePolicyProvider.ResourcePolicy> policies =
                ResourcePolicyProviders.policiesFor(resourcePolicyProviders, targetService, resourceArn);
        List<String> documents = policies.stream()
                .map(ResourcePolicyProvider.ResourcePolicy::policyDocument)
                .filter(document -> document != null && !document.isBlank())
                .toList();
        return new TargetPolicies(policies.isEmpty() ? null : policies.getFirst().ownerAccountId(),
                documents.isEmpty() ? null : documents);
    }
}

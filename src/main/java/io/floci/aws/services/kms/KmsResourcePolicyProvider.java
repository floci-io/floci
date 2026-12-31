package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.ResourcePolicyRequirements;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.kms.model.KmsGrant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Supplies a KMS key's key policy to IAM policy evaluation, together with the account that owns the key: the one in
 * its ARN, also when the key does not exist or has no policy, so a call on another account's key is judged as
 * cross-account, needing the key policy as well as the caller's own. An alias has no policy of its own, and an ARN
 * with its id open names no one key. Supplies the grantees of the key's grants that allow a request too
 * ({@link KmsGrantAuthorization}).
 */
@ApplicationScoped
public class KmsResourcePolicyProvider implements ResourcePolicyProvider {

    private static final String KEY_PREFIX = "key/";
    private static final String NAMESPACE = "kms:";

    private final KmsService kms;

    @Inject
    public KmsResourcePolicyProvider(KmsService kms) {
        this.kms = kms;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "kms");
        if (parsed.isEmpty()) {
            return List.of();
        }
        String target = parsed.get().resource();
        if (!target.startsWith(KEY_PREFIX) || target.length() == KEY_PREFIX.length() || target.contains("*")) {
            return List.of();
        }
        return List.of(new ResourcePolicy(kms.findKeyPolicy(resourceArn).orElse(null), parsed.get().accountId()));
    }

    /**
     * The grantees of the grants on the key {@code resourceArn} names that allow the request. A {@code RetireGrant} is
     * decided by the grant it names, on the key it is on or on none when the request names it by its token alone: the
     * principals that grant lets retire it.
     */
    @Override
    public List<String> grantees(String resourceArn, String action, Map<String, List<String>> context,
                                 Supplier<JsonNode> request) {
        if (action == null || !action.regionMatches(true, 0, NAMESPACE, 0, NAMESPACE.length())) {
            return List.of();
        }
        JsonNode body = request == null ? null : request.get();
        if (ResourcePolicyRequirements.givenByGrant(action)) {
            return retiredGrant(resourceArn, context, body)
                    .map(grant -> KmsGrantAuthorization.retirers(grant, action)).orElse(List.of());
        }
        return kms.findKeyGrants(resourceArn).stream()
                .filter(grant -> KmsGrantAuthorization.allows(grant, action, context, body))
                .map(KmsGrant::getGranteePrincipal)
                .toList();
    }

    /**
     * The grant a {@code RetireGrant} names, found as the retirement finds it, in the Region of the key it is decided
     * on, or the Region it was called in when it is decided on none; empty unless it is on that key.
     */
    private Optional<KmsGrant> retiredGrant(String resourceArn, Map<String, List<String>> context,
                                            JsonNode request) {
        if (request == null) {
            return Optional.empty();
        }
        Optional<AwsArnUtils.Arn> key = ResourcePolicyProvider.regionalArn(resourceArn, "kms");
        String region = key.map(AwsArnUtils.Arn::region).orElse(IamConditionContextResolver.regionCalled(context));
        if (region == null) {
            return Optional.empty();
        }
        return kms.findNamedGrant(text(request, "GrantToken"), text(request, "GrantId"), region)
                .filter(grant -> key.isEmpty() || resourceArn.equals(grant.getKeyArn()));
    }

    private static String text(JsonNode request, String member) {
        JsonNode value = request.path(member);
        return value.isString() ? value.asString() : null;
    }
}

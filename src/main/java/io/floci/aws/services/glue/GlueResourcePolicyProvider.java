package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Supplies the Data Catalog resource policy of the account a Glue ARN names to IAM policy evaluation, owned by that
 * account, for the Data Catalog resources it governs: it names the catalog resources it applies to, so a call on
 * another account's database or table is judged by it beside the caller's own policies, as AWS judges it. A job, a
 * crawler or any other Glue resource outside the catalog gets no policy, and a catalog with none set gives none, the
 * resource still owned by the account its ARN names, so another account's request on it is judged across accounts.
 */
@ApplicationScoped
public class GlueResourcePolicyProvider implements ResourcePolicyProvider {

    private final GlueService glue;

    @Inject
    public GlueResourcePolicyProvider(GlueService glue) {
        this.glue = glue;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "glue");
        if (parsed.isEmpty()) {
            return List.of();
        }
        String owner = parsed.get().accountId();
        return List.of(new ResourcePolicy(glue.storedCatalogPolicy(resourceArn).filter(policy -> !policy.isBlank())
                .orElse(null), owner));
    }
}

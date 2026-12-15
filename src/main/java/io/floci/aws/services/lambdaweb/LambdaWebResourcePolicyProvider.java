package io.floci.aws.services.lambdaweb;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy of a Lambda web function to IAM policy evaluation, for the function and its revisions
 * and endpoints, owned by the account its ARN names. A call on another account's web function is judged by it beside
 * the caller's own policies, as AWS judges it.
 */
@ApplicationScoped
public class LambdaWebResourcePolicyProvider implements ResourcePolicyProvider {

    private final LambdaWebService lambdaWeb;
    private final ObjectMapper objectMapper;

    @Inject
    public LambdaWebResourcePolicyProvider(LambdaWebService lambdaWeb, ObjectMapper objectMapper) {
        this.lambdaWeb = lambdaWeb;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "lambda").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn, lambdaWeb.storedPolicy(resourceArn).orElse(null));
    }
}

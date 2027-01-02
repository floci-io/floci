package io.floci.aws.services.codebuild;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the policy {@code PutResourcePolicy} stored on a project or a report group to IAM policy evaluation, owned
 * by the account its ARN names.
 */
@ApplicationScoped
public class CodeBuildResourcePolicyProvider implements ResourcePolicyProvider {

    private final CodeBuildService codeBuild;
    private final ObjectMapper objectMapper;

    @Inject
    public CodeBuildResourcePolicyProvider(CodeBuildService codeBuild, ObjectMapper objectMapper) {
        this.codeBuild = codeBuild;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "codebuild").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        codeBuild.storedResourcePolicy(resourceArn).orElse(null));
    }
}

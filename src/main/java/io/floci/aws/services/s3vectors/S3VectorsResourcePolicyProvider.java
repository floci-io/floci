package io.floci.aws.services.s3vectors;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the policy S3 Vectors holds on a vector bucket, which governs its indexes too, to IAM policy evaluation,
 * owned by the account its ARN names, so a call on another account's bucket or index is judged by that policy
 * beside the caller's own, as AWS judges it.
 */
@ApplicationScoped
public class S3VectorsResourcePolicyProvider implements ResourcePolicyProvider {

    private final S3VectorsService vectors;
    private final ObjectMapper objectMapper;

    @Inject
    public S3VectorsResourcePolicyProvider(S3VectorsService vectors, ObjectMapper objectMapper) {
        this.vectors = vectors;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "s3vectors").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        vectors.storedBucketPolicy(resourceArn).orElse(null));
    }
}

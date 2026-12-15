package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

/**
 * Supplies the policies S3 Tables holds to IAM policy evaluation, owned by the account the ARN names: a table bucket's,
 * and for a table the bucket's and the table's, which both govern it. A call on another account's table bucket or
 * table is judged by them beside the caller's own policies, as AWS judges it.
 */
@ApplicationScoped
public class S3TablesResourcePolicyProvider implements ResourcePolicyProvider {

    private final S3TablesService tables;
    private final ObjectMapper objectMapper;

    @Inject
    public S3TablesResourcePolicyProvider(S3TablesService tables, ObjectMapper objectMapper) {
        this.tables = tables;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "s3tables");
        if (parsed.isEmpty()) {
            return List.of();
        }
        return tables.storedPolicies(resourceArn).stream()
                .flatMap(policy -> ResourcePolicyProvider.attached(objectMapper, resourceArn, policy)
                        .stream())
                .toList();
    }
}

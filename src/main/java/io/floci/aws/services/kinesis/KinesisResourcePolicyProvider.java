package io.floci.aws.services.kinesis;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy of a Kinesis data stream or consumer to IAM policy evaluation, owned by the account its
 * ARN names. The Amazon Kinesis Data Streams Developer Guide: "Attach a resource-based policy to your data stream to
 * grant access to another account, IAM user, or IAM role", and "When the principal and the resource are in separate
 * AWS accounts, you must also use an identity-based policy to grant the principal access to the resource". A call on
 * another account's stream is judged by it beside the caller's own policies, as AWS judges it.
 */
@ApplicationScoped
public class KinesisResourcePolicyProvider implements ResourcePolicyProvider {

    private final KinesisService kinesis;
    private final ObjectMapper objectMapper;

    @Inject
    public KinesisResourcePolicyProvider(KinesisService kinesis, ObjectMapper objectMapper) {
        this.kinesis = kinesis;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "kinesis").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        kinesis.storedResourcePolicy(resourceArn).orElse(null));
    }
}

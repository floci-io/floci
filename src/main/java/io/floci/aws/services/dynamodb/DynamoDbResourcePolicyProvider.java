package io.floci.aws.services.dynamodb;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy DynamoDB holds on a table, which governs its indexes too, to IAM policy evaluation,
 * owned by the account its ARN names, so a call on another account's table or index is judged by that policy beside
 * the caller's own, as AWS judges it.
 */
@ApplicationScoped
public class DynamoDbResourcePolicyProvider implements ResourcePolicyProvider {

    private final DynamoDbService dynamoDb;
    private final ObjectMapper objectMapper;

    @Inject
    public DynamoDbResourcePolicyProvider(DynamoDbService dynamoDb, ObjectMapper objectMapper) {
        this.dynamoDb = dynamoDb;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "dynamodb").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        dynamoDb.storedResourcePolicy(resourceArn).orElse(null));
    }
}

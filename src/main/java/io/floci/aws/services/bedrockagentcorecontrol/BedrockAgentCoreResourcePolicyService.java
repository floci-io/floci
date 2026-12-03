package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.Map;
import java.util.Optional;

@ApplicationScoped
public class BedrockAgentCoreResourcePolicyService {

    private final StorageBackend<String, String> storage;

    @Inject
    public BedrockAgentCoreResourcePolicyService(StorageFactory storageFactory) {
        this(storageFactory.create("bedrockagentcore", "bedrock-agentcore-resource-policies.json",
                new TypeReference<Map<String, String>>() {}));
    }

    BedrockAgentCoreResourcePolicyService(StorageBackend<String, String> storage) {
        this.storage = storage;
    }

    public String get(String resourceArn) {
        validateResourceArn(resourceArn);
        return storage.get(resourceArn)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Resource policy not found for: " + resourceArn, 404));
    }

    /**
     * The resource policy of the resource {@code arn} names, read in the account the ARN names, whichever account
     * asks; empty for another ARN or a resource with no policy.
     */
    public Optional<String> stored(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "bedrock-agentcore")) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(storage, AwsArnUtils.parse(arn).accountId(), arn);
    }

    public String put(String resourceArn, String policy) {
        validateResourceArn(resourceArn);
        if (policy == null || policy.length() < 1 || policy.length() > 20480) {
            throw new AwsException("ValidationException",
                    "policy must be between 1 and 20480 characters", 400);
        }
        storage.put(resourceArn, policy);
        return policy;
    }

    public void delete(String resourceArn) {
        get(resourceArn);
        storage.delete(resourceArn);
    }

    private static void validateResourceArn(String resourceArn) {
        if (resourceArn == null || resourceArn.length() < 20 || resourceArn.length() > 1011) {
            throw new AwsException("ValidationException",
                    "resourceArn must be between 20 and 1011 characters", 400);
        }
    }
}

package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.Map;
import java.util.Optional;

@ApplicationScoped
public class BedrockAgentCoreResourcePolicyService {

    private final StorageBackend<String, String> storage;
    // The unique id each policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them
    // when the policy is saved, under the ARN of the resource the policy is on.
    private final StorageBackend<String, Map<String, String>> principalStorage;
    /** Keeps the principals a resource policy names by unique id; none outside a running emulator. */
    private final IamService iamService;

    @Inject
    public BedrockAgentCoreResourcePolicyService(StorageFactory storageFactory, IamService iamService) {
        this(storageFactory.create("bedrockagentcore", "bedrock-agentcore-resource-policies.json",
                new TypeReference<Map<String, String>>() {}),
                storageFactory.create("bedrockagentcore", "bedrock-agentcore-resource-policy-principals.json",
                        new TypeReference<Map<String, Map<String, String>>>() {}),
                iamService);
    }

    public BedrockAgentCoreResourcePolicyService(StorageFactory storageFactory) {
        this(storageFactory, null);
    }

    BedrockAgentCoreResourcePolicyService(StorageBackend<String, String> storage) {
        this(storage, new InMemoryStorage<>(), null);
    }

    BedrockAgentCoreResourcePolicyService(StorageBackend<String, String> storage,
                                          StorageBackend<String, Map<String, String>> principalStorage,
                                          IamService iamService) {
        this.storage = storage;
        this.principalStorage = principalStorage;
        this.iamService = iamService;
    }

    public String get(String resourceArn) {
        validateResourceArn(resourceArn);
        return storage.get(resourceArn)
                .map(policy -> policyAsKept(policy, principalStorage.get(resourceArn).orElse(null)))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Resource policy not found for: " + resourceArn, 404));
    }

    /**
     * {@code policy} as it is shown and decided, by the ids it keeps: a role or user deleted since by its unique id, as
     * the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    private String policyAsKept(String policy, Map<String, String> kept) {
        return iamService == null ? policy : iamService.resourcePolicyAsKept(policy, kept);
    }

    /**
     * The resource policy of the resource {@code arn} names, read in the account the ARN names, whichever account
     * asks; empty for another ARN or a resource with no policy.
     */
    public Optional<String> stored(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "bedrock-agentcore")) {
            return Optional.empty();
        }
        String account = AwsArnUtils.parse(arn).accountId();
        return AccountAwareStorageBackend.readInAccount(storage, account, arn).map(policy -> policyAsKept(policy,
                AccountAwareStorageBackend.readInAccount(principalStorage, account, arn).orElse(null)));
    }

    public String put(String resourceArn, String policy) {
        validateResourceArn(resourceArn);
        if (policy == null || policy.length() < 1 || policy.length() > 20480) {
            throw new AwsException("ValidationException",
                    "policy must be between 1 and 20480 characters", 400);
        }
        storage.put(resourceArn, policy);
        Map<String, String> kept = iamService == null ? Map.of() : iamService.keptPolicyPrincipals(policy);
        if (kept.isEmpty()) {
            principalStorage.delete(resourceArn);
        } else {
            principalStorage.put(resourceArn, kept);
        }
        return policy;
    }

    public void delete(String resourceArn) {
        get(resourceArn);
        storage.delete(resourceArn);
        principalStorage.delete(resourceArn);
    }

    private static void validateResourceArn(String resourceArn) {
        if (resourceArn == null || resourceArn.length() < 20 || resourceArn.length() > 1011) {
            throw new AwsException("ValidationException",
                    "resourceArn must be between 20 and 1011 characters", 400);
        }
    }
}

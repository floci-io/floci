package io.floci.aws.services.redshiftserverless;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshiftserverless.model.RedshiftServerlessSnapshot;
import io.floci.aws.services.redshiftserverless.model.ResourcePolicy;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Resource policies for Redshift Serverless snapshots. A policy is stored and echoed here; IAM
 * enforcement evaluates it through {@link RedshiftServerlessResourcePolicyProvider}.
 *
 * <p>A policy belongs to a snapshot but lives in its own store, so deleting the snapshot needs no
 * hook here. Each read checks that the snapshot is still there and drops the policy otherwise.
 */
@ApplicationScoped
public class RedshiftServerlessResourcePolicyService implements Resettable {

    private final AccountAwareStorageBackend<ResourcePolicy> policies;
    private final RedshiftServerlessService serverless;
    private final ObjectReader strictPolicyReader;
    /** Keeps the principals a snapshot policy names by unique id; none outside a running emulator. */
    private final IamService iamService;

    @Inject
    public RedshiftServerlessResourcePolicyService(StorageFactory storageFactory,
                                                   RedshiftServerlessService serverless,
                                                   ObjectMapper objectMapper,
                                                   IamService iamService) {
        this.policies = storageFactory.create("redshiftserverless", "redshiftserverless-resourcepolicies.json",
                new TypeReference<Map<String, ResourcePolicy>>() {});
        this.serverless = serverless;
        this.strictPolicyReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.iamService = iamService;
    }

    public RedshiftServerlessResourcePolicyService(StorageFactory storageFactory,
                                                   RedshiftServerlessService serverless,
                                                   ObjectMapper objectMapper) {
        this(storageFactory, serverless, objectMapper, null);
    }

    /** Replaces the policy on the snapshot {@code resourceArn} names. */
    public synchronized ResourcePolicy putResourcePolicy(String resourceArn, String policy, String region) {
        requireJsonObject(policy);
        RedshiftServerlessSnapshot snapshot = findSnapshot(resourceArn, region)
                .orElseThrow(() -> ServerlessSupport.notFound("The resource " + resourceArn + " was not found."));
        if (!"AVAILABLE".equals(snapshot.getStatus())) {
            throw ServerlessSupport.conflict("The snapshot is not available.");
        }
        ResourcePolicy stored = new ResourcePolicy(resourceArn, policy);
        stored.setSnapshotCreateTime(snapshot.getSnapshotCreateTime());
        stored.setPolicyPrincipalIds(iamService == null ? null : iamService.keptPolicyPrincipals(policy));
        policies.put(storageKey(region, resourceArn), stored);
        return new ResourcePolicy(resourceArn, policyAsKept(stored));
    }

    public synchronized ResourcePolicy getResourcePolicy(String resourceArn, String region) {
        ResourcePolicy stored = require(resourceArn, region);
        return new ResourcePolicy(stored.getResourceArn(), policyAsKept(stored));
    }

    /**
     * The document of {@code stored} as it is shown and decided, by the ids it keeps: a role or user deleted since by
     * its unique id, as the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    private String policyAsKept(ResourcePolicy stored) {
        return iamService == null || stored.getPolicy() == null ? stored.getPolicy()
                : iamService.resourcePolicyAsKept(stored.getPolicy(), stored.getPolicyPrincipalIds());
    }

    public synchronized void deleteResourcePolicy(String resourceArn, String region) {
        require(resourceArn, region);
        policies.delete(storageKey(region, resourceArn));
    }

    /**
     * The policy on a snapshot of {@code ownerAccount}, read for whoever is calling. A policy left by a
     * snapshot since replaced under the same name is not this snapshot's, so it is not returned.
     */
    public synchronized Optional<String> policyOfSnapshot(String ownerAccount, RedshiftServerlessSnapshot snapshot,
                                                          String region) {
        return policies.getForAccount(ownerAccount, storageKey(region, snapshot.getSnapshotArn()))
                .filter(stored -> Objects.equals(stored.getSnapshotCreateTime(), snapshot.getSnapshotCreateTime()))
                .filter(stored -> stored.getPolicy() != null)
                .map(this::policyAsKept);
    }

    synchronized void deleteExpiredSnapshotPolicy(
            AccountAwareStorageBackend.AccountEntry<RedshiftServerlessSnapshot> entry) {
        RedshiftServerlessSnapshot snapshot = entry.value();
        String region = entry.key().substring(0, entry.key().indexOf("::"));
        String key = storageKey(region, snapshot.getSnapshotArn());
        policies.getForAccountMigratingLegacy(entry.accountId(), key,
                        legacy -> policies.getLegacyForAccount(entry.accountId(), key).isPresent())
                .filter(policy -> Objects.equals(policy.getSnapshotCreateTime(), snapshot.getSnapshotCreateTime()))
                .ifPresent(policy -> policies.deleteAllAtomicallyForAccounts(Map.of(entry.accountId(), Set.of(key))));
    }

    @Override
    public void clear() {
        policies.clear();
    }

    private ResourcePolicy require(String resourceArn, String region) {
        serverless.snapshotNameFromArn(resourceArn, region, "resourceArn");
        ResourcePolicy stored = policies.get(storageKey(region, resourceArn)).orElse(null);
        if (stored != null && !isOnSameSnapshot(stored, region)) {
            policies.delete(storageKey(region, resourceArn));
            stored = null;
        }
        if (stored == null) {
            throw ServerlessSupport.notFound("The resource " + resourceArn + " has no resource policy.");
        }
        return stored;
    }

    /**
     * A snapshot ARN carries only the snapshot's name, so a snapshot recreated under the same name
     * is told apart by its creation time: a policy left by its predecessor is not this snapshot's.
     */
    private boolean isOnSameSnapshot(ResourcePolicy stored, String region) {
        return findSnapshot(stored.getResourceArn(), region)
                .map(snapshot -> Objects.equals(snapshot.getSnapshotCreateTime(), stored.getSnapshotCreateTime()))
                .orElse(false);
    }

    private Optional<RedshiftServerlessSnapshot> findSnapshot(String resourceArn, String region) {
        return serverless.findSnapshot(serverless.snapshotNameFromArn(resourceArn, region, "resourceArn"), region);
    }

    private void requireJsonObject(String policy) {
        try {
            JsonNode parsed = strictPolicyReader.readTree(policy);
            if (parsed == null || !parsed.isObject()) {
                throw ServerlessSupport.validation("policy must be a JSON policy document.");
            }
        } catch (JacksonException e) {
            throw ServerlessSupport.validation("policy must be a JSON policy document.");
        }
    }

    private static String storageKey(String region, String resourceArn) {
        return region + "::" + resourceArn;
    }
}

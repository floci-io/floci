package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Verified Permissions of the resources a request names: the policy store a {@code policyStoreId}
 * names, by its id or by an alias of it; the alias such an identifier names, which the request is authorized against
 * too ("Amazon Verified Permissions authorizes verifiedpermissions:GetPolicyStoreAlias against the policy store alias
 * and the requested operation against the associated policy store"); and the tags it holds on a policy store, which
 * an {@code aws:ResourceTag} condition reads.
 */
@ApplicationScoped
public class VerifiedPermissionsStoredResourceArns implements StoredResourceArns {

    private static final String POLICY_STORE = "policy-store";
    private static final String POLICY_STORE_ID = "policyStoreId";

    private final VerifiedPermissionsService verifiedPermissions;
    private final RegionResolver regionResolver;

    @Inject
    public VerifiedPermissionsStoredResourceArns(VerifiedPermissionsService verifiedPermissions,
                                                 RegionResolver regionResolver) {
        this.verifiedPermissions = verifiedPermissions;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "verifiedpermissions";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return findInAccount(type, names, regionResolver.getAccountId(), region);
    }

    /** The policy store a {@code policyStoreId} names, by its id or by an alias of it, as its handlers find it. */
    @Override
    public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
        return POLICY_STORE.equals(type) && names.size() == 1
                ? verifiedPermissions.storeArnInAccount(names.getFirst(), account, region)
                : Optional.empty();
    }

    /**
     * The policy store alias a {@code policyStoreId} names, none for a policy store's own id: at the request's top
     * level, in a structure it holds ({@code filter.policyStoreId}) or in each of a list's
     * ({@code requests[].policyStoreId}).
     */
    @Override
    public List<String> through(String member, String value, String region) {
        return POLICY_STORE_ID.equals(member) || member.endsWith("." + POLICY_STORE_ID)
                ? verifiedPermissions.aliasArnNamedBy(value, region).stream().toList()
                : List.of();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(
                verifiedPermissions.storedTagsInAccount(arn, regionResolver.getRegion()));
    }
}

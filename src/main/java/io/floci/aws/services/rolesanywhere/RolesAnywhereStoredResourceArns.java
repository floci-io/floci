package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Resolves stored tags for Roles Anywhere resources for IAM {@code aws:ResourceTag} conditions.
 */
@ApplicationScoped
public class RolesAnywhereStoredResourceArns implements StoredResourceArns {

    private final RolesAnywhereService rolesAnywhere;
    private final RegionResolver regionResolver;

    @Inject
    public RolesAnywhereStoredResourceArns(RolesAnywhereService rolesAnywhere,
                                           RegionResolver regionResolver) {
        this.rolesAnywhere = rolesAnywhere;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return RolesAnywhereService.SERVICE;
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, RolesAnywhereService.SERVICE)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = regionResolver.getAccountId();
        if (!parsed.accountId().equals(account) || parsed.region().isBlank()) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(
                rolesAnywhere.storedResourceTags(parsed.region(), account, arn));
    }
}

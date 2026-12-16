package io.floci.aws.services.organizations;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Organizations of the resources a request names: the account, OU, root, policy or handshake a request
 * names by its id alone, the one variable of its ARN the request-resources table fills, whose ARN also carries the id
 * of its organization ({@code account/o-<organization>/<account>}), found as the caller's handler finds it, in the
 * caller's organization or, for a handshake, where the caller sent or receives it; and the tags it keeps on an
 * account, root, OU, policy or resource policy, which the table's resource-tag keys for the type take as their values
 * ({@code aws:ResourceTag/<key>}). Organizations' ARNs carry no Region, so the Region a request gives finds nothing
 * else.
 */
@ApplicationScoped
public class OrganizationsStoredResourceArns implements StoredResourceArns {

    private final OrganizationsService organizations;
    private final RegionResolver regionResolver;

    @Inject
    public OrganizationsStoredResourceArns(OrganizationsService organizations, RegionResolver regionResolver) {
        this.organizations = organizations;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "organizations";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (names.size() != 1) {
            return Optional.empty();
        }
        String caller = regionResolver.getAccountId();
        String id = names.getFirst();
        return switch (type) {
            case "account" -> organizations.findAccountArn(caller, id);
            case "organizationalunit" -> organizations.findOrganizationalUnitArn(caller, id);
            case "root" -> organizations.findRootArn(caller, id);
            case "policy" -> organizations.findPolicyArn(caller, id);
            case "handshake" -> organizations.findHandshakeArn(caller, id);
            default -> Optional.empty();
        };
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(organizations.storedTags(arn));
    }

    /**
     * A handshake the caller receives, which its organization's management account holds: the recipient acts on it in
     * that account, on its own policies alone, as on a RAM invitation sent to it. Any other resource of the
     * organization a member names is judged across accounts, its organization's resource policy deciding beside the
     * member's own.
     */
    @Override
    public boolean reachedInItsAccount(String arn, String accountId) {
        return organizations.handshakeSentTo(arn, accountId);
    }
}

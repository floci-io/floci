package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.EndpointAccess;
import io.floci.aws.services.redshift.model.EndpointAuthorization;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static io.floci.aws.services.redshift.RedshiftParameters.given;

/**
 * Redshift-managed VPC endpoints and cross-account endpoint authorizations for provisioned clusters. An endpoint
 * is recorded and echoed: Floci creates no VPC endpoint, so its {@code Address} and {@code Port} are the
 * cluster's own, which is where a client can actually connect, and its {@code VpcEndpoint} carries generated ids
 * over the VPC and the first subnet of its subnet group.
 *
 * <p>Endpoints and endpoint authorizations live in their own stores, kept in step with their cluster by
 * {@link ClusterOwnedRecords}. An endpoint's name is unique in the Region of the account that created it; a
 * cross-account endpoint is stored under the grantee account while its liveness and cluster-removal cleanup
 * follow its {@code resourceOwner} (the cluster owner). Authorizations are stored under the grantor account.
 */
@ApplicationScoped
public class RedshiftEndpointAccessService implements Resettable {

    static final String STATUS_ACTIVE = "active";
    static final String STATUS_DELETING = "deleting";
    static final String STATUS_AUTHORIZED = "Authorized";
    static final String STATUS_REVOKING = "Revoking";

    private static final Logger LOG = Logger.getLogger(RedshiftEndpointAccessService.class);
    private static final Pattern ACCOUNT_ID = Pattern.compile("^[0-9]{12}$");

    private final AccountAwareStorageBackend<EndpointAccess> endpoints;
    private final ClusterOwnedRecords<EndpointAccess> owned;
    private final AccountAwareStorageBackend<EndpointAuthorization> authorizations;
    private final ClusterOwnedRecords<EndpointAuthorization> ownedAuthorizations;
    private final RedshiftService redshift;
    private final RegionResolver regionResolver;

    @Inject
    public RedshiftEndpointAccessService(StorageFactory storageFactory, RedshiftService redshift,
                                         RegionResolver regionResolver) {
        this.endpoints = storageFactory.create("redshift", "redshift-endpoint-access.json",
                new TypeReference<Map<String, EndpointAccess>>() {});
        this.authorizations = storageFactory.create("redshift", "redshift-endpoint-authorizations.json",
                new TypeReference<Map<String, EndpointAuthorization>>() {});
        this.redshift = redshift;
        this.regionResolver = regionResolver;
        this.owned = ClusterOwnedRecords.regional(endpoints, RedshiftEndpointAccessService::storageKey,
                EndpointAccess::getClusterIdentifier, EndpointAccess::getRegion, EndpointAccess::getResourceOwner,
                redshift, regionResolver);
        this.ownedAuthorizations = ClusterOwnedRecords.regional(authorizations,
                RedshiftEndpointAccessService::authStorageKey, EndpointAuthorization::getClusterIdentifier,
                EndpointAuthorization::getRegion, redshift, regionResolver);
    }

    @PostConstruct
    void registerWithClusters() {
        redshift.onClusterRemoved((accountId, clusterIdentifier) -> {
            owned.removeOfCluster(accountId, clusterIdentifier);
            ownedAuthorizations.removeOfCluster(accountId, clusterIdentifier);
        });
    }

    // Observing startup builds this lazy bean at boot, so its removal listener is registered before any
    // cluster can be deleted.
    void onStart(@Observes StartupEvent ignored) {
        LOG.debug("Redshift endpoint access registered for cluster removal");
    }

    /**
     * Grants {@code account} permission to create Redshift-managed VPC endpoints to {@code clusterIdentifier}
     * in the request's Region, either for all VPCs (when {@code vpcIds} is empty) or for the listed VPCs.
     * Calling again on an existing VPC-restricted grant with strictly new VPCs adds them; any overlap or a
     * second call against an all-VPCs grant is {@code EndpointAuthorizationAlreadyExists}.
     */
    public synchronized EndpointAuthorization authorizeEndpointAccess(String clusterIdentifier, String account,
                                                                      List<String> vpcIds) {
        if (!given(clusterIdentifier)) {
            throw new AwsException("InvalidParameterValue", "ClusterIdentifier is required.", 400);
        }
        requireAccountId(account, "Account");
        String caller = regionResolver.getAccountId();
        if (account.equals(caller)) {
            throw new AwsException("UnsupportedOperation",
                    "Cannot authorize endpoint access to the cluster owner's own account.", 400);
        }
        Cluster cluster = redshift.describeClusters(clusterIdentifier).getFirst();
        List<String> normalizedVpcs = normalizeVpcIds(vpcIds);
        String region = regionResolver.getRegion();
        String key = authStorageKey(region, clusterIdentifier, account);
        Optional<EndpointAuthorization> existingOpt = ownedAuthorizations.find(key);
        if (existingOpt.isEmpty()) {
            EndpointAuthorization created = new EndpointAuthorization();
            created.setGrantor(caller);
            created.setGrantee(account);
            created.setClusterIdentifier(clusterIdentifier);
            created.setRegion(region);
            created.setAuthorizeTime(Instant.now());
            created.setAllowedAllVpcs(normalizedVpcs.isEmpty());
            created.setAllowedVpcs(normalizedVpcs);
            ownedAuthorizations.store(created, () -> clusterNotFound(clusterIdentifier));
            return withAuthorizationState(created, cluster, STATUS_AUTHORIZED);
        }
        EndpointAuthorization existing = existingOpt.get();
        if (existing.isAllowedAllVpcs() || normalizedVpcs.isEmpty()
                || normalizedVpcs.stream().anyMatch(existing.getAllowedVpcs()::contains)) {
            throw new AwsException("EndpointAuthorizationAlreadyExists",
                    "Endpoint authorization already exists for cluster " + clusterIdentifier
                            + " and account " + account + ".", 400);
        }
        EndpointAuthorization updated = new EndpointAuthorization(existing);
        List<String> merged = new ArrayList<>(existing.getAllowedVpcs());
        merged.addAll(normalizedVpcs);
        updated.setAllowedVpcs(merged);
        ownedAuthorizations.store(updated, () -> clusterNotFound(clusterIdentifier));
        return withAuthorizationState(updated, cluster, STATUS_AUTHORIZED);
    }

    /**
     * Revokes endpoint access for {@code account} on {@code clusterIdentifier}, either in full (when
     * {@code vpcIds} is empty) or for the listed VPCs. When active grantee endpoints exist in the revoked
     * scope, {@code force=false} fails with {@code InvalidAuthorizationState} and {@code force=true} deletes
     * those endpoints first.
     */
    public synchronized EndpointAuthorization revokeEndpointAccess(String clusterIdentifier, String account,
                                                                   List<String> vpcIds, boolean force) {
        if (!given(clusterIdentifier)) {
            throw new AwsException("InvalidParameterValue", "ClusterIdentifier is required.", 400);
        }
        requireAccountId(account, "Account");
        String caller = regionResolver.getAccountId();
        String region = regionResolver.getRegion();
        Cluster cluster = redshift.describeClusters(clusterIdentifier).getFirst();
        String key = authStorageKey(region, clusterIdentifier, account);
        EndpointAuthorization existing = ownedAuthorizations.find(key)
                .orElseThrow(() -> new AwsException("EndpointAuthorizationNotFound",
                        "Endpoint authorization for cluster " + clusterIdentifier
                                + " and account " + account + " not found.", 404));
        List<String> normalizedVpcs = normalizeVpcIds(vpcIds);
        List<EndpointAccess> granteeEndpoints = liveGranteeEndpoints(account, caller, region, clusterIdentifier);
        if (normalizedVpcs.isEmpty()) {
            if (!granteeEndpoints.isEmpty() && !force) {
                throw new AwsException("InvalidAuthorizationState",
                        "Cannot revoke endpoint authorization while active endpoints exist without Force.", 400);
            }
            if (force) {
                for (EndpointAccess endpoint : granteeEndpoints) {
                    endpoints.deleteForAccount(account, storageKey(endpoint));
                }
            }
            authorizations.delete(key);
            return revokedResponse(existing, cluster, existing.getAllowedVpcs());
        }
        if (existing.isAllowedAllVpcs() || !existing.getAllowedVpcs().containsAll(normalizedVpcs)) {
            throw new AwsException("InvalidAuthorizationState",
                    "Cannot revoke VPCs that are not individually authorized.", 400);
        }
        List<EndpointAccess> affected = granteeEndpoints.stream()
                .filter(endpoint -> endpoint.getVpcId() != null && normalizedVpcs.contains(endpoint.getVpcId()))
                .toList();
        if (!affected.isEmpty() && !force) {
            throw new AwsException("InvalidAuthorizationState",
                    "Cannot revoke VPC access while active endpoints exist in those VPCs without Force.", 400);
        }
        if (force) {
            for (EndpointAccess endpoint : affected) {
                endpoints.deleteForAccount(account, storageKey(endpoint));
            }
        }
        List<String> remaining = existing.getAllowedVpcs().stream()
                .filter(vpc -> !normalizedVpcs.contains(vpc))
                .toList();
        if (remaining.isEmpty()) {
            authorizations.delete(key);
            return revokedResponse(existing, cluster, List.of());
        }
        EndpointAuthorization updated = new EndpointAuthorization(existing);
        updated.setAllowedVpcs(remaining);
        ownedAuthorizations.store(updated, () -> clusterNotFound(clusterIdentifier));
        return withAuthorizationState(updated, cluster, STATUS_AUTHORIZED);
    }

    /**
     * Lists endpoint authorizations in the request's Region from either the grantor's perspective
     * ({@code grantee=false}, {@code account} filters {@code Grantee}) or the grantee's perspective
     * ({@code grantee=true}, {@code account} filters {@code Grantor}).
     */
    public synchronized PaginatedResult<EndpointAuthorization> describeEndpointAuthorization(
            String clusterIdentifier, String account, boolean grantee, Integer maxRecords, String marker) {
        int limit = RedshiftPaging.maxRecords(maxRecords);
        if (given(account)) {
            requireAccountId(account, "Account");
        }
        String caller = regionResolver.getAccountId();
        String region = regionResolver.getRegion();
        List<EndpointAuthorization> matching = new ArrayList<>();
        if (!grantee) {
            if (given(clusterIdentifier)) {
                redshift.describeClusters(clusterIdentifier);
            }
            for (EndpointAuthorization auth : ownedAuthorizations.live()) {
                if (given(clusterIdentifier) && !clusterIdentifier.equals(auth.getClusterIdentifier())) {
                    continue;
                }
                if (given(account) && !account.equals(auth.getGrantee())) {
                    continue;
                }
                findClusterInRegion(caller, region, auth.getClusterIdentifier())
                        .ifPresent(cluster -> matching.add(withAuthorizationState(auth, cluster, STATUS_AUTHORIZED)));
            }
        } else {
            for (AccountEntry<EndpointAuthorization> entry : authorizations.scanAllAccountEntries(key -> true)) {
                EndpointAuthorization auth = entry.value();
                if (!region.equals(auth.getRegion()) || !caller.equals(auth.getGrantee())) {
                    continue;
                }
                if (!isClusterInRegion(entry.accountId(), auth.getClusterIdentifier(), auth.getRegion())) {
                    authorizations.deleteForAccount(entry.accountId(), entry.key());
                    continue;
                }
                if (given(clusterIdentifier) && !clusterIdentifier.equals(auth.getClusterIdentifier())) {
                    continue;
                }
                if (given(account) && !account.equals(auth.getGrantor())) {
                    continue;
                }
                findClusterInRegion(auth.getGrantor(), region, auth.getClusterIdentifier())
                        .ifPresent(cluster -> matching.add(withAuthorizationState(auth, cluster, STATUS_AUTHORIZED)));
            }
        }
        matching.sort(Comparator.comparing(EndpointAuthorization::getClusterIdentifier)
                .thenComparing(EndpointAuthorization::getGrantor)
                .thenComparing(EndpointAuthorization::getGrantee));
        return Pagination.paginate(matching,
                auth -> auth.getClusterIdentifier() + ":" + auth.getGrantor() + ":" + auth.getGrantee(),
                limit, marker, "redshift-endpoint-authorizations",
                token -> new AwsException("InvalidParameterValue", "Invalid Marker.", 400),
                RedshiftEndpointAccessService::compareColonSeparated);
    }

    /**
     * Records an endpoint to a cluster of the request's Region in the VPC of {@code subnetGroupName}. When
     * {@code resourceOwner} names another account, the owner must hold an active endpoint authorization
     * covering the caller account and either all VPCs or the subnet group's VPC; otherwise
     * {@code AccessToClusterDenied} is thrown.
     */
    public synchronized EndpointAccess createEndpointAccess(String endpointName, String clusterIdentifier,
                                                            String resourceOwner, String subnetGroupName,
                                                            List<String> vpcSecurityGroupIds) {
        if (!ManagedVpcEndpoints.isValidName(endpointName)) {
            throw new AwsException("InvalidParameterValue", "EndpointName must be 1 to 30 letters, digits or "
                    + "hyphens, start with a letter, and contain no consecutive or trailing hyphens.", 400);
        }
        if (!given(clusterIdentifier)) {
            throw new AwsException("InvalidParameterValue", "ClusterIdentifier is required", 400);
        }
        if (!given(subnetGroupName)) {
            throw new AwsException("InvalidParameterValue", "SubnetGroupName is required", 400);
        }
        String caller = regionResolver.getAccountId();
        String region = regionResolver.getRegion();
        String owner = given(resourceOwner) ? resourceOwner : caller;
        Cluster cluster;
        ClusterSubnetGroup subnetGroup;
        if (owner.equals(caller)) {
            // Throws ClusterNotFound for a cluster the request's Region does not have.
            cluster = redshift.describeClusters(clusterIdentifier).getFirst();
            // Throws ClusterSubnetGroupNotFoundFault for a group the request's Region does not have.
            subnetGroup = redshift.describeClusterSubnetGroups(subnetGroupName).getFirst();
        } else {
            requireAccountId(owner, "ResourceOwner");
            String authKey = authStorageKey(region, clusterIdentifier, caller);
            Optional<EndpointAuthorization> authOpt = authorizations.getForAccount(owner, authKey);
            if (authOpt.isEmpty()) {
                throw accessDenied(caller, clusterIdentifier, owner);
            }
            Optional<Cluster> clusterOpt = findClusterInRegion(owner, region, clusterIdentifier);
            if (clusterOpt.isEmpty()) {
                authorizations.deleteForAccount(owner, authKey);
                throw accessDenied(caller, clusterIdentifier, owner);
            }
            subnetGroup = redshift.describeClusterSubnetGroups(subnetGroupName).getFirst();
            EndpointAuthorization auth = authOpt.get();
            boolean vpcAllowed = auth.isAllowedAllVpcs()
                    || (subnetGroup.getVpcId() != null && auth.getAllowedVpcs().contains(subnetGroup.getVpcId()));
            if (!vpcAllowed) {
                throw accessDenied(caller, clusterIdentifier, owner);
            }
            cluster = clusterOpt.get();
        }
        if (owned.find(RedshiftService.regionalKey(region, endpointName)).isPresent()) {
            throw new AwsException("EndpointAlreadyExists",
                    "Endpoint " + endpointName + " already exists.", 400);
        }
        EndpointAccess endpoint = new EndpointAccess();
        endpoint.setEndpointName(endpointName);
        endpoint.setClusterIdentifier(clusterIdentifier);
        endpoint.setRegion(region);
        endpoint.setResourceOwner(owner);
        endpoint.setSubnetGroupName(subnetGroupName);
        endpoint.setEndpointStatus(STATUS_ACTIVE);
        endpoint.setEndpointCreateTime(Instant.now());
        endpoint.setVpcSecurityGroupIds(vpcSecurityGroupIds);
        endpoint.setVpcEndpointId(ManagedVpcEndpoints.generatedId("vpce-"));
        endpoint.setVpcId(subnetGroup.getVpcId());
        endpoint.setNetworkInterfaces(networkInterfacesIn(subnetGroup));
        refreshConnection(endpoint, cluster);
        return store(endpoint, () -> clusterNotFound(clusterIdentifier));
    }

    /**
     * Lists the endpoints visible to the caller in the request's Region that match every member given, all of
     * which are optional. A caller sees endpoints it created (for its own clusters or cross-account clusters)
     * as well as cross-account endpoints created by grantees on its own clusters. An {@code endpointName} that
     * names nothing visible is EndpointNotFound and an unknown local cluster is ClusterNotFound.
     */
    public synchronized PaginatedResult<EndpointAccess> describeEndpointAccess(
            String clusterIdentifier, String resourceOwner, String endpointName, String vpcId,
            Integer maxRecords, String marker) {
        int limit = RedshiftPaging.maxRecords(maxRecords);
        String caller = regionResolver.getAccountId();
        List<EndpointAccess> visible = visibleEndpoints();
        if (given(endpointName)
                && visible.stream().noneMatch(candidate -> endpointName.equals(candidate.getEndpointName()))) {
            throw notFound(endpointName);
        }
        if (given(clusterIdentifier)) {
            boolean otherOwnerRequested = given(resourceOwner) && !resourceOwner.equals(caller);
            if (!otherOwnerRequested && (given(resourceOwner)
                    || visible.stream().noneMatch(candidate -> clusterIdentifier.equals(candidate.getClusterIdentifier())))) {
                redshift.describeClusters(clusterIdentifier);
            }
        }
        List<EndpointAccess> matching = visible.stream()
                .filter(candidate -> !given(endpointName) || endpointName.equals(candidate.getEndpointName()))
                .filter(candidate -> !given(clusterIdentifier)
                        || clusterIdentifier.equals(candidate.getClusterIdentifier()))
                .filter(candidate -> !given(resourceOwner) || resourceOwner.equals(candidate.getResourceOwner()))
                .filter(candidate -> !given(vpcId) || vpcId.equals(candidate.getVpcId()))
                .map(this::withCurrentConnection)
                .flatMap(Optional::stream)
                .toList();
        return Pagination.paginate(matching,
                endpoint -> endpoint.getEndpointName() + ":" + endpoint.getVpcEndpointId(),
                limit, marker, "redshift-endpoint-access",
                token -> new AwsException("InvalidParameterValue", "Invalid Marker.", 400),
                RedshiftEndpointAccessService::compareColonSeparated);
    }

    /**
     * Replaces the endpoint's security groups, the only member AWS lets a modification change. A request
     * that names none leaves them as they were.
     */
    public synchronized EndpointAccess modifyEndpointAccess(String endpointName, List<String> vpcSecurityGroupIds) {
        EndpointAccess updated = new EndpointAccess(require(endpointName));
        if (vpcSecurityGroupIds != null && !vpcSecurityGroupIds.isEmpty()) {
            updated.setVpcSecurityGroupIds(vpcSecurityGroupIds);
            store(updated, () -> notFound(endpointName));
        }
        return withCurrentConnection(updated).orElseThrow(() -> notFound(endpointName));
    }

    /** Removes the endpoint and returns it as it was, with the status {@code deleting}. */
    public synchronized EndpointAccess deleteEndpointAccess(String endpointName) {
        EndpointAccess deleted = withCurrentConnection(require(endpointName))
                .orElseThrow(() -> notFound(endpointName));
        endpoints.delete(storageKey(deleted));
        deleted.setEndpointStatus(STATUS_DELETING);
        return deleted;
    }

    @Override
    public void clear() {
        endpoints.clear();
        authorizations.clear();
    }

    /** Writes an endpoint and returns a copy of it; {@code clusterGone} when its cluster was deleted meanwhile. */
    private EndpointAccess store(EndpointAccess endpoint, Supplier<AwsException> clusterGone) {
        owned.store(endpoint, clusterGone);
        return new EndpointAccess(endpoint);
    }

    private EndpointAccess require(String endpointName) {
        return find(endpointName).orElseThrow(() -> notFound(endpointName));
    }

    private static AwsException notFound(String endpointName) {
        return new AwsException("EndpointNotFound", "Endpoint " + endpointName + " not found", 404);
    }

    private static AwsException clusterNotFound(String clusterIdentifier) {
        return new AwsException("ClusterNotFound", "Cluster " + clusterIdentifier + " not found", 404);
    }

    private static AwsException accessDenied(String caller, String clusterIdentifier, String owner) {
        return new AwsException("AccessToClusterDenied", "Account " + caller
                + " is not authorized to access cluster " + clusterIdentifier + " of account "
                + owner + ".", 400);
    }

    private static void requireAccountId(String accountId, String parameterName) {
        if (accountId == null || !ACCOUNT_ID.matcher(accountId).matches()) {
            throw new AwsException("InvalidParameterValue",
                    parameterName + " must be a 12-digit AWS account ID.", 400);
        }
    }

    private static List<String> normalizeVpcIds(List<String> vpcIds) {
        if (vpcIds == null || vpcIds.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String vpcId : vpcIds) {
            if (!given(vpcId)) {
                throw new AwsException("InvalidParameterValue", "VpcIds must not contain blank values.", 400);
            }
            normalized.add(vpcId);
        }
        return new ArrayList<>(normalized);
    }

    /** The endpoint of that name in the request's Region, when its cluster is still there. */
    private Optional<EndpointAccess> find(String endpointName) {
        return owned.find(RedshiftService.regionalKey(regionResolver.getRegion(), endpointName));
    }

    /**
     * All endpoints visible to the caller in the request's Region: the caller's own endpoints plus any
     * cross-account endpoints created by grantees on the caller's clusters.
     */
    private List<EndpointAccess> visibleEndpoints() {
        String caller = regionResolver.getAccountId();
        String region = regionResolver.getRegion();
        List<EndpointAccess> result = new ArrayList<>(owned.live());
        for (AccountEntry<EndpointAccess> entry : endpoints.scanAllAccountEntries(key -> true)) {
            if (caller.equals(entry.accountId())) {
                continue;
            }
            EndpointAccess endpoint = entry.value();
            if (!caller.equals(endpoint.getResourceOwner())) {
                continue;
            }
            if (isLiveEndpointInRegion(entry.accountId(), entry.key(), endpoint, region)) {
                result.add(endpoint);
            }
        }
        result.sort(Comparator.comparing(EndpointAccess::getEndpointName)
                .thenComparing(EndpointAccess::getVpcEndpointId, Comparator.nullsLast(Comparator.naturalOrder())));
        return result;
    }

    /** Live endpoints created by {@code granteeAccount} targeting {@code grantorAccount}'s cluster in {@code region}. */
    private List<EndpointAccess> liveGranteeEndpoints(String granteeAccount, String grantorAccount,
                                                      String region, String clusterIdentifier) {
        String prefix = RedshiftService.regionalKey(region, "");
        List<EndpointAccess> result = new ArrayList<>();
        for (EndpointAccess endpoint : endpoints.scanForAccount(granteeAccount, key -> key.startsWith(prefix))) {
            if (!grantorAccount.equals(endpoint.getResourceOwner())
                    || !clusterIdentifier.equals(endpoint.getClusterIdentifier())) {
                continue;
            }
            if (isLiveEndpointInRegion(granteeAccount, storageKey(endpoint), endpoint, region)) {
                result.add(endpoint);
            }
        }
        return result;
    }

    private boolean isLiveEndpointInRegion(String holderAccount, String key, EndpointAccess endpoint, String region) {
        if (!isClusterInRegion(endpoint.getResourceOwner(), endpoint.getClusterIdentifier(), endpoint.getRegion())) {
            endpoints.deleteForAccount(holderAccount, key);
            return false;
        }
        return region.equals(endpoint.getRegion());
    }

    private static int compareColonSeparated(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int segEndA = a.indexOf(':', i);
            int segEndB = b.indexOf(':', j);
            if (segEndA < 0) {
                segEndA = a.length();
            }
            if (segEndB < 0) {
                segEndB = b.length();
            }
            int cmp = CharSequence.compare(a.subSequence(i, segEndA), b.subSequence(j, segEndB));
            if (cmp != 0) {
                return cmp;
            }
            i = segEndA < a.length() ? segEndA + 1 : a.length();
            j = segEndB < b.length() ? segEndB + 1 : b.length();
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    private static EndpointAuthorization revokedResponse(EndpointAuthorization existing, Cluster cluster,
                                                         List<String> allowedVpcs) {
        EndpointAuthorization revoked = new EndpointAuthorization(existing);
        revoked.setAllowedVpcs(allowedVpcs);
        revoked.setClusterStatus(cluster.getClusterStatus());
        revoked.setStatus(STATUS_REVOKING);
        revoked.setEndpointCount(0);
        return revoked;
    }

    private EndpointAuthorization withAuthorizationState(EndpointAuthorization stored, Cluster cluster, String status) {
        EndpointAuthorization response = new EndpointAuthorization(stored);
        response.setClusterStatus(cluster.getClusterStatus());
        response.setStatus(status);
        response.setEndpointCount(liveGranteeEndpoints(stored.getGrantee(), stored.getGrantor(),
                stored.getRegion(), stored.getClusterIdentifier()).size());
        return response;
    }

    private boolean isClusterInRegion(String ownerAccountId, String clusterIdentifier, String region) {
        return redshift.clusterRegion(ownerAccountId, clusterIdentifier)
                .filter(clusterRegion -> clusterRegion.equals(region))
                .isPresent();
    }

    private Optional<Cluster> findClusterInRegion(String ownerAccountId, String region, String clusterIdentifier) {
        if (ownerAccountId.equals(regionResolver.getAccountId()) && region.equals(regionResolver.getRegion())) {
            return redshift.findCluster(clusterIdentifier);
        }
        return redshift.findCluster(ownerAccountId, region, clusterIdentifier);
    }

    /**
     * A copy of {@code endpoint} with the address and port its cluster has now; empty when the cluster was
     * deleted since the endpoint was read, as the endpoint went with it.
     */
    private Optional<EndpointAccess> withCurrentConnection(EndpointAccess endpoint) {
        return findClusterInRegion(endpoint.getResourceOwner(), endpoint.getRegion(), endpoint.getClusterIdentifier())
                .map(cluster -> {
                    EndpointAccess response = new EndpointAccess(endpoint);
                    refreshConnection(response, cluster);
                    return response;
                });
    }

    private static void refreshConnection(EndpointAccess endpoint, Cluster cluster) {
        endpoint.setAddress(cluster.getEndpoint() == null ? null : cluster.getEndpoint().getAddress());
        endpoint.setPort(cluster.getEndpoint() == null ? null : cluster.getEndpoint().getPort());
    }

    /**
     * One interface in the first subnet of the group, as Redshift deploys an endpoint to a single subnet it
     * chooses from the group; none for a group without subnets.
     */
    private static List<EndpointAccess.NetworkInterface> networkInterfacesIn(ClusterSubnetGroup subnetGroup) {
        if (subnetGroup.getSubnetIds() == null || subnetGroup.getSubnetIds().isEmpty()) {
            return List.of();
        }
        String subnetId = subnetGroup.getSubnetIds().getFirst();
        String zone = subnetGroup.getSubnetZones() == null ? null : subnetGroup.getSubnetZones().get(subnetId);
        return List.of(new EndpointAccess.NetworkInterface(ManagedVpcEndpoints.generatedId("eni-"), subnetId,
                zone));
    }

    private static String storageKey(EndpointAccess endpoint) {
        return RedshiftService.regionalKey(endpoint.getRegion(), endpoint.getEndpointName());
    }

    private static String authStorageKey(EndpointAuthorization authorization) {
        return authStorageKey(authorization.getRegion(), authorization.getClusterIdentifier(),
                authorization.getGrantee());
    }

    static String authStorageKey(String region, String clusterIdentifier, String grantee) {
        return RedshiftService.regionalKey(region, clusterIdentifier + ":" + grantee);
    }
}

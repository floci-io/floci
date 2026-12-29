package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.EndpointAccess;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static io.floci.aws.services.redshift.RedshiftParameters.given;

/**
 * Redshift-managed VPC endpoints of provisioned clusters, within one account. An endpoint is recorded and
 * echoed: Floci creates no VPC endpoint, so its {@code Address} and {@code Port} are the cluster's own, which
 * is where a client can actually connect, and its {@code VpcEndpoint} carries generated ids over the VPC and
 * the first subnet of its subnet group.
 *
 * <p>An endpoint belongs to a cluster but lives in its own store, kept in step with the cluster by
 * {@link ClusterOwnedRecords}. Its name is unique in the Region of an account. An endpoint's cluster counts
 * as gone once that identifier names a cluster of another Region too, so a cluster recreated under the same
 * identifier does not inherit its predecessor's endpoints.
 */
@ApplicationScoped
public class RedshiftEndpointAccessService implements Resettable {

    static final String STATUS_ACTIVE = "active";
    static final String STATUS_DELETING = "deleting";

    private static final Logger LOG = Logger.getLogger(RedshiftEndpointAccessService.class);

    private final AccountAwareStorageBackend<EndpointAccess> endpoints;
    private final ClusterOwnedRecords<EndpointAccess> owned;
    private final RedshiftService redshift;
    private final RegionResolver regionResolver;

    @Inject
    public RedshiftEndpointAccessService(StorageFactory storageFactory, RedshiftService redshift,
                                         RegionResolver regionResolver) {
        this.endpoints = storageFactory.create("redshift", "redshift-endpoint-access.json",
                new TypeReference<Map<String, EndpointAccess>>() {});
        this.redshift = redshift;
        this.regionResolver = regionResolver;
        this.owned = ClusterOwnedRecords.regional(endpoints, RedshiftEndpointAccessService::storageKey,
                EndpointAccess::getClusterIdentifier, EndpointAccess::getRegion, redshift, regionResolver);
    }

    @PostConstruct
    void registerWithClusters() {
        redshift.onClusterRemoved(owned::removeOfCluster);
    }

    // Observing startup builds this lazy bean at boot, so its removal listener is registered before any
    // cluster can be deleted.
    void onStart(@Observes StartupEvent ignored) {
        LOG.debug("Redshift endpoint access registered for cluster removal");
    }

    /**
     * Records an endpoint to a cluster of the request's account and Region, in the VPC of
     * {@code subnetGroupName}. {@code resourceOwner} can only name the caller: reaching another account's
     * cluster takes an endpoint authorization from its owner, which Floci does not model, so that is
     * AccessToClusterDenied. {@code clusterIdentifier} is optional in the model, but there is nothing an
     * endpoint without a cluster could lead to.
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
        if (given(resourceOwner) && !resourceOwner.equals(regionResolver.getAccountId())) {
            throw new AwsException("AccessToClusterDenied", "Account " + regionResolver.getAccountId()
                    + " is not authorized to access cluster " + clusterIdentifier + " of account "
                    + resourceOwner + ".", 400);
        }
        // Throws ClusterNotFound for a cluster the request's Region does not have.
        Cluster cluster = redshift.describeClusters(clusterIdentifier).getFirst();
        // Throws ClusterSubnetGroupNotFoundFault for a group the request's Region does not have.
        ClusterSubnetGroup subnetGroup = redshift.describeClusterSubnetGroups(subnetGroupName).getFirst();
        String region = regionResolver.getRegion();
        if (owned.find(RedshiftService.regionalKey(region, endpointName)).isPresent()) {
            throw new AwsException("EndpointAlreadyExists",
                    "Endpoint " + endpointName + " already exists.", 400);
        }
        EndpointAccess endpoint = new EndpointAccess();
        endpoint.setEndpointName(endpointName);
        endpoint.setClusterIdentifier(clusterIdentifier);
        endpoint.setRegion(region);
        endpoint.setResourceOwner(regionResolver.getAccountId());
        endpoint.setSubnetGroupName(subnetGroupName);
        endpoint.setEndpointStatus(STATUS_ACTIVE);
        endpoint.setEndpointCreateTime(Instant.now());
        endpoint.setVpcSecurityGroupIds(vpcSecurityGroupIds);
        endpoint.setVpcEndpointId(ManagedVpcEndpoints.generatedId("vpce-"));
        endpoint.setVpcId(subnetGroup.getVpcId());
        endpoint.setNetworkInterfaces(networkInterfacesIn(subnetGroup));
        refreshConnection(endpoint, cluster);
        return store(endpoint, () -> new AwsException("ClusterNotFound",
                "Cluster " + clusterIdentifier + " not found", 404));
    }

    /**
     * Lists the endpoints of the request's Region that match every member given, all of which are optional.
     * An {@code endpointName} that names nothing is EndpointNotFound and an unknown cluster is
     * ClusterNotFound, the faults the operation models. Every endpoint is owned by the caller, so another
     * account as {@code resourceOwner} matches none. An endpoint whose cluster is deleted while the list is
     * built is left out of it.
     */
    public synchronized PaginatedResult<EndpointAccess> describeEndpointAccess(
            String clusterIdentifier, String resourceOwner, String endpointName, String vpcId,
            Integer maxRecords, String marker) {
        int limit = RedshiftPaging.maxRecords(maxRecords);
        if (given(endpointName)) {
            require(endpointName);
        }
        if (given(clusterIdentifier)) {
            redshift.describeClusters(clusterIdentifier);
        }
        List<EndpointAccess> matching = live().stream()
                .filter(candidate -> !given(endpointName) || endpointName.equals(candidate.getEndpointName()))
                .filter(candidate -> !given(clusterIdentifier)
                        || clusterIdentifier.equals(candidate.getClusterIdentifier()))
                .filter(candidate -> !given(resourceOwner) || resourceOwner.equals(candidate.getResourceOwner()))
                .filter(candidate -> !given(vpcId) || vpcId.equals(candidate.getVpcId()))
                .map(this::withCurrentConnection)
                .flatMap(Optional::stream)
                .toList();
        return Pagination.paginate(matching, EndpointAccess::getEndpointName, limit, marker,
                "redshift-endpoint-access",
                token -> new AwsException("InvalidParameterValue", "Invalid Marker.", 400));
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

    /** The endpoint of that name in the request's Region, when its cluster is still there. */
    private Optional<EndpointAccess> find(String endpointName) {
        return owned.find(RedshiftService.regionalKey(regionResolver.getRegion(), endpointName));
    }

    /** The request's Region's endpoints whose cluster is still there, by name. */
    private List<EndpointAccess> live() {
        return owned.live().stream()
                .sorted(Comparator.comparing(EndpointAccess::getEndpointName))
                .toList();
    }

    /**
     * A copy of {@code endpoint} with the address and port its cluster has now; empty when the cluster was
     * deleted since the endpoint was read, as the endpoint went with it.
     */
    private Optional<EndpointAccess> withCurrentConnection(EndpointAccess endpoint) {
        return redshift.findCluster(endpoint.getClusterIdentifier()).map(cluster -> {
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
}

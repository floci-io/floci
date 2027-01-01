package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.model.EndpointAccess;
import io.floci.aws.services.redshift.model.EndpointAuthorization;
import io.floci.core.storage.InMemoryStorage;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * The endpoint access service over in-memory stores, with a request scope of {@link #ACCOUNT_ID} in
 * {@link #REGION} and a mocked {@link RedshiftService} in which every cluster exists in that Region, reachable
 * at {@link #ADDRESS} and {@link #PORT}, and every subnet group is {@link #SUBNETS} of {@link #VPC_ID}.
 */
final class RedshiftEndpointAccessFixture {

    static final String ACCOUNT_ID = RedshiftClusterOwnedFixture.ACCOUNT_ID;
    static final String REGION = RedshiftClusterOwnedFixture.REGION;
    static final String ADDRESS = "localhost";
    static final int PORT = 5439;
    static final String VPC_ID = "vpc-0a1b2c3d";
    static final List<String> SUBNETS = List.of("subnet-first", "subnet-second");
    static final String FIRST_SUBNET_ZONE = "us-east-1a";

    private final RedshiftClusterOwnedFixture<EndpointAccess> records =
            new RedshiftClusterOwnedFixture<>("redshift-endpoint-access.json");
    private final AccountAwareStorageBackend<EndpointAuthorization> authorizations;
    private final RedshiftEndpointAccessService service;

    @SuppressWarnings({"unchecked", "rawtypes"})
    RedshiftEndpointAccessFixture() {
        authorizations = new AccountAwareStorageBackend<>(new InMemoryStorage<String, EndpointAuthorization>(),
                records.requestContext(), ACCOUNT_ID);
        when(records.storageFactory().create(eq("redshift"), eq("redshift-endpoint-authorizations.json"),
                any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) authorizations);
        RedshiftService redshift = records.redshift();
        when(redshift.describeClusters(anyString()))
                .thenAnswer(call -> List.of(cluster(call.getArgument(0), ADDRESS, PORT)));
        when(redshift.findCluster(anyString()))
                .thenAnswer(call -> Optional.of(cluster(call.getArgument(0), ADDRESS, PORT)));
        when(redshift.findCluster(anyString(), eq(REGION), anyString()))
                .thenAnswer(call -> Optional.of(cluster(call.getArgument(2), ADDRESS, PORT)));
        when(redshift.describeClusterSubnetGroups(anyString())).thenAnswer(call -> {
            ClusterSubnetGroup group = new ClusterSubnetGroup(call.getArgument(0), "subnets", VPC_ID, SUBNETS);
            group.setSubnetZones(Map.of(SUBNETS.getFirst(), FIRST_SUBNET_ZONE));
            return List.of(group);
        });
        service = new RedshiftEndpointAccessService(records.storageFactory(), redshift, records.regionResolver());
    }

    static Cluster cluster(String identifier, String address, int port) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier(identifier);
        cluster.setClusterStatus("available");
        cluster.setEndpoint(new Endpoint(address, port));
        return cluster;
    }

    AccountAwareStorageBackend<EndpointAccess> store() {
        return records.store();
    }

    AccountAwareStorageBackend<EndpointAuthorization> authorizations() {
        return authorizations;
    }

    RedshiftService redshift() {
        return records.redshift();
    }

    RegionResolver regionResolver() {
        return records.regionResolver();
    }

    RedshiftEndpointAccessService service() {
        return service;
    }
}

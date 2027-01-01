package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.EndpointAccess;
import io.floci.aws.services.redshift.model.EndpointAuthorization;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;

import static io.floci.aws.services.redshift.RedshiftCalls.errorCode;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedshiftEndpointAccessServiceTest {
    private static final String ACCOUNT_ID = RedshiftEndpointAccessFixture.ACCOUNT_ID;
    private static final String GRANTEE_ID = "222222222222";
    private static final String REGION = RedshiftEndpointAccessFixture.REGION;
    private static final String VPC_ID = RedshiftEndpointAccessFixture.VPC_ID;
    private static final String CLUSTER = "analytics";
    private static final String SUBNET_GROUP = "private";

    private AccountAwareStorageBackend<EndpointAccess> store;
    private AccountAwareStorageBackend<EndpointAuthorization> authStore;
    private RedshiftService redshift;
    private RegionResolver regionResolver;
    private RedshiftEndpointAccessService service;

    @BeforeEach
    void setUp() {
        RedshiftEndpointAccessFixture fixture = new RedshiftEndpointAccessFixture();
        store = fixture.store();
        authStore = fixture.authorizations();
        redshift = fixture.redshift();
        regionResolver = fixture.regionResolver();
        service = fixture.service();
    }

    private EndpointAccess create(String endpointName) {
        return create(endpointName, CLUSTER);
    }

    private EndpointAccess create(String endpointName, String cluster) {
        return service.createEndpointAccess(endpointName, cluster, null, SUBNET_GROUP, List.of());
    }

    private List<EndpointAccess> describe(String cluster, String resourceOwner, String endpointName, String vpcId) {
        return service.describeEndpointAccess(cluster, resourceOwner, endpointName, vpcId, null, null).items();
    }

    private List<EndpointAccess> describeAll() {
        return describe(null, null, null, null);
    }

    private static List<String> names(List<EndpointAccess> endpoints) {
        return endpoints.stream().map(EndpointAccess::getEndpointName).toList();
    }

    private static AwsException failure(Runnable call) {
        return assertThrows(AwsException.class, call::run);
    }

    @Test
    void createRecordsAnActiveEndpointOfTheCallerInTheRequestsRegion() {
        EndpointAccess created = service.createEndpointAccess("reporting-vpc", CLUSTER, null, SUBNET_GROUP,
                List.of("sg-1", "sg-2"));

        assertEquals("reporting-vpc", created.getEndpointName());
        assertEquals(CLUSTER, created.getClusterIdentifier());
        assertEquals(ACCOUNT_ID, created.getResourceOwner());
        assertEquals(SUBNET_GROUP, created.getSubnetGroupName());
        assertEquals("active", created.getEndpointStatus());
        assertNotNull(created.getEndpointCreateTime());
        assertEquals(List.of("sg-1", "sg-2"), created.getVpcSecurityGroupIds());
        assertEquals(REGION, store.get(REGION + "::reporting-vpc").orElseThrow().getRegion());
    }

    @Test
    void createPointsTheEndpointAtTheClustersOwnAddressAndPort() {
        EndpointAccess created = create("reporting-vpc");

        assertEquals(RedshiftEndpointAccessFixture.ADDRESS, created.getAddress());
        assertEquals(RedshiftEndpointAccessFixture.PORT, created.getPort());
    }

    @Test
    void createTakesTheVpcFromTheSubnetGroupAndPutsOneInterfaceInItsFirstSubnet() {
        EndpointAccess created = create("reporting-vpc");

        assertTrue(created.getVpcEndpointId().matches("vpce-[0-9a-f]{17}"), created.getVpcEndpointId());
        assertEquals(VPC_ID, created.getVpcId());
        assertEquals(1, created.getNetworkInterfaces().size());
        EndpointAccess.NetworkInterface networkInterface = created.getNetworkInterfaces().getFirst();
        assertTrue(networkInterface.networkInterfaceId().matches("eni-[0-9a-f]{17}"),
                networkInterface.networkInterfaceId());
        assertEquals(RedshiftEndpointAccessFixture.SUBNETS.getFirst(), networkInterface.subnetId());
        assertEquals(RedshiftEndpointAccessFixture.FIRST_SUBNET_ZONE, networkInterface.availabilityZone());
    }

    @Test
    void createOverASubnetGroupEc2DoesNotKnowHasNoVpcOrZoneAndOverAnEmptyOneNoInterface() {
        when(redshift.describeClusterSubnetGroups("unresolved")).thenReturn(List.of(
                new ClusterSubnetGroup("unresolved", "subnets", null, List.of("subnet-aaa"))));
        when(redshift.describeClusterSubnetGroups("empty")).thenReturn(List.of(
                new ClusterSubnetGroup("empty", "subnets", null, List.of())));

        EndpointAccess unresolved = service.createEndpointAccess("unresolved", CLUSTER, null, "unresolved",
                List.of());
        EndpointAccess empty = service.createEndpointAccess("empty", CLUSTER, null, "empty", List.of());

        assertNull(unresolved.getVpcId());
        assertEquals("subnet-aaa", unresolved.getNetworkInterfaces().getFirst().subnetId());
        assertNull(unresolved.getNetworkInterfaces().getFirst().availabilityZone());
        assertTrue(empty.getNetworkInterfaces().isEmpty());
    }

    @Test
    void createRefusesAMalformedEndpointName() {
        for (String name : List.of("", "1st", "-lead", "trailing-", "double--hyphen", "under_score",
                "a".repeat(31))) {
            assertEquals("InvalidParameterValue", errorCode(() -> create(name)), name);
        }
        assertEquals("InvalidParameterValue", errorCode(() -> create(null)));
        assertEquals("a".repeat(30), create("a".repeat(30)).getEndpointName());
        assertEquals("A-1-b", create("A-1-b").getEndpointName());
    }

    @Test
    void createRefusesARequestWithoutAClusterOrASubnetGroup() {
        assertEquals("InvalidParameterValue", errorCode(() -> create("reporting-vpc", null)));
        assertEquals("InvalidParameterValue", errorCode(() -> create("reporting-vpc", " ")));
        assertEquals("InvalidParameterValue", errorCode(() -> service.createEndpointAccess("reporting-vpc",
                CLUSTER, null, null, List.of())));
        assertTrue(describeAll().isEmpty());
    }

    @Test
    void createTakesTheCallerAsResourceOwnerAndRefusesAnotherAccount() {
        assertEquals(ACCOUNT_ID, service.createEndpointAccess("own", CLUSTER, ACCOUNT_ID, SUBNET_GROUP,
                List.of()).getResourceOwner());

        AwsException denied = failure(() -> service.createEndpointAccess("cross-account", CLUSTER,
                "999999999999", SUBNET_GROUP, List.of()));

        assertEquals("AccessToClusterDenied", denied.getErrorCode());
        assertEquals(400, denied.getHttpStatus());
        assertEquals(List.of("own"), names(describeAll()));
    }

    @Test
    void createRefusesAClusterOrASubnetGroupTheRegionDoesNotHave() {
        doThrow(new AwsException("ClusterNotFound", "Cluster gone not found", 404))
                .when(redshift).describeClusters("gone");
        doThrow(new AwsException("ClusterSubnetGroupNotFoundFault", "Cluster subnet group gone not found", 400))
                .when(redshift).describeClusterSubnetGroups("gone");

        AwsException noCluster = failure(() -> create("reporting-vpc", "gone"));
        AwsException noSubnetGroup = failure(() -> service.createEndpointAccess("reporting-vpc", CLUSTER, null,
                "gone", List.of()));

        assertEquals("ClusterNotFound", noCluster.getErrorCode());
        assertEquals(404, noCluster.getHttpStatus());
        assertEquals("ClusterSubnetGroupNotFoundFault", noSubnetGroup.getErrorCode());
        assertEquals(400, noSubnetGroup.getHttpStatus());
        assertTrue(store.scan(key -> true).isEmpty());
    }

    @Test
    void createRefusesANameTheRegionAlreadyHasEvenForAnotherCluster() {
        EndpointAccess first = create("reporting-vpc");

        AwsException taken = failure(() -> create("reporting-vpc", "reporting"));

        assertEquals("EndpointAlreadyExists", taken.getErrorCode());
        assertEquals(400, taken.getHttpStatus());
        assertEquals(CLUSTER, describeAll().getFirst().getClusterIdentifier());
        assertNotEquals(first.getVpcEndpointId(), create("reporting-vpc-2").getVpcEndpointId());
    }

    @Test
    void createDropsTheEndpointWhenTheClusterIsDeletedBetweenTheCheckAndTheWrite() {
        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER)).thenReturn(Optional.empty());

        assertEquals("ClusterNotFound", errorCode(() -> create("reporting-vpc")));
        assertTrue(store.scan(key -> true).isEmpty());
    }

    @Test
    void describeListsByNameAndFiltersByClusterOwnerAndVpc() {
        create("b-endpoint");
        create("a-endpoint");
        create("c-endpoint", "reporting");

        assertEquals(List.of("a-endpoint", "b-endpoint", "c-endpoint"), names(describeAll()));
        assertEquals(List.of("b-endpoint"), names(describe(null, null, "b-endpoint", null)));
        assertEquals(List.of("a-endpoint", "b-endpoint"), names(describe(CLUSTER, null, null, null)));
        assertEquals(List.of("c-endpoint"), names(describe("reporting", null, null, null)));
        assertTrue(describe("reporting", null, "a-endpoint", null).isEmpty());
        assertEquals(3, describe(null, ACCOUNT_ID, null, null).size());
        assertTrue(describe(null, "999999999999", null, null).isEmpty());
        assertEquals(3, describe(null, null, null, VPC_ID).size());
        assertTrue(describe(null, null, null, "vpc-other").isEmpty());
    }

    @Test
    void describeListsEndpointsInNameOrderAcrossPrefixesAndHyphens() {
        create("ep-2");
        create("ep1");
        create("ep");

        assertEquals(List.of("ep", "ep-2", "ep1"), names(describeAll()));
    }

    @Test
    void describeOfAnUnknownNameIsEndpointNotFoundAndOfAnUnknownClusterIsClusterNotFound() {
        create("reporting-vpc");
        doThrow(new AwsException("ClusterNotFound", "Cluster gone not found", 404))
                .when(redshift).describeClusters("gone");

        AwsException noEndpoint = failure(() -> describe(null, null, "absent", null));

        assertEquals("EndpointNotFound", noEndpoint.getErrorCode());
        assertEquals(404, noEndpoint.getHttpStatus());
        assertEquals("ClusterNotFound", errorCode(() -> describe("gone", null, null, null)));
    }

    @Test
    void describeReportsTheAddressAndPortTheClusterHasNow() {
        create("reporting-vpc");
        Cluster moved = RedshiftEndpointAccessFixture.cluster(CLUSTER, "floci.internal", 15439);
        Cluster paused = new Cluster();
        paused.setClusterIdentifier(CLUSTER);
        when(redshift.findCluster(CLUSTER)).thenReturn(Optional.of(moved)).thenReturn(Optional.of(paused));

        EndpointAccess afterMove = describeAll().getFirst();
        EndpointAccess withoutEndpoint = describeAll().getFirst();

        assertEquals("floci.internal", afterMove.getAddress());
        assertEquals(15439, afterMove.getPort());
        assertNull(withoutEndpoint.getAddress());
        assertNull(withoutEndpoint.getPort());
    }

    @Test
    void describeLeavesOutAnEndpointWhoseClusterIsDeletedWhileTheListIsBuilt() {
        create("analytics-vpc");
        create("reporting-vpc", "reporting");
        when(redshift.findCluster(CLUSTER)).thenReturn(Optional.empty());

        assertEquals(List.of("reporting-vpc"), names(describeAll()));
        assertEquals(List.of("reporting-vpc"), names(describe(null, null, null, VPC_ID)));
    }

    @Test
    void modifyAndDeleteOfAnEndpointWhoseClusterIsDeletedMeanwhileAreEndpointNotFound() {
        create("reporting-vpc");
        when(redshift.findCluster(CLUSTER)).thenReturn(Optional.empty());

        AwsException modified = failure(() -> service.modifyEndpointAccess("reporting-vpc", List.of("sg-1")));
        AwsException deleted = failure(() -> service.deleteEndpointAccess("reporting-vpc"));

        assertEquals("EndpointNotFound", modified.getErrorCode());
        assertEquals(404, modified.getHttpStatus());
        assertEquals("EndpointNotFound", deleted.getErrorCode());
    }

    @Test
    void describePagesWithMaxRecordsAndMarker() {
        for (int index = 1; index <= 21; index++) {
            create("endpoint-" + index);
        }

        PaginatedResult<EndpointAccess> first = service.describeEndpointAccess(null, null, null, null, 20, null);
        PaginatedResult<EndpointAccess> second = service.describeEndpointAccess(null, null, null, null, 20,
                first.nextToken());

        assertEquals(20, first.items().size());
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
        assertTrue(names(first.items()).stream().noneMatch(names(second.items())::contains));
        assertEquals("InvalidParameterValue", errorCode(() -> service.describeEndpointAccess(null, null, null,
                null, 19, null)));
        assertEquals("InvalidParameterValue", errorCode(() -> service.describeEndpointAccess(null, null, null,
                null, 101, null)));
        assertEquals("InvalidParameterValue", errorCode(() -> service.describeEndpointAccess(null, null, null,
                null, 20, "not-a-marker")));
    }

    @Test
    void anEndpointIsSeenOnlyInTheRegionOfItsClusterAndItsNameIsFreeElsewhere() {
        create("reporting-vpc");
        when(regionResolver.getRegion()).thenReturn("eu-west-1");

        assertTrue(describeAll().isEmpty());
        assertEquals("EndpointNotFound", errorCode(() -> service.deleteEndpointAccess("reporting-vpc")));
        assertTrue(store.get(REGION + "::reporting-vpc").isPresent());

        when(redshift.clusterRegion(ACCOUNT_ID, "emea")).thenReturn(Optional.of("eu-west-1"));
        assertEquals("eu-west-1", store.get("eu-west-1::" + create("reporting-vpc", "emea").getEndpointName())
                .orElseThrow().getRegion());
    }

    @Test
    void modifyReplacesTheSecurityGroupsAndLeavesThemWhenNoneAreNamed() {
        service.createEndpointAccess("reporting-vpc", CLUSTER, null, SUBNET_GROUP, List.of("sg-1", "sg-2"));

        EndpointAccess replaced = service.modifyEndpointAccess("reporting-vpc", List.of("sg-3"));
        EndpointAccess untouched = service.modifyEndpointAccess("reporting-vpc", List.of());

        assertEquals(List.of("sg-3"), replaced.getVpcSecurityGroupIds());
        assertEquals("active", replaced.getEndpointStatus());
        assertEquals(RedshiftEndpointAccessFixture.ADDRESS, replaced.getAddress());
        assertEquals(List.of("sg-3"), untouched.getVpcSecurityGroupIds());
        assertEquals(List.of("sg-3"), describeAll().getFirst().getVpcSecurityGroupIds());
        assertEquals(SUBNET_GROUP, describeAll().getFirst().getSubnetGroupName());
    }

    @Test
    void modifyOfAMissingEndpointIsEndpointNotFound() {
        AwsException missing = failure(() -> service.modifyEndpointAccess("absent", List.of("sg-1")));

        assertEquals("EndpointNotFound", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
    }

    @Test
    void deleteReturnsTheEndpointAsDeletingAndAMissingOneIsEndpointNotFound() {
        create("reporting-vpc");

        EndpointAccess deleted = service.deleteEndpointAccess("reporting-vpc");

        assertEquals("reporting-vpc", deleted.getEndpointName());
        assertEquals("deleting", deleted.getEndpointStatus());
        assertEquals(RedshiftEndpointAccessFixture.ADDRESS, deleted.getAddress());
        assertTrue(describeAll().isEmpty());
        AwsException missing = failure(() -> service.deleteEndpointAccess("reporting-vpc"));
        assertEquals("EndpointNotFound", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
        assertEquals("active", create("reporting-vpc").getEndpointStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    void removingTheClusterDeletesItsEndpointsAndAReadDropsAnOrphan() {
        service.registerWithClusters();
        ArgumentCaptor<BiConsumer<String, String>> listener = ArgumentCaptor.forClass(BiConsumer.class);
        verify(redshift).onClusterRemoved(listener.capture());
        create("analytics-vpc");
        create("reporting-vpc", "reporting");

        listener.getValue().accept("999999999999", CLUSTER);
        assertEquals(2, store.scan(key -> true).size());
        listener.getValue().accept(ACCOUNT_ID, CLUSTER);
        assertEquals(List.of("reporting-vpc"), names(store.scan(key -> true)));

        when(redshift.clusterRegion(ACCOUNT_ID, "reporting")).thenReturn(Optional.empty());
        assertTrue(describeAll().isEmpty());
        assertTrue(store.scan(key -> true).isEmpty());
    }

    @Test
    void anEndpointIsDroppedOnceItsClusterIdentifierBelongsToAnotherRegion() {
        create("reporting-vpc");
        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER)).thenReturn(Optional.of("eu-west-1"));

        assertEquals("EndpointNotFound", errorCode(() -> service.modifyEndpointAccess("reporting-vpc",
                List.of("sg-1"))));
        assertTrue(store.scan(key -> true).isEmpty());
    }

    @Test
    void modifyDropsTheEndpointWhenTheClusterIsDeletedBetweenTheReadAndTheWrite() {
        create("reporting-vpc");
        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER)).thenReturn(Optional.of(REGION))
                .thenReturn(Optional.empty());

        assertEquals("EndpointNotFound", errorCode(() -> service.modifyEndpointAccess("reporting-vpc",
                List.of("sg-1"))));
        assertTrue(store.scan(key -> true).isEmpty());
    }

    @Test
    void clearForgetsEveryEndpoint() {
        create("reporting-vpc");
        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of());

        service.clear();

        assertTrue(store.scan(key -> true).isEmpty());
        assertTrue(authStore.scan(key -> true).isEmpty());
    }

    @Test
    void authorizeGrantsAllVpcsOrSpecificVpcsAndSupportsIncrementalVpcAdditions() {
        EndpointAuthorization allVpcs = service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of());
        assertEquals(ACCOUNT_ID, allVpcs.getGrantor());
        assertEquals(GRANTEE_ID, allVpcs.getGrantee());
        assertEquals(CLUSTER, allVpcs.getClusterIdentifier());
        assertEquals("available", allVpcs.getClusterStatus());
        assertEquals("Authorized", allVpcs.getStatus());
        assertTrue(allVpcs.isAllowedAllVpcs());
        assertTrue(allVpcs.getAllowedVpcs().isEmpty());
        assertEquals(0, allVpcs.getEndpointCount());
        assertNotNull(allVpcs.getAuthorizeTime());

        AwsException duplicate = failure(() -> service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of()));
        assertEquals("EndpointAuthorizationAlreadyExists", duplicate.getErrorCode());
        assertEquals(400, duplicate.getHttpStatus());
        assertEquals("EndpointAuthorizationAlreadyExists",
                errorCode(() -> service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of("vpc-1"))));

        EndpointAuthorization vpcScoped = service.authorizeEndpointAccess("reporting", GRANTEE_ID, List.of("vpc-1"));
        assertFalse(vpcScoped.isAllowedAllVpcs());
        assertEquals(List.of("vpc-1"), vpcScoped.getAllowedVpcs());

        EndpointAuthorization expanded = service.authorizeEndpointAccess("reporting", GRANTEE_ID, List.of("vpc-2"));
        assertFalse(expanded.isAllowedAllVpcs());
        assertEquals(List.of("vpc-1", "vpc-2"), expanded.getAllowedVpcs());

        assertEquals("EndpointAuthorizationAlreadyExists",
                errorCode(() -> service.authorizeEndpointAccess("reporting", GRANTEE_ID, List.of("vpc-2"))));
        assertEquals("EndpointAuthorizationAlreadyExists",
                errorCode(() -> service.authorizeEndpointAccess("reporting", GRANTEE_ID, List.of())));
    }

    @Test
    void authorizeValidatesParametersAndRefusesSelfGrantAndUnknownCluster() {
        assertEquals("InvalidParameterValue", errorCode(() -> service.authorizeEndpointAccess(null, GRANTEE_ID, null)));
        assertEquals("InvalidParameterValue", errorCode(() -> service.authorizeEndpointAccess(CLUSTER, "bad", null)));
        AwsException selfGrant = failure(() -> service.authorizeEndpointAccess(CLUSTER, ACCOUNT_ID, List.of()));
        assertEquals("UnsupportedOperation", selfGrant.getErrorCode());
        assertEquals(400, selfGrant.getHttpStatus());

        doThrow(new AwsException("ClusterNotFound", "Cluster absent not found", 404))
                .when(redshift).describeClusters("absent");
        AwsException missing = failure(() -> service.authorizeEndpointAccess("absent", GRANTEE_ID, List.of()));
        assertEquals("ClusterNotFound", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
    }

    @Test
    void granteeCanCreateEndpointOnlyWhileGrantCoversItsVpc() {
        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of("vpc-other"));

        when(regionResolver.getAccountId()).thenReturn(GRANTEE_ID);
        AwsException wrongVpc = failure(() -> service.createEndpointAccess("cross-ep", CLUSTER, ACCOUNT_ID,
                SUBNET_GROUP, List.of("sg-1")));
        assertEquals("AccessToClusterDenied", wrongVpc.getErrorCode());
        assertEquals(400, wrongVpc.getHttpStatus());

        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID));

        when(regionResolver.getAccountId()).thenReturn(GRANTEE_ID);
        EndpointAccess created = service.createEndpointAccess("cross-ep", CLUSTER, ACCOUNT_ID,
                SUBNET_GROUP, List.of("sg-1"));
        assertEquals("cross-ep", created.getEndpointName());
        assertEquals(ACCOUNT_ID, created.getResourceOwner());
        assertEquals(VPC_ID, created.getVpcId());
        assertEquals(RedshiftEndpointAccessFixture.ADDRESS, created.getAddress());

        // Grantee sees its cross-account endpoint via DescribeEndpointAccess.
        assertEquals(List.of("cross-ep"), names(describe(CLUSTER, ACCOUNT_ID, null, null)));
        assertEquals(List.of("cross-ep"), names(describe(null, null, "cross-ep", null)));

        // Grantor sees the grantee's endpoint targeting grantor's cluster, and EndpointCount is 1.
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        assertEquals(List.of("cross-ep"), names(describe(CLUSTER, null, null, null)));
        List<EndpointAuthorization> grantorAuths = service.describeEndpointAuthorization(CLUSTER, GRANTEE_ID, false,
                null, null).items();
        assertEquals(1, grantorAuths.size());
        assertEquals(1, grantorAuths.getFirst().getEndpointCount());

        // Grantee describes its own received grants with Grantee=true and Account=grantor.
        when(regionResolver.getAccountId()).thenReturn(GRANTEE_ID);
        List<EndpointAuthorization> granteeAuths = service.describeEndpointAuthorization(CLUSTER, ACCOUNT_ID, true,
                null, null).items();
        assertEquals(1, granteeAuths.size());
        assertEquals(ACCOUNT_ID, granteeAuths.getFirst().getGrantor());
        assertEquals(GRANTEE_ID, granteeAuths.getFirst().getGrantee());
        assertEquals(1, granteeAuths.getFirst().getEndpointCount());
        assertTrue(service.describeEndpointAuthorization(CLUSTER, "999999999999", true, null, null).items().isEmpty());
    }

    @Test
    void revokeEnforcesForceWhenEndpointsExistAndSupportsPartialVpcRevoke() {
        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID, "vpc-second"));

        when(regionResolver.getAccountId()).thenReturn(GRANTEE_ID);
        service.createEndpointAccess("cross-ep", CLUSTER, ACCOUNT_ID, SUBNET_GROUP, List.of());

        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        // Revoking a VPC without endpoints succeeds without Force and keeps the authorization active.
        EndpointAuthorization partial = service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of("vpc-second"), false);
        assertEquals("Authorized", partial.getStatus());
        assertEquals(List.of(VPC_ID), partial.getAllowedVpcs());
        assertEquals(1, partial.getEndpointCount());

        // Revoking a VPC or full authorization with active endpoints requires Force=true.
        AwsException needsForcePartial = failure(() -> service.revokeEndpointAccess(CLUSTER, GRANTEE_ID,
                List.of(VPC_ID), false));
        assertEquals("InvalidAuthorizationState", needsForcePartial.getErrorCode());
        assertEquals(400, needsForcePartial.getHttpStatus());

        AwsException needsForceFull = failure(() -> service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(), false));
        assertEquals("InvalidAuthorizationState", needsForceFull.getErrorCode());
        assertEquals(400, needsForceFull.getHttpStatus());

        // Force=true deletes the grantee's endpoint and revokes the authorization.
        EndpointAuthorization revoked = service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(), true);
        assertEquals("Revoking", revoked.getStatus());
        assertEquals(0, revoked.getEndpointCount());
        assertTrue(service.describeEndpointAuthorization(CLUSTER, null, false, null, null).items().isEmpty());

        AwsException missing = failure(() -> service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(), false));
        assertEquals("EndpointAuthorizationNotFound", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());

        when(regionResolver.getAccountId()).thenReturn(GRANTEE_ID);
        assertTrue(describeAll().isEmpty());
        assertEquals("AccessToClusterDenied", errorCode(() -> service.createEndpointAccess("after-revoke",
                CLUSTER, ACCOUNT_ID, SUBNET_GROUP, List.of())));
    }

    @Test
    @SuppressWarnings("unchecked")
    void removingGrantorClusterDeletesAuthorizationsAndCrossAccountEndpoints() {
        service.registerWithClusters();
        ArgumentCaptor<BiConsumer<String, String>> listener = ArgumentCaptor.forClass(BiConsumer.class);
        verify(redshift).onClusterRemoved(listener.capture());

        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of());
        when(regionResolver.getAccountId()).thenReturn(GRANTEE_ID);
        service.createEndpointAccess("cross-ep", CLUSTER, ACCOUNT_ID, SUBNET_GROUP, List.of());

        listener.getValue().accept(ACCOUNT_ID, CLUSTER);

        assertTrue(authStore.scanAllAccountEntries(k -> true).isEmpty());
        assertTrue(store.scanAllAccountEntries(k -> true).isEmpty());
    }

    @Test
    void partialVpcRevokeRemovingLastVpcDeletesAuthorizationAndSupportsForce() {
        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID));

        EndpointAuthorization cleanRevoke = service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID), false);
        assertEquals("Revoking", cleanRevoke.getStatus());
        assertTrue(cleanRevoke.getAllowedVpcs().isEmpty());
        assertEquals(0, cleanRevoke.getEndpointCount());
        assertTrue(service.describeEndpointAuthorization(CLUSTER, null, false, null, null).items().isEmpty());
        assertEquals("EndpointAuthorizationNotFound",
                errorCode(() -> service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID), false)));

        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID));
        when(regionResolver.getAccountId()).thenReturn(GRANTEE_ID);
        service.createEndpointAccess("cross-ep", CLUSTER, ACCOUNT_ID, SUBNET_GROUP, List.of());

        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        AwsException blocked = failure(() -> service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID), false));
        assertEquals("InvalidAuthorizationState", blocked.getErrorCode());

        EndpointAuthorization forced = service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID), true);
        assertEquals("Revoking", forced.getStatus());
        assertTrue(forced.getAllowedVpcs().isEmpty());
        assertEquals(0, forced.getEndpointCount());
        assertTrue(service.describeEndpointAuthorization(CLUSTER, null, false, null, null).items().isEmpty());

        when(regionResolver.getAccountId()).thenReturn(GRANTEE_ID);
        assertTrue(describeAll().isEmpty());
    }

    @Test
    void partialVpcRevokeRejectsAllVpcsGrantAndUnauthorizedVpc() {
        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of());
        AwsException allVpcs = failure(() -> service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID), false));
        assertEquals("InvalidAuthorizationState", allVpcs.getErrorCode());
        assertEquals(400, allVpcs.getHttpStatus());

        service.revokeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(), false);
        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID));
        AwsException wrongVpc = failure(() -> service.revokeEndpointAccess(CLUSTER, GRANTEE_ID,
                List.of("vpc-absent"), false));
        assertEquals("InvalidAuthorizationState", wrongVpc.getErrorCode());
        assertEquals(400, wrongVpc.getHttpStatus());
    }

    @Test
    void describeEndpointAuthorizationSupportsPaginationAndMultiRegionIsolation() {
        assertEquals("InvalidParameterValue",
                errorCode(() -> service.describeEndpointAuthorization(CLUSTER, null, false, 19, null)));
        assertEquals("InvalidParameterValue",
                errorCode(() -> service.describeEndpointAuthorization(CLUSTER, null, false, 101, null)));
        assertEquals("InvalidParameterValue",
                errorCode(() -> service.describeEndpointAuthorization(CLUSTER, null, false, null, "bad-marker")));

        for (int index = 1; index <= 25; index++) {
            String grantee = String.format("2000000000%02d", index);
            service.authorizeEndpointAccess(CLUSTER, grantee, List.of(VPC_ID));
        }

        PaginatedResult<EndpointAuthorization> pageOne = service.describeEndpointAuthorization(CLUSTER, null, false,
                20, null);
        assertEquals(20, pageOne.items().size());
        assertNotNull(pageOne.nextToken());

        PaginatedResult<EndpointAuthorization> pageTwo = service.describeEndpointAuthorization(CLUSTER, null, false,
                20, pageOne.nextToken());
        assertEquals(5, pageTwo.items().size());
        assertNull(pageTwo.nextToken());

        // Grants created in us-east-1 are hidden and unusable in another Region without deleting originals.
        when(regionResolver.getRegion()).thenReturn("eu-west-1");
        assertTrue(service.describeEndpointAuthorization(CLUSTER, null, false, null, null).items().isEmpty());

        when(regionResolver.getAccountId()).thenReturn("200000000001");
        assertTrue(service.describeEndpointAuthorization(null, null, true, null, null).items().isEmpty());
        assertEquals("AccessToClusterDenied", errorCode(() -> service.createEndpointAccess("eu-ep",
                CLUSTER, ACCOUNT_ID, SUBNET_GROUP, List.of())));

        when(regionResolver.getRegion()).thenReturn(REGION);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        assertEquals(25, service.describeEndpointAuthorization(CLUSTER, null, false, 50, null).items().size());
    }

    @Test
    void twoGranteesCanShareEndpointNameOnSameClusterAndTrackCountsIndependently() {
        String otherGrantee = "333333333333";
        service.authorizeEndpointAccess(CLUSTER, GRANTEE_ID, List.of(VPC_ID));
        service.authorizeEndpointAccess(CLUSTER, otherGrantee, List.of(VPC_ID));

        when(regionResolver.getAccountId()).thenReturn(GRANTEE_ID);
        EndpointAccess first = service.createEndpointAccess("shared-name", CLUSTER, ACCOUNT_ID,
                SUBNET_GROUP, List.of());

        when(regionResolver.getAccountId()).thenReturn(otherGrantee);
        EndpointAccess second = service.createEndpointAccess("shared-name", CLUSTER, ACCOUNT_ID,
                SUBNET_GROUP, List.of());

        assertNotEquals(first.getVpcEndpointId(), second.getVpcEndpointId());

        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        List<EndpointAccess> visible = describe(CLUSTER, null, null, null);
        assertEquals(2, visible.size());
        assertEquals(List.of("shared-name", "shared-name"), names(visible));

        List<EndpointAuthorization> auths = service.describeEndpointAuthorization(CLUSTER, null, false,
                null, null).items();
        assertEquals(2, auths.size());
        assertTrue(auths.stream().allMatch(auth -> auth.getEndpointCount() == 1));
    }
}

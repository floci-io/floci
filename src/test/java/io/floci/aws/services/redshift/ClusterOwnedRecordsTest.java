package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.redshift.model.EndpointAccess;
import io.floci.aws.services.redshift.model.UsageLimit;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ClusterOwnedRecordsTest {
    private static final String ACCOUNT_ID = "123456789012";
    private static final String OTHER_ACCOUNT_ID = "999999999999";

    private AccountAwareStorageBackend<UsageLimit> store;
    private Set<String> clusters;
    private ClusterOwnedRecords<UsageLimit> records;

    @BeforeEach
    void setUp() {
        store = new AccountAwareStorageBackend<>(new InMemoryStorage<String, UsageLimit>(), null, ACCOUNT_ID);
        clusters = new HashSet<>(Set.of("analytics", "reporting"));
        records = new ClusterOwnedRecords<>(store, UsageLimit::getUsageLimitId, UsageLimit::getClusterIdentifier,
                limit -> clusters.contains(limit.getClusterIdentifier()));
    }

    private static UsageLimit limit(String id, String cluster) {
        UsageLimit limit = new UsageLimit();
        limit.setUsageLimitId(id);
        limit.setClusterIdentifier(cluster);
        return limit;
    }

    private static AwsException clusterGone() {
        return new AwsException("ClusterNotFound", "gone", 404);
    }

    private List<String> storedIds() {
        return store.scan(key -> true).stream().map(UsageLimit::getUsageLimitId).sorted().toList();
    }

    @Test
    void removeOfClusterDeletesOnlyTheRecordsOfThatClusterInThatAccount() {
        records.store(limit("a", "analytics"), ClusterOwnedRecordsTest::clusterGone);
        records.store(limit("b", "analytics"), ClusterOwnedRecordsTest::clusterGone);
        records.store(limit("c", "reporting"), ClusterOwnedRecordsTest::clusterGone);
        store.putAllAtomicallyForAccount(OTHER_ACCOUNT_ID, Map.of("d", limit("d", "analytics")));

        records.removeOfCluster(ACCOUNT_ID, "analytics");

        assertEquals(List.of("c"), storedIds());
        assertTrue(store.getForAccount(OTHER_ACCOUNT_ID, "d").isPresent());
    }

    @Test
    void liveAndFindDropARecordWhoseClusterIsGone() {
        records.store(limit("a", "analytics"), ClusterOwnedRecordsTest::clusterGone);
        records.store(limit("c", "reporting"), ClusterOwnedRecordsTest::clusterGone);
        records.store(limit("e", "reporting"), ClusterOwnedRecordsTest::clusterGone);
        clusters.remove("reporting");

        assertTrue(records.find("c").isEmpty());
        assertEquals(List.of("a", "e"), storedIds());
        assertEquals(List.of("a"), records.live().stream().map(UsageLimit::getUsageLimitId).toList());
        assertEquals(List.of("a"), storedIds());
        assertEquals("analytics", records.find("a").orElseThrow().getClusterIdentifier());
        assertTrue(records.find("absent").isEmpty());
    }

    private static UsageLimit limit(String id, String cluster, String region) {
        UsageLimit limit = limit(id, cluster);
        limit.setRegion(region);
        return limit;
    }

    @Test
    void regionalRecordsAnswerOnlyInTheirOwnRegionAndStayStoredWhenReadFromAnother() {
        RedshiftService redshift = mock(RedshiftService.class);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        when(regionResolver.getRegion()).thenReturn("us-east-1");
        when(redshift.clusterRegion(ACCOUNT_ID, "analytics")).thenReturn(Optional.of("us-east-1"));
        when(redshift.clusterRegion(ACCOUNT_ID, "emea")).thenReturn(Optional.of("eu-west-1"));
        ClusterOwnedRecords<UsageLimit> regional = ClusterOwnedRecords.regional(store,
                UsageLimit::getUsageLimitId, UsageLimit::getClusterIdentifier, UsageLimit::getRegion, redshift,
                regionResolver);
        regional.store(limit("a", "analytics", "us-east-1"), ClusterOwnedRecordsTest::clusterGone);
        regional.store(limit("b", "emea", "eu-west-1"), ClusterOwnedRecordsTest::clusterGone);

        assertEquals(List.of("a"), regional.live().stream().map(UsageLimit::getUsageLimitId).toList());
        assertTrue(regional.find("a").isPresent());
        assertTrue(regional.find("b").isEmpty());
        assertEquals(List.of("a", "b"), storedIds());

        when(regionResolver.getRegion()).thenReturn("eu-west-1");
        assertEquals(List.of("b"), regional.live().stream().map(UsageLimit::getUsageLimitId).toList());
        assertTrue(regional.find("a").isEmpty());
        assertEquals(List.of("a", "b"), storedIds());
    }

    @Test
    void aRegionalRecordIsGoneOnceItsClusterIdentifierNamesNoClusterOrOneOfAnotherRegion() {
        RedshiftService redshift = mock(RedshiftService.class);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        when(regionResolver.getRegion()).thenReturn("us-east-1");
        when(redshift.clusterRegion(ACCOUNT_ID, "analytics")).thenReturn(Optional.of("us-east-1"));
        when(redshift.clusterRegion(ACCOUNT_ID, "reporting")).thenReturn(Optional.of("us-east-1"));
        ClusterOwnedRecords<UsageLimit> regional = ClusterOwnedRecords.regional(store,
                UsageLimit::getUsageLimitId, UsageLimit::getClusterIdentifier, UsageLimit::getRegion, redshift,
                regionResolver);
        regional.store(limit("a", "analytics", "us-east-1"), ClusterOwnedRecordsTest::clusterGone);
        regional.store(limit("c", "reporting", "us-east-1"), ClusterOwnedRecordsTest::clusterGone);

        when(redshift.clusterRegion(ACCOUNT_ID, "analytics")).thenReturn(Optional.of("eu-west-1"));
        when(redshift.clusterRegion(ACCOUNT_ID, "reporting")).thenReturn(Optional.empty());

        assertTrue(regional.find("a").isEmpty());
        assertEquals(List.of("c"), storedIds());
        assertTrue(regional.live().isEmpty());
        assertTrue(storedIds().isEmpty());
        assertThrows(AwsException.class, () -> regional.store(limit("d", "reporting", "us-east-1"),
                ClusterOwnedRecordsTest::clusterGone));
        assertTrue(storedIds().isEmpty());
    }

    @Test
    void storeRemovesTheRecordAgainAndThrowsTheCallersFaultWhenTheClusterIsGone() {
        AwsException fault = clusterGone();

        AwsException thrown = assertThrows(AwsException.class,
                () -> records.store(limit("a", "deleted"), () -> fault));

        assertSame(fault, thrown);
        assertTrue(storedIds().isEmpty());
    }

    @Test
    void crossAccountRegionalRecordsFollowClusterOwnerForLivenessAndRemoval() {
        AccountAwareStorageBackend<EndpointAccess> endpointStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<String, EndpointAccess>(), null, OTHER_ACCOUNT_ID);
        RedshiftService redshift = mock(RedshiftService.class);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(OTHER_ACCOUNT_ID);
        when(regionResolver.getRegion()).thenReturn("us-east-1");
        when(redshift.clusterRegion(ACCOUNT_ID, "analytics")).thenReturn(Optional.of("us-east-1"));
        when(redshift.clusterRegion(ACCOUNT_ID, "reporting")).thenReturn(Optional.of("us-east-1"));

        ClusterOwnedRecords<EndpointAccess> crossAccount = ClusterOwnedRecords.regional(endpointStore,
                ep -> ep.getRegion() + "::" + ep.getEndpointName(),
                EndpointAccess::getClusterIdentifier, EndpointAccess::getRegion, EndpointAccess::getResourceOwner,
                redshift, regionResolver);

        EndpointAccess first = new EndpointAccess();
        first.setEndpointName("shared-a");
        first.setClusterIdentifier("analytics");
        first.setRegion("us-east-1");
        first.setResourceOwner(ACCOUNT_ID);
        EndpointAccess second = new EndpointAccess();
        second.setEndpointName("shared-b");
        second.setClusterIdentifier("reporting");
        second.setRegion("us-east-1");
        second.setResourceOwner(ACCOUNT_ID);
        crossAccount.store(first, ClusterOwnedRecordsTest::clusterGone);
        crossAccount.store(second, ClusterOwnedRecordsTest::clusterGone);

        assertEquals(2, crossAccount.live().size());

        crossAccount.removeOfCluster(ACCOUNT_ID, "analytics");
        assertEquals(List.of("shared-b"),
                crossAccount.live().stream().map(EndpointAccess::getEndpointName).toList());

        when(redshift.clusterRegion(ACCOUNT_ID, "reporting")).thenReturn(Optional.of("eu-west-1"));
        assertTrue(crossAccount.live().isEmpty());
        assertTrue(endpointStore.scanForAccount(OTHER_ACCOUNT_ID, k -> true).isEmpty());
    }
}

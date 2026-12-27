package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.redshift.model.UsageLimit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedshiftUsageLimitServiceTest {
    private static final String ACCOUNT_ID = RedshiftUsageLimitFixture.ACCOUNT_ID;
    private static final String REGION = RedshiftUsageLimitFixture.REGION;
    private static final String CLUSTER = "analytics";

    private AccountAwareStorageBackend<UsageLimit> store;
    private RedshiftService redshift;
    private RegionResolver regionResolver;
    private RedshiftUsageLimitService service;

    @BeforeEach
    void setUp() {
        RedshiftUsageLimitFixture fixture = new RedshiftUsageLimitFixture();
        store = fixture.store();
        redshift = fixture.redshift();
        regionResolver = fixture.regionResolver();
        service = fixture.service();
    }

    private UsageLimit spectrum(long amount) {
        return service.createUsageLimit(CLUSTER, "spectrum", "data-scanned", amount, null, null, Map.of());
    }

    private List<UsageLimit> describe(String usageLimitId, String cluster, String featureType) {
        return service.describeUsageLimits(usageLimitId, cluster, featureType, List.of(), List.of(), null, null)
                .items();
    }

    private static String errorCode(Runnable call) {
        return assertThrows(AwsException.class, call::run).getErrorCode();
    }

    @Test
    void createDefaultsThePeriodAndBreachActionAndStoresTheLimitInTheRequestsRegion() {
        UsageLimit created = spectrum(10);

        assertEquals(36, created.getUsageLimitId().length());
        assertEquals(CLUSTER, created.getClusterIdentifier());
        assertEquals("spectrum", created.getFeatureType());
        assertEquals("data-scanned", created.getLimitType());
        assertEquals(10, created.getAmount());
        assertEquals("monthly", created.getPeriod());
        assertEquals("log", created.getBreachAction());
        assertEquals(REGION, store.get(created.getUsageLimitId()).orElseThrow().getRegion());
    }

    @Test
    void createKeepsTheGivenPeriodBreachActionAndTags() {
        UsageLimit created = service.createUsageLimit(CLUSTER, "concurrency-scaling", "time", 60, "weekly",
                "disable", Map.of("team", "data"));

        assertEquals("weekly", created.getPeriod());
        assertEquals("disable", created.getBreachAction());
        assertEquals(Map.of("team", "data"), created.getTags());
    }

    @Test
    void everyFeatureTypeTakesOnlyItsOwnLimitType() {
        Map<String, String> limitTypes = Map.of("spectrum", "data-scanned", "concurrency-scaling", "time",
                "cross-region-datasharing", "data-scanned", "extra-compute-for-automatic-optimization", "time");
        limitTypes.forEach((featureType, limitType) -> {
            String other = "time".equals(limitType) ? "data-scanned" : "time";

            assertEquals(limitType, service.createUsageLimit(CLUSTER, featureType, limitType, 1, null, null,
                    Map.of()).getLimitType());
            assertEquals("InvalidUsageLimit", errorCode(() -> service.createUsageLimit(CLUSTER, featureType,
                    other, 1, null, null, Map.of())), featureType);
        });
    }

    @Test
    void createRefusesValuesOutsideAParametersDomainAndANonPositiveAmount() {
        assertEquals("InvalidParameterValue", errorCode(() -> service.createUsageLimit(CLUSTER, "federated",
                "time", 1, null, null, Map.of())));
        assertEquals("InvalidParameterValue", errorCode(() -> service.createUsageLimit(CLUSTER, "spectrum",
                "rows", 1, null, null, Map.of())));
        assertEquals("InvalidParameterValue", errorCode(() -> service.createUsageLimit(CLUSTER, "spectrum",
                "data-scanned", 1, "hourly", null, Map.of())));
        assertEquals("InvalidParameterValue", errorCode(() -> service.createUsageLimit(CLUSTER, "spectrum",
                "data-scanned", 1, null, "deactivate", Map.of())));
        assertEquals("InvalidUsageLimit", errorCode(() -> spectrum(0)));
        assertTrue(describe(null, null, null).isEmpty());
    }

    @Test
    void createRefusesAClusterTheRegionDoesNotHave() {
        doThrow(new AwsException("ClusterNotFound", "Cluster analytics not found", 404))
                .when(redshift).describeClusters(CLUSTER);

        AwsException failure = assertThrows(AwsException.class, () -> spectrum(10));

        assertEquals("ClusterNotFound", failure.getErrorCode());
        assertEquals(404, failure.getHttpStatus());
    }

    @Test
    void createRefusesAnIdenticalLimitButTakesAnotherAmountBreachActionPeriodOrCluster() {
        UsageLimit first = spectrum(10);

        assertEquals("UsageLimitAlreadyExists", errorCode(() -> spectrum(10)));
        assertEquals("UsageLimitAlreadyExists", errorCode(() -> service.createUsageLimit(CLUSTER, "spectrum",
                "data-scanned", 10, "monthly", "log", Map.of("team", "data"))));

        assertNotEquals(first.getUsageLimitId(), spectrum(20).getUsageLimitId());
        service.createUsageLimit(CLUSTER, "spectrum", "data-scanned", 10, null, "disable", Map.of());
        service.createUsageLimit(CLUSTER, "spectrum", "data-scanned", 10, "daily", null, Map.of());
        service.createUsageLimit("reporting", "spectrum", "data-scanned", 10, null, null, Map.of());
        assertEquals(5, describe(null, null, null).size());
    }

    @Test
    void createDropsTheLimitWhenTheClusterIsDeletedBetweenTheCheckAndTheWrite() {
        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER)).thenReturn(Optional.empty());

        assertEquals("ClusterNotFound", errorCode(() -> spectrum(10)));
        assertTrue(store.scan(key -> true).isEmpty());
    }

    @Test
    void describeFiltersByIdClusterFeatureTypeAndTags() {
        UsageLimit spectrum = service.createUsageLimit(CLUSTER, "spectrum", "data-scanned", 10, null, null,
                Map.of("team", "data"));
        UsageLimit scaling = service.createUsageLimit(CLUSTER, "concurrency-scaling", "time", 60, null, null,
                Map.of("stage", "prod"));
        UsageLimit other = service.createUsageLimit("reporting", "spectrum", "data-scanned", 10, null, null,
                Map.of());

        assertEquals(3, describe(null, null, null).size());
        assertEquals(List.of(scaling.getUsageLimitId()), ids(describe(scaling.getUsageLimitId(), null, null)));
        assertEquals(2, describe(null, CLUSTER, null).size());
        assertEquals(List.of(spectrum.getUsageLimitId()), ids(describe(null, CLUSTER, "spectrum")));
        assertEquals(List.of(other.getUsageLimitId()), ids(describe(null, "reporting", null)));
        assertTrue(describe(scaling.getUsageLimitId(), "reporting", null).isEmpty());
        assertEquals(List.of(spectrum.getUsageLimitId()), ids(service.describeUsageLimits(null, null, null,
                List.of("team", "absent"), List.of(), null, null).items()));
        assertEquals(List.of(scaling.getUsageLimitId()), ids(service.describeUsageLimits(null, null, null,
                List.of(), List.of("prod"), null, null).items()));
        assertTrue(service.describeUsageLimits(null, null, null, List.of("team"), List.of("prod"), null, null)
                .items().isEmpty());
    }

    @Test
    void describeOfAnUnknownIdIsEmptyAndOfAnUnknownClusterOrFeatureTypeIsRefused() {
        spectrum(10);
        doThrow(new AwsException("ClusterNotFound", "Cluster gone not found", 404))
                .when(redshift).describeClusters("gone");

        assertTrue(describe("00000000-0000-0000-0000-000000000000", null, null).isEmpty());
        assertEquals("ClusterNotFound", errorCode(() -> describe(null, "gone", null)));
        assertEquals("InvalidParameterValue", errorCode(() -> describe(null, null, "federated")));
    }

    @Test
    void describePagesWithMaxRecordsAndMarker() {
        for (int amount = 1; amount <= 21; amount++) {
            spectrum(amount);
        }

        PaginatedResult<UsageLimit> first = service.describeUsageLimits(null, null, null, List.of(), List.of(),
                20, null);
        PaginatedResult<UsageLimit> second = service.describeUsageLimits(null, null, null, List.of(), List.of(),
                20, first.nextToken());

        assertEquals(20, first.items().size());
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
        assertTrue(ids(first.items()).stream().noneMatch(ids(second.items())::contains));
        assertEquals("InvalidParameterValue", errorCode(() -> service.describeUsageLimits(null, null, null,
                List.of(), List.of(), 19, null)));
        assertEquals("InvalidParameterValue", errorCode(() -> service.describeUsageLimits(null, null, null,
                List.of(), List.of(), 101, null)));
        assertEquals("InvalidParameterValue", errorCode(() -> service.describeUsageLimits(null, null, null,
                List.of(), List.of(), 20, "not-a-marker")));
    }

    @Test
    void aLimitIsSeenOnlyInTheRegionOfItsCluster() {
        UsageLimit created = spectrum(10);
        when(regionResolver.getRegion()).thenReturn("eu-west-1");

        assertTrue(describe(null, null, null).isEmpty());
        assertEquals("UsageLimitNotFound", errorCode(() -> service.deleteUsageLimit(created.getUsageLimitId())));
        assertNull(service.storedTags(ACCOUNT_ID, "eu-west-1", created.getUsageLimitId()));
        assertTrue(store.get(created.getUsageLimitId()).isPresent());
    }

    @Test
    void modifyChangesOnlyTheMembersGiven() {
        UsageLimit created = service.createUsageLimit(CLUSTER, "spectrum", "data-scanned", 10, "daily", null,
                Map.of("team", "data"));

        UsageLimit amountOnly = service.modifyUsageLimit(created.getUsageLimitId(), 25L, null);
        UsageLimit actionOnly = service.modifyUsageLimit(created.getUsageLimitId(), null, "emit-metric");

        assertEquals(25, amountOnly.getAmount());
        assertEquals("log", amountOnly.getBreachAction());
        assertEquals(25, actionOnly.getAmount());
        assertEquals("emit-metric", actionOnly.getBreachAction());
        assertEquals("daily", actionOnly.getPeriod());
        assertEquals("spectrum", actionOnly.getFeatureType());
        assertEquals(Map.of("team", "data"), actionOnly.getTags());
    }

    @Test
    void modifyRefusesAnInvalidAmountOrBreachActionAndAMissingLimit() {
        UsageLimit created = spectrum(10);

        assertEquals("InvalidUsageLimit", errorCode(() -> service.modifyUsageLimit(created.getUsageLimitId(),
                -1L, null)));
        assertEquals("InvalidParameterValue", errorCode(() -> service.modifyUsageLimit(
                created.getUsageLimitId(), null, "deactivate")));
        AwsException missing = assertThrows(AwsException.class,
                () -> service.modifyUsageLimit("absent", 5L, null));
        assertEquals("UsageLimitNotFound", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
        assertEquals(10, describe(created.getUsageLimitId(), null, null).getFirst().getAmount());
    }

    @Test
    void deleteRemovesTheLimitAndAMissingOneIsNotFound() {
        UsageLimit created = spectrum(10);

        service.deleteUsageLimit(created.getUsageLimitId());

        assertTrue(describe(null, null, null).isEmpty());
        AwsException missing = assertThrows(AwsException.class,
                () -> service.deleteUsageLimit(created.getUsageLimitId()));
        assertEquals("UsageLimitNotFound", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    void removingTheClusterDeletesItsLimitsAndAReadDropsAnOrphan() {
        service.registerWithClusters();
        ArgumentCaptor<BiConsumer<String, String>> listener = ArgumentCaptor.forClass(BiConsumer.class);
        verify(redshift).onClusterRemoved(listener.capture());
        verify(redshift).registerTagStore("usagelimit", service);
        spectrum(10);
        UsageLimit kept = service.createUsageLimit("reporting", "spectrum", "data-scanned", 10, null, null,
                Map.of());

        listener.getValue().accept("999999999999", CLUSTER);
        assertEquals(2, store.scan(key -> true).size());
        listener.getValue().accept(ACCOUNT_ID, CLUSTER);
        assertEquals(List.of(kept.getUsageLimitId()), ids(store.scan(key -> true)));

        when(redshift.clusterRegion(ACCOUNT_ID, "reporting")).thenReturn(Optional.empty());
        assertTrue(describe(null, null, null).isEmpty());
        assertTrue(store.scan(key -> true).isEmpty());
    }

    @Test
    void aLimitIsDroppedOnceItsClusterIdentifierBelongsToAnotherRegion() {
        UsageLimit leftover = spectrum(10);
        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER)).thenReturn(Optional.of("eu-west-1"));

        assertEquals("UsageLimitNotFound", errorCode(() -> service.modifyUsageLimit(leftover.getUsageLimitId(),
                5L, null)));
        assertTrue(store.scan(key -> true).isEmpty());

        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER)).thenReturn(Optional.of(REGION));
        spectrum(10);
        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER)).thenReturn(Optional.of("eu-west-1"));
        when(regionResolver.getRegion()).thenReturn("eu-west-1");
        assertTrue(describe(null, null, null).isEmpty());
        assertTrue(store.scan(key -> true).isEmpty());
    }

    @Test
    void modifyRefusesAChangeThatWouldMakeTheLimitIdenticalToAnother() {
        UsageLimit ten = spectrum(10);
        UsageLimit twenty = spectrum(20);
        UsageLimit disabling = service.createUsageLimit(CLUSTER, "spectrum", "data-scanned", 10, null, "disable",
                Map.of());

        AwsException byAmount = assertThrows(AwsException.class,
                () -> service.modifyUsageLimit(twenty.getUsageLimitId(), 10L, null));
        assertEquals("InvalidUsageLimit", byAmount.getErrorCode());
        assertEquals(400, byAmount.getHttpStatus());
        assertEquals("InvalidUsageLimit", errorCode(() -> service.modifyUsageLimit(disabling.getUsageLimitId(),
                null, "log")));
        assertEquals(20, describe(twenty.getUsageLimitId(), null, null).getFirst().getAmount());
        assertEquals("disable", describe(disabling.getUsageLimitId(), null, null).getFirst().getBreachAction());

        assertEquals(10, service.modifyUsageLimit(ten.getUsageLimitId(), 10L, "log").getAmount());
        assertEquals(30, service.modifyUsageLimit(twenty.getUsageLimitId(), 30L, null).getAmount());
    }

    @Test
    void modifyAndTaggingDropTheLimitWhenTheClusterIsDeletedBetweenTheReadAndTheWrite() {
        UsageLimit modified = spectrum(10);
        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER))
                .thenReturn(Optional.of(REGION), Optional.of(REGION), Optional.empty());

        assertEquals("UsageLimitNotFound", errorCode(() -> service.modifyUsageLimit(modified.getUsageLimitId(),
                25L, null)));
        assertTrue(store.scan(key -> true).isEmpty());

        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER)).thenReturn(Optional.of(REGION));
        UsageLimit tagged = spectrum(10);
        when(redshift.clusterRegion(ACCOUNT_ID, CLUSTER)).thenReturn(Optional.of(REGION), Optional.empty());

        assertEquals("ResourceNotFoundFault", errorCode(() -> service.replaceTags(tagged.getUsageLimitId(),
                Map.of("team", "data"))));
        assertTrue(store.scan(key -> true).isEmpty());
    }

    @Test
    void theTagStoreReadsAndReplacesTheTagsOfALimit() {
        UsageLimit created = service.createUsageLimit(CLUSTER, "spectrum", "data-scanned", 10, null, null,
                Map.of("team", "data"));
        String id = created.getUsageLimitId();

        assertEquals(Map.of("team", "data"), service.tags(id));
        service.replaceTags(id, Map.of("stage", "prod"));

        assertEquals(Map.of("stage", "prod"), service.tags(id));
        assertEquals(Map.of(id, Map.of("stage", "prod")), service.tagsById());
        assertEquals(Map.of("stage", "prod"), service.storedTags(ACCOUNT_ID, REGION, id));
        assertNull(service.storedTags(ACCOUNT_ID, REGION, "absent"));
        assertEquals(10, describe(id, null, null).getFirst().getAmount());
        AwsException missing = assertThrows(AwsException.class, () -> service.tags("absent"));
        assertEquals("ResourceNotFoundFault", missing.getErrorCode());
        assertEquals("ResourceNotFoundFault", errorCode(() -> service.replaceTags("absent", Map.of())));
    }

    private static List<String> ids(List<UsageLimit> limits) {
        return limits.stream().map(UsageLimit::getUsageLimitId).toList();
    }
}

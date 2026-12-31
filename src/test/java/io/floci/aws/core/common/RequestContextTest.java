package io.floci.aws.core.common;

import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequestContextTest {

    @Test
    void asAccountRunsAsTheAccountAndRestoresTheRequestsOwnAfterAThrowToo() {
        RequestContext context = new RequestContext();
        context.setAccountId("111111111111");

        assertEquals("222222222222", context.asAccount("222222222222", context::getAccountId));
        assertEquals("111111111111", context.getAccountId());
        assertThrows(IllegalStateException.class, () -> context.asAccount("222222222222", () -> {
            throw new IllegalStateException("refused");
        }));
        assertEquals("111111111111", context.getAccountId());
    }

    /**
     * The keys a forwarded call carries are those IAM decided the request on with one value for every resource of it:
     * one some resources were decided on and others not is carried by none, and none were decided before any.
     */
    @Test
    void theKeysAForwardedCallCarriesAreThoseEveryResourceOfTheRequestWasDecidedOn() {
        RequestContext context = new RequestContext();
        assertEquals(Map.of(), context.getForwardedConnectionKeys());

        context.decidedOnForwardedConnectionKeys(Map.of("aws:SourceIp", List.of("203.0.113.9")));
        context.decidedOnForwardedConnectionKeys(Map.of("aws:SourceIp", List.of("203.0.113.9")));
        assertEquals(Map.of("aws:SourceIp", List.of("203.0.113.9")), context.getForwardedConnectionKeys());

        context.decidedOnForwardedConnectionKeys(Map.of());
        assertEquals(Map.of(), context.getForwardedConnectionKeys());
        context.decidedOnForwardedConnectionKeys(Map.of("aws:SourceIp", List.of("203.0.113.9")));
        assertEquals(Map.of(), context.getForwardedConnectionKeys());
    }

    /**
     * Once the request's own resources are decided the keys stay as they were decided on: a check of what else the
     * request needs, decided on a connection without the address, takes it from no forwarded call.
     */
    @Test
    void theKeysSettledOnTheRequestsOwnResourcesAreNotNarrowedByItsLaterChecks() {
        RequestContext context = new RequestContext();
        context.decidedOnForwardedConnectionKeys(Map.of("aws:SourceIp", List.of("203.0.113.9")));

        context.settleForwardedConnectionKeys();
        context.decidedOnForwardedConnectionKeys(Map.of());

        assertEquals(Map.of("aws:SourceIp", List.of("203.0.113.9")), context.getForwardedConnectionKeys());
        RequestContext undecided = new RequestContext();
        undecided.settleForwardedConnectionKeys();
        undecided.decidedOnForwardedConnectionKeys(Map.of("aws:SourceIp", List.of("203.0.113.9")));
        assertEquals(Map.of(), undecided.getForwardedConnectionKeys());
    }

    /** A check asked in another scope carries the keys its request was decided on, and the scope's own come back. */
    @Test
    void aCheckAskedLaterCarriesItsRequestsKeysAndRestoresTheScopesAfterAThrowToo() {
        RequestContext context = new RequestContext();
        Map<String, List<String>> decided = Map.of("aws:SourceIp", List.of("203.0.113.9"));

        assertEquals(decided, context.callWithForwardedConnectionKeys(decided, context::getForwardedConnectionKeys));
        assertEquals(Map.of(), context.getForwardedConnectionKeys());
        assertThrows(IllegalStateException.class, () -> context.callWithForwardedConnectionKeys(decided, () -> {
            throw new IllegalStateException("refused");
        }));
        assertEquals(Map.of(), context.getForwardedConnectionKeys());
    }

    private static final RegionResolver COMMERCIAL_DEPLOYMENT = new RegionResolver("us-east-1", PartitionMatrix.ACCOUNT);

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void applyRegionSetsTheRegionAndItsPartitionTogether(PartitionCase partitionCase) {
        RequestContext context = new RequestContext();

        context.applyRegion(partitionCase.region(), COMMERCIAL_DEPLOYMENT);

        assertEquals(partitionCase.region(), context.getRegion());
        assertEquals(partitionCase.partition(), context.getPartition());
    }

    @Test
    void applyRegionReplacesThePartitionOfTheRegionThatWasThere() {
        RequestContext context = new RequestContext();
        context.applyRegion("cn-north-1", COMMERCIAL_DEPLOYMENT);

        context.applyRegion("us-gov-west-1", COMMERCIAL_DEPLOYMENT);

        assertEquals("us-gov-west-1", context.getRegion());
        assertEquals("aws-us-gov", context.getPartition());
    }

    /** As {@link RegionResolver#partitionForRegion} scopes a request: no Region, or one no partition has, is local. */
    @ParameterizedTest
    @NullAndEmptySource
    void applyRegionWithoutARegionTakesTheDeploymentsPartition(String region) {
        RequestContext context = new RequestContext();

        context.applyRegion(region, new RegionResolver("cn-north-1", PartitionMatrix.ACCOUNT));

        assertEquals(region, context.getRegion());
        assertEquals("aws-cn", context.getPartition());
    }

    @Test
    void applyRegionWithARegionNoPartitionHasTakesTheDeploymentsPartition() {
        RequestContext context = new RequestContext();

        context.applyRegion("xx-nowhere-9", new RegionResolver("us-gov-west-1", PartitionMatrix.ACCOUNT));

        assertEquals("xx-nowhere-9", context.getRegion());
        assertEquals("aws-us-gov", context.getPartition());
    }

    @Test
    void setRegionAloneLeavesThePartitionUntouched() {
        RequestContext context = new RequestContext();

        context.setRegion("cn-north-1");

        assertNull(context.getPartition());
    }
}

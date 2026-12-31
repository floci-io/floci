package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.opensearch.model.ReservedInstance;
import io.floci.aws.services.opensearch.model.ReservedInstanceOffering;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenSearchReservedInstanceServiceTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final int ONE_YEAR = 31_536_000;
    private static final int THREE_YEARS = 94_608_000;
    private static final Instant START = Instant.parse("2026-12-30T10:00:00Z");

    private final ManualClock clock = new ManualClock(START);
    private OpenSearchReservedInstanceService service;

    @BeforeEach
    void setUp() {
        service = new OpenSearchReservedInstanceService(new InMemoryStorageFactory(ACCOUNT),
                new RegionResolver(REGION, ACCOUNT), clock);
    }

    @Test
    void everyInstanceTypeIsOfferedForBothTermsWithEachPaymentOption() {
        List<ReservedInstanceOffering> offerings = offerings(REGION);
        assertEquals(36, offerings.size());
        assertEquals(36, offerings.stream().map(ReservedInstanceOffering::id).distinct().count());
        Set<String> types = offerings.stream().map(ReservedInstanceOffering::instanceType)
                .collect(Collectors.toSet());
        assertEquals(6, types.size());
        for (String type : types) {
            assertNotNull(OpenSearchInstanceTypes.specOf(type), type);
            for (int duration : new int[]{ONE_YEAR, THREE_YEARS}) {
                assertEquals(Set.of(ReservedInstanceOffering.NO_UPFRONT, ReservedInstanceOffering.PARTIAL_UPFRONT,
                        ReservedInstanceOffering.ALL_UPFRONT), offerings.stream()
                        .filter(offering -> offering.instanceType().equals(type) && offering.duration() == duration)
                        .map(ReservedInstanceOffering::paymentOption).collect(Collectors.toSet()));
            }
        }
    }

    @Test
    void aPaymentOptionDecidesWhatIsPaidUpfrontAndWhatByTheHour() {
        ReservedInstanceOffering noUpfront = offering("m5.large.search", ONE_YEAR, ReservedInstanceOffering.NO_UPFRONT);
        assertEquals(0.0, noUpfront.fixedPrice());
        assertEquals(0.098, noUpfront.hourlyCharge());
        ReservedInstanceOffering partial = offering("m5.large.search", ONE_YEAR,
                ReservedInstanceOffering.PARTIAL_UPFRONT);
        assertEquals(417.0, partial.fixedPrice());
        assertEquals(0.048, partial.hourlyCharge());
        ReservedInstanceOffering allUpfront = offering("m5.large.search", THREE_YEARS,
                ReservedInstanceOffering.ALL_UPFRONT);
        assertEquals(1791.0, allUpfront.fixedPrice());
        assertEquals(0.0, allUpfront.hourlyCharge());
    }

    @Test
    void anOfferingKeepsItsIdAndHasAnotherOneInAnotherRegion() {
        ReservedInstanceOffering first = offerings(REGION).get(0);
        assertEquals(first, offerings(REGION).get(0));
        assertEquals(first.id(), UUID.fromString(first.id()).toString());
        ReservedInstanceOffering elsewhere = offerings(OTHER_REGION).get(0);
        assertEquals(first.instanceType(), elsewhere.instanceType());
        assertNotEquals(first.id(), elsewhere.id());

        assertEquals(List.of(first), service.offerings(first.id(), null, null, REGION).items());
        assertNotFound(() -> service.offerings(first.id(), null, null, OTHER_REGION));
        assertNotFound(() -> service.offerings(UUID.randomUUID().toString(), null, null, REGION));
    }

    @Test
    void thePagesOfTheOfferingsFollowOneAnother() {
        List<ReservedInstanceOffering> paged = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            PaginatedResult<ReservedInstanceOffering> page = service.offerings(null, 10, token, REGION);
            paged.addAll(page.items());
            token = page.nextToken();
            pages++;
        } while (token != null);
        assertEquals(4, pages);
        assertEquals(offerings(REGION), paged);

        String first = service.offerings(null, 10, null, REGION).nextToken();
        assertInvalid(() -> service.offerings(null, 10, first, OTHER_REGION));
        assertInvalid(() -> service.reservations(null, 10, first, REGION));
        assertInvalid(() -> service.offerings(null, 10, "not-a-token", REGION));
        assertInvalid(() -> service.offerings(null, -1, null, REGION));
    }

    @Test
    void aPurchaseKeepsTheOfferingAndCountsOneInstanceByDefault() {
        ReservedInstanceOffering offering = offering("r5.large.search", THREE_YEARS,
                ReservedInstanceOffering.PARTIAL_UPFRONT);
        ReservedInstance single = service.purchase(offering.id(), "single", null, REGION);
        clock.advance(Duration.ofSeconds(1));
        ReservedInstance triple = service.purchase(offering.id(), "triple", 3, REGION);

        assertEquals(1, single.instanceCount());
        assertEquals(3, triple.instanceCount());
        assertEquals(offering, triple.offering());
        assertEquals(START.toEpochMilli(), single.startTime());
        assertNotEquals(single.id(), triple.id());
        assertEquals(List.of(single, triple), service.reservations(null, null, null, REGION).items());
        assertEquals(List.of(triple), service.reservations(triple.id(), null, null, REGION).items());
    }

    @Test
    void anOfferingOfAnotherRegionOrOfNoneCannotBeBought() {
        assertNotFound(() -> service.purchase(UUID.randomUUID().toString(), "missing", 1, REGION));
        assertNotFound(() -> service.purchase(offerings(OTHER_REGION).get(0).id(), "elsewhere", 1, REGION));
        assertTrue(service.reservations(null, null, null, REGION).items().isEmpty());
    }

    @Test
    void aReservationNameIsTakenOnceInARegion() {
        service.purchase(offerings(REGION).get(0).id(), "my-reservation", 1, REGION);
        AwsException taken = assertThrows(AwsException.class,
                () -> service.purchase(offerings(REGION).get(1).id(), "my-reservation", 1, REGION));
        assertEquals("ResourceAlreadyExistsException", taken.getErrorCode());
        assertEquals(409, taken.getHttpStatus());

        ReservedInstance elsewhere = service.purchase(offerings(OTHER_REGION).get(0).id(), "my-reservation", 1,
                OTHER_REGION);
        assertEquals(List.of(elsewhere), service.reservations(null, null, null, OTHER_REGION).items());
        assertEquals(1, service.reservations(null, null, null, REGION).items().size());
        assertNotFound(() -> service.reservations(elsewhere.id(), null, null, REGION));
    }

    @Test
    void thePagesOfTheReservationsFollowOneAnother() {
        String offeringId = offerings(REGION).get(0).id();
        List<ReservedInstance> bought = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            bought.add(service.purchase(offeringId, "reservation-" + i, 1, REGION));
        }
        PaginatedResult<ReservedInstance> first = service.reservations(null, 2, null, REGION);
        assertEquals(2, first.items().size());
        PaginatedResult<ReservedInstance> second = service.reservations(null, 2, first.nextToken(), REGION);
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
        List<ReservedInstance> paged = new ArrayList<>(first.items());
        paged.addAll(second.items());
        assertEquals(Set.copyOf(bought), Set.copyOf(paged));
        assertEquals(3, paged.size());
    }

    @Test
    void aReservationIsActiveUntilItsTermIsOver() {
        ReservedInstance reservation = service.purchase(
                offering("c5.large.search", ONE_YEAR, ReservedInstanceOffering.ALL_UPFRONT).id(), "one-year", 1,
                REGION);
        assertEquals(ReservedInstance.ACTIVE, service.stateOf(reservation));
        clock.advance(Duration.ofSeconds(ONE_YEAR - 1));
        assertEquals(ReservedInstance.ACTIVE, service.stateOf(reservation));
        clock.advance(Duration.ofSeconds(1));
        assertEquals(ReservedInstance.RETIRED, service.stateOf(reservation));
    }

    private List<ReservedInstanceOffering> offerings(String region) {
        PaginatedResult<ReservedInstanceOffering> page = service.offerings(null, null, null, region);
        assertNull(page.nextToken());
        return page.items();
    }

    private ReservedInstanceOffering offering(String instanceType, int duration, String paymentOption) {
        return offerings(REGION).stream().filter(offering -> offering.instanceType().equals(instanceType)
                && offering.duration() == duration && offering.paymentOption().equals(paymentOption))
                .findFirst().orElseThrow();
    }

    private static void assertNotFound(Executable call) {
        AwsException e = assertThrows(AwsException.class, call);
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(409, e.getHttpStatus());
    }

    private static void assertInvalid(Executable call) {
        AwsException e = assertThrows(AwsException.class, call);
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }
}

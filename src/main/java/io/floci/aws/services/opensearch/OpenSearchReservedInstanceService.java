package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.opensearch.model.ReservedInstance;
import io.floci.aws.services.opensearch.model.ReservedInstanceOffering;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * Reserved Instances: the offerings of a Region and the reservations an account bought of them. A reservation is a
 * billing discount, so no domain depends on one, and it is active from its purchase until its term is over.
 */
@ApplicationScoped
public class OpenSearchReservedInstanceService {

    private static final int ONE_YEAR = 31_536_000;
    private static final int THREE_YEARS = 94_608_000;

    /**
     * What one instance costs for a term: its hourly rate with no upfront fee, its fee and hourly rate with a partial
     * one, and its fee when all is paid upfront.
     */
    private record Term(double noUpfrontHourly, double partialUpfrontFee, double partialUpfrontHourly,
                        double allUpfrontFee) {
    }

    private record Prices(String instanceType, Term oneYear, Term threeYears) {
    }

    /** The us-east-1 prices of the AWS Price List for AmazonES as published on 2026-12-10, used in every Region. */
    private static final List<Prices> PRICES = List.of(
            new Prices("m5.large.search", new Term(0.098, 417, 0.048, 809), new Term(0.074, 933, 0.036, 1791)),
            new Prices("m5.xlarge.search", new Term(0.195, 830, 0.095, 1611), new Term(0.147, 1859, 0.071, 3570)),
            new Prices("r5.large.search", new Term(0.128, 546, 0.062, 1059), new Term(0.097, 1222, 0.047, 2346)),
            new Prices("r5.xlarge.search", new Term(0.257, 1092, 0.125, 2118), new Term(0.193, 2444, 0.093, 4693)),
            new Prices("c5.large.search", new Term(0.086, 367, 0.042, 712), new Term(0.065, 821, 0.031, 1577)),
            new Prices("c5.xlarge.search", new Term(0.173, 737, 0.084, 1429), new Term(0.131, 1649, 0.063, 3166)));

    private final AccountAwareStorageBackend<ReservedInstance> reservations;
    private final RegionResolver regionResolver;
    private final Clock clock;

    @Inject
    public OpenSearchReservedInstanceService(StorageFactory storageFactory, RegionResolver regionResolver,
                                             Clock clock) {
        this.reservations = storageFactory.create("opensearch", "opensearch-reserved-instances.json",
                new TypeReference<Map<String, ReservedInstance>>() {});
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    /** The offerings of a Region, or the one {@code offeringId} names. Their IDs differ from Region to Region. */
    public PaginatedResult<ReservedInstanceOffering> offerings(String offeringId, Integer maxResults,
                                                               String nextToken, String region) {
        List<ReservedInstanceOffering> all = offeringsOf(region);
        if (offeringId != null) {
            return new PaginatedResult<>(List.of(requireOffering(all, offeringId)), null);
        }
        PaginatedResult<Integer> page = OpenSearchPaging.page(IntStream.range(0, all.size()).boxed().toList(),
                "%04d"::formatted, maxResults, nextToken, "reserved-instance-offerings:" + region,
                OpenSearchReservedInstanceService::invalidToken);
        return new PaginatedResult<>(page.items().stream().map(all::get).toList(), page.nextToken());
    }

    /** Buys {@code instanceCount} instances of an offering, one when the request gives no count. */
    public synchronized ReservedInstance purchase(String offeringId, String reservationName, Integer instanceCount,
                                                  String region) {
        ReservedInstanceOffering offering = requireOffering(offeringsOf(region), offeringId);
        String accountId = regionResolver.getAccountId();
        if (list(accountId, region).stream().anyMatch(reservation -> reservation.name().equals(reservationName))) {
            throw new AwsException("ResourceAlreadyExistsException",
                    "A reservation named " + reservationName + " already exists.", 409);
        }
        ReservedInstance reservation = new ReservedInstance(UUID.randomUUID().toString(), reservationName, offering,
                instanceCount == null ? 1 : instanceCount, clock.millis());
        reservations.putForAccount(accountId, key(region, reservation.id()), reservation);
        return reservation;
    }

    /** The reservations of the caller's account in a Region, oldest first, or the one {@code reservationId} names. */
    public PaginatedResult<ReservedInstance> reservations(String reservationId, Integer maxResults, String nextToken,
                                                          String region) {
        String accountId = regionResolver.getAccountId();
        if (reservationId != null) {
            return new PaginatedResult<>(List.of(reservations.getForAccount(accountId, key(region, reservationId))
                    .orElseThrow(() -> notFound("Reserved instance " + reservationId + " does not exist."))), null);
        }
        return OpenSearchPaging.page(list(accountId, region), reservation -> "%013d:%s".formatted(
                reservation.startTime(), reservation.id()), maxResults, nextToken,
                "reserved-instances:" + accountId + ":" + region, OpenSearchReservedInstanceService::invalidToken);
    }

    /** The state of a reservation now. */
    public String stateOf(ReservedInstance reservation) {
        return reservation.stateAt(clock.millis());
    }

    private List<ReservedInstance> list(String accountId, String region) {
        return reservations.scanForAccount(accountId, key -> key.startsWith(region + "::")).stream()
                .sorted(Comparator.comparingLong(ReservedInstance::startTime).thenComparing(ReservedInstance::id))
                .toList();
    }

    private static ReservedInstanceOffering requireOffering(List<ReservedInstanceOffering> offerings, String id) {
        return offerings.stream().filter(offering -> offering.id().equals(id)).findFirst()
                .orElseThrow(() -> notFound("Reserved instance offering " + id + " does not exist."));
    }

    private static List<ReservedInstanceOffering> offeringsOf(String region) {
        List<ReservedInstanceOffering> offerings = new ArrayList<>();
        for (Prices prices : PRICES) {
            offerings.addAll(offeringsOf(region, prices.instanceType(), ONE_YEAR, prices.oneYear()));
            offerings.addAll(offeringsOf(region, prices.instanceType(), THREE_YEARS, prices.threeYears()));
        }
        return offerings;
    }

    private static List<ReservedInstanceOffering> offeringsOf(String region, String instanceType, int duration,
                                                              Term term) {
        return List.of(
                offering(region, instanceType, duration, 0, ReservedInstanceOffering.NO_UPFRONT,
                        term.noUpfrontHourly()),
                offering(region, instanceType, duration, term.partialUpfrontFee(),
                        ReservedInstanceOffering.PARTIAL_UPFRONT, term.partialUpfrontHourly()),
                offering(region, instanceType, duration, term.allUpfrontFee(), ReservedInstanceOffering.ALL_UPFRONT,
                        0));
    }

    /** An offering keeps its ID for as long as Floci lists it, so a script can name one it read before a restart. */
    private static ReservedInstanceOffering offering(String region, String instanceType, int duration,
                                                     double fixedPrice, String paymentOption, double hourlyCharge) {
        String name = String.join("/", region, instanceType, String.valueOf(duration), paymentOption);
        return new ReservedInstanceOffering(UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString(),
                instanceType, duration, fixedPrice, paymentOption, hourlyCharge);
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }

    /** The model gives {@code ResourceNotFoundException} the status 409 in this service. */
    private static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 409);
    }

    private static AwsException invalidToken(String token) {
        return new AwsException("ValidationException", "Pagination token provided is invalid", 400);
    }
}

package io.floci.aws.services.bcmpricingcalculator;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bcmpricingcalculator.BcmPricingCalculatorService.Period;
import io.floci.aws.services.bcmpricingcalculator.BcmPricingCalculatorService.UsageBatchResult;
import io.floci.aws.services.bcmpricingcalculator.BcmPricingCalculatorService.UsageError;
import io.floci.aws.services.bcmpricingcalculator.BcmPricingCalculatorService.UsageInput;
import io.floci.aws.services.bcmpricingcalculator.BcmPricingCalculatorService.UsageUpdate;
import io.floci.aws.services.bcmpricingcalculator.model.RateTypePreferences;
import io.floci.aws.services.bcmpricingcalculator.model.WorkloadEstimate;
import io.floci.aws.services.bcmpricingcalculator.model.WorkloadEstimateUsage;
import io.floci.aws.services.pricing.PricingService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BcmPricingCalculatorServiceTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:bcm-pricing-calculator::" + ACCOUNT + ":workload-estimate/";
    private static final Period ANY_TIME = new Period(null, null);
    private static final String UNPRICED = "No matching usage found for the provided ServiceCode, UsageType, and "
            + "Operation. Check your inputs and try again.";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final PricingService pricing = mock(PricingService.class);
    private final MutableClock clock = new MutableClock();
    private final BcmPricingCalculatorService service = new BcmPricingCalculatorService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), pricing, mapper, clock);

    @BeforeEach
    void priceEc2AtHalfADollar() {
        ObjectNode priced = mapper.createObjectNode();
        priced.putArray("PriceList").add("""
                {"product":{"attributes":{"location":"US East (N. Virginia)","regionCode":"us-east-1"}},
                 "terms":{"OnDemand":{"t":{"priceDimensions":{"d":{"unit":"Hrs","pricePerUnit":{"USD":"0.5"}}}}}}}
                """);
        ObjectNode none = mapper.createObjectNode();
        none.putArray("PriceList");
        when(pricing.getProducts(eq("AmazonEC2"), any(), any(), any(), anyInt())).thenReturn(priced);
        when(pricing.getProducts(eq("AmazonS3"), any(), any(), any(), anyInt())).thenReturn(none);
        when(pricing.getProducts(eq("Unknown"), any(), any(), any(), anyInt()))
                .thenThrow(new AwsException("InvalidParameterException", "Invalid ServiceCode: Unknown", 400));
    }

    @Test
    void anEstimateIsKeptThirteenMonthsUnlessItsExpirationMoves() {
        WorkloadEstimate estimate = create("first");
        assertEquals("2027-02-01", estimate.getExpiresAt().toString().substring(0, 10));

        Instant moved = Instant.parse("2026-06-01T00:00:00Z");
        assertEquals("first", service.update(estimate.getId(), null, moved).getName());
        assertEquals("second", service.update(estimate.getId(), "second", null).getName());
        assertEquals(moved, service.get(estimate.getId()).getExpiresAt());
        assertRefused("ResourceNotFoundException", 404,
                () -> service.update(UUID.randomUUID().toString(), "third", null));
    }

    @Test
    void aRenamedEstimateIsStillTheOneItsTokenCreated() {
        String id = service.create("first", "token", null, Map.of()).getId();
        service.update(id, "second", null);

        assertEquals(id, service.create("first", "token", null, Map.of()).getId());
        assertRefused("ConflictException", 400, () -> service.create("second", "token", null, Map.of()));
    }

    @Test
    void estimatesAreListedLatestFirstByPageAndFilter() {
        create("web-one");
        Instant between = clock.instant();
        create("web-two");
        create("batch");

        assertEquals(List.of("batch", "web-two", "web-one"), names(ANY_TIME, List.of()));
        assertEquals(List.of("web-two", "web-one"), names(ANY_TIME, List.of(filter("NAME", "STARTS_WITH", "web-"))));
        assertEquals(List.of("batch", "web-one"), names(ANY_TIME, List.of(filter("NAME", null, "web-one", "batch"))));
        assertEquals(List.of("web-two"), names(ANY_TIME, List.of(filter("NAME", "CONTAINS", "two"),
                filter("STATUS", "EQUALS", "VALID"))));
        assertEquals(List.of(), names(ANY_TIME, List.of(filter("STATUS", "EQUALS", "INVALID"))));
        assertEquals(List.of("web-one"), names(new Period(null, between), List.of()));
        assertEquals(List.of("batch", "web-two"), names(new Period(between, null), List.of()));

        PaginatedResult<WorkloadEstimate> page = service.list(ANY_TIME, ANY_TIME, List.of(), 2, null);
        assertEquals(List.of("batch", "web-two"), page.items().stream().map(WorkloadEstimate::getName).toList());
        PaginatedResult<WorkloadEstimate> last = service.list(ANY_TIME, ANY_TIME, List.of(), 2, page.nextToken());
        assertEquals(List.of("web-one"), last.items().stream().map(WorkloadEstimate::getName).toList());
        assertNull(last.nextToken());
        assertRefused("ValidationException", 400, () -> service.list(ANY_TIME, ANY_TIME,
                List.of(filter("STATUS", null, "VALID")), 2, page.nextToken()));
    }

    @Test
    void usageIsRepricedByItsAmountAndTheTotalFollows() {
        String id = create("usage").getId();
        Instant rates = service.get(id).getRateTimestamp();
        UsageBatchResult created = service.batchCreateUsage(id, List.of(usage("a", "AmazonEC2", 10),
                usage("b", "AmazonEC2", 2), usage("c", "AmazonS3", 1), usage("d", "Unknown", 1)));
        assertEquals(List.of(new UsageError("c", "BAD_REQUEST", UNPRICED),
                new UsageError("d", "BAD_REQUEST", UNPRICED)), created.errors());
        assertEquals("us-east-1", created.items().getFirst().getLocation());
        assertEquals(6.0, service.get(id).getTotalCost());

        String first = created.items().get(0).getId();
        String second = created.items().get(1).getId();
        String unknown = UUID.randomUUID().toString();
        UsageBatchResult updated = service.batchUpdateUsage(id, List.of(new UsageUpdate(first, null, 20.0),
                new UsageUpdate(second, "web", null), new UsageUpdate(unknown, null, 1.0),
                new UsageUpdate(second, "batch", -1.0)));
        assertEquals(List.of(first, second), updated.items().stream().map(WorkloadEstimateUsage::getId).toList());
        assertEquals(List.of("NOT_FOUND", "BAD_REQUEST"),
                updated.errors().stream().map(UsageError::errorCode).toList());
        assertEquals(10.0, updated.items().get(0).getCost());
        assertEquals(1.0, updated.items().get(1).getCost());
        assertEquals("web", updated.items().get(1).getGroup());
        assertEquals(11.0, service.get(id).getTotalCost());

        assertEquals(List.of(unknown), service.batchDeleteUsage(id, List.of(first, unknown)).stream()
                .map(UsageError::entry).toList());
        assertEquals(1.0, service.get(id).getTotalCost());
        assertEquals(List.of(second), service.listUsage(id, List.of(), null, null).items().stream()
                .map(WorkloadEstimateUsage::getId).toList());
        assertEquals(rates, service.get(id).getRateTimestamp());
    }

    @Test
    void usageIsListedByPageAndByEachAttribute() {
        String id = create("listed").getId();
        String other = create("other").getId();
        service.batchCreateUsage(id, List.of(
                new UsageInput("AmazonEC2", "BoxUsage", "RunInstances", "a", ACCOUNT, "web", 1,
                        Map.of("serviceCode", "AmazonS3", "location", "eu-west-1")),
                usage("b", "AmazonEC2", 1)));
        for (ListFilter one : List.of(filter("USAGE_GROUP", null, "web"), filter("OPERATION", "STARTS_WITH", "Run"),
                filter("HISTORICAL_SERVICE_CODE", null, "AmazonS3"),
                filter("HISTORICAL_LOCATION", "CONTAINS", "west"))) {
            assertEquals(List.of("a"), keys(service.listUsage(id, List.of(one), null, null)), one.name());
        }
        for (ListFilter none : List.of(filter("HISTORICAL_OPERATION", null, "RunInstances"),
                filter("LOCATION", null, "eu-west-1"), filter("USAGE_TYPE", null, "Box"))) {
            assertEquals(List.of(), keys(service.listUsage(id, List.of(none), null, null)), none.name());
        }
        assertEquals(List.of("a", "b"), keys(service.listUsage(id, List.of(filter("SERVICE_CODE", null, "AmazonEC2"),
                filter("USAGE_ACCOUNT_ID", null, ACCOUNT)), null, null)));

        PaginatedResult<WorkloadEstimateUsage> page = service.listUsage(id, List.of(), 1, null);
        assertEquals(List.of("a"), keys(page));
        assertEquals(List.of("b"), keys(service.listUsage(id, List.of(), 1, page.nextToken())));
        assertRefused("ValidationException", 400, () -> service.listUsage(other, List.of(), 1, page.nextToken()));

        service.delete(id);
        assertRefused("ResourceNotFoundException", 404, () -> service.listUsage(id, List.of(), null, null));
    }

    @Test
    void preferencesKeepTheSelectionsAnUpdateLeavesOut() {
        assertEquals(new RateTypePreferences(null, List.of("BEFORE_DISCOUNTS"), null), service.preferences());
        service.updatePreferences(new RateTypePreferences(List.of("AFTER_DISCOUNTS"), null, null));
        service.updatePreferences(new RateTypePreferences(null, null, List.of("AFTER_DISCOUNTS_AND_COMMITMENTS")));
        assertEquals(new RateTypePreferences(List.of("AFTER_DISCOUNTS"), List.of("BEFORE_DISCOUNTS"),
                List.of("AFTER_DISCOUNTS_AND_COMMITMENTS")), service.preferences());
    }

    @Test
    void tagsAreAddedAndRemovedByTheEstimatesArn() {
        String arn = ARN + service.create("tagged", null, null, Map.of("env", "test")).getId();
        service.tag(arn, Map.of("env", "prod", "team", "blue"));
        service.untag(arn, List.of("env", "unknown"));
        assertEquals(Map.of("team", "blue"), service.tags(arn));
        assertEquals(Map.of("team", "blue"), service.storedTags(arn));

        AwsException system = assertThrows(AwsException.class, () -> service.tag(arn, Map.of("aws:x", "y")));
        assertEquals("ValidationException", system.getErrorCode());
        assertEquals("System tags cannot be added/updated by requester", system.getMessage());
        assertEquals(Map.of("team", "blue"), service.tags(arn));
        for (String missing : List.of(ARN + UUID.randomUUID(), arn.replace(ACCOUNT, "210987654321"),
                arn.replace("workload-estimate/", "bill-scenario/"))) {
            AwsException refused = assertThrows(AwsException.class, () -> service.tag(missing, Map.of("a", "b")));
            assertEquals("ResourceNotFoundException", refused.getErrorCode());
            assertEquals("Resource not found", refused.getMessage());
        }
        assertTrue(service.storedTags(arn.replace(ACCOUNT, "210987654321")).isEmpty());
    }

    private WorkloadEstimate create(String name) {
        return service.create(name, null, null, Map.of());
    }

    private List<String> names(Period created, List<ListFilter> filters) {
        return service.list(created, ANY_TIME, filters, null, null).items().stream()
                .map(WorkloadEstimate::getName).toList();
    }

    private static List<String> keys(PaginatedResult<WorkloadEstimateUsage> page) {
        return page.items().stream().map(WorkloadEstimateUsage::getKey).toList();
    }

    private static UsageInput usage(String key, String serviceCode, double amount) {
        return new UsageInput(serviceCode, "BoxUsage", "", key, ACCOUNT, null, amount, null);
    }

    private static ListFilter filter(String name, String matchOption, String... values) {
        return new ListFilter(name, List.of(values), matchOption);
    }

    private static void assertRefused(String code, int status, Runnable action) {
        AwsException error = assertThrows(AwsException.class, action::run);
        assertEquals(code, error.getErrorCode());
        assertEquals(status, error.getHttpStatus());
    }
}

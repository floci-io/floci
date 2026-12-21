package io.floci.aws.services.ce;

import io.floci.aws.services.pricing.PricingService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PricingRateLookupTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final PricingService pricing = mock(PricingService.class);
    private final PricingRateLookup lookup = new PricingRateLookup(pricing);

    /** The rates come from every product of the Region, read in one walk rather than page by page. */
    @Test
    void ratesComeFromEveryProduct() {
        handsOver(item("BoxUsage:t3.micro", "0.0104"), item("BoxUsage:m5.large", "0.096"));

        Map<String, Double> rates = lookup.ratesFor("AmazonEC2", "us-east-1", "RunInstances");

        assertEquals(Map.of("BoxUsage:t3.micro", 0.0104, "BoxUsage:m5.large", 0.096), rates);
        verify(pricing, never()).getProducts(any(), any(), any(), any(), any());
    }

    /**
     * A usage type's rate is its product's for the line's operation, as AWS lists one product per operating system
     * under the same usage type; the highest of them when none is for the operation.
     */
    @Test
    void aUsageTypesRateIsItsProductsForTheOperation() {
        handsOver(item("BoxUsage:t3.micro", "RunInstances:0002", "0.0196"),
                item("BoxUsage:t3.micro", "RunInstances", "0.0104"));

        assertEquals(Map.of("BoxUsage:t3.micro", 0.0104), lookup.ratesFor("AmazonEC2", "us-east-1", "RunInstances"));
        assertEquals(Map.of("BoxUsage:t3.micro", 0.0196),
                lookup.ratesFor("AmazonEC2", "us-east-1", "RunInstances:0010"));
        assertEquals(Map.of("BoxUsage:t3.micro", 0.0196), lookup.ratesFor("AmazonEC2", "us-east-1", null));
    }

    /** The snapshot is read again on every request, so its rates are too. */
    @Test
    void ratesFromTheSnapshotAreReadEachTime() {
        handsOver(item("BoxUsage:t3.micro", "0.0104"));

        lookup.ratesFor("AmazonEC2", "us-east-1", "RunInstances");
        lookup.ratesFor("AmazonEC2", "us-east-1", "RunInstances");

        verify(pricing, times(2)).eachProduct(eq("AmazonEC2"), anyList(), any());
    }

    /** Rates read from a version of AWS's price list are kept until AWS publishes another. */
    @Test
    void ratesFromAVersionAreKeptUntilTheVersionChanges() {
        handsOver(item("BoxUsage:t3.micro", "0.0104"));
        when(pricing.productsVersion(eq("AmazonEC2"), anyList())).thenReturn("v1", "v1", "v2");

        Map<String, Double> first = lookup.ratesFor("AmazonEC2", "us-east-1", "RunInstances");
        Map<String, Double> again = lookup.ratesFor("AmazonEC2", "us-east-1", "RunInstances");
        verify(pricing, times(1)).eachProduct(eq("AmazonEC2"), anyList(), any());

        lookup.ratesFor("AmazonEC2", "us-east-1", "RunInstances");
        verify(pricing, times(2)).eachProduct(eq("AmazonEC2"), anyList(), any());
        assertEquals(Map.of("BoxUsage:t3.micro", 0.0104), first);
        assertEquals(first, again);
    }

    private void handsOver(JsonNode... items) {
        doAnswer(call -> {
            List.of(items).forEach(call.<Consumer<JsonNode>>getArgument(2));
            return null;
        }).when(pricing).eachProduct(eq("AmazonEC2"), anyList(), any());
    }

    private ObjectNode item(String usageType, String usd) {
        return item(usageType, "RunInstances", usd);
    }

    private ObjectNode item(String usageType, String operation, String usd) {
        ObjectNode item = mapper.createObjectNode();
        item.putObject("product").putObject("attributes").put("usagetype", usageType).put("operation", operation);
        item.putObject("terms").putObject("OnDemand").putObject("SKU.TERM").putObject("priceDimensions")
                .putObject("SKU.TERM.RATE").putObject("pricePerUnit").put("USD", usd);
        return item;
    }
}

package io.floci.aws.services.ce;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.pricing.PricingService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Looks up unit prices through {@link PricingService}: from the bundled snapshot, or from AWS's price list files when
 * {@code floci.services.pricing.aws-price-list} is on.
 * Used by {@link CostSynthesizer} to attach a USD rate to each
 * {@link io.floci.aws.core.common.UsageLine}.
 *
 * <p>Maps a {@code (serviceCode, regionCode, usageType, operation)} key to {@code USD per unit}. Callers keep the
 * rates of a {@code (serviceCode, regionCode, operation)} for the lifetime of the request. Rates read from a version
 * of AWS's price list are also kept across requests, until AWS publishes another version.
 */
@ApplicationScoped
public class PricingRateLookup {

    private static final Logger LOG = Logger.getLogger(PricingRateLookup.class);

    private final PricingService pricing;
    /**
     * The rates last read for each service and Region, by usage type and then operation, kept while the products they
     * came from keep their version.
     */
    private final Map<RatesKey, Rates> rates = new ConcurrentHashMap<>();
    private final Map<RatesKey, Object> reading = new ConcurrentHashMap<>();

    @Inject
    public PricingRateLookup(PricingService pricing) {
        this.pricing = pricing;
    }

    /**
     * Returns USD-per-unit for {@code usageType} under {@code (serviceCode, regionCode)}.
     * Returns {@code 0.0} when no matching offer exists in the snapshot.
     */
    public double rate(String serviceCode, String regionCode, String usageType) {
        return ratesFor(serviceCode, regionCode, null).getOrDefault(usageType, 0.0);
    }

    /**
     * Returns the full {@code usageType -> USD/unit} map for a (service, region) pair, read from every product. A
     * usage type's rate is the rate of its product for {@code operation}, which a usage line and a product both
     * name, and the highest rate of its products when none is for the operation or it is null.
     */
    public Map<String, Double> ratesFor(String serviceCode, String regionCode, String operation) {
        Map<String, Double> result = new HashMap<>();
        productRates(serviceCode, regionCode).forEach((usageType, byOperation) -> {
            Double exact = operation == null ? null : byOperation.get(operation);
            result.put(usageType, exact != null ? exact : Collections.max(byOperation.values()));
        });
        return result;
    }

    /**
     * The rates of the service's products in the Region, by usage type and then operation. Rates read from a version
     * of AWS's price list are kept until AWS publishes another.
     */
    private Map<String, Map<String, Double>> productRates(String serviceCode, String regionCode) {
        List<PricingService.FilterSpec> filters =
                List.of(new PricingService.FilterSpec("TERM_MATCH", "regionCode", regionCode));
        try {
            String version = pricing.productsVersion(serviceCode, filters);
            if (version == null) {
                return readRates(serviceCode, filters);
            }
            RatesKey key = new RatesKey(serviceCode, regionCode);
            synchronized (reading.computeIfAbsent(key, ignored -> new Object())) {
                Rates known = rates.get(key);
                if (known == null || !known.version().equals(version)) {
                    known = new Rates(version, readRates(serviceCode, filters));
                    rates.put(key, known);
                }
                return known.byUsageType();
            }
        } catch (Exception e) {
            LOG.warnv(e, "Pricing rate lookup failed for {0}/{1}", serviceCode, regionCode);
            return Map.of();
        }
    }

    private Map<String, Map<String, Double>> readRates(String serviceCode, List<PricingService.FilterSpec> filters) {
        Map<String, Map<String, Double>> result = new HashMap<>();
        pricing.eachProduct(serviceCode, filters, product -> addRate(serviceCode, product, result));
        return result;
    }

    private static void addRate(String serviceCode, JsonNode product, Map<String, Map<String, Double>> result) {
        String usageType = JsonNodes.asText(product.path("product").path("attributes").path("usagetype"), null);
        if (usageType == null || usageType.isEmpty()) {
            // Fallback for user-supplied snapshots that don't include
            // a usagetype attribute. The bundled fixtures populate it
            // directly, so this path applies only to externally provided
            // snapshots via FLOCI_SERVICES_PRICING_SNAPSHOT_PATH.
            usageType = synthesizeUsageType(product, serviceCode);
        }
        if (usageType == null) {
            return;
        }
        double rate = extractOnDemandRate(product.path("terms"));
        if (rate > 0) {
            String operation = JsonNodes.asText(product.path("product").path("attributes").path("operation"), "");
            result.computeIfAbsent(usageType, ignored -> new HashMap<>()).merge(operation, rate, Double::max);
        }
    }

    private record RatesKey(String serviceCode, String regionCode) {
    }

    private record Rates(String version, Map<String, Map<String, Double>> byUsageType) {
    }

    /**
     * Returns a synthesized usage-type key for a product offer that doesn't carry
     * the {@code usagetype} attribute. Compatibility-only fallback for incomplete
     * external snapshots; bundled fixtures populate {@code usagetype} directly,
     * and future enumerators should emit AWS-native usage types that match the
     * snapshot's real {@code usagetype} attribute rather than relying on this
     * synthesis path.
     */
    private static String synthesizeUsageType(JsonNode product, String serviceCode) {
        JsonNode attrs = product.path("product").path("attributes");
        return switch (serviceCode) {
            case "AmazonEC2" -> "BoxUsage:" + JsonNodes.asText(attrs.path("instanceType"), "");
            case "AmazonS3" -> "TimedStorage-" + JsonNodes.asText(attrs.path("volumeType"), "");
            case "AWSLambda" -> JsonNodes.asText(attrs.path("group"), "AWS-Lambda-Requests");
            default -> null;
        };
    }

    private static double extractOnDemandRate(JsonNode terms) {
        JsonNode onDemand = terms.path("OnDemand");
        if (!onDemand.isObject()) {
            return 0.0;
        }
        Iterator<Map.Entry<String, JsonNode>> termIter = onDemand.properties().iterator();
        while (termIter.hasNext()) {
            JsonNode dimensions = termIter.next().getValue().path("priceDimensions");
            if (!dimensions.isObject()) {
                continue;
            }
            Iterator<Map.Entry<String, JsonNode>> dimIter = dimensions.properties().iterator();
            while (dimIter.hasNext()) {
                JsonNode dim = dimIter.next().getValue();
                String usd = JsonNodes.asText(dim.path("pricePerUnit").path("USD"), "0");
                try {
                    double v = Double.parseDouble(usd);
                    if (v > 0) {
                        return v;
                    }
                } catch (NumberFormatException ignored) {
                    // skip malformed entries
                }
            }
        }
        return 0.0;
    }
}

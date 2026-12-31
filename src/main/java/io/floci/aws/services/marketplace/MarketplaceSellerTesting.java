package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The seller testing frameworks an assessment can be started for.
 *
 * <p>AWS doesn't call the product: it looks for a call the seller's account already made in the last 90 days, and for
 * metering that every metered dimension was sent and that no record of the last 24 hours names an undeclared one.
 * AWS doesn't publish its control IDs or error codes, so the ones here are Floci's own: a control is named after the
 * operation it looks for.
 */
@ApplicationScoped
public class MarketplaceSellerTesting {
    static final String PASS = "PASS";
    static final String FAIL = "FAIL";
    private static final String NOT_EXECUTED = "NOT_EXECUTED";
    private static final Duration LOOKBACK = Duration.ofDays(90);
    private static final Duration UNDECLARED_LOOKBACK = Duration.ofHours(24);

    enum Framework {
        SAAS_RESOLVE_CUSTOMER("SaaSResolveCustomerSellerTesting", "ResolveCustomer", false),
        SAAS_ENTITLEMENT("SaaSEntitlementSellerTesting", "GetEntitlements", false),
        SAAS_METERING("SaaSMeteringSellerTesting", "BatchMeterUsage", true),
        AMI_METERING("AMIMeteringSellerTesting", "MeterUsage", true),
        CONTAINER_CUSTOM_METERING("ContainerCustomMeteringSellerTesting", "MeterUsage", true),
        CONTAINER_HOURLY_METERING("ContainerHourlyMeteringSellerTesting", "RegisterUsage", false),
        SELF_ATTESTED("SelfAttestedSellerTesting", null, false);

        private final String id;
        private final String operation;
        private final boolean metering;

        Framework(String id, String operation, boolean metering) {
            this.id = id;
            this.operation = operation;
            this.metering = metering;
        }

        static Optional<Framework> of(String id) {
            for (Framework framework : values()) {
                if (framework.id.equals(id)) {
                    return Optional.of(framework);
                }
            }
            return Optional.empty();
        }

        String versionedId() {
            return id + "@1.0";
        }
    }

    private final ObjectMapper mapper;
    private final MarketplaceIntegrationCalls calls;

    @Inject
    public MarketplaceSellerTesting(ObjectMapper mapper, MarketplaceIntegrationCalls calls) {
        this.mapper = mapper;
        this.calls = calls;
    }

    /** The control results of the framework for the product, given the ones of its previous assessment, if any. */
    ArrayNode evaluate(Framework framework, JsonNode product, JsonNode controls, JsonNode previous, Instant now) {
        if (framework == Framework.SELF_ATTESTED) {
            return attested(controls, previous);
        }
        ArrayNode errors = mapper.createArrayNode();
        String productCode = MarketplaceProducts.productCode(product);
        if (framework.metering) {
            checkUsage(framework.operation, product, productCode, now, errors);
        } else if (calls.lastCall(framework.operation, productCode).filter(at -> within(at, now, LOOKBACK)).isEmpty()) {
            addError(errors, "CALL_NOT_FOUND", "No successful " + framework.operation
                    + " call was found for the product in the last 90 days.", "PRODUCT_CODE", productCode);
        }
        ArrayNode results = mapper.createArrayNode();
        ObjectNode result = results.addObject()
                .put("ControlId", framework.operation)
                .put("ControlAssessmentResult", errors.isEmpty() ? PASS : FAIL)
                .put("VerificationSource", "AWS_VERIFIED");
        if (!errors.isEmpty()) {
            result.set("Errors", errors);
        }
        return results;
    }

    /** A framework passes when it has a control result and each of them passed. */
    static String overall(ArrayNode results) {
        for (JsonNode result : results) {
            if (!PASS.equals(JsonNodes.asText(result.path("ControlAssessmentResult")))) {
                return FAIL;
            }
        }
        return results.isEmpty() ? FAIL : PASS;
    }

    private void checkUsage(String operation, JsonNode product, String productCode, Instant now, ArrayNode errors) {
        Map<String, JsonNode> dimensions = MarketplaceProducts.dimensions(product);
        Map<String, Instant> usage = calls.lastUsage(operation, productCode);
        boolean metered = false;
        for (Map.Entry<String, JsonNode> dimension : dimensions.entrySet()) {
            if (!MarketplaceProducts.hasType(dimension.getValue(), "ExternallyMetered")) {
                continue;
            }
            metered = true;
            Instant last = usage.get(dimension.getKey());
            if (last == null || !within(last, now, LOOKBACK)) {
                addError(errors, "DIMENSION_NOT_METERED", "No metering record was found for the dimension in the last "
                        + "90 days.", "DIMENSION_KEY", dimension.getKey());
            }
        }
        if (!metered) {
            addError(errors, "NO_METERED_DIMENSIONS", "The product has no ExternallyMetered dimension.",
                    "PRODUCT_CODE", productCode);
        }
        usage.forEach((key, last) -> {
            if (!dimensions.containsKey(key) && within(last, now, UNDECLARED_LOOKBACK)) {
                addError(errors, "UNDECLARED_DIMENSION", "A metering record of the last 24 hours names a dimension the "
                        + "product doesn't have.", "DIMENSION_KEY", key);
            }
        });
    }

    private ArrayNode attested(JsonNode controls, JsonNode previous) {
        Map<String, String> results = new LinkedHashMap<>();
        for (JsonNode control : previous) {
            results.put(JsonNodes.asText(control.path("ControlId")),
                    JsonNodes.asText(control.path("ControlAssessmentResult")));
        }
        for (JsonNode control : controls) {
            String id = JsonNodes.asText(control.path("ControlId"));
            if (control.hasNonNull("Input")) {
                results.put(id, attestedResult(control.path("Input")));
            } else {
                results.putIfAbsent(id, NOT_EXECUTED);
            }
        }
        ArrayNode out = mapper.createArrayNode();
        results.forEach((id, result) -> out.addObject()
                .put("ControlId", id)
                .put("ControlAssessmentResult", result)
                .put("VerificationSource", "SELF_ATTESTED"));
        return out;
    }

    private static String attestedResult(JsonNode input) {
        JsonNode value = input.isObject() ? input.path("ControlAssessmentResult") : input;
        String result = value.isString() ? JsonNodes.asText(value) : null;
        if (result == null || !Set.of(PASS, FAIL).contains(result)) {
            throw new AwsException("ValidationException",
                    "The input of a self-attested control must be PASS or FAIL.", 422);
        }
        return result;
    }

    private static boolean within(Instant at, Instant now, Duration window) {
        return !at.isBefore(now.minus(window));
    }

    private static void addError(ArrayNode errors, String code, String message, String scope, String value) {
        errors.addObject().put("Code", code).put("Message", message)
                .putArray("Scope").addObject().put("Name", scope).put("Value", value);
    }
}

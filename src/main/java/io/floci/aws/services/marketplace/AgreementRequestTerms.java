package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.Set;

final class AgreementRequestTerms {
    private static final Set<String> TYPES = Set.of(
            "legalTerm", "supportTerm", "renewalTerm", "usageBasedPricingTerm", "configurableUpfrontPricingTerm",
            "byolPricingTerm", "recurringPaymentTerm", "validityTerm", "paymentScheduleTerm", "freeTrialPricingTerm",
            "fixedUpfrontPricingTerm", "variablePaymentTerm", "netPaymentTerm", "discountPricingTerm", "commitmentTerm");

    private AgreementRequestTerms() {}

    static ArrayNode resolve(ObjectMapper mapper, JsonNode requested, JsonNode offer) {
        JsonNode details = offer == null ? mapper.createObjectNode() : offer.path("DetailsDocument");
        JsonNode offered = details.has("OfferTerms") ? details.path("OfferTerms") : details.path("Terms");
        // Catalog terms use Type, Id and Price. Keep existing camelCase terms and SDK unions intact.
        ArrayNode terms = mapper.createArrayNode();
        for (JsonNode term : offered) {
            terms.add(term.has("Type") ? ApiShapeConverter.convert(term, ApiShapeConverter.OMIT_NULL_PROPERTIES) : term);
        }
        ArrayNode result = mapper.createArrayNode();
        for (JsonNode term : requested) {
            JsonNode resolved = resolveTerm(mapper, term, terms);
            result.add(resolved);
        }
        return result;
    }

    private static JsonNode resolveTerm(ObjectMapper mapper, JsonNode term, JsonNode terms) {
        JsonNode config = term.path("configuration");
        for (JsonNode offered : terms) {
            String type = JsonNodes.asText(offered.path("type"), "");
            String key = type.isEmpty() ? offered.propertyNames().stream().findFirst().orElse("")
                    : ApiShapeConverter.lowerFirst(type);
            JsonNode detail = type.isEmpty() ? offered.path(key) : offered;
            if (TYPES.contains(key) && term.hasNonNull("id") && term.get("id").equals(detail.get("id"))) {
                ObjectNode value = (ObjectNode) detail.deepCopy();
                if (config.hasNonNull(key + "Configuration")) {
                    value.set("configuration", config.get(key + "Configuration"));
                }
                return mapper.createObjectNode().set(key, value);
            }
        }
        for (String key : TYPES) {
            if (config.hasNonNull(key + "Configuration")) {
                ObjectNode value = mapper.createObjectNode().set("id", term.get("id"));
                value.set("configuration", config.get(key + "Configuration"));
                return mapper.createObjectNode().set(key, value);
            }
        }
        return term;
    }

    // Only quote a complete, single-currency upfront price. Unknown pricing is not free.
    static Optional<ObjectNode> quote(ObjectMapper mapper, ArrayNode terms) {
        BigDecimal total = BigDecimal.ZERO;
        String currency = null;
        for (JsonNode term : terms) {
            if (term.has("legalTerm") || term.has("supportTerm") || term.has("validityTerm") || term.has("renewalTerm")) {
                continue;
            }
            boolean fixed = term.has("fixedUpfrontPricingTerm");
            JsonNode pricing = term.path(fixed ? "fixedUpfrontPricingTerm" : "configurableUpfrontPricingTerm");
            String code = JsonNodes.asText(pricing.path("currencyCode"), null);
            if (code == null || (currency != null && !currency.equals(code))) {
                return Optional.empty();
            }
            currency = code;
            BigDecimal amount = fixed ? price(pricing) : configuredPrice(pricing);
            if (amount == null) {
                return Optional.empty();
            }
            total = total.add(amount);
        }
        if (currency == null) {
            return Optional.empty();
        }
        return Optional.of(mapper.createObjectNode().put("currencyCode", currency).put("newAgreementValue", total.toPlainString()));
    }

    private static BigDecimal configuredPrice(JsonNode term) {
        JsonNode config = term.path("configuration");
        JsonNode dimensions = config.path("dimensions");
        if (!config.hasNonNull("selectorValue") || !dimensions.isArray() || dimensions.isEmpty()) {
            return null;
        }
        for (JsonNode card : term.path("rateCards")) {
            if (!config.get("selectorValue").equals(card.at("/selector/value"))) {
                continue;
            }
            BigDecimal total = BigDecimal.ZERO;
            for (JsonNode dimension : dimensions) {
                JsonNode quantity = dimension.path("dimensionValue");
                if (!quantity.isInt() || quantity.intValue() < 0 || !dimension.hasNonNull("dimensionKey")) {
                    return null;
                }
                JsonNode rate = card.path("rateCard").valueStream()
                        .filter(r -> dimension.get("dimensionKey").equals(r.get("dimensionKey"))).findFirst().orElse(null);
                BigDecimal unit = rate == null ? null : price(rate);
                if (unit == null) {
                    return null;
                }
                total = total.add(unit.multiply(BigDecimal.valueOf(quantity.intValue())));
            }
            return total;
        }
        return null;
    }

    private static BigDecimal price(JsonNode term) {
        String price = JsonNodes.asText(term.path("price"), "");
        return price.matches("[0-9]+([.][0-9]+)?") ? new BigDecimal(price) : null;
    }
}

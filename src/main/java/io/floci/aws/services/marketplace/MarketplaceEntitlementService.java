package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.marketplace.model.MarketplaceEntitlementRecord;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

@ApplicationScoped
public class MarketplaceEntitlementService implements Resettable {
    // The regions AWS publishes an Entitlement endpoint in, across partitions (botocore endpoints.json).
    private static final Set<String> REGIONS = Set.of(
            "us-east-1", "cn-northwest-1", "eusc-de-east-1"); // partition-literal: AWS's endpoint regions
    private static final Set<String> FILTER_KEYS = Set.of(
            "CUSTOMER_IDENTIFIER", "DIMENSION", "CUSTOMER_AWS_ACCOUNT_ID", "LICENSE_ARN");

    private final ObjectMapper mapper;
    private final AccountAwareStorageBackend<JsonNode> entitlements;
    private final MarketplaceIntegrationCalls calls;

    @Inject
    public MarketplaceEntitlementService(StorageFactory factory, ObjectMapper mapper,
                                         MarketplaceIntegrationCalls calls) {
        this(mapper, calls, factory.create("marketplace", "marketplace-entitlements.json",
                new TypeReference<Map<String, JsonNode>>() {}));
    }

    MarketplaceEntitlementService(ObjectMapper mapper, MarketplaceIntegrationCalls calls,
                                  AccountAwareStorageBackend<JsonNode> entitlements) {
        this.mapper = mapper;
        this.calls = calls;
        this.entitlements = entitlements;
    }

    ObjectNode getEntitlements(JsonNode request, String region) {
        if (region != null && !region.isBlank() && !REGIONS.contains(region)) {
            throw new AwsException("InvalidParameterException",
                    "AWS Marketplace Entitlement Service is available only in "
                            + "us-east-1, cn-northwest-1, " // partition-literal: the served regions
                            + "and eusc-de-east-1.", 400); // partition-literal: the served regions
        }
        String productCode = requireText(request, "ProductCode", 1, 255);
        JsonNode filter = request == null ? null : request.get("Filter");
        validateFilter(filter);

        int maxResults = 25;
        if (request != null && request.has("MaxResults")) {
            if (!request.get("MaxResults").isIntegralNumber()
                    || !JsonNodes.canConvertToInt(request.get("MaxResults"))) {
                throw invalid("MaxResults must be an integer between 1 and 25.");
            }
            maxResults = JsonNodes.asInt(request.get("MaxResults"), 0);
            if (maxResults < 1 || maxResults > 25) {
                throw invalid("MaxResults must be between 1 and 25.");
            }
        }
        int offset = parseToken(request == null ? null : JsonNodes.asText(request.path("NextToken"), null));

        List<StoredEntitlement> matches = new ArrayList<>();
        for (JsonNode value : entitlements.scan(key -> key.startsWith(productCode + "/"))) {
            matches.add(new StoredEntitlement(value, MarketplaceEntitlementRecord.fromJson(value)));
        }
        matches.removeIf(value -> !matchesFilter(value.record(), filter));
        matches.sort(Comparator.comparing(value -> sortKey(value.record())));
        if (offset > matches.size()) {
            throw invalid("NextToken is invalid.");
        }
        int end = Math.min(matches.size(), offset + maxResults);
        ObjectNode response = mapper.createObjectNode();
        ArrayNode out = response.putArray("Entitlements");
        matches.subList(offset, end).forEach(value -> out.add(value.raw().deepCopy()));
        if (end < matches.size()) {
            response.put("NextToken", Integer.toString(end));
        }
        calls.record("GetEntitlements", productCode, Instant.now());
        return response;
    }

    private void validateFilter(JsonNode filter) {
        if (filter == null || filter.isNull()) {
            return;
        }
        if (!filter.isObject()) {
            throw invalid("Filter must be an object.");
        }
        if (filter.has("CUSTOMER_IDENTIFIER") && filter.has("CUSTOMER_AWS_ACCOUNT_ID")) {
            throw invalid("CustomerIdentifier and CustomerAWSAccountId are mutually exclusive.");
        }
        filter.properties().iterator().forEachRemaining(entry -> {
            if (!FILTER_KEYS.contains(entry.getKey())) {
                throw invalid("Unsupported filter key: " + entry.getKey());
            }
            JsonNode values = entry.getValue();
            if (!values.isArray() || values.isEmpty()) {
                throw invalid("Filter values for " + entry.getKey() + " must be a non-empty list.");
            }
            for (JsonNode value : values) {
                if (!value.isString() || JsonNodes.asText(value).isBlank()) {
                    throw invalid("Filter values for " + entry.getKey() + " must be non-empty strings.");
                }
            }
        });
    }

    private boolean matchesFilter(MarketplaceEntitlementRecord entitlement, JsonNode filter) {
        if (filter == null || filter.isNull()) {
            return true;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = filter.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String actual = switch (entry.getKey()) {
                case "CUSTOMER_IDENTIFIER" -> entitlement.customerIdentifier();
                case "CUSTOMER_AWS_ACCOUNT_ID" -> entitlement.customerAwsAccountId();
                case "DIMENSION" -> entitlement.dimension();
                case "LICENSE_ARN" -> entitlement.licenseArn();
                default -> throw invalid("Unsupported filter key: " + entry.getKey());
            };
            boolean matched = false;
            for (JsonNode wanted : entry.getValue()) {
                if (JsonNodes.asText(wanted).equals(actual)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    private String sortKey(MarketplaceEntitlementRecord value) {
        return textOrEmpty(value.customerAwsAccountId()) + "|"
                + textOrEmpty(value.customerIdentifier()) + "|"
                + textOrEmpty(value.dimension()) + "|"
                + textOrEmpty(value.licenseArn());
    }

    private static String textOrEmpty(String value) {
        return value == null ? "" : value;
    }

    private record StoredEntitlement(JsonNode raw, MarketplaceEntitlementRecord record) {
    }

    private static int parseToken(String token) {
        if (token == null || token.isBlank()) {
            return 0;
        }
        try {
            int value = Integer.parseInt(token);
            if (value < 0) {
                throw new NumberFormatException();
            }
            return value;
        } catch (NumberFormatException e) {
            throw invalid("NextToken is invalid.");
        }
    }

    private static String requireText(JsonNode request, String field, int min, int max) {
        JsonNode value = request == null ? null : request.get(field);
        if (value == null || !value.isString()) {
            throw invalid(field + " is required.");
        }
        String text = JsonNodes.asText(value);
        if (text.length() < min || text.length() > max) {
            throw invalid(field + " must be between " + min + " and " + max + " characters.");
        }
        return text;
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }

    @Override
    public void clear() {
        entitlements.clear();
    }
}

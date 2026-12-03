package io.floci.aws.services.marketplace.model;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

/** Read-only entitlement record returned by the AWS Marketplace Entitlement Service. */
public record MarketplaceEntitlementRecord(
        String productCode,
        String dimension,
        String customerIdentifier,
        String customerAwsAccountId,
        String licenseArn,
        JsonNode value,
        Double expirationDate) {

    public MarketplaceEntitlementRecord {
        value = value == null ? null : value.deepCopy();
    }

    public static MarketplaceEntitlementRecord fromJson(JsonNode node) {
        return new MarketplaceEntitlementRecord(
                text(node, "ProductCode"),
                text(node, "Dimension"),
                text(node, "CustomerIdentifier"),
                text(node, "CustomerAWSAccountId"),
                text(node, "LicenseArn"),
                node.get("Value"),
                node.hasNonNull("ExpirationDate") ? JsonNodes.asDouble(node.path("ExpirationDate"), 0.0) : null);
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? JsonNodes.asText(node.path(field)) : null;
    }
}

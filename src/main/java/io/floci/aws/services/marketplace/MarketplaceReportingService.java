package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.marketplace.model.MarketplaceBuyerDashboard;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@ApplicationScoped
public class MarketplaceReportingService {
    private static final Pattern DASHBOARD = Pattern.compile(
            "arn:" + AwsArnUtils.PARTITION_REGEX + ":aws-marketplace::[0-9]{12}:AWSMarketplace/ReportingData/(Agreement_V1/Dashboard/AgreementSummary_V1|BillingEvent_V1/Dashboard/CostAnalysis_V1)");
    private static final Pattern DOMAIN = Pattern.compile(
            "(https://[a-zA-Z.*0-9_-]+[.][a-zA-Z]+[a-zA-Z0-9&?/_=-]*[a-zA-Z*0-9/]+|https?://localhost(:[0-9]{1,5})?)");
    private final ObjectMapper mapper;

    @Inject
    public MarketplaceReportingService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public ObjectNode getBuyerDashboard(JsonNode request, String accountId) {
        String dashboard = text(request, "dashboardIdentifier");
        if (!DASHBOARD.matcher(dashboard).matches()) {
            throw badRequest("dashboardIdentifier must be a supported AWS Marketplace procurement insights dashboard ARN.");
        }
        JsonNode domains = request.get("embeddingDomains");
        if (domains == null || !domains.isArray() || domains.size() < 1 || domains.size() > 2) {
            throw badRequest("embeddingDomains must contain one or two domains.");
        }
        List<String> copiedDomains = new ArrayList<>(domains.size());
        for (JsonNode domain : domains) {
            if (!domain.isString() || JsonNodes.asText(domain).length() > 2000 || !DOMAIN.matcher(JsonNodes.asText(domain)).matches()) {
                throw badRequest("embeddingDomains contains an invalid domain.");
            }
            copiedDomains.add(JsonNodes.asText(domain));
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        String dashboardName = dashboard.substring(dashboard.lastIndexOf('/') + 1);
        String embedUrl = "https://us-east-1.quicksight.aws.amazon.com/sn/embed/share/accounts/" // partition-literal: Marketplace reporting dashboards embed from QuickSight in us-east-1
                + accountId + "/dashboards/" + URLEncoder.encode(dashboardName, StandardCharsets.UTF_8)
                + "?code=" + token;
        MarketplaceBuyerDashboard result = new MarketplaceBuyerDashboard(
                dashboard, embedUrl, copiedDomains);
        return mapper.valueToTree(result);
    }

    private static String text(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        if (value == null || !value.isString() || JsonNodes.asText(value).isBlank()) {
            throw badRequest(field + " is required.");
        }
        return JsonNodes.asText(value);
    }

    private static AwsException badRequest(String message) {
        return new AwsException("BadRequestException", message, 400);
    }
}

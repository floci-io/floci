package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketplaceReportingServiceTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final MarketplaceReportingService service = new MarketplaceReportingService(mapper);

    @Test
    void getBuyerDashboardBuildsAccountScopedEmbedUrl() throws Exception {
        ObjectNode response = service.getBuyerDashboard(mapper.readTree("""
                {"dashboardIdentifier":"arn:aws:aws-marketplace::123456789012:AWSMarketplace/ReportingData/Agreement_V1/Dashboard/AgreementSummary_V1",
                "embeddingDomains":["https://example.com"]}
                """), "123456789012");
        assertTrue(response.path("embedUrl").asString().contains("accounts/123456789012/dashboards/AgreementSummary_V1"));
        assertEquals("https://example.com", response.path("embeddingDomains").get(0).asString());
    }

    @Test
    void invalidDomainsAreRejected() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> service.getBuyerDashboard(mapper.readTree("""
                {"dashboardIdentifier":"arn:aws:aws-marketplace::123456789012:AWSMarketplace/ReportingData/Agreement_V1/Dashboard/AgreementSummary_V1",
                "embeddingDomains":["javascript:alert(1)"]}
                """), "123456789012"));
        assertEquals("BadRequestException", error.getErrorCode());
    }
}

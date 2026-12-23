package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.model.Scraper;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApsScraperControllerTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String CONFIGURATION = Base64.getEncoder().encodeToString(
            "global:\n  scrape_interval: 30s\nscrape_configs: []\n".getBytes(StandardCharsets.UTF_8));

    private final ApsScraperService service = Mockito.mock(ApsScraperService.class);
    private final ApsScraperController controller = new ApsScraperController(service,
            new RegionResolver("us-east-1", "000000000000"), JSON);

    @Test
    void aBase64ConfigurationBlobMeetsTheModelAndReachesTheServiceAsSent() {
        Scraper created = new Scraper();
        created.setScraperId("s-1");
        created.setArn("arn:aws:aps:us-east-1:000000000000:scraper/s-1");
        created.setStatus("CREATING");
        when(service.createScraper(eq("us-east-1"), any())).thenReturn(created);

        assertEquals(202, controller.createScraper(Mockito.mock(HttpHeaders.class), request(CONFIGURATION))
                .getStatus());

        ArgumentCaptor<ObjectNode> sent = ArgumentCaptor.forClass(ObjectNode.class);
        verify(service).createScraper(eq("us-east-1"), sent.capture());
        assertEquals(CONFIGURATION, sent.getValue().path("scrapeConfiguration").path("configurationBlob")
                .asString());
    }

    @Test
    void aConfigurationBlobThatIsNotBase64IsAValidationException() {
        AwsException refused = assertThrows(AwsException.class,
                () -> controller.createScraper(Mockito.mock(HttpHeaders.class), request("not base64!")));

        assertEquals("ValidationException", refused.getErrorCode());
        Mockito.verifyNoInteractions(service);
    }

    @Test
    void aUnionWithTwoMembersIsAValidationException() {
        Map<String, Object> request = new HashMap<>(request(CONFIGURATION));
        request.put("destination", Map.of(
                "ampConfiguration", Map.of("workspaceArn", "arn:aws:aps:us-east-1:000000000000:workspace/ws-1"),
                "cloudWatchConfiguration", Map.of("datasetArn", "arn:aws:cloudwatch:us-east-1:000000000000:dataset/d")));

        AwsException refused = assertThrows(AwsException.class,
                () -> controller.createScraper(Mockito.mock(HttpHeaders.class), request));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("FIELD_VALIDATION_FAILED", refused.getExtendedData().get("reason"));
        Mockito.verifyNoInteractions(service);
    }

    // Catches: an OpenSearch exporter whose domain ARN the model refuses reaching the service, which would accept the
    // scraper and fail it later as a domain that does not exist.
    @Test
    void anOpenSearchExporterNeedsADomainArnOfTheModelsPattern() {
        for (Map<String, Object> exporter : List.<Map<String, Object>>of(Map.of(),
                Map.of("domainArn", ""), Map.of("domainArn", "arn:aws:es:us-east-1:000000000000:collection/logs"))) {
            AwsException refused = assertThrows(AwsException.class, () -> controller.createScraper(
                    Mockito.mock(HttpHeaders.class), withOpenSearchExporter(exporter)), exporter.toString());

            assertEquals("ValidationException", refused.getErrorCode(), exporter.toString());
            assertEquals("FIELD_VALIDATION_FAILED", refused.getExtendedData().get("reason"), exporter.toString());
        }
        Mockito.verifyNoInteractions(service);

        Scraper created = new Scraper();
        created.setScraperId("s-1");
        created.setArn("arn:aws:aps:us-east-1:000000000000:scraper/s-1");
        created.setStatus("CREATING");
        when(service.createScraper(eq("us-east-1"), any())).thenReturn(created);
        assertEquals(202, controller.createScraper(Mockito.mock(HttpHeaders.class), withOpenSearchExporter(
                Map.of("domainArn", "arn:aws:es:us-east-1:000000000000:domain/logs"))).getStatus());
    }

    private static Map<String, Object> withOpenSearchExporter(Map<String, Object> configuration) {
        Map<String, Object> request = new HashMap<>(request(CONFIGURATION));
        request.put("exporters", List.of(Map.of("openSearchConfiguration", configuration)));
        return request;
    }

    @Test
    void aLoggingDestinationWithoutCloudWatchLogsIsAValidationException() {
        for (Map<String, Object> destination : List.<Map<String, Object>>of(Map.of(),
                Map.of("unknownDestination", Map.of()))) {
            AwsException refused = assertThrows(AwsException.class, () -> controller.updateScraperLoggingConfiguration(
                    Mockito.mock(HttpHeaders.class), "s-1", Map.of("loggingDestination", destination)));

            assertEquals("ValidationException", refused.getErrorCode(), destination.toString());
        }
        Mockito.verifyNoInteractions(service);
    }

    private static Map<String, Object> request(String configurationBlob) {
        return Map.of(
                "scrapeConfiguration", Map.of("configurationBlob", configurationBlob),
                "source", Map.of("eksConfiguration", Map.of(
                        "clusterArn", "arn:aws:eks:us-east-1:000000000000:cluster/metrics",
                        "subnetIds", List.of("subnet-1"))),
                "destination", Map.of("ampConfiguration", Map.of(
                        "workspaceArn", "arn:aws:aps:us-east-1:000000000000:workspace/ws-1")));
    }
}

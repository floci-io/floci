package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.VpcOptions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OpenSearchEndpointTest {
    @Test
    void allDomainResponsesReturnAnEndpointWithoutItsScheme() {
        OpenSearchService service = mock(OpenSearchService.class);
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.resolveRegion(any())).thenReturn("us-east-1");
        Domain domain = new Domain();
        when(service.createDomain(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(domain);
        when(service.describeDomain(anyString(), anyString())).thenReturn(domain);
        when(service.describeDomains(anyList(), anyString())).thenReturn(List.of(domain));
        when(service.deleteDomain(anyString(), anyString())).thenReturn(domain);
        when(service.clientEndpoint(domain)).thenAnswer(answer -> domain.getEndpoint());
        OpenSearchController controller = new OpenSearchController(service, null, resolver, JacksonConfig.jsonMapper());

        String[][] cases = {{"http://host:9200", "host:9200"}, {"HTTPS://host:443", "host:443"},
                {"host", "host"}, {"http://[::1]:9200", "[::1]:9200"}, {null, ""}, {"", ""}};
        for (String[] testCase : cases) {
            domain.setEndpoint(testCase[0]);
            JsonNode create = (JsonNode) controller.createDomain(null, "{\"DomainName\":\"test\"}").getEntity();
            JsonNode describe = (JsonNode) controller.describeDomain(null, "test").getEntity();
            JsonNode bulk = (JsonNode) controller.describeDomains(null, "{\"DomainNames\":[\"test\"]}").getEntity();
            JsonNode delete = (JsonNode) controller.deleteDomain(null, "test").getEntity();
            assertEquals(testCase[1], create.path("DomainStatus").path("Endpoint").asString());
            assertEquals(testCase[1], describe.path("DomainStatus").path("Endpoint").asString());
            assertEquals(testCase[1], bulk.path("DomainStatusList").get(0).path("Endpoint").asString());
            assertEquals(testCase[1], delete.path("DomainStatus").path("Endpoint").asString());
            assertEquals(testCase[0], domain.getEndpoint());
            domain.setVpcOptions(new VpcOptions());
            JsonNode vpc = (JsonNode) controller.describeDomain(null, "test").getEntity();
            assertEquals(testCase[1], vpc.path("DomainStatus").path("Endpoints").path("vpc").asString());
            assertEquals(testCase[0], domain.getEndpoint());
            domain.setVpcOptions(null);
        }
    }

    @Test
    void aDomainWithASigV4FrontAnswersTheFrontsEndpointInPlaceOfItsNodes() {
        OpenSearchService service = mock(OpenSearchService.class);
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.resolveRegion(any())).thenReturn("us-east-1");
        Domain domain = new Domain();
        domain.setEndpoint("http://172.17.0.5:9200");
        when(service.describeDomain(anyString(), anyString())).thenReturn(domain);
        when(service.clientEndpoint(domain)).thenReturn("floci:9500");
        OpenSearchController controller = new OpenSearchController(service, null, resolver, JacksonConfig.jsonMapper());

        JsonNode describe = (JsonNode) controller.describeDomain(null, "test").getEntity();

        assertEquals("floci:9500", describe.path("DomainStatus").path("Endpoint").asString());
    }
}

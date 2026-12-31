package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MarketplaceSellerTestingTest {
    private static final Instant NOW = Instant.parse("2026-12-26T12:00:00Z");
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final MarketplaceIntegrationCalls calls = new MarketplaceIntegrationCalls(mapper,
            AccountAwareStorageBackend.inMemory("000000000000"));
    private final MarketplaceSellerTesting testing = new MarketplaceSellerTesting(mapper, calls);
    private final JsonNode product = mapper.readTree("""
            {"EntityType":"SaaSProduct@1.0","EntityId":"prod-1","DetailsDocument":{
              "Description":{"ProductCode":"code-1"},
              "Dimensions":[{"Key":"requests","Types":["ExternallyMetered"]},
                            {"Key":"storage","Types":["ExternallyMetered","Entitled"]},
                            {"Key":"seats","Types":["Entitled"]}]}}
            """);

    @Test
    void aCallCountsForItsProductForNinetyDays() {
        assertEquals(List.of("CALL_NOT_FOUND"), errors(MarketplaceSellerTesting.Framework.SAAS_ENTITLEMENT));

        calls.record("GetEntitlements", "code-2", NOW);
        calls.record("GetEntitlements", "code-1", NOW.minus(Duration.ofDays(91)));
        assertEquals(List.of("CALL_NOT_FOUND"), errors(MarketplaceSellerTesting.Framework.SAAS_ENTITLEMENT));

        calls.record("GetEntitlements", "code-1", NOW.minus(Duration.ofDays(89)));
        assertEquals(List.of(), errors(MarketplaceSellerTesting.Framework.SAAS_ENTITLEMENT));
    }

    @Test
    void meteringNeedsEveryExternallyMeteredDimension() {
        calls.recordUsage("BatchMeterUsage", "code-1", "requests", NOW);
        assertEquals(List.of("DIMENSION_NOT_METERED"), errors(MarketplaceSellerTesting.Framework.SAAS_METERING));

        calls.recordUsage("BatchMeterUsage", "code-1", "storage", NOW);
        assertEquals(List.of(), errors(MarketplaceSellerTesting.Framework.SAAS_METERING));
        assertEquals(2, errors(MarketplaceSellerTesting.Framework.AMI_METERING).size());
    }

    @Test
    void meteringFailsOnAnUndeclaredDimensionOfTheLastDay() {
        calls.recordUsage("BatchMeterUsage", "code-1", "requests", NOW);
        calls.recordUsage("BatchMeterUsage", "code-1", "storage", NOW);
        calls.recordUsage("BatchMeterUsage", "code-1", "Requests", NOW.minus(Duration.ofHours(23)));
        assertEquals(List.of("UNDECLARED_DIMENSION"), errors(MarketplaceSellerTesting.Framework.SAAS_METERING));

        calls.recordUsage("BatchMeterUsage", "code-1", "Requests", NOW.minus(Duration.ofHours(25)));
        assertEquals(List.of(), errors(MarketplaceSellerTesting.Framework.SAAS_METERING));
    }

    @Test
    void anAttestedControlKeepsItsLastResultUntilItIsReportedAgain() {
        ArrayNode first = attest("[{\"ControlId\":\"a\",\"Input\":\"PASS\"},{\"ControlId\":\"b\",\"Input\":\"FAIL\"}]",
                mapper.createArrayNode());
        assertEquals(MarketplaceSellerTesting.FAIL, MarketplaceSellerTesting.overall(first));

        ArrayNode second = attest("[{\"ControlId\":\"b\",\"Input\":{\"ControlAssessmentResult\":\"PASS\"}}]", first);
        assertEquals(2, second.size());
        assertEquals(MarketplaceSellerTesting.PASS, MarketplaceSellerTesting.overall(second));
    }

    @Test
    void aControlListedWithoutAnInputIsNotExecutedOrKeepsItsLastResult() {
        ArrayNode first = attest("[{\"ControlId\":\"a\"}]", mapper.createArrayNode());
        assertEquals("NOT_EXECUTED", JsonNodes.asText(first.get(0).path("ControlAssessmentResult")));
        assertEquals(MarketplaceSellerTesting.FAIL, MarketplaceSellerTesting.overall(first));

        ArrayNode passed = attest("[{\"ControlId\":\"a\",\"Input\":\"PASS\"}]", first);
        assertEquals(MarketplaceSellerTesting.PASS,
                MarketplaceSellerTesting.overall(attest("[{\"ControlId\":\"a\"}]", passed)));
    }

    @Test
    void attestingNothingFailsAndAnotherResultIsRefused() {
        assertEquals(MarketplaceSellerTesting.FAIL,
                MarketplaceSellerTesting.overall(attest("[]", mapper.createArrayNode())));
        AwsException refused = assertThrows(AwsException.class,
                () -> attest("[{\"ControlId\":\"a\",\"Input\":\"MAYBE\"}]", mapper.createArrayNode()));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    private ArrayNode attest(String controls, JsonNode previous) {
        return testing.evaluate(MarketplaceSellerTesting.Framework.SELF_ATTESTED, product, mapper.readTree(controls),
                previous, NOW);
    }

    private List<String> errors(MarketplaceSellerTesting.Framework framework) {
        ArrayNode results = testing.evaluate(framework, product, mapper.createArrayNode(), mapper.createArrayNode(),
                NOW);
        List<String> codes = StreamSupport.stream(results.get(0).path("Errors").spliterator(), false)
                .map(error -> JsonNodes.asText(error.path("Code"))).toList();
        assertEquals(codes.isEmpty() ? MarketplaceSellerTesting.PASS : MarketplaceSellerTesting.FAIL,
                MarketplaceSellerTesting.overall(results));
        return codes;
    }
}

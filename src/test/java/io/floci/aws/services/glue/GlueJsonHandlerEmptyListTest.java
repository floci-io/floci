package io.floci.aws.services.glue;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.GlueServiceFixtures;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the wire-accurate empty-list responses for empty Glue resource collections.
 * Each must return HTTP 200, an empty list under its result key, and omit NextToken.
 */
class GlueJsonHandlerEmptyListTest {

    private static final String REGION = "us-east-1";

    private GlueJsonHandler handler;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        mapper = JacksonConfig.jsonMapper();
        GlueServiceFixtures.Wiring wiring = GlueServiceFixtures.inMemory();
        GlueService glueService = wiring.glue();
        GlueJobRunService jobRunService =
                new GlueJobRunService(new InMemoryStorage<>(), new InMemoryStorage<>(), glueService, 0, Clock.systemUTC());
        GlueCrawlerRunService crawlerRunService =
                new GlueCrawlerRunService(new InMemoryStorage<>(), new InMemoryStorage<>(), glueService, 0, Clock.systemUTC());
        handler = new GlueJsonHandler(glueService, jobRunService, crawlerRunService,
                new GlueTriggerService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), glueService,
                        jobRunService, crawlerRunService),
                wiring.schemaRegistry(), new GlueCatalogService(new InMemoryStorage<>(), null, null,
                        new RegionResolver("us-east-1", "000000000000"), null, mapper), mapper);
    }

    @Test
    void listDataQualityRulesetsReturnsEmptyRulesetsList() throws Exception {
        assertEmptyList("ListDataQualityRulesets", "Rulesets");
    }

    @Test
    void getSecurityConfigurationsReturnsEmptyList() throws Exception {
        assertEmptyList("GetSecurityConfigurations", "SecurityConfigurations");
    }

    private void assertEmptyList(String action, String listKey) throws Exception {
        Response response = handler.handle(action, mapper.createObjectNode(), REGION);

        assertEquals(200, response.getStatus());

        JsonNode body = mapper.valueToTree(response.getEntity());
        assertTrue(body.has(listKey), action + " response must contain " + listKey);
        assertTrue(body.get(listKey).isArray(), listKey + " must be a JSON array");
        assertEquals(0, body.get(listKey).size(), listKey + " must be empty");
        assertFalse(body.has("NextToken"), action + " response must omit NextToken");
        assertEquals(1, body.size(), action + " response must contain only " + listKey);
    }
}
package io.floci.aws.services.msk;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.msk.model.BrokerNodeGroupInfo;
import io.floci.aws.services.msk.model.ConfigurationRevision;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.MskConfiguration;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.when;

// Covers the response views the controller assembles by hand, without standing up Quarkus.
// The configuration views are built into a HashMap, which - unlike Map.of - accepts a null
// value and keeps the key, and nothing in this application sets a NON_NULL serialization
// inclusion. So a null latestRevision does not vanish from the response: it goes out as an
// explicit "latestRevision": null, and AWS marks Configuration's LatestRevision required.
class MskControllerTest {

    private MskService mskService;
    private MskScramSecretsService mskScramSecretsService;
    private MskController controller;

    // A configuration exactly as the pre-revision-history schema persisted it - the one case
    // that used to reach the views with no revision history at all.
    private static final String LEGACY_JSON = """
            {
              "arn": "arn:aws:kafka:us-east-1:000000000000:configuration/legacy/id",
              "name": "legacy",
              "description": "desc",
              "kafkaVersions": ["3.6.0"],
              "state": "ACTIVE",
              "creationTime": 1700000000,
              "latestRevision": {"revision": 1, "creationTime": 1700000000, "description": "desc"},
              "serverProperties": "auto.create.topics.enable=true"
            }
            """;

    @BeforeEach
    void setUp() {
        mskService = Mockito.mock(MskService.class);
        mskScramSecretsService = Mockito.mock(MskScramSecretsService.class);
        controller = new MskController(mskService, mskScramSecretsService);
    }

    private static MskConfiguration legacyConfiguration() throws Exception {
        return JacksonConfig.jsonMapper()
                .readValue(LEGACY_JSON, MskConfiguration.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entityOf(Response response) {
        return (Map<String, Object>) response.getEntity();
    }

    @Test
    void describeConfigurationReturnsLatestRevisionForPreRevisionHistoryEntry() throws Exception {
        MskConfiguration legacy = legacyConfiguration();
        when(mskService.describeConfiguration(legacy.getArn())).thenReturn(legacy);

        Map<String, Object> view = entityOf(controller.describeConfiguration(legacy.getArn()));

        // Present as a key at all is not enough - a HashMap holds the key with a null value,
        // and that is what would be serialized.
        assertNotNull(view.get("latestRevision"));
        assertEquals(1L, ((ConfigurationRevision) view.get("latestRevision")).getRevision());
    }

    @Test
    void listConfigurationsReturnsLatestRevisionForPreRevisionHistoryEntry() throws Exception {
        MskConfiguration legacy = legacyConfiguration();
        when(mskService.listConfigurations(null, null))
                .thenReturn(new PaginatedResult<>(List.of(legacy), null));

        Map<String, Object> response = entityOf(controller.listConfigurations(null, null));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> configurations = (List<Map<String, Object>>) response.get("configurations");
        assertEquals(1, configurations.size());
        assertNotNull(configurations.get(0).get("latestRevision"));
        assertEquals(1L, ((ConfigurationRevision) configurations.get(0).get("latestRevision")).getRevision());
    }

    // Catches: a ListNodes view an SDK cannot read: a broker without its name or type, an absent address sent as
    // null, or a time in a shape the string member does not take.
    @Test
    @SuppressWarnings("unchecked")
    void listNodesReportsEachBrokersNodeInfo() {
        MskCluster cluster = new MskCluster("arn:aws:kafka:us-east-1:000000000000:cluster/orders/abc-1", "orders",
                "3.6.0");
        BrokerNodeGroupInfo nodeGroup = new BrokerNodeGroupInfo();
        nodeGroup.setInstanceType("express.m7g.large");
        cluster.setBrokerNodeGroupInfo(nodeGroup);
        when(mskService.listNodes(cluster.getClusterArn(), 1, null)).thenReturn(new PaginatedResult<>(List.of(
                new MskService.BrokerNode(cluster, 1, "subnet-a", "b-1.orders.x.c1.kafka.us-east-1.amazonaws.com",
                        null)), "token-2"));

        Map<String, Object> response = entityOf(controller.listNodes(cluster.getClusterArn(), "1", null));

        assertEquals("token-2", response.get("nextToken"));
        Map<String, Object> node = ((List<Map<String, Object>>) response.get("nodeInfoList")).getFirst();
        assertEquals("BROKER", node.get("nodeType"));
        assertEquals("express.m7g.large", node.get("instanceType"));
        assertEquals(DateTimeFormatter.ISO_INSTANT.format(cluster.getCreationTime()), node.get("addedToClusterTime"));
        Map<String, Object> broker = (Map<String, Object>) node.get("brokerNodeInfo");
        assertEquals(1, broker.get("brokerId"));
        assertEquals("subnet-a", broker.get("clientSubnet"));
        assertEquals(List.of("b-1.orders.x.c1.kafka.us-east-1.amazonaws.com"), broker.get("endpoints"));
        assertEquals("EXPRESS", broker.get("brokerNodeType"));
        assertFalse(broker.containsKey("clientVpcIpAddress"), "a broker not served in its VPC has no address");
        assertFalse(broker.containsKey("attachedENIId"));
        assertFalse(node.containsKey("nodeARN"));
    }
}

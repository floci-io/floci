package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.msk.model.BrokerNodeGroupInfo;
import io.floci.aws.services.msk.model.BrokerSoftwareInfo;
import io.floci.aws.services.msk.model.ClientAuthentication;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.Iam;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.Sasl;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaExporterTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-west-2";
    private static final String CLUSTER = "arn:aws:kafka:us-west-2:000000000000:cluster/my-cluster/abcd-1";

    // Catches: a filter the managed exporter would read unanchored, or fail to compile as Go's RE2 after the
    // scraper was accepted.
    @Test
    void aFilterIsAnAnchoredRe2ExpressionWithoutControlCharacters() {
        assertEquals(Optional.empty(), KafkaExporter.invalidFilter("topicFilter", null));
        assertEquals(Optional.empty(), KafkaExporter.invalidFilter("topicFilter", "^orders.*$"));
        assertTrue(KafkaExporter.invalidFilter("topicFilter", "orders.*").orElseThrow()
                .contains("starts with ^ and ends with $"));
        assertTrue(KafkaExporter.invalidFilter("topicFilter", "^orders.*").isPresent());
        assertTrue(KafkaExporter.invalidFilter("topicFilter", "^a\tb$").orElseThrow()
                .contains("control characters"));
        // A lookahead is Java's but not RE2's.
        assertTrue(KafkaExporter.invalidFilter("consumerGroupFilter", "^(?=pay).*$").orElseThrow()
                .startsWith("consumerGroupFilter is not a valid RE2 regular expression"));
    }

    @Test
    void anActiveProvisionedClusterWithIamOnAndKafkaFromThreeSixMeetsThePrerequisites() {
        assertEquals(Optional.empty(), unmet(cluster()));
        for (String version : List.of("3.6.0", "3.7.x", "3.8.x.kraft", "4.0.x.kraft")) {
            MskCluster cluster = cluster();
            cluster.getCurrentBrokerSoftwareInfo().setKafkaVersion(version);
            assertEquals(Optional.empty(), unmet(cluster), version);
        }
    }

    // Catches: a scraper accepted for a cluster its exporter can never collect from, which AWS refuses when it
    // validates the cluster.
    @Test
    void aClusterThatMissesAPrerequisiteIsRefusedWithWhy() {
        assertTrue(KafkaExporter.unmetPrerequisite("arn:aws:kafka:us-east-1:000000000000:cluster/my-cluster/abcd-1",
                cluster(), ACCOUNT, REGION).orElseThrow().contains("same account and Region"));
        assertTrue(KafkaExporter.unmetPrerequisite("arn:aws:kafka:us-west-2:111111111111:cluster/my-cluster/abcd-1",
                cluster(), ACCOUNT, REGION).orElseThrow().contains("same account and Region"));
        assertTrue(unmet(null).orElseThrow().endsWith("does not exist."));

        MskCluster serverless = cluster();
        serverless.setClusterType("SERVERLESS");
        assertTrue(unmet(serverless).orElseThrow().contains("MSK Serverless"));
        MskCluster creating = cluster();
        creating.setState(ClusterState.CREATING);
        assertTrue(unmet(creating).orElseThrow().endsWith("must be active."));
        MskCluster withoutIam = cluster();
        withoutIam.getClientAuthentication().getSasl().getIam().setEnabled(false);
        assertTrue(unmet(withoutIam).orElseThrow().contains("IAM authentication"));
        MskCluster unauthenticated = cluster();
        unauthenticated.setClientAuthentication(null);
        assertTrue(unmet(unauthenticated).orElseThrow().contains("IAM authentication"));
        MskCluster express = cluster();
        express.getBrokerNodeGroupInfo().setInstanceType("express.m7g.large");
        assertTrue(unmet(express).orElseThrow().contains("Express brokers"));
        for (String version : List.of("3.5.1", "2.8.2.tiered")) {
            MskCluster old = cluster();
            old.getCurrentBrokerSoftwareInfo().setKafkaVersion(version);
            assertTrue(unmet(old).orElseThrow().contains("3.6.0 or later"), version);
        }
    }

    // Catches: the default filters or the offset mode drifting from the guide's, which says consumer-group metrics
    // can include other topics a selected group consumes.
    @Test
    void theExporterReadsTheBrokerWithTheFiltersOrSelectsEverything() {
        JsonNode filtered = JacksonConfig.jsonMapper().readTree(
                "{\"clusterArn\":\"" + CLUSTER + "\",\"topicFilter\":\"^orders.*$\",\"consumerGroupFilter\":\"^pay$\"}");
        JsonNode unfiltered = JacksonConfig.jsonMapper().readTree("{\"clusterArn\":\"" + CLUSTER + "\"}");

        assertEquals(List.of("--kafka.server=broker:9092", "--topic.filter=^orders.*$", "--group.filter=^pay$",
                "--no-offset.show-all"), KafkaExporter.command("broker:9092", filtered));
        assertEquals(List.of("--kafka.server=broker:9092", "--topic.filter=^.*$", "--group.filter=^.*$",
                "--no-offset.show-all"), KafkaExporter.command("broker:9092", unfiltered));
    }

    private static Optional<String> unmet(MskCluster cluster) {
        return KafkaExporter.unmetPrerequisite(CLUSTER, cluster, ACCOUNT, REGION);
    }

    /** An active provisioned cluster with IAM authentication on, Standard brokers and Kafka 3.6.0. */
    static MskCluster cluster() {
        MskCluster cluster = new MskCluster();
        cluster.setClusterArn(CLUSTER);
        cluster.setClusterType("PROVISIONED");
        cluster.setState(ClusterState.ACTIVE);
        Iam iam = new Iam();
        iam.setEnabled(true);
        Sasl sasl = new Sasl();
        sasl.setIam(iam);
        ClientAuthentication authentication = new ClientAuthentication();
        authentication.setSasl(sasl);
        cluster.setClientAuthentication(authentication);
        BrokerNodeGroupInfo brokers = new BrokerNodeGroupInfo();
        brokers.setInstanceType("kafka.m5.large");
        cluster.setBrokerNodeGroupInfo(brokers);
        BrokerSoftwareInfo software = new BrokerSoftwareInfo();
        software.setKafkaVersion("3.6.0");
        cluster.setCurrentBrokerSoftwareInfo(software);
        return cluster;
    }
}

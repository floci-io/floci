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
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaExporterTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-west-2";
    private static final String CLUSTER = "arn:aws:kafka:us-west-2:000000000000:cluster/my-cluster/abcd-1";

    @Test
    void theKafkaExporterIsFoundAmongTheScrapersExporters() {
        JsonNode kafka = KafkaExporter.configuration(
                "[{\"kafkaConfiguration\":{\"clusterArn\":\"" + CLUSTER + "\"}}]");

        assertEquals(CLUSTER, kafka.path("clusterArn").asString());
        assertNull(KafkaExporter.configuration(null));
        assertNull(KafkaExporter.configuration("[]"));
        assertNull(KafkaExporter.configuration("[{\"openSearchConfiguration\":{\"domainArn\":\"d\"}}]"));
    }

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

    @Test
    void theJobIsFoundByItsExactName() {
        assertTrue(KafkaExporter.hasJob(blob("scrape_configs:\n  - job_name: kafka-exporter\n")));
        assertFalse(KafkaExporter.hasJob(blob("scrape_configs:\n  - job_name: kafka-exporters\n")));
        assertFalse(KafkaExporter.hasJob(blob("global:\n  scrape_interval: 30s\n")));
        assertFalse(KafkaExporter.hasJob(blob("scrape_configs: [unclosed\n")));
    }

    // Catches: a job that keeps scraping where its own targets, discovery or relabel rules point, rather than the
    // exporter the collector runs for it.
    @Test
    void theJobScrapesTheExporterWhateverItsTargetsAndRelabelRulesSay() {
        MappingNode configuration = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                    scrape_interval: 15s
                    scheme: https
                    metrics_path: /elsewhere
                    proxy_url: http://proxy:3128
                    no_proxy: example.com
                    static_configs:
                      - targets: ["broker:11001"]
                    dns_sd_configs:
                      - names: [b-1.my-cluster]
                    relabel_configs:
                      - target_label: clusterArn
                        replacement: my-cluster
                      - target_label: __address__
                        replacement: somewhere:1
                  - job_name: msk-node
                    static_configs:
                      - targets: ["broker:11002"]
                """);

        KafkaExporter.pointJob(configuration);

        Map<String, Object> read = new Yaml().load(CortexYaml.serialize(configuration));
        List<?> jobs = (List<?>) read.get("scrape_configs");
        Map<?, ?> job = (Map<?, ?>) jobs.get(0);
        assertEquals("15s", job.get("scrape_interval"));
        assertEquals("http", job.get("scheme"));
        assertEquals("/metrics", job.get("metrics_path"));
        assertFalse(job.containsKey("dns_sd_configs"));
        assertFalse(job.containsKey("proxy_url"), "the exporter is scraped directly");
        assertFalse(job.containsKey("no_proxy"));
        assertEquals(List.of(Map.of("targets", List.of(KafkaExporter.TARGET))), job.get("static_configs"));
        List<?> rules = (List<?>) job.get("relabel_configs");
        assertEquals(List.of("clusterArn", "__address__", "__address__", "__scheme__", "__metrics_path__"),
                rules.stream().map(rule -> ((Map<?, ?>) rule).get("target_label")).toList());
        assertEquals(KafkaExporter.TARGET, ((Map<?, ?>) rules.get(2)).get("replacement"));
        assertEquals(List.of(Map.of("targets", List.of("broker:11002"))),
                ((Map<?, ?>) jobs.get(1)).get("static_configs"), "another job is left as it is");
    }

    // Catches: the reset rules appended to a relabel list an anchor shares with another job, which then scrapes the
    // exporter instead of its own targets.
    @Test
    void anotherJobSharingTheJobsRelabelRulesByAnAnchorKeepsItsTargets() {
        MappingNode configuration = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                    relabel_configs: &rules
                      - target_label: env
                        replacement: test
                  - job_name: msk-node
                    static_configs:
                      - targets: ["broker:11002"]
                    relabel_configs: *rules
                """);

        KafkaExporter.pointJob(configuration);

        Map<String, Object> read = new Yaml().load(CortexYaml.serialize(configuration));
        List<?> jobs = (List<?>) read.get("scrape_configs");
        assertEquals(4, ((List<?>) ((Map<?, ?>) jobs.get(0)).get("relabel_configs")).size());
        Map<?, ?> other = (Map<?, ?>) jobs.get(1);
        assertEquals(List.of(Map.of("target_label", "env", "replacement", "test")), other.get("relabel_configs"));
        assertEquals(List.of(Map.of("targets", List.of("broker:11002"))), other.get("static_configs"));
    }

    @Test
    void aJobWithoutRelabelRulesGetsTheResetRulesAlone() {
        MappingNode configuration = (MappingNode) CortexYaml.compose(
                "scrape_configs:\n  - job_name: kafka-exporter\n");

        KafkaExporter.pointJob(configuration);

        Map<String, Object> read = new Yaml().load(CortexYaml.serialize(configuration));
        Map<?, ?> job = (Map<?, ?>) ((List<?>) read.get("scrape_configs")).get(0);
        assertEquals(3, ((List<?>) job.get("relabel_configs")).size());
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

    private static String blob(String yaml) {
        return Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8));
    }
}

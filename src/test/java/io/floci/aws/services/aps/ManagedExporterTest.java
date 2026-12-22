package io.floci.aws.services.aps;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedExporterTest {

    private static final String CLUSTER = "arn:aws:kafka:us-west-2:000000000000:cluster/my-cluster/abcd-1";
    private static final String DOMAIN = "arn:aws:es:us-west-2:000000000000:domain/logs";

    @Test
    void theExporterIsFoundAmongTheScrapersExportersByItsMember() {
        ManagedExporter kafka = ManagedExporter.of("[{\"kafkaConfiguration\":{\"clusterArn\":\"" + CLUSTER + "\"}}]");
        ManagedExporter openSearch = ManagedExporter.of(
                "[{\"openSearchConfiguration\":{\"domainArn\":\"" + DOMAIN + "\"}}]");

        assertEquals(ManagedExporter.Kind.KAFKA, kafka.kind());
        assertEquals(CLUSTER, kafka.configuration().path("clusterArn").asString());
        assertEquals(ManagedExporter.Kind.OPENSEARCH, openSearch.kind());
        assertEquals(DOMAIN, openSearch.configuration().path("domainArn").asString());
        assertNull(ManagedExporter.of(null));
        assertNull(ManagedExporter.of("[]"));
        assertNull(ManagedExporter.of("[{}]"));
    }

    @Test
    void theJobIsFoundByItsExactName() {
        assertTrue(ManagedExporter.hasJob(blob("scrape_configs:\n  - job_name: kafka-exporter\n"), "kafka-exporter"));
        assertTrue(ManagedExporter.hasJob(blob("scrape_configs:\n  - job_name: opensearch-exporter\n"),
                "opensearch-exporter"));
        assertFalse(ManagedExporter.hasJob(blob("scrape_configs:\n  - job_name: kafka-exporter\n"),
                "opensearch-exporter"));
        assertFalse(ManagedExporter.hasJob(blob("scrape_configs:\n  - job_name: kafka-exporters\n"),
                "kafka-exporter"));
        assertFalse(ManagedExporter.hasJob(blob("global:\n  scrape_interval: 30s\n"), "kafka-exporter"));
        assertFalse(ManagedExporter.hasJob(blob("scrape_configs: [unclosed\n"), "kafka-exporter"));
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
                    metric_relabel_configs:
                      - source_labels: [topic]
                        regex: internal
                        action: drop
                  - job_name: msk-node
                    static_configs:
                      - targets: ["broker:11002"]
                """);

        kafka().pointJob(configuration);

        Map<String, Object> read = new Yaml().load(CortexYaml.serialize(configuration));
        List<?> jobs = (List<?>) read.get("scrape_configs");
        Map<?, ?> job = (Map<?, ?>) jobs.get(0);
        assertEquals("15s", job.get("scrape_interval"));
        assertEquals("http", job.get("scheme"));
        assertEquals("/metrics", job.get("metrics_path"));
        assertFalse(job.containsKey("dns_sd_configs"));
        assertFalse(job.containsKey("proxy_url"), "the exporter is scraped directly");
        assertFalse(job.containsKey("no_proxy"));
        assertEquals(List.of(Map.of("targets", List.of(ManagedExporter.Kind.KAFKA.target()))),
                job.get("static_configs"));
        List<?> rules = (List<?>) job.get("relabel_configs");
        assertEquals(List.of("clusterArn", "__address__", "__address__", "__scheme__", "__metrics_path__"),
                rules.stream().map(rule -> ((Map<?, ?>) rule).get("target_label")).toList());
        assertEquals(ManagedExporter.Kind.KAFKA.target(), ((Map<?, ?>) rules.get(2)).get("replacement"));
        assertEquals(List.of(Map.of("source_labels", List.of("topic"), "regex", "internal", "action", "drop")),
                job.get("metric_relabel_configs"), "a Kafka exporter's metrics keep their names");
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

        kafka().pointJob(configuration);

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

        kafka().pointJob(configuration);

        Map<String, Object> read = new Yaml().load(CortexYaml.serialize(configuration));
        Map<?, ?> job = (Map<?, ?>) ((List<?>) read.get("scrape_configs")).get(0);
        assertEquals(3, ((List<?>) job.get("relabel_configs")).size());
        assertFalse(job.containsKey("metric_relabel_configs"));
    }

    // Catches: the exporter's elasticsearch_ names reaching the workspace, where the guide's opensearch_ queries find
    // nothing, or the job's own metric rules running before the rename and missing the names it documents.
    @Test
    void anOpenSearchJobScrapesTheExporterAndRenamesItsMetricsBeforeItsOwnRules() {
        MappingNode configuration = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: opensearch-exporter
                    scrape_interval: 60s
                    metric_relabel_configs: &own
                      - source_labels: [__name__]
                        regex: opensearch_index_stats_.*
                        action: drop
                  - job_name: other
                    metric_relabel_configs: *own
                """);

        openSearch().pointJob(configuration);

        Map<String, Object> read = new Yaml().load(CortexYaml.serialize(configuration));
        List<?> jobs = (List<?>) read.get("scrape_configs");
        Map<?, ?> job = (Map<?, ?>) jobs.get(0);
        assertEquals(List.of(Map.of("targets", List.of(ManagedExporter.Kind.OPENSEARCH.target()))),
                job.get("static_configs"));
        assertEquals("60s", job.get("scrape_interval"));
        assertEquals(List.of(
                        Map.of("source_labels", List.of("__name__"), "regex", "elasticsearch_(.*)",
                                "target_label", "__name__", "replacement", "opensearch_$1"),
                        Map.of("source_labels", List.of("__name__"), "regex", "opensearch_index_stats_.*",
                                "action", "drop")),
                job.get("metric_relabel_configs"));
        assertEquals(1, ((List<?>) ((Map<?, ?>) jobs.get(1)).get("metric_relabel_configs")).size(),
                "a job sharing the rules by an anchor keeps its own list");
    }

    @Test
    void anOpenSearchJobWithoutMetricRulesGetsTheRenameAlone() {
        MappingNode configuration = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: opensearch-exporter
                    metric_relabel_configs:
                """);

        openSearch().pointJob(configuration);

        Map<String, Object> read = new Yaml().load(CortexYaml.serialize(configuration));
        Map<?, ?> job = (Map<?, ?>) ((List<?>) read.get("scrape_configs")).get(0);
        List<?> rules = (List<?>) job.get("metric_relabel_configs");
        assertEquals(1, rules.size());
        assertEquals("opensearch_$1", ((Map<?, ?>) rules.get(0)).get("replacement"));
    }

    // Catches: metric rules that are no list dropped, so a configuration Prometheus refuses passes as one it runs.
    @Test
    void anOpenSearchJobWhoseMetricRulesAreNoListKeepsThemForTheCollectorToRefuse() {
        MappingNode configuration = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: opensearch-exporter
                    metric_relabel_configs: drop
                """);

        openSearch().pointJob(configuration);

        Map<String, Object> read = new Yaml().load(CortexYaml.serialize(configuration));
        Map<?, ?> job = (Map<?, ?>) ((List<?>) read.get("scrape_configs")).get(0);
        assertEquals("drop", job.get("metric_relabel_configs"));
        assertEquals(List.of(ManagedExporter.Kind.OPENSEARCH.target()),
                ((Map<?, ?>) ((List<?>) job.get("static_configs")).get(0)).get("targets"),
                "the job still scrapes the exporter");
    }

    private static ManagedExporter kafka() {
        return ManagedExporter.of("[{\"kafkaConfiguration\":{\"clusterArn\":\"" + CLUSTER + "\"}}]");
    }

    private static ManagedExporter openSearch() {
        return ManagedExporter.of("[{\"openSearchConfiguration\":{\"domainArn\":\"" + DOMAIN + "\"}}]");
    }

    private static String blob(String yaml) {
        return Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8));
    }
}

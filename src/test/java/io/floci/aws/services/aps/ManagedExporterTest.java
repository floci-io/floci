package io.floci.aws.services.aps;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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
    // Catches: another job of the configuration, which shares the exporter's network namespace, reaching it as the
    // exporter's own job does and so reading what the policy keeps from it; the job's own TLS settings deciding how
    // it connects; or its key readable as a PEM block by a job naming the configuration's file as its certificate
    // and key.
    @Test
    void aKafkaJobReachesTheExporterOverTlsWithTheCertificateOnlyItHolds() {
        MappingNode configuration = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                    scheme: http
                    tls_config:
                      insecure_skip_verify: true
                      cert_file: /elsewhere.pem
                  - job_name: msk-node
                    static_configs:
                      - targets: ["%s"]
                """.formatted(ManagedExporter.Kind.KAFKA.target()));
        ExporterTls tls = ExporterTls.mint(ManagedExporter.Kind.KAFKA);

        kafka().pointJob(configuration, Map.of("topic", "(?:orders)"), tls);

        String file = CortexYaml.serialize(configuration);
        List<?> jobs = (List<?>) new Yaml().<Map<String, Object>>load(file).get("scrape_configs");
        Map<?, ?> job = (Map<?, ?>) jobs.get(0);
        assertEquals("https", job.get("scheme"));
        assertEquals("https", ((List<?>) job.get("relabel_configs")).stream().map(rule -> (Map<?, ?>) rule)
                .filter(rule -> "__scheme__".equals(rule.get("target_label"))).findFirst().orElseThrow()
                .get("replacement"));
        assertEquals(Map.of("ca", tls.authorityPem(), "cert", tls.clientCertificatePem(), "key", tls.clientKeyPem(),
                "server_name", ManagedExporter.Kind.KAFKA.host()), job.get("tls_config"));
        assertFalse(((Map<?, ?>) jobs.get(1)).containsKey("tls_config"), "another job holds no certificate");
        // Go's pem.Decode, which reads a job's certificate and key files, takes a block only from a -----BEGIN line
        // that ends at its type's dashes.
        List<String> begins = file.lines().filter(line -> line.contains("-----BEGIN")).toList();
        assertEquals(3, begins.size());
        assertTrue(begins.stream().noneMatch(line -> line.strip().endsWith("-----")),
                "no PEM block is read from the configuration's file");
    }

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

    // Catches: the metrics of a topic the cluster's policy refuses reaching the workspace through a group's offsets,
    // a job's own metric rules running before the policy's and seeing them, a name's backslash lost on the way, or
    // the mark the rules set left on the metrics.
    @Test
    void aKafkaJobKeepsOnlyWhatThePolicyAllowsBeforeItsOwnRules() {
        MappingNode configuration = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                    relabel_configs:
                      - target_label: topic
                        replacement: orders
                    metric_relabel_configs:
                      - source_labels: [__name__]
                        regex: kafka_topic_partition_.*
                        action: drop
                """);
        Map<String, String> kept = new LinkedHashMap<>();
        kept.put("topic", "(?:orders\\.eu|payments)");
        kept.put("consumergroup", "(?:g2)");

        kafka().pointJob(configuration, kept, null);

        Map<String, Object> read = new Yaml().load(CortexYaml.serialize(configuration));
        Map<?, ?> job = (Map<?, ?>) ((List<?>) read.get("scrape_configs")).get(0);
        List<?> rules = (List<?>) job.get("metric_relabel_configs");
        assertEquals(List.of(
                        Map.of("source_labels", List.of("exported_topic"), "regex", "|(?:(?:orders\\.eu|payments))",
                                "action", "keep"),
                        Map.of("source_labels", List.of("exported_topic"), "regex", ".+", "target_label",
                                "__tmp_floci_moved_topic", "replacement", "1", "action", "replace"),
                        Map.of("source_labels", List.of("__tmp_floci_moved_topic", "topic"), "separator", ";",
                                "regex", "1;.*|;(?:|(?:(?:orders\\.eu|payments)))", "action", "keep"),
                        Map.of("regex", "__tmp_floci_moved_topic", "action", "labeldrop")),
                rules.subList(0, 4));
        assertEquals(Map.of("source_labels", List.of("__name__"), "regex", "kafka_topic_partition_.*",
                "action", "drop"), rules.getLast());
        assertEquals(9, rules.size(), "four rules for each label, then the job's own");
        assertEquals(Map.of("regex", "(?:exported_)+(?:topic|consumergroup)", "action", "labeldrop"),
                ((List<?>) job.get("relabel_configs")).getLast());
        assertEquals(Map.of("topic", "orders.eu", "consumergroup", "g2"),
                kept(rules.subList(0, 8), Map.of("topic", "orders.eu", "consumergroup", "g2")).orElseThrow());
        assertEquals(List.of(Map.of("targets", List.of(ManagedExporter.Kind.KAFKA.target()))),
                job.get("static_configs"));
    }

    // Catches: a job without metric rules left reading what the policy refuses, or one that reads all it selects
    // given an empty rule list where it had none.
    @Test
    void aKafkaJobWithoutMetricRulesGetsThePolicysAloneAndNoneWhenNothingWasDecided() {
        MappingNode deciding = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                """);
        MappingNode undecided = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                """);

        kafka().pointJob(deciding, Map.of("topic", "(?:payments)"), null);
        kafka().pointJob(undecided, Map.of(), null);

        Map<?, ?> decidingJob = (Map<?, ?>) ((List<?>) new Yaml().<Map<String, Object>>load(
                CortexYaml.serialize(deciding)).get("scrape_configs")).get(0);
        assertEquals(4, ((List<?>) decidingJob.get("metric_relabel_configs")).size());
        Map<?, ?> undecidedJob = (Map<?, ?>) ((List<?>) new Yaml().<Map<String, Object>>load(
                CortexYaml.serialize(undecided)).get("scrape_configs")).get(0);
        assertFalse(undecidedJob.containsKey("metric_relabel_configs"));
    }

    // Catches: a target label naming another topic dropping a metric of an allowed one, whose topic Prometheus moved
    // to exported_topic; a refused or unlisted topic's metric kept where a target label moved it there, or where none
    // did; a metric naming no topic dropped while the target holds none; a group whose name holds the separator
    // passing; or the label for a policy allowing nothing keeping any value.
    @Test
    void theRulesDecideTheNameTheExporterWroteWhereverPrometheusMovedIt() {
        MappingNode configuration = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                """);
        Map<String, String> kept = new LinkedHashMap<>();
        kept.put("topic", "(?:orders)");
        kept.put("consumergroup", KafkaExporter.anyOf(new TreeSet<>(Set.of("a"))));
        MappingNode nothing = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                """);

        kafka().pointJob(configuration, kept, null);
        kafka().pointJob(nothing, Map.of("topic", KafkaExporter.NONE), null);

        List<?> rules = rules(configuration);
        assertTrue(kept(rules, Map.of("exported_topic", "orders", "topic", "payments")).isPresent());
        assertEquals(Map.of("exported_topic", "orders", "topic", "payments"),
                kept(rules, Map.of("exported_topic", "orders", "topic", "payments")).orElseThrow());
        assertTrue(kept(rules, Map.of("exported_topic", "payments", "topic", "orders")).isEmpty());
        assertTrue(kept(rules, Map.of("topic", "payments")).isEmpty());
        assertTrue(kept(rules, Map.of("topic", "orders-new")).isEmpty(), "a topic created since the listing");
        assertTrue(kept(rules, Map.of("topic", "orders")).isPresent());
        assertTrue(kept(rules, Map.of("__name__", "kafka_brokers")).isPresent());
        assertTrue(kept(rules, Map.of("consumergroup", "a;b")).isEmpty());
        assertTrue(kept(rules, Map.of("exported_consumergroup", "a;b", "consumergroup", "a")).isEmpty());
        List<?> none = rules(nothing);
        assertTrue(kept(none, Map.of("topic", "orders")).isEmpty());
        assertTrue(kept(none, Map.of("__name__", "kafka_brokers")).isPresent());
    }

    // Catches: a target label the job's relabel rules name exported_topic passing for the exporter's topic moved
    // aside, which leaves the exporter's own unread, or pushing that one further aside, to exported_exported_topic,
    // where nothing reads it either.
    @Test
    void aTargetLabelNamedAsTheExportersMovedOneDoesNotPassForIt() {
        MappingNode posing = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                    relabel_configs:
                      - target_label: exported_topic
                        replacement: orders
                """);
        MappingNode both = (MappingNode) CortexYaml.compose("""
                scrape_configs:
                  - job_name: kafka-exporter
                    relabel_configs:
                      - target_label: topic
                        replacement: elsewhere
                      - target_label: exported_topic
                        replacement: orders
                """);

        kafka().pointJob(posing, Map.of("topic", "(?:orders)"), null);
        kafka().pointJob(both, Map.of("topic", "(?:orders)"), null);

        assertTrue(delivered(posing, Map.of("topic", "payments")).isEmpty());
        assertEquals(Optional.of(Map.of("topic", "orders")), delivered(posing, Map.of("topic", "orders")));
        assertTrue(delivered(both, Map.of("topic", "payments")).isEmpty());
        assertEquals(Optional.of(Map.of("topic", "elsewhere", "exported_topic", "orders")),
                delivered(both, Map.of("topic", "orders")));
    }

    /**
     * The labels a metric the exporter writes with {@code scraped} reaches the job's destination with, as Prometheus
     * scrapes it: the job's target labels its relabel rules set ({@code replace} of a literal and {@code labeldrop},
     * those starting {@code __} removed after), the target's taking a label's name and the exporter's moved to
     * {@code exported_} that name, prefixed again until it names no label set, then the metric rules ({@link #kept}).
     */
    private static Optional<Map<String, String>> delivered(MappingNode configuration, Map<String, String> scraped) {
        Map<?, ?> job = (Map<?, ?>) ((List<?>) new Yaml().<Map<String, Object>>load(
                CortexYaml.serialize(configuration)).get("scrape_configs")).get(0);
        Map<String, String> target = new HashMap<>();
        for (Object each : (List<?>) job.get("relabel_configs")) {
            Map<?, ?> rule = (Map<?, ?>) each;
            Pattern regex = Pattern.compile("^(?:" + (rule.containsKey("regex") ? rule.get("regex") : "(.*)") + ")$");
            if ("labeldrop".equals(rule.get("action"))) {
                target.keySet().removeIf(name -> regex.matcher(name).matches());
            } else if (!rule.containsKey("source_labels") && regex.matcher("").matches()) {
                target.put((String) rule.get("target_label"), (String) rule.get("replacement"));
            }
        }
        target.keySet().removeIf(name -> name.startsWith("__"));
        Map<String, String> merged = new HashMap<>(scraped);
        List<Map.Entry<String, String>> conflicting = new ArrayList<>();
        target.forEach((name, value) -> {
            String exposed = merged.put(name, value);
            if (exposed != null && !exposed.isEmpty()) {
                conflicting.add(Map.entry(name, exposed));
            }
        });
        conflicting.sort(Comparator.comparingInt(conflict -> conflict.getKey().length()));
        for (Map.Entry<String, String> conflict : conflicting) {
            String name = conflict.getKey();
            do {
                name = "exported_" + name;
            } while (!merged.getOrDefault(name, "").isEmpty());
            merged.put(name, conflict.getValue());
        }
        return kept((List<?>) job.get("metric_relabel_configs"), merged);
    }

    private static List<?> rules(MappingNode configuration) {
        return (List<?>) ((Map<?, ?>) ((List<?>) new Yaml().<Map<String, Object>>load(
                CortexYaml.serialize(configuration)).get("scrape_configs")).get(0)).get("metric_relabel_configs");
    }

    /**
     * The labels a metric of {@code labels} has after {@code rules}, as Prometheus applies a {@code keep}, a
     * {@code drop}, a {@code replace} setting its target to its replacement, and a {@code labeldrop}: each rule's
     * source labels' values, an absent one empty, joined with its separator and matched by its regex anchored at both
     * ends; empty when a rule drops the metric.
     */
    private static Optional<Map<String, String>> kept(List<?> rules, Map<String, String> labels) {
        Map<String, String> current = new HashMap<>(labels);
        for (Object each : rules) {
            Map<?, ?> rule = (Map<?, ?>) each;
            Pattern regex = Pattern.compile("^(?:" + rule.get("regex") + ")$");
            String action = (String) rule.get("action");
            if ("labeldrop".equals(action)) {
                current.keySet().removeIf(name -> regex.matcher(name).matches());
                continue;
            }
            String separator = rule.containsKey("separator") ? (String) rule.get("separator") : ";";
            String value = ((List<?>) rule.get("source_labels")).stream()
                    .map(label -> current.getOrDefault((String) label, "")).collect(Collectors.joining(separator));
            boolean matches = regex.matcher(value).matches();
            if ("keep".equals(action) && !matches || "drop".equals(action) && matches) {
                return Optional.empty();
            }
            if ("replace".equals(action) && matches) {
                current.put((String) rule.get("target_label"), (String) rule.get("replacement"));
            }
        }
        return Optional.of(current);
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

package io.floci.aws.services.aps;

import io.floci.aws.services.aps.model.Scraper;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class CloudWatchCollectorTest {

    private static final String DATASET = "arn:aws:cloudwatch:eu-west-2:000000000000:dataset/default";
    private static final String FLOCI = "http://floci:4566";

    @Test
    void theCollectorScrapesWithTheConfigurationAndExportsToFlocisMetricsEndpointSignedInTheDatasetsRegion() {
        Map<String, Object> collector = collector("global:\n  scrape_interval: 30s\nscrape_configs:\n"
                + "  - job_name: apiserver\n    kubernetes_sd_configs:\n      - role: endpoints\n");

        assertEquals(Map.of("sigv4auth", Map.of("region", "eu-west-2", "service", "monitoring")),
                collector.get("extensions"));
        assertEquals(Map.of("prometheus", Map.of("config", Map.of(
                        "global", Map.of("scrape_interval", "30s", "body_size_limit", "50MB"),
                        "scrape_configs", List.of(Map.of("job_name", "apiserver",
                                "kubernetes_sd_configs", List.of(Map.of("role", "endpoints"))))))),
                collector.get("receivers"));
        assertEquals(Map.of("otlp_http", Map.of("metrics_endpoint", "http://floci:4566/v1/metrics",
                "auth", Map.of("authenticator", "sigv4auth"),
                "sending_queue", Map.of("batch", Map.of("sizer", "bytes", "max_size", 1000000)))),
                collector.get("exporters"));
        assertEquals(Map.of("metrics", Map.of("receivers", List.of("prometheus"),
                        "processors", List.of("resource", "batch"), "exporters", List.of("otlp_http"))),
                at(collector, "service", "pipelines"));
        assertEquals(Map.of("encoding", "json", "level", "debug"), at(collector, "service", "telemetry", "logs"));
        assertEquals(Map.of("send_batch_size", 200, "send_batch_max_size", 200), at(collector, "processors", "batch"));
    }

    @Test
    void everyMetricCarriesTheScrapersAccountAndRegionAsText() {
        Map<String, Object> collector = collector("scrape_configs: []\n", "123456789012", "eu-west-1");

        // The account is quoted: a YAML reader would take 123456789012 unquoted for a number.
        assertEquals(List.of(
                        Map.of("key", "cloud.provider", "value", "aws", "action", "upsert"),
                        Map.of("key", "cloud.account.id", "value", "123456789012", "action", "upsert"),
                        Map.of("key", "cloud.region", "value", "eu-west-1", "action", "upsert")),
                at(collector, "processors", "resource", "attributes"));
    }

    @Test
    void theDeliveryTheConfigurationNamesIsLeftOut() {
        Map<String, Object> collector = collector("remote_write:\n  - url: http://elsewhere/write\n"
                + "remote_read:\n  - url: http://elsewhere/read\nscrape_configs: []\n");

        assertEquals(Map.of("scrape_configs", List.of(), "global", Map.of("body_size_limit", "50MB")),
                at(collector, "receivers", "prometheus", "config"));
    }

    @Test
    void aDollarInAValueIsDoubledOnceAsTheCollectorReadsTwoAsTheCharacter() {
        Map<String, Object> collector = collector("""
                scrape_configs:
                  - job_name: pods
                    relabel_configs: &relabel
                      - source_labels: [__address__]
                        regex: '(.*):\\d+$'
                        replacement: ${1}
                        target_label: host
                  - job_name: nodes
                    relabel_configs: *relabel
                """);

        // The alias repeats the list, whose values are still doubled once.
        Map<String, String> relabel = Map.of("regex", "(.*):\\d+$$", "replacement", "$${1}");
        for (Object job : (List<?>) at(collector, "receivers", "prometheus", "config", "scrape_configs")) {
            Map<?, ?> rule = (Map<?, ?>) ((List<?>) ((Map<?, ?>) job).get("relabel_configs")).getFirst();
            assertEquals(relabel.get("regex"), rule.get("regex"));
            assertEquals(relabel.get("replacement"), rule.get("replacement"));
            assertEquals(List.of("__address__"), rule.get("source_labels"));
        }
    }

    @Test
    void aScraperWithAKafkaExporterScrapesItFromItsReceiversJob() {
        Map<String, Object> collector = new Yaml().load(CloudWatchCollector.configuration(
                scraper("scrape_configs:\n  - job_name: kafka-exporter\n"), DATASET, "000000000000", "eu-west-2", FLOCI,
                ManagedExporter.of("[{\"kafkaConfiguration\":{\"clusterArn\":\"c\"}}]")).orElseThrow());

        Map<?, ?> job = (Map<?, ?>) ((List<?>) at(collector, "receivers", "prometheus", "config", "scrape_configs"))
                .getFirst();
        assertEquals(List.of(Map.of("targets", List.of(ManagedExporter.Kind.KAFKA.target()))),
                job.get("static_configs"));
    }

    // Catches: the rules keeping only what the cluster's policy allows missing from the receiver's job, or a $ in a
    // group's name read by the collector as the start of a variable, which leaves the regex matching another name or
    // refused; or the receiver's job reaching the exporter without the client certificate it answers alone.
    @Test
    void aScraperWithAKafkaExporterKeepsWhatThePolicyAllowsThroughTheCollectorsEscaping() {
        ExporterTls tls = ExporterTls.mint(ManagedExporter.Kind.KAFKA);
        Map<String, Object> collector = new Yaml().load(CloudWatchCollector.configuration(
                scraper("scrape_configs:\n  - job_name: kafka-exporter\n"), DATASET, "000000000000", "eu-west-2", FLOCI,
                ManagedExporter.of("[{\"kafkaConfiguration\":{\"clusterArn\":\"c\"}}]"),
                Map.of("consumergroup", "(?:pay\\$ments)"), tls).orElseThrow());

        Map<?, ?> job = (Map<?, ?>) ((List<?>) at(collector, "receivers", "prometheus", "config", "scrape_configs"))
                .getFirst();
        assertEquals("https", job.get("scheme"));
        assertEquals(Map.of("ca", tls.authorityPem(), "cert", tls.clientCertificatePem(), "key", tls.clientKeyPem(),
                "server_name", "localhost"), job.get("tls_config"));
        assertEquals(List.of(Map.of("source_labels", List.of("exported_consumergroup"), "regex",
                                "|(?:(?:pay\\$$ments))", "action", "keep"),
                        Map.of("source_labels", List.of("exported_consumergroup"), "regex", ".+", "target_label",
                                "__tmp_floci_moved_consumergroup", "replacement", "1", "action", "replace"),
                        Map.of("source_labels", List.of("__tmp_floci_moved_consumergroup", "consumergroup"),
                                "separator", ";", "regex", "1;.*|;(?:|(?:(?:pay\\$$ments)))", "action", "keep"),
                        Map.of("regex", "__tmp_floci_moved_consumergroup", "action", "labeldrop")),
                job.get("metric_relabel_configs"));
    }

    // Catches: the rename's $1 read by the collector as a variable, which leaves every OpenSearch metric named
    // opensearch_ alone and so all of them one series.
    @Test
    void aScraperWithAnOpenSearchExporterRenamesItsMetricsThroughTheCollectorsEscaping() {
        Map<String, Object> collector = new Yaml().load(CloudWatchCollector.configuration(
                scraper("scrape_configs:\n  - job_name: opensearch-exporter\n"), DATASET, "000000000000",
                "eu-west-2", FLOCI, ManagedExporter.of("[{\"openSearchConfiguration\":{\"domainArn\":\"d\"}}]"))
                .orElseThrow());

        Map<?, ?> job = (Map<?, ?>) ((List<?>) at(collector, "receivers", "prometheus", "config", "scrape_configs"))
                .getFirst();
        assertEquals(List.of(Map.of("targets", List.of(ManagedExporter.Kind.OPENSEARCH.target()))),
                job.get("static_configs"));
        Map<?, ?> rename = (Map<?, ?>) ((List<?>) job.get("metric_relabel_configs")).getFirst();
        assertEquals("opensearch_$$1", rename.get("replacement"));
    }

    @Test
    void aConfigurationThatIsNoMappingIsRefused() {
        assertEquals(Optional.empty(),
                CloudWatchCollector.configuration(scraper("- a list\n"), DATASET, "000000000000", "eu-west-2", FLOCI,
                        null));
        assertEquals(Optional.empty(), CloudWatchCollector.configuration(scraper("global: [unclosed\n"), DATASET,
                "000000000000", "eu-west-2", FLOCI, null));
    }

    @Test
    void onlyTheDefaultDatasetExists() {
        assertEquals(Optional.empty(), CloudWatchCollector.missingDataset(DATASET));

        String other = "arn:aws:cloudwatch:eu-west-2:000000000000:dataset/metrics";
        assertEquals(Optional.of("The dataset " + other + " does not exist."),
                CloudWatchCollector.missingDataset(other));
        String nested = "arn:aws:cloudwatch:eu-west-2:000000000000:dataset/metrics/default";
        assertEquals(Optional.of("The dataset " + nested + " does not exist."),
                CloudWatchCollector.missingDataset(nested));
    }

    @Test
    void theCollectorsReadyLineSettlesTheStart() {
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();
        Consumer<String> watch = CloudWatchCollector.loadWatch(loaded);

        watch.accept("2026/12/21 17:50:29 ADOT Collector version: v0.51.0");
        watch.accept("{\"level\":\"info\",\"msg\":\"Starting extensions...\"}");
        assertFalse(loaded.isDone());
        watch.accept("{\"level\":\"info\",\"ts\":\"2026-12-21T17:50:29.627Z\","
                + "\"msg\":\"Everything is ready. Begin running and processing data.\"}");

        assertEquals(Optional.empty(), loaded.join());
    }

    @Test
    void aConfigurationPrometheusRefusesGivesPrometheussError() {
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();
        Consumer<String> watch = CloudWatchCollector.loadWatch(loaded);

        // The collector's lines as it prints them before it exits.
        watch.accept("Error: failed to get config: cannot unmarshal the configuration: decoding failed due to the "
                + "following error(s):");
        watch.accept("");
        watch.accept("'receivers' error reading configuration for \"prometheus\": decoding failed due to the following "
                + "error(s):");
        watch.accept("");
        watch.accept("'config' prometheus receiver: failed to unmarshal yaml to prometheus config object: unknown unit "
                + "\"x\" in duration \"1x\"");
        watch.accept("2026/12/21 17:52:01 application run finished with error: failed to get config: cannot unmarshal "
                + "the configuration: decoding failed due to the following error(s):");

        assertEquals(Optional.of("The scrape configuration is not valid: unknown unit \"x\" in duration \"1x\""),
                loaded.join());
    }

    @Test
    void aConfigurationTheReceiverRefusesGivesTheCollectorsWholeError() {
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();
        Consumer<String> watch = CloudWatchCollector.loadWatch(loaded);

        watch.accept("2026/12/21 18:35:52 ADOT Collector version: v0.51.0");
        watch.accept("Error: invalid configuration: receivers::prometheus::config: unsupported features:");
        watch.accept("\trule_files");
        watch.accept("extensions::sigv4auth: could not retrieve credential provider: failed to refresh cached "
                + "credentials");
        assertFalse(loaded.isDone());
        watch.accept("2026/12/21 18:35:52 application run finished with error: invalid configuration: "
                + "receivers::prometheus::config: unsupported features:");
        watch.accept("\trule_files");

        assertEquals(Optional.of("The collector did not start: invalid configuration: receivers::prometheus::config: "
                + "unsupported features:\nrule_files\nextensions::sigv4auth: could not retrieve credential provider: "
                + "failed to refresh cached credentials"), loaded.join());
    }

    @Test
    void anErrorWithoutItsOwnLinesIsReadFromTheCollectorsLastLine() {
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();

        CloudWatchCollector.loadWatch(loaded).accept("2026/12/21 18:35:52 application run finished with error: "
                + "cannot start pipelines");

        assertEquals(Optional.of("The collector did not start: cannot start pipelines"), loaded.join());
    }

    private static Map<String, Object> collector(String scrapeConfiguration) {
        return collector(scrapeConfiguration, "000000000000", "eu-west-2");
    }

    private static Map<String, Object> collector(String scrapeConfiguration, String accountId, String region) {
        return new Yaml().load(CloudWatchCollector.configuration(scraper(scrapeConfiguration), DATASET, accountId,
                region, FLOCI, null).orElseThrow());
    }

    @SuppressWarnings("unchecked")
    private static Object at(Map<String, Object> map, String... path) {
        Object node = map;
        for (String key : path) {
            node = ((Map<String, Object>) node).get(key);
        }
        return node;
    }

    private static Scraper scraper(String yaml) {
        Scraper scraper = new Scraper();
        scraper.setConfigurationBlob(Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        return scraper;
    }
}

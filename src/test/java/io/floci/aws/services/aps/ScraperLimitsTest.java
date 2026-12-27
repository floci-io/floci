package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScraperLimitsTest {

    private static final String TOKEN = "/var/run/secrets/kubernetes.io/serviceaccount/token";

    // Catches: a limitation read from the vendored page under another name or unit, so a check holds to no value or
    // to the wrong one; a page that stops giving a value in its unit read as some other number.
    @Test
    void theLimitationsAreTheGuidesValuesInItsUnits() {
        ApsScraperLimitations limitations = ApsScraperLimitations.table();

        assertEquals(30, limitations.configuration(ScraperLimits.SCRAPE_INTERVAL).valueIn("seconds"));
        assertEquals(10, ScraperLimits.maxScrapers());
        assertEquals(50, limitations.scraper(ScraperLimits.METRICS_RESPONSE).valueIn("megabytes (MB)"));
        assertEquals(List.of("kubernetes.default.svc"),
                limitations.configuration(ScraperLimits.DNS_RESOLUTION).code());
        assertThrows(IllegalStateException.class,
                () -> limitations.configuration(ScraperLimits.SCRAPE_INTERVAL).valueIn("minutes"));
        assertThrows(IllegalStateException.class,
                () -> limitations.configuration(ScraperLimits.TARGETS).requireValue());
        assertThrows(IllegalStateException.class, () -> limitations.scraper("Workspaces"));
    }

    // Catches: a vendored file whose limitation has no sentences, or whose list is empty, loaded as if it held one.
    @Test
    void aMalformedVendoredFileFailsToLoad() {
        assertThrows(IllegalStateException.class, () -> parse("{\"configuration\": [{\"name\": \"Targets\", "
                + "\"code\": []}], \"scrapers\": []}"));
        assertThrows(IllegalStateException.class, () -> parse("{\"configuration\": [{\"name\": \"Targets\", "
                + "\"text\": \"IP only.\", \"code\": [], \"value\": null}], \"scrapers\": []}"));
    }

    // Catches: the configuration GetDefaultScraperConfiguration answers, the user guide's own sample, refused by the
    // limitations the same page gives.
    @Test
    void theGuidesDefaultConfigurationBreaksNoLimitation() throws Exception {
        String sample = new String(ApsScraperLimitations.class.getClassLoader()
                .getResourceAsStream("aws/aps-default-scraper-configuration.json").readAllBytes(),
                StandardCharsets.UTF_8);
        String configuration = JacksonConfig.jsonMapper().readTree(sample)
                .path("configuration").asString();

        assertEquals(Optional.empty(), violation(configuration));
    }

    // Catches: a scraper's cluster or workspace of another Region than the scraper's used, where the guide says all
    // three are in the same Region; one of the scraper's Region refused; the guide's sentence put after the ARN, so
    // the status reason's 256 characters cut it for a workspace's ARN or a long cluster name.
    @Test
    void aClusterOrWorkspaceOfAnotherRegionIsRefused() {
        String workspace = "arn:aws:aps:eu-west-1:000000000000:workspace/ws-1";

        assertEquals(Optional.of("Your EKS cluster, managed scraper, and Amazon Managed Service for Prometheus "
                + "workspace must all be in the same AWS Region. The workspace " + workspace + " is in another Region "
                + "than the scraper."), ScraperLimits.otherRegion("workspace", workspace, "us-east-1"));
        assertTrue(ScraperLimits.otherRegion("Amazon EKS cluster",
                "arn:aws:eks:us-west-2:000000000000:cluster/metrics", "us-east-1").isPresent());
        assertEquals(Optional.empty(), ScraperLimits.otherRegion("workspace", workspace, "eu-west-1"));
        assertEquals(Optional.empty(), ScraperLimits.otherRegion("workspace", "not-an-arn", "eu-west-1"));
    }

    // Catches: a scrape interval under 30 seconds, global or a job's, in any of Prometheus's duration forms, let
    // through; one of 30 seconds or more refused.
    @Test
    void aScrapeIntervalUnderTheGuidesIsRefused() {
        assertTrue(violation("global:\n  scrape_interval: 29s\n").orElseThrow().startsWith(
                "The global has scrape_interval 29s: The scraper config can't specify"));
        assertTrue(violation("scrape_configs:\n  - job_name: fast\n    scrape_interval: 500ms\n").orElseThrow()
                .startsWith("The job fast has scrape_interval 500ms:"));
        for (String interval : List.of("30s", "1m", "1m30s", "1h", "2d")) {
            assertEquals(Optional.empty(), violation("global:\n  scrape_interval: " + interval + "\n"
                    + "scrape_configs:\n  - job_name: slow\n    scrape_interval: " + interval + "\n"), interval);
        }
        // Prometheus refuses a duration it cannot read, or one too long for it; the collector reports it.
        assertEquals(Optional.empty(), violation("global:\n  scrape_interval: soon\n"));
        assertEquals(Optional.empty(), violation("global:\n  scrape_interval: 99999999999999999999s\n"));
    }

    // Catches: a static target named by a host other than the API server's let through, or an IP address, IPv6 in
    // brackets or bare, or the API server's name refused.
    @Test
    void aStaticTargetMustBeAnIpAddressOrTheApiServer() {
        for (String target : List.of("10.0.0.1:9100", "10.0.0.1", "'[fd00::1]:9100'", "'::1'",
                "kubernetes.default.svc:443", "kubernetes.default.svc")) {
            assertEquals(Optional.empty(), violation(job("static_configs:\n      - targets: [" + target + "]\n")),
                    target);
        }
        for (String target : List.of("localhost:443", "app.internal:443", "my-host")) {
            assertTrue(violation(job("static_configs:\n      - targets: [10.0.0.1:1, " + target + "]\n"))
                    .orElseThrow().startsWith("The job app has the target " + target + ": Targets in the "
                            + "static_config must be specified as IP addresses. Related to the target name"), target);
        }
        // Service discovery by name, as the MSK and OpenSearch guides configure it, is not a static target.
        assertEquals(Optional.empty(), violation(job("dns_sd_configs:\n      - names: [b-1.orders.kafka]\n")));
    }

    // Catches: an authorization other than Bearer pointing to the service account token let through, in any of the
    // forms Prometheus reads, or the guide's own forms (its example, with or without the default type, and the
    // bearer_token_file its sample uses) refused.
    @Test
    void theOnlyAuthorizationIsBearerPointingToTheServiceAccountToken() {
        for (String allowed : List.of(
                "authorization:\n      type: Bearer\n      credentials_file: " + TOKEN + "\n",
                "authorization:\n      credentials_file: " + TOKEN + "\n",
                "bearer_token_file: " + TOKEN + "\n",
                "authorization: null\n")) {
            assertEquals(Optional.empty(), violation(job(allowed)), allowed);
        }
        for (String refused : List.of(
                "authorization:\n      type: Basic\n      credentials_file: " + TOKEN + "\n",
                "authorization:\n      credentials_file: /etc/token\n",
                "authorization:\n      type: Bearer\n",
                "authorization:\n      credentials: secret\n      credentials_file: " + TOKEN + "\n",
                "authorization: Bearer\n",
                "bearer_token_file: /etc/token\n",
                "bearer_token: secret\n",
                "basic_auth:\n      username: me\n",
                "oauth2:\n      client_id: me\n")) {
            assertTrue(violation(job(refused)).orElseThrow().startsWith("The job app has another authorization: Omit "
                    + "if no authorization is needed."), refused);
        }
    }

    // Catches: a configuration that is no YAML mapping, or no Base64, refused here rather than by the collector as
    // Prometheus refuses it.
    @Test
    void aConfigurationThatIsNoMappingIsLeftToTheCollector() {
        assertEquals(Optional.empty(), violation("- a list\n"));
        assertEquals(Optional.empty(), violation("global: [unclosed\n"));
        assertEquals(Optional.empty(), ScraperLimits.violation("not base64!"));
    }

    // Catches: a response larger than the guide's 50 MB scraped because the global limit was missing, larger or 0, or
    // a job's larger or 0 one kept; a smaller limit raised, or one Prometheus cannot read rewritten.
    @Test
    void everyResponseIsHeldToTheGuidesSize() {
        assertEquals(Map.of("body_size_limit", "50MB"), limited("scrape_configs: []\n").get("global"));
        assertEquals(Map.of("scrape_interval", "30s", "body_size_limit", "50MB"),
                limited("global:\n  scrape_interval: 30s\n").get("global"));
        assertEquals(Map.of("body_size_limit", "10MB"), limited("global:\n  body_size_limit: 10MB\n").get("global"));
        assertEquals(Map.of("body_size_limit", "50MB"), limited("global:\n  body_size_limit: 1GB\n").get("global"));
        assertEquals(Map.of("body_size_limit", "50MB"), limited("global:\n  body_size_limit: 0\n").get("global"));

        Map<String, Object> jobs = limited("scrape_configs:\n  - job_name: none\n"
                + "  - job_name: unlimited\n    body_size_limit: 0\n"
                + "  - job_name: large\n    body_size_limit: 100MiB\n"
                + "  - job_name: small\n    body_size_limit: 512KB\n"
                + "  - job_name: unread\n    body_size_limit: lots\n");
        assertEquals(List.of(Map.of("job_name", "none"),
                Map.of("job_name", "unlimited", "body_size_limit", "50MB"),
                Map.of("job_name", "large", "body_size_limit", "50MB"),
                Map.of("job_name", "small", "body_size_limit", "512KB"),
                Map.of("job_name", "unread", "body_size_limit", "lots")), jobs.get("scrape_configs"));
    }

    // Catches: a setting a merge key gives read as absent, so a job merging a 15-second interval, a host name target, a
    // basic authorization or an unlimited body size from an anchor escapes the guide's limitations; or a merged value a
    // later key overrides, as Prometheus's YAML decoder reads it, refused anyway.
    @Test
    void aSettingAMergeKeyGivesIsReadAsPrometheusReadsIt() {
        String defaults = "defaults: &defaults\n  scrape_interval: 15s\n";
        assertTrue(violation(defaults + "scrape_configs:\n  - job_name: app\n    <<: *defaults\n").orElseThrow()
                .startsWith("The job app has scrape_interval 15s"));
        assertTrue(violation("global:\n  <<: {scrape_interval: 10s}\n").orElseThrow()
                .startsWith("The global has scrape_interval 10s"));
        assertTrue(violation(job("<<: [{scrape_interval: 10s}, {scrape_interval: 60s}]\n")).isPresent());
        assertEquals(Optional.empty(), violation(job("<<: [{scrape_interval: 60s}, {scrape_interval: 10s}]\n")));
        assertEquals(Optional.empty(), violation(defaults
                + "scrape_configs:\n  - job_name: app\n    <<: *defaults\n    scrape_interval: 60s\n"));
        assertTrue(violation(job("scrape_interval: 60s\n    <<: {scrape_interval: 10s}\n")).isPresent());
        assertEquals(Optional.empty(), violation(job("\"<<\": {scrape_interval: 10s}\n")));
        assertTrue(violation(job("static_configs:\n      - <<: {targets: [app.local:80]}\n")).orElseThrow()
                .startsWith("The job app has the target app.local:80"));
        assertTrue(violation(job("<<: {basic_auth: {username: me}}\n")).orElseThrow()
                .startsWith("The job app has another authorization"));
        assertTrue(violation(job("authorization:\n      <<: {credentials: secret}\n      credentials_file: " + TOKEN
                + "\n")).isPresent());

        Map<String, Object> merged = limited("scrape_configs:\n  - job_name: app\n    <<: {body_size_limit: 0}\n");
        assertEquals(List.of(Map.of("job_name", "app", "body_size_limit", "50MB")), merged.get("scrape_configs"));
        assertEquals(Map.of("body_size_limit", "50MB"),
                limited("global:\n  <<: {body_size_limit: 1GB}\n").get("global"));
    }

    // Catches: an anchor merged in several places worked out again on every path through the anchors that merge it,
    // so a configuration of 16 anchors each merging the one before three times, under SnakeYAML's 50 aliases, holds a
    // CreateScraper request for 43 million walks.
    @Test
    void anAnchorMergedManyTimesIsWorkedOutOnce() {
        for (String interval : List.of("60s", "10s")) {
            StringBuilder anchors = new StringBuilder("a0: &a0 {scrape_interval: " + interval + "}\n");
            for (int level = 1; level <= 16; level++) {
                String below = "*a" + (level - 1);
                anchors.append("a").append(level).append(": &a").append(level).append(" {<<: [")
                        .append(below).append(", ").append(below).append(", ").append(below).append("]}\n");
            }
            String configuration = anchors + "scrape_configs:\n  - job_name: app\n    <<: *a16\n";
            Optional<String> violation = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> violation(configuration));
            assertEquals(interval.equals("10s"), violation.isPresent(), interval);
        }
    }

    // Catches: a key set twice other than by a merge key, which Prometheus refuses ("field ... already set"), kept
    // once while merges are applied, in the mapping or in one it merges, so the collector runs a configuration
    // Prometheus outside Floci refuses.
    @Test
    void aMappingThatSetsAKeyTwiceIsLeftForPrometheusToRefuse() {
        String global = serializedLimited("global:\n  <<: {}\n  scrape_interval: 1m\n  scrape_interval: 2m\n");
        assertEquals(2, global.lines().filter(line -> line.strip().startsWith("scrape_interval:")).count());
        assertTrue(global.lines().anyMatch(line -> line.strip().startsWith("<<:")));

        String merged = serializedLimited(job("<<:\n      body_size_limit: 0\n      body_size_limit: 0\n"));
        assertEquals(2, merged.lines().filter(line -> line.strip().equals("body_size_limit: 0")).count());
        assertTrue(merged.lines().anyMatch(line -> line.strip().startsWith("<<:")));
    }

    // Catches: a second global section added beside a null one, or beside one that is no mapping, which Prometheus
    // refuses as a key set twice; a null global left without the limit.
    @Test
    void aNullGlobalSectionIsGivenTheLimitInItsPlaceAndAnotherIsLeftAsItIs() {
        for (String empty : List.of("global:\nscrape_configs: []\n", "global: ~\n", "global: null\n")) {
            String serialized = serializedLimited(empty);
            assertEquals(1, serialized.lines().filter(line -> line.startsWith("global:")).count(), empty);
            assertEquals(Map.of("body_size_limit", "50MB"),
                    new Yaml().<Map<String, Object>>load(serialized).get("global"), empty);
        }
        String unread = serializedLimited("global: [a]\n");
        assertEquals(1, unread.lines().filter(line -> line.startsWith("global:")).count());
        assertEquals(List.of("a"), new Yaml().<Map<String, Object>>load(unread).get("global"));
    }

    // Catches: a fractional or compound body_size_limit above the guide's 50 MB kept because it was read as none, or a
    // null one, which Prometheus reads as 0 (no limit), left as it is.
    @Test
    void aFractionalCompoundOrNullBodySizeIsHeldToTheGuidesSize() {
        assertEquals(Map.of("body_size_limit", "50MB"), limited("global:\n  body_size_limit: 1.5GB\n").get("global"));
        assertEquals(Map.of("body_size_limit", "50MB"),
                limited("global:\n  body_size_limit: 1GB512MB\n").get("global"));
        assertEquals(Map.of("body_size_limit", "10.5MB"),
                limited("global:\n  body_size_limit: 10.5MB\n").get("global"));
        assertEquals(Map.of("body_size_limit", "50MB"), limited("global:\n  body_size_limit: ~\n").get("global"));
        assertEquals(List.of(Map.of("job_name", "app", "body_size_limit", "50MB")),
                limited(job("body_size_limit: 64.5MiB\n")).get("scrape_configs"));
    }

    private static String job(String settings) {
        return "scrape_configs:\n  - job_name: app\n    " + settings;
    }

    private static Optional<String> violation(String configuration) {
        return ScraperLimits.violation(
                Base64.getEncoder().encodeToString(configuration.getBytes(StandardCharsets.UTF_8)));
    }

    private static Map<String, Object> limited(String configuration) {
        return new Yaml().load(serializedLimited(configuration));
    }

    private static String serializedLimited(String configuration) {
        MappingNode root = (MappingNode) CortexYaml.compose(configuration);
        ScraperLimits.limitResponses(root);
        return CortexYaml.serialize(root);
    }

    private static ApsScraperLimitations parse(String json) throws Exception {
        return ApsScraperLimitations.parse(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }
}

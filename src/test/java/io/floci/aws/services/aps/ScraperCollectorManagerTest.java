package io.floci.aws.services.aps;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.model.SessionCredential;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScraperCollectorManagerTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String WORKSPACE = "arn:aws:aps:eu-west-1:000000000000:workspace/ws-1";
    private static final String CLUSTER_ARN = "arn:aws:eks:eu-west-1:000000000000:cluster/c-1";
    private static final String FLOCI = "http://floci:4566";

    @Test
    void theConfigurationWritesToTheWorkspaceOnFlociSignedInItsRegion() {
        String configuration = configuration("global:\n  scrape_interval: 30s\nscrape_configs:\n"
                + "  - job_name: pod_exporter\n    kubernetes_sd_configs:\n      - role: pod\n").orElseThrow();

        assertEquals("global:\n  scrape_interval: 30s\nscrape_configs:\n- job_name: pod_exporter\n"
                + "  kubernetes_sd_configs:\n  - role: pod\nremote_write:\n"
                + "- url: http://floci:4566/workspaces/ws-1/api/v1/remote_write\n  sigv4:\n    region: eu-west-1\n",
                configuration);
    }

    @Test
    void aRemoteWriteTheConfigurationHasIsReplaced() {
        String configuration = configuration("remote_write:\n  - url: http://elsewhere/write\n"
                + "scrape_configs: []\n").orElseThrow();

        assertFalse(configuration.contains("elsewhere"), configuration);
        assertTrue(configuration.startsWith("scrape_configs: []\nremote_write:\n"), configuration);
    }

    @Test
    void aCollectorActsOnlyInItsScrapersAccount() {
        String role = "arn:aws:iam::000000000000:role/writer";
        assertEquals(Optional.empty(), ScraperCollectorManager.otherAccount("000000000000", WORKSPACE, role, null));

        String otherWorkspace = WORKSPACE.replace("000000000000", "111111111111");
        assertEquals(Optional.of("The workspace " + otherWorkspace + " is not in account 000000000000: Floci does"
                + " not run cross-account scrapers yet."),
                ScraperCollectorManager.otherAccount("000000000000", otherWorkspace, null, null));
        String otherRole = role.replace("000000000000", "111111111111");
        assertEquals(Optional.of("The role " + otherRole + " is not in account 000000000000: Floci does not run"
                + " cross-account scrapers yet."),
                ScraperCollectorManager.otherAccount("000000000000", WORKSPACE, role, otherRole));
    }

    @Test
    void aConfigurationThatIsNoMappingIsRefused() {
        assertEquals(Optional.empty(), configuration("- just\n- a list\n"));
        assertEquals(Optional.empty(), configuration("global: [unclosed\n"));
    }

    @Test
    void theSessionFileIsWhatACredentialProcessPrints() {
        SessionCredential session = new SessionCredential("ASIAEXAMPLE", "secret", "token",
                "arn:aws:iam::000000000000:role/r", Instant.parse("2026-12-20T08:00:00Z"), null, "000000000000");

        JsonNode file = JSON.readTree(ScraperCollectorManager.credentialsFile(session));

        assertEquals(1, file.path("Version").asInt());
        assertEquals("ASIAEXAMPLE", file.path("AccessKeyId").asString());
        assertEquals("secret", file.path("SecretAccessKey").asString());
        assertEquals("token", file.path("SessionToken").asString());
        assertEquals("2026-12-20T08:00:00Z", file.path("Expiration").asString());
    }

    @Test
    void theAgentsLoadedLineSettlesTheStart() {
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();

        ScraperCollectorManager.watchLoad("{\"level\":\"INFO\",\"msg\":\"Loading configuration file\"}", loaded);
        assertFalse(loaded.isDone());
        ScraperCollectorManager.watchLoad("{\"level\":\"INFO\",\"msg\":\"Completed loading of configuration file\"}",
                loaded);

        assertEquals(Optional.empty(), loaded.join());
    }

    @Test
    void theAgentsRefusalIsTheReason() {
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();

        ScraperCollectorManager.watchLoad("not json", loaded);
        ScraperCollectorManager.watchLoad("{\"level\":\"ERROR\",\"msg\":\"Error loading config "
                + "(--config.file=/etc/floci/scraper.yml)\",\"err\":\"parsing YAML file: unknown field\"}", loaded);

        assertEquals(Optional.of("The scrape configuration is not valid: parsing YAML file: unknown field"),
                loaded.join());
    }

    private static Optional<String> configuration(String yaml) {
        Scraper scraper = new Scraper();
        scraper.setConfigurationBlob(Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        return ScraperCollectorManager.configuration(scraper, WORKSPACE, FLOCI);
    }

    @Test
    void untilTheLeftoversAreGoneAStopRemovesTheScrapersCollectorByName() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenThrow(new IllegalStateException("the listing failed"));
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", ranACollector(scraper("s-1")));

        verify(docker).removeIfExistsStrict(endsWith("aps-scraper-s-1"));
    }

    @Test
    void aScraperThatRanACollectorWaitsForDockerToConfirmItGone() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        Mockito.doThrow(new IllegalStateException("Docker does not answer")).when(docker)
                .removeIfExistsStrict(anyString());
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();

        assertThrows(IllegalStateException.class,
                () -> manager.stop("000000000000", "eu-west-1", ranACollector(scraper("s-1"))));
    }

    @Test
    void aScraperThatNeverRanACollectorIsStoppedWithoutDocker() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", scraper("s-1"));

        verify(docker, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void aScraperWhoseClusterRunsAnApiServerWaitsThoughItStoredNoCollector() {
        // A crash while the collector started leaves it running before the scraper stores its subnet.
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        Mockito.doThrow(new IllegalStateException("Docker does not answer")).when(docker)
                .removeIfExistsStrict(anyString());
        ScraperCollectorManager manager = manager(docker, eksWith(cluster("k3s-1")));

        manager.removeLeftovers();

        assertThrows(IllegalStateException.class,
                () -> manager.stop("000000000000", "eu-west-1", ofCluster(scraper("s-1"))));
    }

    @Test
    void aScraperOfAClusterWithoutAnApiServerIsStoppedWithoutDocker() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        ScraperCollectorManager manager = manager(docker, eksWith(cluster(null)));

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", ofCluster(scraper("s-1")));

        verify(docker, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void aSweepADockerOutageSkippedRunsOnceTheDaemonAnswers() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(false, true);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();
        verify(docker, never()).getDockerClient();
        manager.removeLeftovers();

        verify(docker, atLeastOnce()).getDockerClient();
        manager.stop("000000000000", "eu-west-1", ranACollector(scraper("s-1")));
        verify(docker, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void onceTheLeftoversAreGoneAStopOfAScraperWithoutACollectorTouchesNoContainer() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", ranACollector(scraper("s-1")));

        verify(docker, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void aCollectorDockerDidNotRemoveIsRemovedByALaterPassThoughAResetWipedItsScraper() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        Mockito.doThrow(new IllegalStateException("Docker did not remove it")).doNothing().when(docker)
                .stopAndRemoveStrict("c-1", null);
        ScraperCollectorManager manager = manager(docker);
        manager.keepUnremoved("arn:aws:aps:eu-west-1:000000000000:scraper/s-1", "s-1", "c-1", null);

        manager.removeLeftovers();
        manager.removeLeftovers();
        manager.removeLeftovers();

        verify(docker, Mockito.times(2)).stopAndRemoveStrict("c-1", null);
    }

    @Test
    void withoutADockerDaemonACollectorDockerDidNotRemoveWaits() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        ScraperCollectorManager manager = manager(docker);
        manager.keepUnremoved("arn:aws:aps:eu-west-1:000000000000:scraper/s-1", "s-1", "c-1", null);

        manager.removeLeftovers();

        verify(docker, never()).stopAndRemoveStrict(anyString(), Mockito.any());
    }

    private static ScraperCollectorManager manager(ContainerLifecycleManager docker) {
        return manager(docker, null);
    }

    private static ScraperCollectorManager manager(ContainerLifecycleManager docker, EksService eks) {
        return new ScraperCollectorManager(null, docker, Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS),
                null, eks, null, null, null, null, null);
    }

    private static EksService eksWith(Cluster cluster) {
        EksService eks = Mockito.mock(EksService.class);
        when(eks.findAuthenticationCluster("000000000000", "eu-west-1", "c-1")).thenReturn(Optional.of(cluster));
        return eks;
    }

    private static Cluster cluster(String containerId) {
        Cluster cluster = new Cluster();
        cluster.setArn(CLUSTER_ARN);
        cluster.setContainerId(containerId);
        return cluster;
    }

    private static Scraper ofCluster(Scraper scraper) {
        scraper.setSource("{\"eksConfiguration\": {\"clusterArn\": \"" + CLUSTER_ARN + "\"}}");
        return scraper;
    }

    private static Scraper ranACollector(Scraper scraper) {
        scraper.setCollectorSubnetId("subnet-1");
        return scraper;
    }

    private static Scraper scraper(String scraperId) {
        Scraper scraper = new Scraper();
        scraper.setScraperId(scraperId);
        scraper.setArn("arn:aws:aps:eu-west-1:000000000000:scraper/" + scraperId);
        return scraper;
    }
}

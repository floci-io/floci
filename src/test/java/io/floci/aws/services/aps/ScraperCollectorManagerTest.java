package io.floci.aws.services.aps;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.RedpandaManager;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.VpcOptions;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ScraperCollectorManagerTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String WORKSPACE = "arn:aws:aps:eu-west-1:000000000000:workspace/ws-1";
    private static final String CLUSTER_ARN = "arn:aws:eks:eu-west-1:000000000000:cluster/c-1";
    private static final String DOMAIN_ARN = "arn:aws:es:eu-west-1:000000000000:domain/logs";
    private static final String SCRAPER_ARN = "arn:aws:aps:eu-west-1:000000000000:scraper/s-1";
    private static final String SOURCE_ROLE = "arn:aws:iam::000000000000:role/Source";
    private static final String TARGET_ROLE = "arn:aws:iam::000000000000:role/Target";
    /** The service-linked role of scraper {@code s-1}, which its managed exporter reads as. */
    private static final String SERVICE_ROLE = "arn:aws:iam::000000000000:role/aws-service-role/"
            + "scraper.aps.amazonaws.com/AWSServiceRoleForAmazonPrometheusScraper_s-1";
    private static final List<IamAuthorizedActions.ExporterGrant> KAFKA_GRANTS =
            IamAuthorizedActions.exporterGrants("kafkaConfiguration");
    private static final String KAFKA_CLUSTER = "arn:aws:kafka:eu-west-1:000000000000:cluster/orders/abcd-1";
    private static final RedpandaManager.SiblingBroker BROKER =
            new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.4");
    private static final String FLOCI = "http://floci:4566";
    private static final Instant MINTED = Instant.parse("2026-12-21T08:00:00Z");
    private static final long SESSION_SECONDS = 21600;

    @Test
    void theConfigurationWritesToTheWorkspaceOnFlociSignedInItsRegion() {
        String configuration = configuration("global:\n  scrape_interval: 30s\nscrape_configs:\n"
                + "  - job_name: pod_exporter\n    kubernetes_sd_configs:\n      - role: pod\n").orElseThrow();

        assertEquals("global:\n  scrape_interval: 30s\n  body_size_limit: 50MB\nscrape_configs:\n"
                + "- job_name: pod_exporter\n  kubernetes_sd_configs:\n  - role: pod\nremote_write:\n"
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
    void aScraperWritesToAnotherAccountsWorkspaceAsThatAccountsRoleAndScrapesAsItsOwn() {
        String writer = "arn:aws:iam::000000000000:role/writer";
        String source = "arn:aws:iam::000000000000:role/source";
        String otherWorkspace = WORKSPACE.replace("000000000000", "111111111111");
        String otherWriter = writer.replace("000000000000", "111111111111");
        assertEquals(Optional.empty(),
                ScraperCollectorManager.crossAccountRefusal("000000000000", "workspace", WORKSPACE, writer, source));
        // The user guide's cross-account setup: the source role is the scraper's account's, the target role the
        // workspace's.
        assertEquals(Optional.empty(), ScraperCollectorManager.crossAccountRefusal("000000000000", "workspace",
                otherWorkspace, otherWriter, source));

        assertEquals(Optional.of("The workspace " + otherWorkspace + " is not in the account of the role " + writer
                + " the scraper writes as: Floci does not write to another account's workspace yet."),
                ScraperCollectorManager.crossAccountRefusal("000000000000", "workspace", otherWorkspace, writer,
                        source));
        String otherDataset = "arn:aws:cloudwatch:eu-west-1:111111111111:dataset/default";
        assertEquals(Optional.of("The dataset " + otherDataset + " is not in the account of the role " + writer
                + " the scraper writes as: Floci does not write to another account's dataset yet."),
                ScraperCollectorManager.crossAccountRefusal("000000000000", "dataset", otherDataset, writer, source));
        String otherSource = source.replace("000000000000", "111111111111");
        assertEquals(Optional.of("The role " + otherSource + " is not in account 000000000000: a role can only be"
                + " passed to a service of its own account."),
                ScraperCollectorManager.crossAccountRefusal("000000000000", "workspace", otherWorkspace, otherWriter,
                        otherSource));

        String otherDomain = "arn:aws:es:eu-west-1:111111111111:domain/metrics";
        assertEquals(Optional.of("The OpenSearch Service domain " + otherDomain + " is not in account 000000000000:"
                + " Floci collects only from the scraper's own account."),
                ScraperCollectorManager.otherAccount("000000000000", "OpenSearch Service domain", otherDomain));
    }

    @Test
    void aWorkspaceWithACustomerManagedKeyTakesAScraperOnlyWithItsSourceAndTargetRolesInOneAccount() {
        String key = "arn:aws:kms:eu-west-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        Optional<String> refusal = Optional.of("Workspaces created with customer managed keys cannot use AWS managed"
                + " collectors for ingestion: give the scraper a role configuration with both the source and target"
                + " set to the same account.");

        assertEquals(Optional.empty(), ScraperCollectorManager.customerKeyRefusal(key, SOURCE_ROLE, TARGET_ROLE));
        assertEquals(Optional.empty(), ScraperCollectorManager.customerKeyRefusal(null, null, null));
        // The collector AWS manages, as the scraper's service-linked role, or with only one of the two roles.
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, null, null));
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, SOURCE_ROLE, null));
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, null, TARGET_ROLE));
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, SOURCE_ROLE,
                TARGET_ROLE.replace("000000000000", "111111111111")));
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, SOURCE_ROLE,
                TARGET_ROLE.replace("arn:aws:", "arn:aws-cn:")));
        assertTrue(refusal.get().length() <= 256, refusal.get());
    }

    @Test
    void eachRolesSessionIsOfThatRolesOwnAccount() {
        Clock clock = Mockito.mock(Clock.class);
        when(clock.instant()).thenReturn(MINTED);
        Scraper scraper = scraper("s-1");
        String target = "arn:aws:iam::111111111111:role/writer";
        String source = "arn:aws:iam::000000000000:role/source";
        scraper.setRoleConfiguration("{\"sourceRoleArn\": \"" + source + "\", \"targetRoleArn\": \"" + target + "\"}");
        EcsTaskRoleCredentials sessions = rotatingSessions();
        ScraperCollectorManager manager = renewingManager(Mockito.mock(ContainerLifecycleManager.class),
                Mockito.mock(ContainerCredentialsEndpoint.class), clock, scraper, null, null, null, sessions);

        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", false, false);

        // The role it writes as is the workspace's account's, as in the user guide's cross-account setup.
        verify(sessions).issue(Mockito.eq(scraper.getArn() + "#writer#" + target), Mockito.eq(target),
                Mockito.eq("111111111111"), Mockito.eq("s-1"), Mockito.any(), Mockito.eq(MINTED));
        verify(sessions, never()).issue(anyString(), Mockito.eq(target), Mockito.eq("000000000000"), anyString(),
                Mockito.any(), Mockito.any());
    }

    @Test
    void aRunningCollectorsNextSessionsAreIssuedOnlyWhileItsRolesStillLetItActAsThem() {
        Roles roles = new Roles();
        EcsTaskRoleCredentials sessions = rotatingSessions();
        Scraper scraper = scraper("s-1");
        scraper.setRoleConfiguration("{\"sourceRoleArn\": \"" + SOURCE_ROLE + "\", \"targetRoleArn\": \""
                + TARGET_ROLE + "\"}");
        ScraperCollectorManager manager = new ScraperCollectorManager(null,
                Mockito.mock(ContainerLifecycleManager.class), roles.config, null, null, null, null, sessions,
                Mockito.mock(ContainerCredentialsEndpoint.class), null, null, null, null, null, roles.service,
                roles.access, Mockito.mock(RoleResourceAccessAuthorizer.class), Clock.fixed(MINTED, ZoneOffset.UTC));

        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", false, false);

        // The check each of its sessions after the first is minted under, the endpoint's included.
        ArgumentCaptor<BooleanSupplier> renewable = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(sessions).issue(Mockito.eq(scraper.getArn() + "#writer#" + TARGET_ROLE), Mockito.eq(TARGET_ROLE),
                Mockito.eq("000000000000"), Mockito.eq("s-1"), renewable.capture(), Mockito.eq(MINTED));
        when(roles.service.refusal(SOURCE_ROLE, "000000000000", "scraper.aps.amazonaws.com", scraper.getArn(),
                List.of())).thenReturn(Optional.of("The role " + SOURCE_ROLE + " does not trust it."));
        List<String> messages = LogCapture.formattedFromThisThread(ScraperCollectorManager.class,
                () -> assertFalse(renewable.getValue().getAsBoolean()));
        assertTrue(messages.contains("AMP scraper s-1 is not issued its roles' next sessions: The role "
                + SOURCE_ROLE + " does not trust it."), messages.toString());
        when(roles.service.refusal(SOURCE_ROLE, "000000000000", "scraper.aps.amazonaws.com", scraper.getArn(),
                List.of())).thenReturn(Optional.empty());
        when(roles.access.refusal(Mockito.eq(SOURCE_ROLE), anyString(), Mockito.eq(TARGET_ROLE),
                Mockito.eq("eu-west-1"), Mockito.any())).thenReturn(Optional.of("not authorized"));
        assertFalse(renewable.getValue().getAsBoolean());
        when(roles.access.refusal(Mockito.eq(SOURCE_ROLE), anyString(), Mockito.eq(TARGET_ROLE),
                Mockito.eq("eu-west-1"), Mockito.any())).thenReturn(Optional.empty());
        assertTrue(renewable.getValue().getAsBoolean());
    }

    @Test
    void aScraperScrapesAsARoleThatTrustsAmpsScraperPrincipalForIt() {
        Roles roles = new Roles();
        when(roles.service.refusal(SOURCE_ROLE, "000000000000", "scraper.aps.amazonaws.com", SCRAPER_ARN, List.of()))
                .thenReturn(Optional.of("The role " + SOURCE_ROLE + " does not trust scraper.aps.amazonaws.com."));

        assertEquals(Optional.of("The role " + SOURCE_ROLE + " does not trust scraper.aps.amazonaws.com."),
                roles.manager.roleRefusal("000000000000", "eu-west-1", scraper(), SOURCE_ROLE, TARGET_ROLE));
        verifyNoInteractions(roles.access);
    }

    @Test
    void aScraperWritesAsItsTargetRoleOnlyAsItsSourceRoleMayAssumeItForTheScraper() {
        Roles roles = new Roles();
        when(roles.service.refusal(SOURCE_ROLE, "000000000000", "scraper.aps.amazonaws.com", SCRAPER_ARN, List.of()))
                .thenReturn(Optional.empty());
        IamAuthorizedActions.ResourceRequest request = IamAuthorizedActions.requestFor(SCRAPER_ARN).orElseThrow();
        Map<String, List<String>> keys = Map.of(request.keys().keySet().iterator().next(), List.of(SCRAPER_ARN));
        when(roles.access.refusal(SOURCE_ROLE, request.action(), TARGET_ROLE, "eu-west-1", keys))
                .thenReturn(Optional.of("not authorized"));

        assertEquals(1, request.keys().size());
        assertEquals(Optional.of("not authorized"),
                roles.manager.roleRefusal("000000000000", "eu-west-1", scraper(), SOURCE_ROLE, TARGET_ROLE));
        assertEquals(Optional.empty(),
                roles.manager.roleRefusal("000000000000", "eu-west-1", scraper(), SOURCE_ROLE, null));
    }

    @Test
    void withoutIamEnforcedAScrapersRolesAreNotDecided() {
        Roles roles = new Roles();
        when(roles.config.services().iam().enforcementEnabled()).thenReturn(false);

        assertEquals(Optional.empty(),
                roles.manager.roleRefusal("000000000000", "eu-west-1", scraper(), SOURCE_ROLE, TARGET_ROLE));
        verifyNoInteractions(roles.service, roles.access);
    }

    /** A manager deciding a scraper's roles under IAM enforcement, by the authorizers it holds. */
    private static final class Roles {
        final EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        final ServiceRoleAuthorizer service = Mockito.mock(ServiceRoleAuthorizer.class);
        final RoleAssumptionAuthorizer access = Mockito.mock(RoleAssumptionAuthorizer.class);
        final ScraperCollectorManager manager;

        Roles() {
            when(config.services().iam().enforcementEnabled()).thenReturn(true);
            manager = new ScraperCollectorManager(null, Mockito.mock(ContainerLifecycleManager.class), config, null,
                    null, null, null, null, null, null, null, null, null, null, service, access,
                    Mockito.mock(RoleResourceAccessAuthorizer.class));
        }
    }

    private static Scraper scraper() {
        Scraper scraper = new Scraper();
        scraper.setArn(SCRAPER_ARN);
        return scraper;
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
        return ScraperCollectorManager.configuration(scraper, WORKSPACE, FLOCI, null);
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

    // Catches: a VPC source's collector and exporter, left starting by a Floci that stopped, outliving their deleted
    // scraper because it has no cluster to say a collector may run.
    @Test
    void aScraperOfAVpcSourceRemovesItsCollectorAndExporterByNameThoughItStoredNoCollector() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenThrow(new IllegalStateException("the listing failed"));
        ScraperCollectorManager manager = manager(docker);
        Scraper scraper = scraper("s-1");
        scraper.setSource("{\"vpcConfiguration\": {\"subnetIds\": [\"subnet-1\"]}}");

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", scraper);

        verify(docker).removeIfExistsStrict(endsWith("aps-scraper-s-1-exporter"));
        verify(docker).removeIfExistsStrict(endsWith("aps-scraper-s-1"));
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
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        ScraperCollectorManager manager = manager(docker, null, endpoint);
        manager.keepUnremoved("arn:aws:aps:eu-west-1:000000000000:scraper/s-1", "s-1", "c-1", null, "owner-1");

        manager.removeLeftovers();
        // The container may still answer at its link-local address: no other container takes it yet.
        verify(endpoint, never()).release(anyString());
        manager.removeLeftovers();
        manager.removeLeftovers();

        verify(docker, Mockito.times(2)).stopAndRemoveStrict("c-1", null);
        verify(endpoint).release("owner-1");
    }

    @Test
    void theNextCollectorOfAScraperGivesBackWhatItsEarlierUnremovedOneHeld() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        ScraperCollectorManager manager = manager(docker, null, endpoint);
        String scraperArn = "arn:aws:aps:eu-west-1:000000000000:scraper/s-1";
        manager.keepUnremoved(scraperArn, "s-1", "c-1", null, "owner-1");

        // Its name is the next one's, so the next one's start removes it.
        manager.removeEarlier(scraperArn, "floci-aps-scraper-s-1");
        manager.keepUnremoved(scraperArn, "s-1", "c-2", null, "owner-2");
        manager.removeLeftovers();

        verify(docker).removeIfExistsStrict("floci-aps-scraper-s-1");
        verify(docker).stopAndRemoveStrict("c-1", null);
        verify(endpoint).release("owner-1");
        verify(endpoint).release("owner-2");
    }

    // Catches: a collector removed while its Kafka exporter still holds the collector's network namespace, and the
    // addresses in it.
    @Test
    void aLeftCollectorsKafkaExporterGoesBeforeItAndItsAddressesAfterBoth() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        ScraperCollectorManager manager = manager(docker, null, endpoint);
        String scraperArn = "arn:aws:aps:eu-west-1:000000000000:scraper/s-1";
        manager.keepUnremoved(scraperArn, "s-1", "c-1", null, "owner-1", "e-1");

        manager.removeEarlier(scraperArn, "floci-aps-scraper-s-1");

        InOrder order = Mockito.inOrder(docker, endpoint);
        order.verify(docker).removeIfExistsStrict("floci-aps-scraper-s-1-exporter");
        order.verify(docker).removeIfExistsStrict("floci-aps-scraper-s-1");
        order.verify(docker).stopAndRemoveStrict("e-1", null);
        order.verify(docker).stopAndRemoveStrict("c-1", null);
        order.verify(endpoint).release("owner-1");
    }

    // Catches: a collector on Docker's default bridge, configured by its name, left without the broker's hosts entry
    // its Kafka exporter needs, as that bridge names no container.
    @Test
    void onlyAUserDefinedNetworkResolvesContainerNames() {
        assertTrue(ScraperCollectorManager.resolvesContainerNames("floci-net"));
        assertFalse(ScraperCollectorManager.resolvesContainerNames("bridge"));
        assertFalse(ScraperCollectorManager.resolvesContainerNames("default"));
        assertFalse(ScraperCollectorManager.resolvesContainerNames(null));
    }

    // Catches: an exporter left reading a broker that was replaced, at an address the collector's hosts entry no longer
    // names on the default bridge.
    @Test
    void aCollectorWhoseClustersBrokerMovedRestartsWithItsExporterFirstOut() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(), Mockito.anyBoolean()))
                .thenReturn(true);
        String kafkaCluster = "arn:aws:kafka:eu-west-1:000000000000:cluster/orders/abcd-1";
        MskCluster cluster = new MskCluster();
        MskService msk = Mockito.mock(MskService.class);
        when(msk.getClusterForAccount("000000000000", kafkaCluster)).thenReturn(Optional.of(cluster));
        RedpandaManager.SiblingBroker first = new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.4");
        RedpandaManager redpanda = Mockito.mock(RedpandaManager.class);
        when(redpanda.siblingBroker(cluster)).thenReturn(Optional.of(first),
                Optional.of(new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.9")));
        Scraper scraper = scraper("s-1");
        scraper.setExporters("[{\"kafkaConfiguration\":{\"clusterArn\":\"" + kafkaCluster + "\"}}]");
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, msk, redpanda);
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                new ScraperCollectorManager.ExporterRun("kafka-exporter-image", KafkaExporter.command(
                        first.bootstrap(), KafkaExporter.unchecked(KAFKA_GRANTS,
                                ManagedExporter.of(scraper.getExporters()).configuration())), first, Map.of()));

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()), "the same broker keeps the collector");
        manager.refresh();

        assertFalse(manager.runs(scraper.getArn()));
        InOrder order = Mockito.inOrder(docker);
        order.verify(docker).stopAndConfirmRemoved("e-1", null, 5, false);
        order.verify(docker).stopAndConfirmRemoved(Mockito.eq("c-1"), Mockito.any(), Mockito.eq(5), Mockito.eq(false));
    }

    // Catches: a collector left reading a topic the cluster's policy no longer allows the scraper's service-linked
    // role, or what it reads decided for another role than that one.
    @Test
    void aCollectorWhoseClusterPolicyStopsAllowingATopicRestartsWithItsExporterFirstOut() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(), Mockito.anyBoolean()))
                .thenReturn(true);
        MskCluster cluster = kafkaCluster();
        RedpandaManager redpanda = listingBroker(cluster);
        RoleResourceAccessAuthorizer roleAccess = allowingTheServiceRole();
        when(roleAccess.resourceRefusal(SERVICE_ROLE, "kafka-cluster:DescribeTopic",
                "arn:aws:kafka:eu-west-1:000000000000:topic/orders/abcd-1/payments", "eu-west-1"))
                .thenReturn(Optional.empty(), Optional.of("the cluster's policy no longer allows it"));
        Scraper scraper = kafkaScraper();
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, mskWith(cluster), redpanda, null, rotatingSessions(),
                roleAccess);
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                everythingListedRun(scraper));

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()), "a policy allowing everything keeps the collector");
        manager.refresh();

        assertFalse(manager.runs(scraper.getArn()));
        InOrder order = Mockito.inOrder(docker);
        order.verify(docker).stopAndConfirmRemoved("e-1", null, 5, false);
        order.verify(docker).stopAndConfirmRemoved(Mockito.eq("c-1"), Mockito.any(), Mockito.eq(5), Mockito.eq(false));
    }

    // Catches: a collector and its exporter stopped because the broker failed once to list what the policy is decided
    // on, which says nothing of what the policy allows, so a busy broker leaves a gap in the scraper's metrics.
    @Test
    void aBrokerThatFailsToListKeepsTheCollectorAndItsExporterAsTheyRun() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        MskCluster cluster = kafkaCluster();
        RedpandaManager redpanda = listingBroker(cluster);
        when(redpanda.listTopics(cluster)).thenReturn(Optional.empty(), Optional.of(List.of("orders", "payments")));
        Scraper scraper = kafkaScraper();
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, mskWith(cluster), redpanda, null, rotatingSessions(),
                allowingTheServiceRole());
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                everythingListedRun(scraper));

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()), "a broker that fails to list keeps the exporter as it runs");
        manager.refresh();

        assertTrue(manager.runs(scraper.getArn()), "listing again, it reads what it read");
        verify(docker, never()).stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyBoolean());
    }

    // Catches: an exporter restarted while the domain's node runs where it did, or one left reading a domain
    // recreated under the same name, which "gets a new endpoint" that AWS's scraper does not follow until an update.
    @Test
    void aCollectorKeepsItsOpenSearchExporterOnTheResolvedDomainsNodeAndNotOnARecreatedOne() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(), Mockito.anyBoolean()))
                .thenReturn(true);
        when(docker.resolveContainerNetworkIp("os-1", null)).thenReturn("172.17.0.5");
        OpenSearchService openSearch = Mockito.mock(OpenSearchService.class);
        when(openSearch.findDomainForAccount("000000000000", DOMAIN_ARN))
                .thenReturn(Optional.of(domain(1, "os-1")), Optional.of(domain(2, "os-1")));
        Scraper scraper = openSearchScraper();
        scraper.setOpenSearchDomainCreatedAt(created(1));
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, null, null, openSearch);
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                new ScraperCollectorManager.ExporterRun("opensearch-exporter-image",
                        OpenSearchExporter.command("172.17.0.5"), null, Map.of()));

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()), "the resolved domain's node keeps the collector");
        manager.refresh();

        assertFalse(manager.runs(scraper.getArn()), "a recreated domain is not the one the scraper resolved");
        InOrder order = Mockito.inOrder(docker);
        order.verify(docker).stopAndConfirmRemoved("e-1", null, 5, false);
        order.verify(docker).stopAndConfirmRemoved(Mockito.eq("c-1"), Mockito.any(), Mockito.eq(5), Mockito.eq(false));
    }

    // Catches: a scraper running for a domain its collector cannot collect from as AWS's does, or one that resolves
    // the domain again on every start and so follows a recreated domain AWS's scraper does not.
    @Test
    void aScrapersOpenSearchDomainIsResolvedOnceAndOnlyWhenItCanBeCollectedFrom() {
        Domain deleted = domain(0, "os-0");
        deleted.setDeleted(true);
        Domain open = domain(1, "os-1");
        open.setVpcOptions(null);
        OpenSearchService openSearch = Mockito.mock(OpenSearchService.class);
        when(openSearch.findDomainForAccount("000000000000", DOMAIN_ARN)).thenReturn(Optional.empty(),
                Optional.of(deleted), Optional.of(open), Optional.of(domain(3, "os-3")));
        Scraper scraper = openSearchScraper();
        ScraperCollectorManager manager = renewingManager(Mockito.mock(ContainerLifecycleManager.class),
                Mockito.mock(ContainerCredentialsEndpoint.class), Clock.fixed(MINTED, ZoneOffset.UTC), scraper, null,
                null, openSearch);
        ManagedExporter exporter = ManagedExporter.of(scraper.getExporters());

        assertTrue(manager.resolveDomain("111111111111", scraper, exporter).orElseThrow()
                .endsWith("Floci collects only from the scraper's own account."));
        assertTrue(manager.resolveDomain("000000000000", scraper, exporter).orElseThrow().endsWith("does not exist."));
        assertTrue(manager.resolveDomain("000000000000", scraper, exporter).orElseThrow().endsWith("does not exist."));
        assertTrue(manager.resolveDomain("000000000000", scraper, exporter).orElseThrow().contains("public access"));
        assertNull(scraper.getOpenSearchDomainCreatedAt());
        assertEquals(Optional.empty(), manager.resolveDomain("000000000000", scraper, exporter));
        assertEquals(created(3), scraper.getOpenSearchDomainCreatedAt());
        assertEquals(Optional.empty(), manager.resolveDomain("000000000000", scraper, exporter));

        verify(openSearch, Mockito.times(4)).findDomainForAccount("000000000000", DOMAIN_ARN);
    }

    // Catches: a domain with fine-grained access control left unresolved, or its exporter given anything but the node's
    // address and no credentials: AWS's collector reads it unsigned like any other domain, and the plugin refuses it.
    @Test
    void aDomainWithFineGrainedAccessControlIsResolvedAndItsNodeReadUnsigned() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.resolveContainerNetworkIp("os-1", null)).thenReturn("172.17.0.5");
        Domain guarded = domain(1, "os-1");
        guarded.setSecurityPluginEnabled(true);
        OpenSearchService openSearch = Mockito.mock(OpenSearchService.class);
        when(openSearch.findDomainForAccount("000000000000", DOMAIN_ARN)).thenReturn(Optional.of(guarded));
        Scraper scraper = openSearchScraper();
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, null, null, openSearch);

        assertEquals(Optional.empty(),
                manager.resolveDomain("000000000000", scraper, ManagedExporter.of(scraper.getExporters())));
        assertEquals(created(1), scraper.getOpenSearchDomainCreatedAt());
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                new ScraperCollectorManager.ExporterRun("opensearch-exporter-image",
                        List.of("--es.uri=http://172.17.0.5:9200", "--es.all", "--es.indices", "--es.indices_settings",
                                "--es.shards", "--collector.clustersettings"), null, Map.of()));
        manager.refresh();

        assertTrue(manager.runs(scraper.getArn()), "the exporter reading the node unsigned is the one it wants");
        verify(docker, never()).stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyBoolean());
    }

    @Test
    void withoutADockerDaemonACollectorDockerDidNotRemoveWaits() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        ScraperCollectorManager manager = manager(docker);
        manager.keepUnremoved("arn:aws:aps:eu-west-1:000000000000:scraper/s-1", "s-1", "c-1", null, "owner-1");

        manager.removeLeftovers();

        verify(docker, never()).stopAndRemoveStrict(anyString(), Mockito.any());
    }

    @Test
    void aCloudWatchCollectorHandedKeysStopsOnceTheyRotateForTheReconcileToStartItWithTheNext() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        when(docker.stopAndConfirmRemoved("c-1", null, 5, false)).thenReturn(true);
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        Clock clock = Mockito.mock(Clock.class);
        // Started, a minute later, then within the last five minutes of its session.
        when(clock.instant()).thenReturn(MINTED, MINTED.plusSeconds(60), MINTED.plusSeconds(SESSION_SECONDS - 60));
        Scraper scraper = scraper("s-1");
        ScraperCollectorManager manager = renewingManager(docker, endpoint, clock, scraper);
        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", true, true);

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()));
        verify(docker, never()).stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyBoolean());

        manager.refresh();
        assertFalse(manager.runs(scraper.getArn()));
        verify(docker).stopAndConfirmRemoved("c-1", null, 5, false);
        verify(endpoint).release(anyString());
    }

    @Test
    void aCloudWatchCollectorReadingTheEndpointKeepsRunningAsItsSessionRotates() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        DockerClient client = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(docker.getDockerClient()).thenReturn(client);
        Clock clock = Mockito.mock(Clock.class);
        when(clock.instant()).thenReturn(MINTED, MINTED.plusSeconds(SESSION_SECONDS - 60));
        Scraper scraper = scraper("s-1");
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                clock, scraper);
        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", true, false);

        manager.refresh();

        assertTrue(manager.runs(scraper.getArn()));
        verify(docker, never()).stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyBoolean());
        // Only its cluster token is copied in, as it is older than five minutes.
        verify(client, Mockito.times(1)).copyArchiveToContainerCmd("c-1");
    }

    /**
     * A manager on {@code clock} whose role sessions rotate as {@link EcsTaskRoleCredentials} rotates them: one session
     * until its last five minutes, the next from then on.
     */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper) {
        return renewingManager(docker, endpoint, clock, scraper, null, null);
    }

    /** {@link #renewingManager} finding Kafka clusters in {@code msk} and their brokers through {@code redpanda}. */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, MskService msk, RedpandaManager redpanda) {
        return renewingManager(docker, endpoint, clock, scraper, msk, redpanda, null);
    }

    /**
     * {@link #renewingManager} finding OpenSearch domains in {@code openSearch} as well, its exporters' images named
     * {@code kafka-exporter-image} and {@code opensearch-exporter-image}, on Docker's default network.
     */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, MskService msk, RedpandaManager redpanda,
                                                           OpenSearchService openSearch) {
        return renewingManager(docker, endpoint, clock, scraper, msk, redpanda, openSearch, rotatingSessions());
    }

    /** Role sessions that rotate as {@link EcsTaskRoleCredentials} rotates them, each role's at one path. */
    private static EcsTaskRoleCredentials rotatingSessions() {
        EcsTaskRoleCredentials sessions = Mockito.mock(EcsTaskRoleCredentials.class);
        when(sessions.issue(anyString(), anyString(), anyString(), anyString(), Mockito.any(), Mockito.any()))
                .thenReturn(Optional.of("/v2/credentials/1"));
        Instant rotated = MINTED.plusSeconds(SESSION_SECONDS - 300);
        when(sessions.resolveByPath(Mockito.eq("/v2/credentials/1"), Mockito.any())).thenAnswer(call ->
                Optional.of(session(call.<Instant>getArgument(1).isBefore(rotated) ? "ASIAFIRST" : "ASIANEXT")));
        return sessions;
    }

    /** {@link #renewingManager} with its role sessions issued by {@code sessions}. */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, MskService msk, RedpandaManager redpanda,
                                                           OpenSearchService openSearch,
                                                           EcsTaskRoleCredentials sessions) {
        return renewingManager(docker, endpoint, clock, scraper, msk, redpanda, openSearch, sessions, null);
    }

    /**
     * {@link #renewingManager} under IAM enforcement when {@code roleAccess} is given, which decides what the
     * scraper's service-linked role, {@link #SERVICE_ROLE}, may read.
     */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, MskService msk, RedpandaManager redpanda,
                                                           OpenSearchService openSearch,
                                                           EcsTaskRoleCredentials sessions,
                                                           RoleResourceAccessAuthorizer roleAccess) {
        scraper.setRoleArn(SERVICE_ROLE);
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(roleAccess != null);
        when(config.services().aps().kafkaExporterImage()).thenReturn("kafka-exporter-image");
        when(config.services().aps().opensearchExporterImage()).thenReturn("opensearch-exporter-image");
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        when(containers.resolveDockerNetwork(Mockito.any())).thenReturn(Optional.empty());
        return new ScraperCollectorManager(containers, docker, config, null, null, null, null, sessions, endpoint, null,
                null, msk, redpanda, openSearch, null, null, roleAccess, clock);
    }

    /** The MSK cluster {@link #KAFKA_CLUSTER}. */
    private static MskCluster kafkaCluster() {
        MskCluster cluster = new MskCluster();
        cluster.setClusterArn(KAFKA_CLUSTER);
        return cluster;
    }

    private static MskService mskWith(MskCluster cluster) {
        MskService msk = Mockito.mock(MskService.class);
        when(msk.getClusterForAccount("000000000000", cluster.getClusterArn())).thenReturn(Optional.of(cluster));
        return msk;
    }

    /** The broker of {@code cluster} at {@link #BROKER}, listing topics orders and payments and group g1. */
    private static RedpandaManager listingBroker(MskCluster cluster) {
        RedpandaManager redpanda = Mockito.mock(RedpandaManager.class);
        when(redpanda.siblingBroker(cluster)).thenReturn(Optional.of(BROKER));
        when(redpanda.listTopics(cluster)).thenReturn(Optional.of(List.of("orders", "payments")));
        when(redpanda.listGroups(cluster)).thenReturn(Optional.of(List.of("g1")));
        return redpanda;
    }

    /** IAM allowing {@link #SERVICE_ROLE} whatever it asks in eu-west-1, and refusing any other role. */
    private static RoleResourceAccessAuthorizer allowingTheServiceRole() {
        RoleResourceAccessAuthorizer roleAccess = Mockito.mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.resourceRefusal(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of("not the scraper's service-linked role"));
        when(roleAccess.resourceRefusal(Mockito.eq(SERVICE_ROLE), anyString(), anyString(), Mockito.eq("eu-west-1")))
                .thenReturn(Optional.empty());
        return roleAccess;
    }

    /** Scraper {@code s-1} with a managed Kafka exporter reading {@link #KAFKA_CLUSTER}. */
    private static Scraper kafkaScraper() {
        Scraper scraper = scraper("s-1");
        scraper.setExporters("[{\"kafkaConfiguration\":{\"clusterArn\":\"" + KAFKA_CLUSTER + "\"}}]");
        return scraper;
    }

    /** The run of {@code scraper}'s exporter against {@link #BROKER} reading all {@link #listingBroker} lists. */
    private static ScraperCollectorManager.ExporterRun everythingListedRun(Scraper scraper) {
        KafkaExporter.Access access = KafkaExporter.access(KAFKA_GRANTS, KAFKA_CLUSTER,
                ManagedExporter.of(scraper.getExporters()).configuration(),
                member -> Optional.of(member.equals(KafkaExporter.TOPIC_FILTER) ? List.of("orders", "payments")
                        : List.of("g1")), (action, arn) -> true).orElseThrow();
        return new ScraperCollectorManager.ExporterRun("kafka-exporter-image",
                KafkaExporter.command(BROKER.bootstrap(), access), BROKER, ScraperCollectorManager.keptByLabel(access));
    }

    private static SessionCredential session(String accessKeyId) {
        return new SessionCredential(accessKeyId, "secret", "token", "arn:aws:iam::000000000000:role/r",
                MINTED.plusSeconds(SESSION_SECONDS), null, "000000000000");
    }

    private static Cluster namedCluster() {
        Cluster cluster = cluster("k3s-1");
        cluster.setName("c-1");
        return cluster;
    }

    private static ScraperCollectorManager manager(ContainerLifecycleManager docker) {
        return manager(docker, null);
    }

    private static ScraperCollectorManager manager(ContainerLifecycleManager docker, EksService eks) {
        return manager(docker, eks, Mockito.mock(ContainerCredentialsEndpoint.class));
    }

    private static ScraperCollectorManager manager(ContainerLifecycleManager docker, EksService eks,
                                                   ContainerCredentialsEndpoint endpoint) {
        return new ScraperCollectorManager(null, docker, Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS),
                null, eks, null, null, null, endpoint, null, null, null, null, null, null, null, null);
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

    private static Scraper openSearchScraper() {
        Scraper scraper = scraper("s-1");
        scraper.setExporters("[{\"openSearchConfiguration\":{\"domainArn\":\"" + DOMAIN_ARN + "\"}}]");
        return scraper;
    }

    /**
     * The domain {@link #DOMAIN_ARN} names, with VPC access, as created the {@code n}th time: every one has its ARN's
     * {@code DomainId}, as OpenSearch gives a domain created again under its name, and its node runs in
     * {@code containerId}.
     */
    private static Domain domain(int n, String containerId) {
        Domain domain = new Domain();
        domain.setDomainId("000000000000/logs");
        domain.setCreatedAt(created(n));
        domain.setArn(DOMAIN_ARN);
        domain.setContainerId(containerId);
        domain.setVpcOptions(new VpcOptions());
        return domain;
    }

    /** When the domain {@link #DOMAIN_ARN} names was created the {@code n}th time. */
    private static Instant created(int n) {
        return Instant.parse("2026-12-22T10:00:00.123456789Z").plusSeconds(n);
    }
}

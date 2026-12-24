package io.floci.aws.services.aps;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.RequestReceipt;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.aps.model.ScraperLoggingConfiguration;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApsScraperServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String CLUSTER = "arn:aws:eks:us-east-1:000000000000:cluster/metrics";
    private static final String OTHER_CLUSTER = "arn:aws:eks:us-east-1:000000000000:cluster/other";
    private static final String WORKSPACE = "arn:aws:aps:us-east-1:000000000000:workspace/ws-1";
    private static final String OTHER_WORKSPACE = "arn:aws:aps:us-east-1:000000000000:workspace/ws-2";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:000000000000:log-group:scrapers:*";
    private static final String MISSING_GROUP_ARN = "arn:aws:logs:us-east-1:000000000000:log-group:missing:*";
    private static final String KAFKA_CLUSTER = "arn:aws:kafka:us-east-1:000000000000:cluster/orders/abcd-1";
    private static final String KAFKA_CONFIGURATION = Base64.getEncoder().encodeToString(
            "scrape_configs:\n  - job_name: kafka-exporter\n".getBytes(StandardCharsets.UTF_8));
    private static final String DOMAIN = "arn:aws:es:us-east-1:000000000000:domain/logs";
    private static final String OPENSEARCH_CONFIGURATION = Base64.getEncoder().encodeToString(
            "scrape_configs:\n  - job_name: opensearch-exporter\n".getBytes(StandardCharsets.UTF_8));
    private static final String CONFIGURATION = Base64.getEncoder().encodeToString(
            "global:\n  scrape_interval: 30s\nscrape_configs: []\n".getBytes(StandardCharsets.UTF_8));
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String ROLE_PREFIX = "AWSServiceRoleForAmazonPrometheusScraper_";
    private static final String ROLE_ID_PREFIX = "AROASCRAPER";

    private final FakeCollectors collectors = new FakeCollectors();
    private final ScraperAccessEntries accessEntries = Mockito.mock(ScraperAccessEntries.class);
    private final Queue<Runnable> pending = new ArrayDeque<>();
    /** The MSK clusters the service finds, by ARN. */
    private final Map<String, MskCluster> mskClusters = new HashMap<>();
    private IamService iam;
    private ApsScraperStore store;
    private ApsScraperService service;
    private ApsService aps;
    private boolean runAtOnce = true;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        iam = Mockito.mock(IamService.class);
        when(iam.ensureServiceLinkedRole(anyString(), anyString(), isNull())).thenAnswer(invocation -> {
            IamRole role = new IamRole();
            role.setArn("arn:aws:iam::000000000000:role/aws-service-role/scraper.aps.amazonaws.com/"
                    + ROLE_PREFIX + invocation.getArgument(1));
            role.setRoleId(ROLE_ID_PREFIX + invocation.getArgument(1));
            return role;
        });
        store = new ApsScraperStore(storageFactory);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        service = new ApsScraperService(store, regionResolver, iam, collectors, accessEntries,
                (name, region) -> "scrapers".equals(name) && REGION.equals(region),
                (accountId, clusterArn) -> Optional.ofNullable(mskClusters.get(clusterArn)),
                task -> {
                    if (runAtOnce) {
                        task.run();
                    } else {
                        pending.add(task);
                    }
                }, true);
        aps = new ApsService(storageFactory, regionResolver,
                new ApsEndpointFormatter(false, null, "http://localhost:4566"),
                Mockito.mock(TlsCertificateManager.class), Mockito.mock(CortexAdminClient.class),
                () -> "http://floci.test:4566", new ApsLoggingStore(storageFactory), (name, region) -> false, store);
    }

    @Test
    void aCreatedScraperIsCreatingThenActiveOnceItsCollectorRuns() {
        runAtOnce = false;
        Scraper created = service.createScraper(REGION, request(CLUSTER, WORKSPACE, "t-1"));

        assertEquals("CREATING", created.getStatus());
        assertTrue(created.getScraperId().matches("s-[0-9a-f-]{36}"), created.getScraperId());
        assertEquals("arn:aws:aps:us-east-1:000000000000:scraper/" + created.getScraperId(), created.getArn());
        assertEquals("CREATING", service.describeScraper(REGION, created.getScraperId()).getStatus());

        runPending();

        Scraper described = service.describeScraper(REGION, created.getScraperId());
        assertEquals("ACTIVE", described.getStatus());
        assertNull(described.getStatusReason());
        assertEquals(List.of(created.getScraperId()), collectors.started);
        assertEquals("subnet-1", described.getCollectorSubnetId());
    }

    @Test
    void theScrapersRoleIsItsOwnServiceLinkedRoleNamedWithItsId() {
        Scraper created = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null));

        String suffix = created.getScraperId().substring(2, 17);
        verify(iam).ensureServiceLinkedRole(eq("scraper.aps.amazonaws.com"), eq(suffix), isNull());
        assertTrue(service.describeScraper(REGION, created.getScraperId()).getRoleArn()
                .endsWith("/" + roleName(created.getScraperId())));
    }

    @Test
    void aCollectorThatCannotStartFailsTheCreationWithItsReason() {
        collectors.failure = "The Amazon EKS cluster " + CLUSTER + " does not exist.";

        Scraper created = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null));

        Scraper described = service.describeScraper(REGION, created.getScraperId());
        assertEquals("CREATION_FAILED", described.getStatus());
        assertEquals("The Amazon EKS cluster " + CLUSTER + " does not exist.", described.getStatusReason());
    }

    @Test
    void aCreatedScraperGetsItsAccessEntryOnceActiveAndItsDeleteRemovesIt() {
        runAtOnce = false;
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        verify(accessEntries, never()).grant(anyString(), anyString(), any());

        runPending();
        String role = "/" + roleName(scraperId);
        verify(accessEntries).grant(eq(ACCOUNT), eq(REGION), argThat(scraper -> scraperId.equals(scraper.getScraperId())
                && scraper.getRoleArn().endsWith(role)));
        service.updateScraper(REGION, scraperId, JSON.createObjectNode()
                .set("destination", destination(OTHER_WORKSPACE)));
        runPending();
        verify(accessEntries, never()).revoke(anyString(), anyString(), any());

        service.deleteScraper(REGION, scraperId, null);
        runPending();
        verify(accessEntries).revoke(eq(ACCOUNT), eq(REGION),
                argThat(scraper -> scraperId.equals(scraper.getScraperId())));
        // The update that settled ACTIVE again asked for the entry again, which keeps the one the role has.
        verify(accessEntries, times(2)).grant(anyString(), anyString(), any());
    }

    @Test
    void aScraperWhoseCreationFailedGetsItsAccessEntryOnceAnUpdateMakesItActive() {
        collectors.failure = "The workspace " + WORKSPACE + " does not exist.";
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        verify(accessEntries, never()).grant(anyString(), anyString(), any());
        collectors.failure = null;

        service.updateScraper(REGION, scraperId, JSON.createObjectNode()
                .set("destination", destination(OTHER_WORKSPACE)));

        assertEquals("ACTIVE", service.describeScraper(REGION, scraperId).getStatus());
        verify(accessEntries).grant(eq(ACCOUNT), eq(REGION),
                argThat(scraper -> scraperId.equals(scraper.getScraperId())));
    }

    @Test
    void anAccessEntryNotMadeLeavesTheScraperCreatingUntilTheNextTickMakesIt() {
        doThrow(new IllegalStateException("storage")).doNothing().when(accessEntries)
                .grant(anyString(), anyString(), any());

        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();

        assertEquals("CREATING", service.describeScraper(REGION, scraperId).getStatus());
        service.reconcile();
        assertEquals("ACTIVE", service.describeScraper(REGION, scraperId).getStatus());
        verify(accessEntries, times(2)).grant(eq(ACCOUNT), eq(REGION),
                argThat(scraper -> scraperId.equals(scraper.getScraperId())));
    }

    @Test
    void anAccessEntryNotDeletedKeepsTheScraperDeletingAndTheOthersAreStillReconciled() {
        String failing = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        String other = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        // Both deletes are left to the next pass, as after a restart.
        runAtOnce = false;
        service.deleteScraper(REGION, failing, null);
        service.deleteScraper(REGION, other, null);
        pending.clear();
        runAtOnce = true;
        doThrow(new IllegalStateException("storage")).doNothing().when(accessEntries)
                .revoke(eq(ACCOUNT), eq(REGION), argThat(scraper -> failing.equals(scraper.getScraperId())));

        service.reconcile();

        assertEquals("DELETING", service.describeScraper(REGION, failing).getStatus());
        assertThrows(AwsException.class, () -> service.describeScraper(REGION, other));
        service.reconcile();
        assertThrows(AwsException.class, () -> service.describeScraper(REGION, failing));
    }

    @Test
    void aDeletedScrapersServiceLinkedRoleIsDeletedWithItOnceItsCollectorIsGone() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        collectors.failedStops = 1;

        service.deleteScraper(REGION, scraperId, null);

        verify(iam, never()).deleteServiceLinkedRoleIfPresent(anyString(), any());
        service.reconcile();
        // Only the role its create got: one made since under the same name has another id, and IAM leaves it.
        verify(iam).deleteServiceLinkedRoleIfPresent(roleName(scraperId), ROLE_ID_PREFIX + scraperId.substring(2, 17));
        verify(iam, never()).deleteServiceLinkedRoleIfPresent(anyString());
    }

    @Test
    void aScraperStoredBeforeItsRolesIdWasKeptLeavesTheRoleAsItIs() {
        when(iam.ensureServiceLinkedRole(anyString(), anyString(), isNull())).thenAnswer(invocation -> {
            IamRole role = new IamRole();
            role.setArn("arn:aws:iam::000000000000:role/aws-service-role/scraper.aps.amazonaws.com/"
                    + ROLE_PREFIX + invocation.getArgument(1));
            return role;
        });
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();

        service.deleteScraper(REGION, scraperId, null);

        assertThrows(AwsException.class, () -> service.describeScraper(REGION, scraperId));
        verify(iam, never()).deleteServiceLinkedRoleIfPresent(anyString(), any());
        verify(iam, never()).deleteServiceLinkedRoleIfPresent(anyString());
    }

    @Test
    void aServiceLinkedRoleNotDeletedKeepsTheScraperDeletingUntilTheNextPass() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        doThrow(new IllegalStateException("storage")).doNothing().when(iam)
                .deleteServiceLinkedRoleIfPresent(eq(roleName(scraperId)), anyString());

        service.deleteScraper(REGION, scraperId, null);

        assertEquals("DELETING", service.describeScraper(REGION, scraperId).getStatus());
        service.reconcile();
        assertThrows(AwsException.class, () -> service.describeScraper(REGION, scraperId));
    }

    @Test
    void aScraperThatFailsToBeCreatedGetsNoAccessEntry() {
        collectors.failure = "The Amazon EKS cluster " + CLUSTER + " does not exist.";

        service.createScraper(REGION, request(CLUSTER, WORKSPACE, null));

        verify(accessEntries, never()).grant(anyString(), anyString(), any());
    }

    @Test
    void aScraperWhoseCollectorDockerDidNotRemoveKeepsItsAccessEntryUntilItIsGone() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        collectors.failedStops = 1;

        service.deleteScraper(REGION, scraperId, null);

        verify(accessEntries, never()).revoke(anyString(), anyString(), any());
        service.reconcile();
        verify(accessEntries).revoke(eq(ACCOUNT), eq(REGION), any());
    }

    @Test
    void aVpcSourceRunsItsCollector() {
        ObjectNode request = kafkaRequest(CONFIGURATION, null);
        request.remove("exporters");

        Scraper created = service.createScraper(REGION, request);

        assertEquals("ACTIVE", service.describeScraper(REGION, created.getScraperId()).getStatus());
        assertEquals(List.of(created.getScraperId()), collectors.started);
    }

    @Test
    void aKafkaExporterOfAClusterThatMeetsThePrerequisitesRuns() {
        mskClusters.put(KAFKA_CLUSTER, kafkaCluster());

        Scraper created = service.createScraper(REGION, kafkaRequest(KAFKA_CONFIGURATION, "^orders.*$"));

        assertEquals("ACTIVE", service.describeScraper(REGION, created.getScraperId()).getStatus());
    }

    // Catches: a scraper accepted for a Kafka exporter that can never collect, where AWS validates the cluster, its
    // filters and the configuration's job when the scraper is created.
    @Test
    void aKafkaExporterThatCannotRunIsAValidationExceptionAndMakesNoScraper() {
        AwsException missing = assertThrows(AwsException.class,
                () -> service.createScraper(REGION, kafkaRequest(KAFKA_CONFIGURATION, null)));
        mskClusters.put(KAFKA_CLUSTER, kafkaCluster());
        AwsException unanchored = assertThrows(AwsException.class,
                () -> service.createScraper(REGION, kafkaRequest(KAFKA_CONFIGURATION, "orders")));
        AwsException withoutJob = assertThrows(AwsException.class,
                () -> service.createScraper(REGION, kafkaRequest(CONFIGURATION, null)));

        assertEquals("ValidationException", missing.getErrorCode());
        assertTrue(missing.getMessage().endsWith("does not exist."), missing.getMessage());
        assertTrue(unanchored.getMessage().startsWith("kafkaConfiguration.topicFilter"), unanchored.getMessage());
        assertTrue(withoutJob.getMessage().contains("kafka-exporter"), withoutJob.getMessage());
        assertTrue(service.listScrapers(REGION, Map.of(), null, null).items().isEmpty());
    }

    // Catches: an account's scraper past the user guide's "maximum of 10" per Region made, or refused as anything but
    // the quota it is; a retry of a create, by its token, refused once the Region is full.
    @Test
    void anAccountsScrapersInARegionStopAtTheGuidesMaximum() {
        long most = ScraperLimits.maxScrapers();
        String first = service.createScraper(REGION, request(CLUSTER, WORKSPACE, "t-0")).getScraperId();
        for (long made = 1; made < most; made++) {
            service.createScraper(REGION, request(CLUSTER, WORKSPACE, "t-" + made));
        }

        AwsException refused = assertThrows(AwsException.class,
                () -> service.createScraper(REGION, request(CLUSTER, WORKSPACE, "t-past")));

        assertEquals("ServiceQuotaExceededException", refused.getErrorCode());
        assertEquals(402, refused.getHttpStatus());
        assertEquals("You can have a maximum of 10 Amazon Managed Service for Prometheus scrapers per region per "
                + "account.", refused.getMessage());
        assertEquals(Map.of("serviceCode", "aps"), refused.getExtendedData());
        assertEquals(most, service.listScrapers(REGION, Map.of(), null, null).items().size());
        assertEquals(first, service.createScraper(REGION, request(CLUSTER, WORKSPACE, "t-0")).getScraperId());
    }

    // Catches: a configuration the user guide says a scraper's can't be, a scrape interval under its 30 seconds or a
    // target named by a host, accepted by a create or by an update, or refused as anything but a field's validation.
    @Test
    void aConfigurationPastTheGuidesLimitationsIsRefusedByACreateAndAnUpdate() {
        ObjectNode fast = request(CLUSTER, WORKSPACE, null);
        fast.putObject("scrapeConfiguration").put("configurationBlob", base64("global:\n  scrape_interval: 15s\n"));
        AwsException created = assertThrows(AwsException.class, () -> service.createScraper(REGION, fast));
        Scraper scraper = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null));
        ObjectNode named = JSON.createObjectNode();
        named.putObject("scrapeConfiguration").put("configurationBlob", base64(
                "scrape_configs:\n  - job_name: app\n    static_configs:\n      - targets: [app.internal:8080]\n"));
        AwsException updated = assertThrows(AwsException.class,
                () -> service.updateScraper(REGION, scraper.getScraperId(), named));

        assertEquals("ValidationException", created.getErrorCode());
        assertEquals(Map.of("reason", "FIELD_VALIDATION_FAILED"), created.getExtendedData());
        assertEquals("The global has scrape_interval 15s: The scraper config can't specify a scrape interval of less "
                + "than 30 seconds.", created.getMessage());
        assertEquals("ValidationException", updated.getErrorCode());
        assertTrue(updated.getMessage().startsWith("The job app has the target app.internal:8080: Targets in the "
                + "static_config must be specified as IP addresses."), updated.getMessage());
        assertEquals(1, service.listScrapers(REGION, Map.of(), null, null).items().size());
        assertEquals(CONFIGURATION, store.scrapers().get(ApsScraperStore.key(REGION, scraper.getScraperId()))
                .orElseThrow().getConfigurationBlob());
    }

    private static String base64(String configuration) {
        return Base64.getEncoder().encodeToString(configuration.getBytes(StandardCharsets.UTF_8));
    }

    // Catches: an update of the alias alone accepted while the exporter's cluster is gone, where AWS validates the
    // cluster on every update.
    @Test
    void anyUpdateChecksTheExporterTheScraperKeeps() {
        mskClusters.put(KAFKA_CLUSTER, kafkaCluster());
        String scraperId = service.createScraper(REGION, kafkaRequest(KAFKA_CONFIGURATION, null)).getScraperId();
        mskClusters.clear();
        ObjectNode alias = JSON.createObjectNode().put("alias", "renamed");

        AwsException refused = assertThrows(AwsException.class, () -> service.updateScraper(REGION, scraperId, alias));
        ObjectNode removal = JSON.createObjectNode();
        removal.putArray("exporters");
        removal.putObject("scrapeConfiguration").put("configurationBlob", CONFIGURATION);
        service.updateScraper(REGION, scraperId, removal);

        assertTrue(refused.getMessage().endsWith("does not exist."), refused.getMessage());
        assertEquals("ACTIVE", service.describeScraper(REGION, scraperId).getStatus());
    }

    // Catches: an update that drops the kafka-exporter job while the scraper keeps its exporter, which the guide
    // says an update without exporters does.
    @Test
    void anUpdateKeepsTheExporterItDoesNotNameSoTheJobMustStayUntilTheExportersAreEmptied() {
        mskClusters.put(KAFKA_CLUSTER, kafkaCluster());
        String scraperId = service.createScraper(REGION, kafkaRequest(KAFKA_CONFIGURATION, null)).getScraperId();
        ObjectNode withoutJob = JSON.createObjectNode();
        withoutJob.putObject("scrapeConfiguration").put("configurationBlob", CONFIGURATION);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.updateScraper(REGION, scraperId, withoutJob));
        withoutJob.putArray("exporters");
        service.updateScraper(REGION, scraperId, withoutJob);

        assertEquals("ValidationException", refused.getErrorCode());
        Scraper updated = service.describeScraper(REGION, scraperId);
        assertEquals("ACTIVE", updated.getStatus());
        assertEquals("[]", updated.getExporters());
    }

    @Test
    void aScraperWritingToACloudWatchDatasetRunsItsCollector() {
        ObjectNode request = request(CLUSTER, WORKSPACE, null);
        request.putObject("destination").putObject("cloudWatchConfiguration")
                .put("datasetArn", "arn:aws:cloudwatch:" + REGION + ":000000000000:dataset/default");

        Scraper created = service.createScraper(REGION, request);
        runPending();

        assertEquals("ACTIVE", service.describeScraper(REGION, created.getScraperId()).getStatus());
        assertEquals(List.of(created.getScraperId()), collectors.started);
    }

    @Test
    void aConfigurationThatIsNotBase64IsRefused() {
        ObjectNode request = request(CLUSTER, WORKSPACE, null);
        ((ObjectNode) request.path("scrapeConfiguration")).put("configurationBlob", "not base64!");

        AwsException refused = assertThrows(AwsException.class, () -> service.createScraper(REGION, request));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aRetriedCreateAnswersTheScraperItMadeAndMakesNoOther() {
        Scraper first = service.createScraper(REGION, request(CLUSTER, WORKSPACE, "t-1"));

        Scraper retried = service.createScraper(REGION, request(CLUSTER, WORKSPACE, "t-1"));

        assertEquals(first.getScraperId(), retried.getScraperId());
        assertEquals(first.getArn(), retried.getArn());
        assertEquals(1, service.listScrapers(REGION, Map.of(), null, null).items().size());
        assertEquals(1, collectors.started.size());
    }

    @Test
    void theTokenOfACreateWithAnotherRequestIsAConflict() {
        service.createScraper(REGION, request(CLUSTER, WORKSPACE, "t-1"));

        AwsException conflict = assertThrows(AwsException.class,
                () -> service.createScraper(REGION, request(OTHER_CLUSTER, WORKSPACE, "t-1")));

        assertEquals("ConflictException", conflict.getErrorCode());
        assertEquals(409, conflict.getHttpStatus());
    }

    @Test
    void anUnknownScraperIsNotFound() {
        AwsException missing = assertThrows(AwsException.class,
                () -> service.describeScraper(REGION, "s-00000000-0000-0000-0000-000000000000"));

        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
    }

    @Test
    void filtersOfOneKeyAreOrAndDifferentKeysAreAnd() {
        String metrics = service.createScraper(REGION, aliased(request(CLUSTER, WORKSPACE, null), "metrics"))
                .getScraperId();
        String other = service.createScraper(REGION, aliased(request(OTHER_CLUSTER, WORKSPACE, null), "other"))
                .getScraperId();
        String elsewhere = service.createScraper(REGION, aliased(request(CLUSTER, OTHER_WORKSPACE, null), "else"))
                .getScraperId();

        assertEquals(Set.of(metrics, elsewhere), ids(service.listScrapers(REGION,
                Map.of("sourceArn", List.of(CLUSTER)), null, null)));
        assertEquals(Set.of(metrics, other), ids(service.listScrapers(REGION,
                Map.of("alias", List.of("metrics", "other")), null, null)));
        assertEquals(Set.of(metrics), ids(service.listScrapers(REGION,
                Map.of("sourceArn", List.of(CLUSTER), "destinationArn", List.of(WORKSPACE)), null, null)));
        assertEquals(Set.of(), ids(service.listScrapers(REGION, Map.of("status", List.of("CREATING")), null,
                null)));
        assertEquals(Set.of(metrics, other, elsewhere), ids(service.listScrapers(REGION,
                Map.of("unsupported", List.of("x")), null, null)));
    }

    @Test
    void aFilterMatchesNoScraperWithoutTheMember() {
        String named = service.createScraper(REGION, aliased(request(CLUSTER, WORKSPACE, null), "metrics"))
                .getScraperId();
        service.createScraper(REGION, request(CLUSTER, WORKSPACE, null));

        assertEquals(Set.of(named), ids(service.listScrapers(REGION, Map.of("alias", List.of("metrics")), null,
                null)));
    }

    @Test
    void scrapersArePagedByMaxResults() {
        for (int i = 0; i < 3; i++) {
            service.createScraper(REGION, request(CLUSTER, WORKSPACE, null));
        }

        PaginatedResult<Scraper> first = service.listScrapers(REGION, Map.of(), 2, null);
        PaginatedResult<Scraper> second = service.listScrapers(REGION, Map.of(), 2, first.nextToken());

        assertEquals(2, first.items().size());
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
    }

    @Test
    void anUpdateRestartsTheCollectorWithTheNewDestination() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();

        Scraper updated = service.updateScraper(REGION, scraperId, JSON.createObjectNode()
                .set("destination", destination(OTHER_WORKSPACE)));

        assertEquals("UPDATING", updated.getStatus());
        Scraper described = service.describeScraper(REGION, scraperId);
        assertEquals("ACTIVE", described.getStatus());
        assertEquals(OTHER_WORKSPACE, JSON.readTree(described.getDestination()).path("ampConfiguration")
                .path("workspaceArn").asString());
        assertEquals(List.of(scraperId, scraperId), collectors.started);
    }

    @Test
    void aNewDestinationWithoutARoleConfigurationGoesBackToTheServiceLinkedRole() {
        ObjectNode request = request(CLUSTER, WORKSPACE, null);
        request.putObject("roleConfiguration").put("targetRoleArn", "arn:aws:iam::000000000000:role/Target");
        String scraperId = service.createScraper(REGION, request).getScraperId();

        service.updateScraper(REGION, scraperId, JSON.createObjectNode().set("destination", destination(WORKSPACE)));

        assertNull(service.describeScraper(REGION, scraperId).getRoleConfiguration());
    }

    @Test
    void aScraperStillSettlingTakesNoUpdate() {
        runAtOnce = false;
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();

        AwsException conflict = assertThrows(AwsException.class, () -> service.updateScraper(REGION, scraperId,
                JSON.createObjectNode().put("alias", "later")));

        assertEquals("ConflictException", conflict.getErrorCode());
    }

    @Test
    void aRetriedUpdateAnswersAsItDidAndChangesNothing() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        ObjectNode update = JSON.createObjectNode().put("alias", "renamed").put("clientToken", "u-1");
        service.updateScraper(REGION, scraperId, update);

        Scraper retried = service.updateScraper(REGION, scraperId, update.deepCopy());

        assertEquals("UPDATING", retried.getStatus());
        assertEquals(List.of(scraperId, scraperId), collectors.started);
    }

    @Test
    void aDeletedScraperIsDeletingThenGoneWithItsCollectorAndLoggingConfiguration() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        service.updateScraperLoggingConfiguration(REGION, scraperId, GROUP_ARN, null, null);
        runAtOnce = false;

        Scraper deleting = service.deleteScraper(REGION, scraperId, "d-1");

        assertEquals("DELETING", deleting.getStatus());
        assertEquals("DELETING", service.describeScraper(REGION, scraperId).getStatus());
        runPending();
        assertThrows(AwsException.class, () -> service.describeScraper(REGION, scraperId));
        assertEquals(List.of(scraperId), collectors.stopped);
        assertTrue(store.loggingIn(ACCOUNT, REGION, scraperId).isEmpty());
        assertEquals("DELETING", service.deleteScraper(REGION, scraperId, "d-1").getStatus());
    }

    @Test
    void aDeleteWhileTheCollectorStartsIsNotUndone() {
        runAtOnce = false;
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        collectors.onStart = () -> service.deleteScraper(REGION, scraperId, null);

        pending.poll().run();

        assertEquals("DELETING", service.describeScraper(REGION, scraperId).getStatus());
        runPending();
        assertThrows(AwsException.class, () -> service.describeScraper(REGION, scraperId));
        assertEquals(List.of(scraperId), collectors.stopped);
        // The scraper its delete took first gets no access entry, so none outlives it.
        verify(accessEntries, never()).grant(anyString(), anyString(), any());
    }

    @Test
    void aScraperWhoseCollectorDockerDidNotRemoveStaysDeletingUntilItIs() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        collectors.failedStops = 1;

        service.deleteScraper(REGION, scraperId, null);

        assertEquals("DELETING", service.describeScraper(REGION, scraperId).getStatus());
        service.reconcile();
        assertThrows(AwsException.class, () -> service.describeScraper(REGION, scraperId));
        assertEquals(List.of(scraperId), collectors.stopped);
    }

    @Test
    void workARestartInterruptedIsFinishedByTheNextReconcile() {
        String deleted = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        runAtOnce = false;
        String created = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        service.deleteScraper(REGION, deleted, null);
        // The restart: the queued work is lost, the stored statuses are not.
        pending.clear();
        runAtOnce = true;

        service.reconcile();

        assertEquals("ACTIVE", service.describeScraper(REGION, created).getStatus());
        assertThrows(AwsException.class, () -> service.describeScraper(REGION, deleted));
    }

    @Test
    void aCollectorStartedForAScraperAResetWipedIsStopped() {
        runAtOnce = false;
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        collectors.onStart = () -> store.scrapers().delete(ApsScraperStore.key(REGION, scraperId));

        runPending();

        assertEquals(List.of(scraperId), collectors.stopped);
        assertTrue(collectors.running.isEmpty());
    }

    @Test
    void aStartAResetStoppedSettlesNothingUntilTheNextReconcile() {
        collectors.stoppedStarts = 1;

        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();

        assertEquals("CREATING", service.describeScraper(REGION, scraperId).getStatus());
        service.reconcile();
        assertEquals("ACTIVE", service.describeScraper(REGION, scraperId).getStatus());
    }

    // Catches: a scraper accepted with an OpenSearch exporter its configuration never scrapes: "A configuration that
    // does not contain a job named opensearch-exporter is rejected".
    @Test
    void anOpenSearchExporterWithoutItsJobIsRejected() {
        ObjectNode withoutJob = openSearchRequest(CONFIGURATION);

        AwsException refused = assertThrows(AwsException.class, () -> service.createScraper(REGION, withoutJob));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("The scrape configuration must have a scrape_configs job named opensearch-exporter for the "
                + "managed OpenSearch exporter.", refused.getMessage());
        assertTrue(collectors.started.isEmpty());
    }

    // Catches: an update that keeps the domain resolved before it, so a recreated domain is never collected from,
    // where the guide says to "update the existing one with UpdateScraper to collect from it".
    @Test
    void anUpdateResolvesTheOpenSearchDomainAnew() {
        String scraperId = service.createScraper(REGION, openSearchRequest(OPENSEARCH_CONFIGURATION)).getScraperId();
        assertEquals(Instant.EPOCH.plusSeconds(1),
                service.describeScraper(REGION, scraperId).getOpenSearchDomainCreatedAt());

        service.updateScraper(REGION, scraperId, JSON.createObjectNode().put("alias", "renamed"));

        assertEquals(Arrays.asList(null, null), collectors.domainsAtStart);
        assertEquals(Instant.EPOCH.plusSeconds(2),
                service.describeScraper(REGION, scraperId).getOpenSearchDomainCreatedAt());
    }

    @Test
    void theTokenOfADeleteOfAnotherScraperIsAConflict() {
        String first = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        String second = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        service.deleteScraper(REGION, first, "d-1");

        AwsException conflict = assertThrows(AwsException.class,
                () -> service.deleteScraper(REGION, second, "d-1"));

        assertEquals("ConflictException", conflict.getErrorCode());
    }

    @Test
    void aLoggingConfigurationToAnExistingLogGroupIsActiveWithEveryComponent() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();

        RequestReceipt answer = service.updateScraperLoggingConfiguration(REGION, scraperId, GROUP_ARN, null, null);

        assertEquals("ACTIVE", answer.getStatus());
        ScraperLoggingConfiguration described = service.describeScraperLoggingConfiguration(REGION, scraperId);
        assertEquals(GROUP_ARN, described.getLogGroupArn());
        assertEquals("[{\"type\":\"SERVICE_DISCOVERY\"},{\"type\":\"COLLECTOR\"},{\"type\":\"EXPORTER\"}]",
                described.getScraperComponents());
    }

    @Test
    void aMissingLogGroupFailsTheCreationThenTheUpdate() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();

        RequestReceipt created = service.updateScraperLoggingConfiguration(REGION, scraperId, MISSING_GROUP_ARN,
                null, null);
        RequestReceipt updated = service.updateScraperLoggingConfiguration(REGION, scraperId, MISSING_GROUP_ARN,
                null, null);

        assertEquals("CREATION_FAILED", created.getStatus());
        assertEquals("UPDATE_FAILED", updated.getStatus());
        assertTrue(updated.getStatusReason().contains("missing"), updated.getStatusReason());
    }

    @Test
    void theLoggingConfigurationKeepsTheComponentsGiven() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        JsonNode components = JSON.readTree("[{\"type\":\"EXPORTER\",\"config\":{\"options\":{\"a\":\"b\"}}}]");

        service.updateScraperLoggingConfiguration(REGION, scraperId, GROUP_ARN, components, null);

        assertEquals(components, JSON.readTree(service.describeScraperLoggingConfiguration(REGION, scraperId)
                .getScraperComponents()));
    }

    @Test
    void aDeletedLoggingConfigurationIsNotFound() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        service.updateScraperLoggingConfiguration(REGION, scraperId, GROUP_ARN, null, null);

        service.deleteScraperLoggingConfiguration(REGION, scraperId, "l-1");
        service.deleteScraperLoggingConfiguration(REGION, scraperId, "l-1");

        AwsException missing = assertThrows(AwsException.class,
                () -> service.describeScraperLoggingConfiguration(REGION, scraperId));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
    }

    @Test
    void reconcilingRestartsTheCollectorOfAnActiveScraperThatRunsNone() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        collectors.running.clear();

        service.reconcile();

        assertEquals(List.of(scraperId, scraperId), collectors.started);
        assertEquals(1, collectors.refreshes);
        assertEquals("ACTIVE", service.describeScraper(REGION, scraperId).getStatus());
        // Catches: a scraper whose entry was stored before its rules were kept with it never given them again, which
        // leaves its collector allowed nothing once Floci is upgraded.
        verify(accessEntries, times(2)).grant(eq(ACCOUNT), eq(REGION),
                argThat(scraper -> scraperId.equals(scraper.getScraperId())));
    }

    @Test
    void aCollectorThatCannotRestartLeavesTheScraperUpdateFailed() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        collectors.running.clear();
        collectors.failure = "The workspace " + WORKSPACE + " does not exist.";

        service.reconcile();

        Scraper described = service.describeScraper(REGION, scraperId);
        assertEquals("UPDATE_FAILED", described.getStatus());
        assertEquals("The workspace " + WORKSPACE + " does not exist.", described.getStatusReason());
        // The restart gives the entry before it starts the collector, as the create did.
        verify(accessEntries, times(2)).grant(anyString(), anyString(), any());
    }

    // Catches: a collector restarted without its access entry, which a failed grant once left running with the
    // scraper ACTIVE and no tick to try again, since a tick restarts only a scraper that runs no collector.
    @Test
    void aFailedGrantLeavesTheCollectorDownForTheNextTickToRestartWithItsEntry() {
        String scraperId = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null)).getScraperId();
        collectors.running.clear();
        doThrow(new IllegalStateException("storage")).doNothing().when(accessEntries)
                .grant(anyString(), anyString(), any());

        service.reconcile();

        assertEquals(List.of(scraperId), collectors.started);
        assertEquals("ACTIVE", service.describeScraper(REGION, scraperId).getStatus());

        service.reconcile();

        assertEquals(List.of(scraperId, scraperId), collectors.started);
        assertEquals("ACTIVE", service.describeScraper(REGION, scraperId).getStatus());
        verify(accessEntries, times(3)).grant(eq(ACCOUNT), eq(REGION),
                argThat(scraper -> scraperId.equals(scraper.getScraperId())));
    }

    @Test
    void reconcilingLeavesARunningCollectorAlone() {
        service.createScraper(REGION, request(CLUSTER, WORKSPACE, null));

        service.reconcile();

        assertEquals(1, collectors.started.size());
    }

    @Test
    void stoppingEndsTheLifecycleThread() {
        ExecutorService lifecycle = Executors.newSingleThreadExecutor();
        ApsScraperService stopping = new ApsScraperService(store, new RegionResolver(REGION, ACCOUNT), iam, collectors,
                accessEntries, (name, region) -> false, (accountId, clusterArn) -> Optional.empty(), lifecycle, true);

        stopping.onStop(null);

        assertTrue(lifecycle.isShutdown());
    }

    @Test
    void theDefaultConfigurationIsTheUserGuidesSample() {
        String configuration = new String(service.defaultScraperConfiguration(), StandardCharsets.UTF_8);

        assertTrue(configuration.startsWith("global:"), configuration);
        assertTrue(configuration.contains("job_name: pod_exporter"), configuration);
    }

    @Test
    void scrapersAreTaggedThroughTheServicesTagCalls() {
        Scraper created = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null));

        aps.tagResource(REGION, created.getArn(), Map.of("team", "metrics"));
        aps.untagResource(REGION, created.getArn(), List.of("k"));

        assertEquals(Map.of("team", "metrics"), aps.listTags(REGION, created.getArn()));
        assertEquals(Map.of("team", "metrics"), aps.storedTags(created.getArn()));
        assertEquals(Map.of("team", "metrics"), service.describeScraper(REGION, created.getScraperId()).getTags());
        assertEquals("ACTIVE", service.describeScraper(REGION, created.getScraperId()).getStatus());
    }

    @Test
    void anUnknownScrapersTagsAreNotFound() {
        AwsException missing = assertThrows(AwsException.class, () -> aps.listTags(REGION,
                "arn:aws:aps:us-east-1:000000000000:scraper/s-00000000-0000-0000-0000-000000000000"));

        assertEquals("ResourceNotFoundException", missing.getErrorCode());
    }

    @Test
    void anArnNamingAScrapersIdButNotTheScraperFindsNoScraper() {
        Scraper created = service.createScraper(REGION, request(CLUSTER, WORKSPACE, null));
        String id = created.getScraperId();

        for (String arn : List.of("arn:aws:aps:us-east-1:000000000000:scraper/other/" + id,
                "arn:aws-cn:aps:us-east-1:000000000000:scraper/" + id)) {
            AwsException missing = assertThrows(AwsException.class,
                    () -> aps.tagResource(REGION, arn, Map.of("team", "metrics")), arn);
            assertEquals("ResourceNotFoundException", missing.getErrorCode(), arn);
            assertEquals(Map.of(), aps.storedTags(arn), arn);
        }
        assertEquals(Map.of("k", "v"), aps.listTags(REGION, created.getArn()));
    }

    /** The service-linked role a scraper's create gets: AMP's role name with the scraper's id as its suffix. */
    private static String roleName(String scraperId) {
        return ROLE_PREFIX + scraperId.substring(2, 17);
    }

    private void runPending() {
        runAtOnce = true;
        while (!pending.isEmpty()) {
            pending.poll().run();
        }
    }

    /** A scraper of a VPC source with a managed OpenSearch exporter of {@link #DOMAIN}. */
    private static ObjectNode openSearchRequest(String configurationBlob) {
        ObjectNode request = request(CLUSTER, WORKSPACE, null);
        request.putObject("scrapeConfiguration").put("configurationBlob", configurationBlob);
        ObjectNode vpc = request.putObject("source").putObject("vpcConfiguration");
        vpc.putArray("subnetIds").add("subnet-1").add("subnet-2");
        vpc.putArray("securityGroupIds").add("sg-1");
        request.putArray("exporters").addObject().putObject("openSearchConfiguration").put("domainArn", DOMAIN);
        return request;
    }

    /** A scraper of a VPC source with a managed Kafka exporter of {@link #KAFKA_CLUSTER}. */
    private static ObjectNode kafkaRequest(String configurationBlob, String topicFilter) {
        ObjectNode request = request(CLUSTER, WORKSPACE, null);
        request.putObject("scrapeConfiguration").put("configurationBlob", configurationBlob);
        ObjectNode vpc = request.putObject("source").putObject("vpcConfiguration");
        vpc.putArray("subnetIds").add("subnet-1").add("subnet-2");
        vpc.putArray("securityGroupIds").add("sg-1");
        ObjectNode kafka = request.putArray("exporters").addObject().putObject("kafkaConfiguration");
        kafka.put("clusterArn", KAFKA_CLUSTER);
        if (topicFilter != null) {
            kafka.put("topicFilter", topicFilter);
        }
        return request;
    }

    private static MskCluster kafkaCluster() {
        MskCluster cluster = KafkaExporterTest.cluster();
        cluster.setClusterArn(KAFKA_CLUSTER);
        return cluster;
    }

    private static ObjectNode request(String clusterArn, String workspaceArn, String clientToken) {
        ObjectNode request = JSON.createObjectNode();
        request.putObject("scrapeConfiguration").put("configurationBlob", CONFIGURATION);
        ObjectNode eks = request.putObject("source").putObject("eksConfiguration");
        eks.put("clusterArn", clusterArn);
        eks.putArray("subnetIds").add("subnet-1").add("subnet-2");
        request.set("destination", destination(workspaceArn));
        request.putObject("tags").put("k", "v");
        if (clientToken != null) {
            request.put("clientToken", clientToken);
        }
        return request;
    }

    private static ObjectNode aliased(ObjectNode request, String alias) {
        return request.put("alias", alias);
    }

    private static ObjectNode destination(String workspaceArn) {
        ObjectNode destination = JSON.createObjectNode();
        destination.putObject("ampConfiguration").put("workspaceArn", workspaceArn);
        return destination;
    }

    private static Set<String> ids(PaginatedResult<Scraper> page) {
        Set<String> ids = new HashSet<>();
        page.items().forEach(scraper -> ids.add(scraper.getScraperId()));
        return ids;
    }

    /** Starts and stops nothing, and records what it was asked. */
    private static final class FakeCollectors implements ScraperCollectors {
        final List<String> started = new ArrayList<>();
        final List<String> stopped = new ArrayList<>();
        final Set<String> running = new HashSet<>();
        /** The OpenSearch domain each start was given as resolved, by its creation time; null to resolve anew. */
        final List<Instant> domainsAtStart = new ArrayList<>();
        /** Why the next start fails, or null for a start that succeeds. */
        String failure;
        /** Runs while a collector starts, as a request racing the start does. */
        Runnable onStart = () -> { };
        /** How many starts a reset or the shutdown stops next. */
        int stoppedStarts;
        /** How many stops Docker fails next. */
        int failedStops;
        int refreshes;
        int leftoverSweeps;

        @Override
        public Optional<String> start(String accountId, String region, Scraper scraper) {
            started.add(scraper.getScraperId());
            onStart.run();
            if (stoppedStarts > 0) {
                stoppedStarts--;
                throw new Stopped();
            }
            if (failure != null) {
                return Optional.of(failure);
            }
            running.add(scraper.getArn());
            scraper.setCollectorSubnetId("subnet-1");
            if (ManagedExporter.of(scraper.getExporters()) != null && ManagedExporter.of(scraper.getExporters()).kind()
                    == ManagedExporter.Kind.OPENSEARCH) {
                domainsAtStart.add(scraper.getOpenSearchDomainCreatedAt());
                if (scraper.getOpenSearchDomainCreatedAt() == null) {
                    // As the manager resolves it: once per create or update.
                    scraper.setOpenSearchDomainCreatedAt(Instant.EPOCH.plusSeconds(domainsAtStart.size()));
                }
            }
            return Optional.empty();
        }

        @Override
        public void stop(String accountId, String region, Scraper scraper) {
            if (failedStops > 0) {
                failedStops--;
                throw new IllegalStateException("Docker did not remove the container");
            }
            stopped.add(scraper.getScraperId());
            running.remove(scraper.getArn());
        }

        @Override
        public boolean runs(String scraperArn) {
            return running.contains(scraperArn);
        }

        @Override
        public void refresh() {
            refreshes++;
        }

        @Override
        public void removeLeftovers() {
            leftoverSweeps++;
        }
    }
}

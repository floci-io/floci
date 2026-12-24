package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.services.aps.model.RequestReceipt;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.aps.model.ScraperLoggingConfiguration;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.model.MskCluster;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

/**
 * AMP's scrapers: collectors that scrape an EKS cluster or a VPC source from inside its VPC and write what they
 * collect to a workspace or a CloudWatch dataset, each run by {@link ScraperCollectors}. A scraper is answered
 * CREATING, UPDATING or DELETING at once, as AMP answers 202, and settles in the background: ACTIVE once its collector
 * runs, CREATION_FAILED or UPDATE_FAILED with the reason it cannot, and gone once its collector is. A scraper whose
 * source cluster runs no API server, as in EKS's metadata-only mode, is ACTIVE with nothing to scrape. A managed
 * exporter's job, and a managed Kafka exporter's cluster, are checked when the scraper is created or updated; a
 * managed OpenSearch exporter's domain is resolved as its collector starts.
 *
 * <p>Every change of a collector runs on one thread, in the order asked, so a delete always follows the start it
 * overtakes. Every write of a scraper holds {@link ApsScraperStore}'s lock. A tick every minute renews the running
 * collectors' sessions and cluster tokens and starts the collector of an ACTIVE scraper that runs none, as after a
 * restart of Floci.
 *
 * <p>A scraper's role is the service-linked role of {@code scraper.aps}, one per scraper, named with the scraper's ID
 * as the user guide's example names it ({@code AWSServiceRoleForAmazonPrometheusScraper_1234abcd-56ef-7}).
 */
@ApplicationScoped
public class ApsScraperService {

    static final String CREATING = "CREATING";
    static final String UPDATING = "UPDATING";
    static final String ACTIVE = "ACTIVE";
    static final String DELETING = "DELETING";
    static final String CREATION_FAILED = "CREATION_FAILED";
    static final String UPDATE_FAILED = "UPDATE_FAILED";
    static final List<String> COMPONENTS = List.of("SERVICE_DISCOVERY", "COLLECTOR", "EXPORTER");

    private static final Logger LOG = Logger.getLogger(ApsScraperService.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    /** The principal AMP's scrapers act as. */
    static final String SCRAPER_SERVICE = ServicePrincipals.of("scraper.aps");
    private static final String SCRAPER_PREFIX = "s-";
    /** The characters of a scraper's UUID its role's name carries, as the user guide's example role name does. */
    private static final int ROLE_SUFFIX_LENGTH = 15;
    // The model documents ListScrapers' maxResults as "default=100, maximum=1000".
    private static final int DEFAULT_PAGE = 100;
    private static final int MAX_PAGE = 1000;
    private static final int MAX_STATUS_REASON = 256;
    private static final Set<String> FILTER_KEYS = Set.of("status", "sourceArn", "destinationArn", "alias");
    private static final String DEFAULT_CONFIGURATION = "aws/aps-default-scraper-configuration.json";
    private static final long TICK_SECONDS = 60;

    private final ApsScraperStore store;
    private final RegionResolver regionResolver;
    private final IamService iam;
    private final ScraperCollectors collectors;
    private final ScraperAccessEntries accessEntries;
    private final BiPredicate<String, String> logGroups;
    /** An account's MSK cluster by its ARN. */
    private final BiFunction<String, String, Optional<MskCluster>> mskClusters;
    private final Executor lifecycle;
    private final ScheduledExecutorService ticker;
    private final boolean enabled;

    @Inject
    public ApsScraperService(ApsScraperStore store, RegionResolver regionResolver, IamService iam,
                             ScraperCollectorManager collectors, ScraperAccessEntries accessEntries,
                             CloudWatchLogsService logsService, MskService msk, EmulatorConfig config) {
        this(store, regionResolver, iam, collectors, accessEntries, logsService::logGroupExists,
                msk::getClusterForAccount, newLifecycleThread(), config.services().aps().enabled());
    }

    /** With {@code lifecycle} running the collectors' changes; the tests' runs each at once. */
    ApsScraperService(ApsScraperStore store, RegionResolver regionResolver, IamService iam, ScraperCollectors collectors,
                      ScraperAccessEntries accessEntries, BiPredicate<String, String> logGroups,
                      BiFunction<String, String, Optional<MskCluster>> mskClusters, Executor lifecycle,
                      boolean enabled) {
        this.store = store;
        this.regionResolver = regionResolver;
        this.iam = iam;
        this.collectors = collectors;
        this.accessEntries = accessEntries;
        this.logGroups = logGroups;
        this.mskClusters = mskClusters;
        this.lifecycle = lifecycle;
        this.enabled = enabled;
        this.ticker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "aps-scraper-ticker");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static ExecutorService newLifecycleThread() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "aps-scraper-lifecycle");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Removes the collectors a Floci that crashed left running, then reconciles every {@link #TICK_SECONDS}. */
    void onStart(@Observes StartupEvent event) {
        if (!enabled) {
            return;
        }
        lifecycle.execute(collectors::removeLeftovers);
        ticker.scheduleWithFixedDelay(this::tick, TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Stops the ticker and lets the lifecycle thread end once its queue is done, so a restart in the same JVM leaves no
     * thread behind. Work still queued finds the collectors stopping and settles nothing, for the next start to finish.
     */
    void onStop(@Observes ShutdownEvent event) {
        ticker.shutdownNow();
        if (lifecycle instanceof ExecutorService executor) {
            executor.shutdown();
        }
    }

    // ── Scrapers ──

    /**
     * Creates a scraper from {@code request}, the members of a CreateScraper request that meet the model's constraints,
     * and starts its collector. A retry of a create, by its {@code clientToken}, answers the scraper that create made;
     * the token with another request is a ConflictException. An account with the user guide's most scrapers in the
     * Region ("Collectors") gets a ServiceQuotaExceededException, as the guide says the limit can be raised: it names
     * no quota code, nor a resource, which the guide and the quotas page give none of.
     */
    public Scraper createScraper(String region, JsonNode request) {
        String configuration = configurationBlob(request.path("scrapeConfiguration"));
        String clientToken = text(request, "clientToken");
        String fingerprint = fingerprint(request);
        Scraper created;
        synchronized (store.lock()) {
            if (clientToken != null) {
                Optional<RequestReceipt> receipt = store.receipts().get(createReceiptKey(region, clientToken));
                if (receipt.isPresent()) {
                    requireSameRequest(receipt.get(), fingerprint);
                    return answered(region, receipt.get(), tagsOf(request));
                }
            }
            requireRunnableExporter(region, jsonOrNull(request.get("exporters")), configuration);
            requireScraperQuota(region);
            String scraperId = SCRAPER_PREFIX + UUID.randomUUID();
            Instant now = Instant.now();
            Scraper scraper = new Scraper();
            scraper.setScraperId(scraperId);
            scraper.setArn(regionResolver.buildArn("aps", region, ApsScraperStore.SCRAPER_PREFIX + scraperId));
            scraper.setAlias(text(request, "alias"));
            IamRole role = iam.ensureServiceLinkedRole(SCRAPER_SERVICE,
                    scraperId.substring(SCRAPER_PREFIX.length(), SCRAPER_PREFIX.length() + ROLE_SUFFIX_LENGTH), null);
            scraper.setRoleArn(role.getArn());
            scraper.setRoleId(role.getRoleId());
            scraper.setStatus(CREATING);
            scraper.setCreatedAt(now);
            scraper.setLastModifiedAt(now);
            scraper.setTags(tagsOf(request));
            scraper.setConfigurationBlob(configuration);
            scraper.setSource(JSON.writeValueAsString(request.path("source")));
            scraper.setDestination(JSON.writeValueAsString(request.path("destination")));
            scraper.setRoleConfiguration(jsonOrNull(request.get("roleConfiguration")));
            scraper.setExporters(jsonOrNull(request.get("exporters")));
            store.scrapers().put(ApsScraperStore.key(region, scraperId), scraper);
            if (clientToken != null) {
                RequestReceipt receipt = new RequestReceipt(CREATING, null, null);
                receipt.setResourceId(scraperId);
                receipt.setRequest(fingerprint);
                store.receipts().put(createReceiptKey(region, clientToken), receipt);
            }
            created = copy(scraper);
        }
        LOG.infov("Created AMP scraper {0} in {1}", created.getScraperId(), region);
        settleLater(region, created.getScraperId(), CREATION_FAILED);
        return created;
    }

    public Scraper describeScraper(String region, String scraperId) {
        return store.scrapers().get(ApsScraperStore.key(region, scraperId))
                .orElseThrow(() -> ApsService.scraperNotFound(scraperId));
    }

    /**
     * The Region's scrapers that {@code filters} keep: a scraper is kept when, for every key given, one of the key's
     * values matches it, as the model's ListScrapers says ("Filters on the same key are OR'd together, and filters on
     * different keys are AND'd together"). The model names the keys it supports, status, sourceArn, destinationArn and
     * alias, and not what becomes of another, so another is ignored.
     */
    public PaginatedResult<Scraper> listScrapers(String region, Map<String, List<String>> filters, Integer maxResults,
                                                 String nextToken) {
        String prefix = region + "::";
        List<Scraper> kept = store.scrapers().scan(key -> key.startsWith(prefix)).stream()
                .filter(scraper -> filters.entrySet().stream()
                        .filter(filter -> FILTER_KEYS.contains(filter.getKey()))
                        .allMatch(filter -> {
                            // A scraper without the member, such as one with no alias, matches no value.
                            String value = filterValue(scraper, filter.getKey());
                            return value != null && filter.getValue().contains(value);
                        }))
                .toList();
        return Pagination.paginate(kept, Scraper::getScraperId, maxResults, nextToken, DEFAULT_PAGE, MAX_PAGE,
                "ValidationException");
    }

    /**
     * Changes the scraper's alias, configuration, destination, role configuration or exporters, and restarts its
     * collector with them. Updating the destination without a role configuration removes the one it has, so the
     * scraper writes as its service-linked role again, as the user guide says an update without one does. A scraper
     * that is still settling is a ConflictException. A retry of an update, by its
     * {@code clientToken}, answers what that update did and changes nothing.
     */
    public Scraper updateScraper(String region, String scraperId, JsonNode request) {
        String configuration = request.has("scrapeConfiguration")
                ? configurationBlob(request.path("scrapeConfiguration")) : null;
        String clientToken = text(request, "clientToken");
        String fingerprint = fingerprint(request);
        Scraper updated;
        synchronized (store.lock()) {
            Scraper scraper = describeScraper(region, scraperId);
            String receiptKey = ApsScraperStore.key(region, scraperId) + "::UpdateScraper::" + clientToken;
            if (clientToken != null) {
                Optional<RequestReceipt> receipt = store.receipts().get(receiptKey);
                if (receipt.isPresent()) {
                    requireSameRequest(receipt.get(), fingerprint);
                    return answer(scraper, receipt.get().getStatus());
                }
            }
            requireSettled(scraper);
            requireRunnableExporter(region, request.has("exporters")
                            ? jsonOrNull(request.get("exporters")) : scraper.getExporters(),
                    configuration != null ? configuration : scraper.getConfigurationBlob());
            if (request.has("alias")) {
                scraper.setAlias(text(request, "alias"));
            }
            if (configuration != null) {
                scraper.setConfigurationBlob(configuration);
            }
            if (request.has("destination")) {
                scraper.setDestination(JSON.writeValueAsString(request.path("destination")));
                scraper.setRoleConfiguration(jsonOrNull(request.get("roleConfiguration")));
            } else if (request.has("roleConfiguration")) {
                scraper.setRoleConfiguration(jsonOrNull(request.get("roleConfiguration")));
            }
            if (request.has("exporters")) {
                scraper.setExporters(jsonOrNull(request.get("exporters")));
            }
            // An update resolves the OpenSearch domain anew, as a recreated one needs.
            scraper.setOpenSearchDomainCreatedAt(null);
            scraper.setStatus(UPDATING);
            scraper.setStatusReason(null);
            scraper.setLastModifiedAt(Instant.now());
            store.scrapers().put(ApsScraperStore.key(region, scraperId), scraper);
            if (clientToken != null) {
                RequestReceipt receipt = new RequestReceipt(UPDATING, null, null);
                receipt.setRequest(fingerprint);
                store.receipts().put(receiptKey, receipt);
            }
            updated = copy(scraper);
        }
        settleLater(region, scraperId, UPDATE_FAILED);
        return updated;
    }

    /**
     * Marks the scraper DELETING, then stops its collector and deletes it with its logging configuration. A retry of a
     * delete, by its {@code clientToken}, answers DELETING again however late it comes, the scraper gone or not; the
     * token with another scraper is a ConflictException.
     */
    public Scraper deleteScraper(String region, String scraperId, String clientToken) {
        Scraper deleting;
        synchronized (store.lock()) {
            String receiptKey = ":DeleteScraper::" + region + "::" + clientToken;
            if (clientToken != null) {
                Optional<RequestReceipt> receipt = store.receipts().get(receiptKey);
                if (receipt.isPresent()) {
                    requireSameRequest(receipt.get(), scraperId);
                    Scraper answered = new Scraper();
                    answered.setScraperId(scraperId);
                    answered.setStatus(receipt.get().getStatus());
                    return answered;
                }
            }
            Scraper scraper = describeScraper(region, scraperId);
            if (!DELETING.equals(scraper.getStatus())) {
                scraper.setStatus(DELETING);
                scraper.setStatusReason(null);
                scraper.setLastModifiedAt(Instant.now());
                store.scrapers().put(ApsScraperStore.key(region, scraperId), scraper);
            }
            if (clientToken != null) {
                RequestReceipt receipt = new RequestReceipt(DELETING, null, null);
                receipt.setRequest(scraperId);
                store.receipts().put(receiptKey, receipt);
            }
            deleting = copy(scraper);
        }
        String accountId = regionResolver.getAccountId();
        lifecycle.execute(() -> RequestScopes.runAs(accountId, region, () -> remove(accountId, region, scraperId)));
        return deleting;
    }

    /** The configuration GetDefaultScraperConfiguration answers: the user guide's, vendored. */
    public byte[] defaultScraperConfiguration() {
        return DefaultConfiguration.BYTES.clone();
    }

    // ── Scraper logging ──

    public ScraperLoggingConfiguration describeScraperLoggingConfiguration(String region, String scraperId) {
        describeScraper(region, scraperId);
        return store.logging().get(ApsScraperStore.key(region, scraperId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Scraper logging configuration not found for scraper " + scraperId, 404));
    }

    /**
     * Sends the scraper's collector events of {@code scraperComponents}, every component when none is given, to the log
     * group {@code logGroupArn} names: ACTIVE when the account has the log group, else CREATION_FAILED or
     * UPDATE_FAILED with the reason. A stored configuration is never changed, so the collectors' log reader always
     * reads a whole one. A retry, by its {@code clientToken}, answers what that update did and changes nothing.
     */
    public RequestReceipt updateScraperLoggingConfiguration(String region, String scraperId, String logGroupArn,
                                                            JsonNode scraperComponents, String clientToken) {
        synchronized (store.lock()) {
            describeScraper(region, scraperId);
            String components = scraperComponents == null || scraperComponents.isNull()
                    ? JSON.writeValueAsString(allComponents()) : JSON.writeValueAsString(scraperComponents);
            String receiptKey = ApsScraperStore.key(region, scraperId) + "::UpdateScraperLoggingConfiguration::"
                    + clientToken;
            String fingerprint = logGroupArn + "\n" + components;
            if (clientToken != null) {
                Optional<RequestReceipt> receipt = store.receipts().get(receiptKey);
                if (receipt.isPresent()) {
                    requireSameRequest(receipt.get(), fingerprint);
                    return receipt.get();
                }
            }
            boolean exists = store.logging().get(ApsScraperStore.key(region, scraperId)).isPresent();
            Optional<String> missing = ApsService.missingLogGroup(logGroupArn, regionResolver, logGroups);
            ScraperLoggingConfiguration configuration = new ScraperLoggingConfiguration();
            configuration.setScraperId(scraperId);
            configuration.setLogGroupArn(logGroupArn);
            configuration.setScraperComponents(components);
            configuration.setStatus(missing.isEmpty() ? ACTIVE : exists ? UPDATE_FAILED : CREATION_FAILED);
            configuration.setStatusReason(missing.orElse(null));
            configuration.setModifiedAt(Instant.now());
            store.logging().put(ApsScraperStore.key(region, scraperId), configuration);
            RequestReceipt answered = new RequestReceipt(configuration.getStatus(), configuration.getStatusReason(),
                    null);
            if (clientToken != null) {
                answered.setRequest(fingerprint);
                store.receipts().put(receiptKey, answered);
            }
            return answered;
        }
    }

    /** Stops sending the scraper's events. A retry, by its {@code clientToken}, answers as that delete did. */
    public void deleteScraperLoggingConfiguration(String region, String scraperId, String clientToken) {
        synchronized (store.lock()) {
            describeScraper(region, scraperId);
            String receiptKey = ApsScraperStore.key(region, scraperId) + "::DeleteScraperLoggingConfiguration::"
                    + clientToken;
            if (clientToken != null && store.receipts().get(receiptKey).isPresent()) {
                return;
            }
            describeScraperLoggingConfiguration(region, scraperId);
            store.logging().delete(ApsScraperStore.key(region, scraperId));
            if (clientToken != null) {
                RequestReceipt receipt = new RequestReceipt();
                receipt.setRequest("");
                store.receipts().put(receiptKey, receipt);
            }
        }
    }

    // ── Background ──

    private void settleLater(String region, String scraperId, String failed) {
        String accountId = regionResolver.getAccountId();
        lifecycle.execute(() -> RequestScopes.runAs(accountId, region,
                () -> settle(accountId, region, scraperId, failed)));
    }

    /**
     * Starts the collector of a scraper that is CREATING or UPDATING, and stores what came of it: ACTIVE, or
     * {@code failed} with the reason. A scraper that cannot run keeps no collector, not even the one it ran before an
     * update. A scraper deleted meanwhile is left to its delete, which runs next; a start a reset or the shutdown
     * stopped settles nothing, so the next tick, after a restart too, starts it again. A scraper turns ACTIVE with the
     * access entry AMP makes on the EKS cluster it scrapes, one a failed creation missed included; an entry not made
     * settles nothing either.
     */
    private void settle(String accountId, String region, String scraperId, String failed) {
        Scraper scraper;
        synchronized (store.lock()) {
            // A copy, taken with its status under the lock a delete holds: the stored scraper can be the store's own
            // object, which a delete changes while the collector starts.
            scraper = store.scraperIn(accountId, region, scraperId).map(ApsScraperService::copy).orElse(null);
        }
        if (scraper == null || !(CREATING.equals(scraper.getStatus()) || UPDATING.equals(scraper.getStatus()))) {
            return;
        }
        Optional<String> failure;
        try {
            failure = collectors.start(accountId, region, scraper);
        } catch (ScraperCollectors.Stopped e) {
            return;
        } catch (RuntimeException e) {
            LOG.warnv(e, "The collector of AMP scraper {0} did not start", scraperId);
            failure = Optional.of("The collector did not start: " + e.getMessage());
        }
        Scraper current;
        synchronized (store.lock()) {
            current = store.scraperIn(accountId, region, scraperId).orElse(null);
            if (current != null) {
                if (!current.getStatus().equals(scraper.getStatus())) {
                    // Deleted meanwhile: its delete stops the collector.
                    return;
                }
                if (failure.isEmpty()) {
                    // Under the lock a delete takes, so the delete's revoke comes after the entry is made.
                    try {
                        accessEntries.grant(accountId, region, scraper);
                    } catch (RuntimeException e) {
                        LOG.warnv(e, "Could not give AMP scraper {0} its access entry on its EKS cluster; the next "
                                + "tick settles it again", scraperId);
                        return;
                    }
                }
                current.setStatus(failure.isEmpty() ? ACTIVE : failed);
                current.setStatusReason(failure.map(ApsScraperService::statusReason).orElse(null));
                current.setCollectorSubnetId(scraper.getCollectorSubnetId());
                current.setCollectorAddress(scraper.getCollectorAddress());
                current.setOpenSearchDomainCreatedAt(scraper.getOpenSearchDomainCreatedAt());
                store.scrapers().put(ApsScraperStore.key(region, scraperId), current);
            }
        }
        if (current == null) {
            stopOrphan(accountId, region, scraper);
            return;
        }
        failure.ifPresent(reason -> LOG.infov("AMP scraper {0} is {1}: {2}", scraperId, failed, reason));
    }

    /**
     * Stops the scraper's collector, then deletes the access entry of its role on its EKS cluster, its service-linked
     * role, the scraper, its logging configuration and the receipts of its updates and logging requests. The
     * receipts of the create and delete outlive it, as CreateWorkspace's do. A collector Docker did not remove, or an
     * access entry or role not deleted, keeps the scraper DELETING, and the next tick tries again.
     */
    private void remove(String accountId, String region, String scraperId) {
        Scraper scraper = store.scraperIn(accountId, region, scraperId).orElse(null);
        if (scraper == null || !DELETING.equals(scraper.getStatus())) {
            return;
        }
        try {
            collectors.stop(accountId, region, copy(scraper));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the collector of AMP scraper {0}; its delete is tried again", scraperId);
            return;
        }
        try {
            accessEntries.revoke(accountId, region, scraper);
            // "Amazon Managed Service for Prometheus cleans up the resources and deletes the service-linked role for
            // you" once every collector of the role is deleted, and each scraper has its own. Only the role its create
            // got is deleted: a role the account deleted already, or one made since under the same name, is left as
            // it is, as is the role of a scraper stored before its role's id was kept.
            if (scraper.getRoleId() != null && AwsArnUtils.isArn(scraper.getRoleArn())) {
                AwsArnShapes.roleName(AwsArnUtils.parse(scraper.getRoleArn()))
                        .ifPresent(name -> iam.deleteServiceLinkedRoleIfPresent(name, scraper.getRoleId()));
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not delete the access entry or the service-linked role of AMP scraper {0}; its delete "
                    + "is tried again", scraperId);
            return;
        }
        synchronized (store.lock()) {
            String key = ApsScraperStore.key(region, scraperId);
            store.logging().delete(key);
            String receiptPrefix = key + "::";
            store.receipts().deleteAllAtomically(store.receipts().keys().stream()
                    .filter(k -> k.startsWith(receiptPrefix)).collect(Collectors.toSet()));
            store.scrapers().delete(key);
        }
        LOG.infov("Deleted AMP scraper {0} in {1}", scraperId, region);
    }

    private void tick() {
        try {
            lifecycle.execute(this::reconcile);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not reconcile the AMP scrapers' collectors");
        }
    }

    /**
     * Removes the collectors a Floci that crashed left, until they are gone, renews the running collectors' sessions
     * and tokens, finishes the work a restart of Floci or a failed collector removal left (a scraper still CREATING or
     * UPDATING is settled, one DELETING deleted), and starts the collector of every ACTIVE scraper that runs none, as
     * after a restart; one that cannot start any more is UPDATE_FAILED with the reason. It runs on the lifecycle
     * thread, after the work queued before it, so it repeats none of it.
     */
    void reconcile() {
        collectors.removeLeftovers();
        try {
            collectors.refresh();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not renew the AMP scrapers' collectors");
        }
        for (AccountEntry<Scraper> entry : store.everyScraper(regionResolver.getDefaultAccountId())) {
            Scraper scraper = entry.value();
            String accountId = entry.accountId();
            String region = ApsScraperStore.regionOf(entry.key());
            String scraperId = scraper.getScraperId();
            switch (scraper.getStatus()) {
                case CREATING -> RequestScopes.runAs(accountId, region,
                        () -> settle(accountId, region, scraperId, CREATION_FAILED));
                case UPDATING -> RequestScopes.runAs(accountId, region,
                        () -> settle(accountId, region, scraperId, UPDATE_FAILED));
                case DELETING -> RequestScopes.runAs(accountId, region, () -> remove(accountId, region, scraperId));
                case ACTIVE -> {
                    if (!collectors.runs(scraper.getArn())) {
                        Scraper restarted = copy(scraper);
                        RequestScopes.runAs(accountId, region, () -> restart(accountId, region, restarted));
                    }
                }
                default -> {
                    // CREATION_FAILED and UPDATE_FAILED run nothing until an update.
                }
            }
        }
    }

    private void restart(String accountId, String region, Scraper scraper) {
        synchronized (store.lock()) {
            Scraper current = store.scraperIn(accountId, region, scraper.getScraperId()).orElse(null);
            if (current == null || !ACTIVE.equals(current.getStatus())) {
                return;
            }
            // As settle gives it, under the lock a delete takes, so the delete's revoke comes after the entry is made:
            // an entry stored before its rules were kept with it gets them as the collector comes back. Given before
            // the collector starts, so a grant that fails leaves none running, and the next tick, which restarts an
            // ACTIVE scraper that runs none, tries again.
            try {
                accessEntries.grant(accountId, region, scraper);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not give AMP scraper {0} its access entry on its EKS cluster again; the next tick "
                        + "tries again", scraper.getScraperId());
                return;
            }
        }
        Optional<String> failure;
        try {
            failure = collectors.start(accountId, region, scraper);
        } catch (ScraperCollectors.Stopped e) {
            return;
        } catch (RuntimeException e) {
            LOG.warnv(e, "The collector of AMP scraper {0} did not restart", scraper.getScraperId());
            failure = Optional.of("The collector did not start: " + e.getMessage());
        }
        Scraper current;
        synchronized (store.lock()) {
            current = store.scraperIn(accountId, region, scraper.getScraperId()).orElse(null);
            if (current != null) {
                if (!ACTIVE.equals(current.getStatus())) {
                    // Updated or deleted meanwhile, which settles the collector.
                    return;
                }
                if (failure.isPresent()) {
                    current.setStatus(UPDATE_FAILED);
                    current.setStatusReason(statusReason(failure.get()));
                }
                current.setCollectorSubnetId(scraper.getCollectorSubnetId());
                current.setCollectorAddress(scraper.getCollectorAddress());
                current.setOpenSearchDomainCreatedAt(scraper.getOpenSearchDomainCreatedAt());
                store.scrapers().put(ApsScraperStore.key(region, scraper.getScraperId()), current);
            }
        }
        if (current == null) {
            stopOrphan(accountId, region, scraper);
        }
    }

    /**
     * Stops the collector of a scraper that is gone without a delete, as a reset leaves one that started while it wiped
     * the store: no delete is coming to stop it.
     */
    private void stopOrphan(String accountId, String region, Scraper scraper) {
        try {
            collectors.stop(accountId, region, scraper);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the collector of AMP scraper {0}, which no longer exists",
                    scraper.getScraperId());
        }
    }

    // ── Helpers ──

    /**
     * Rejects a managed exporter that cannot run as asked: a scrape configuration without the exporter's job, which
     * "is rejected" for either exporter, and for a Kafka exporter, as AWS validates the cluster when a scraper is
     * created or updated (the user guide's "Permission to create or update a scraper and to validate the cluster"), a
     * filter the model does not allow or a cluster that misses one of its prerequisites. The guide documents no such
     * check of an OpenSearch domain, which the collector resolves as it starts. {@code exporters} and
     * {@code configurationBlob} are the scraper's once the request applies: an update without exporters keeps the ones
     * it has.
     */
    private void requireRunnableExporter(String region, String exporters, String configurationBlob) {
        ManagedExporter exporter = ManagedExporter.of(exporters);
        if (exporter == null) {
            return;
        }
        if (exporter.kind() == ManagedExporter.Kind.KAFKA) {
            requireRunnableKafkaExporter(region, exporter.configuration());
        }
        if (!ManagedExporter.hasJob(configurationBlob, exporter.kind().job())) {
            throw ApsRequestShapes.validation("The scrape configuration must have a scrape_configs job named "
                    + exporter.kind().job() + " for the managed " + exporter.kind().title() + " exporter.",
                    "FIELD_VALIDATION_FAILED");
        }
    }

    /** {@link #requireRunnableExporter}'s checks of the {@code kafka} exporter's filters and cluster. */
    private void requireRunnableKafkaExporter(String region, JsonNode kafka) {
        for (String filter : List.of("topicFilter", "consumerGroupFilter")) {
            Optional<String> invalid = KafkaExporter.invalidFilter("kafkaConfiguration." + filter, text(kafka, filter));
            if (invalid.isPresent()) {
                throw ApsRequestShapes.validation(invalid.get(), "FIELD_VALIDATION_FAILED");
            }
        }
        String accountId = regionResolver.getAccountId();
        String clusterArn = text(kafka, "clusterArn");
        Optional<String> unmet = KafkaExporter.unmetPrerequisite(clusterArn,
                mskClusters.apply(accountId, clusterArn).orElse(null), accountId, region);
        if (unmet.isPresent()) {
            throw ApsRequestShapes.validation(unmet.get(), "FIELD_VALIDATION_FAILED");
        }
    }

    /** Refuses a create past the user guide's most scrapers per Region per account. */
    private void requireScraperQuota(String region) {
        String prefix = region + "::";
        if (store.scrapers().scan(key -> key.startsWith(prefix)).size() >= ScraperLimits.maxScrapers()) {
            throw new AwsException("ServiceQuotaExceededException", ScraperLimits.scrapersLimitation(),
                    402, Map.of("serviceCode", "aps"));
        }
    }

    /**
     * The configuration blob, base64 as the request gives it, once it decodes and breaks none of the limitations the
     * user guide gives a scraper's configuration ({@link ScraperLimits}).
     */
    private static String configurationBlob(JsonNode scrapeConfiguration) {
        String blob = text(scrapeConfiguration, "configurationBlob");
        if (blob == null || blob.isEmpty()) {
            throw ApsRequestShapes.validation("scrapeConfiguration.configurationBlob must not be empty.",
                    "FIELD_VALIDATION_FAILED");
        }
        try {
            Base64.getDecoder().decode(blob);
        } catch (IllegalArgumentException e) {
            throw ApsRequestShapes.validation("scrapeConfiguration.configurationBlob must be base64-encoded.",
                    "FIELD_VALIDATION_FAILED");
        }
        Optional<String> violation = ScraperLimits.violation(blob);
        if (violation.isPresent()) {
            throw ApsRequestShapes.validation(violation.get(), "FIELD_VALIDATION_FAILED");
        }
        return blob;
    }

    /** A scraper that is still settling takes no update: it is CREATING, UPDATING or DELETING. */
    private static void requireSettled(Scraper scraper) {
        String status = scraper.getStatus();
        if (CREATING.equals(status) || UPDATING.equals(status) || DELETING.equals(status)) {
            throw new AwsException("ConflictException",
                    "Scraper " + scraper.getScraperId() + " is " + status + "; update it once it settles.", 409);
        }
    }

    private static void requireSameRequest(RequestReceipt receipt, String request) {
        if (!request.equals(receipt.getRequest())) {
            throw new AwsException("ConflictException", "clientToken has already been used with a different request.",
                    409);
        }
    }

    /** What a retried create answers: the scraper it made, as it answered then. */
    private Scraper answered(String region, RequestReceipt receipt, Map<String, String> tags) {
        Scraper answered = new Scraper();
        answered.setScraperId(receipt.getResourceId());
        answered.setArn(regionResolver.buildArn("aps", region, ApsScraperStore.SCRAPER_PREFIX
                + receipt.getResourceId()));
        answered.setStatus(receipt.getStatus());
        answered.setTags(tags);
        return answered;
    }

    private static Scraper answer(Scraper scraper, String status) {
        Scraper answered = copy(scraper);
        answered.setStatus(status);
        return answered;
    }

    /** The value of filter key {@code key} a scraper has. */
    private static String filterValue(Scraper scraper, String key) {
        return switch (key) {
            case "status" -> scraper.getStatus();
            case "alias" -> scraper.getAlias();
            case "sourceArn" -> JSON.readTree(scraper.getSource()).path("eksConfiguration").path("clusterArn")
                    .asString(null);
            case "destinationArn" -> {
                JsonNode destination = JSON.readTree(scraper.getDestination());
                String workspace = destination.path("ampConfiguration").path("workspaceArn").asString(null);
                yield workspace != null ? workspace
                        : destination.path("cloudWatchConfiguration").path("datasetArn").asString(null);
            }
            default -> null;
        };
    }

    /** The request's members other than its client token, in one canonical text, to tell two requests apart. */
    private static String fingerprint(JsonNode request) {
        ObjectNode members = request.deepCopy() instanceof ObjectNode object ? object : JSON.createObjectNode();
        members.remove("clientToken");
        return JSON.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .writeValueAsString(JSON.convertValue(members, Map.class));
    }

    private static ArrayNode allComponents() {
        ArrayNode components = JSON.createArrayNode();
        COMPONENTS.forEach(type -> components.addObject().put("type", type));
        return components;
    }

    private static Map<String, String> tagsOf(JsonNode request) {
        Map<String, String> tags = new HashMap<>();
        request.path("tags").properties().forEach(tag -> tags.put(tag.getKey(), tag.getValue().asString()));
        return tags;
    }

    private static String jsonOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : JSON.writeValueAsString(node);
    }

    private static String text(JsonNode node, String member) {
        JsonNode value = node == null ? null : node.get(member);
        return value == null || value.isNull() ? null : value.asString();
    }

    /** A status reason within the model's 256 characters. */
    private static String statusReason(String reason) {
        return reason.length() <= MAX_STATUS_REASON ? reason : reason.substring(0, MAX_STATUS_REASON - 3) + "...";
    }

    private static String createReceiptKey(String region, String clientToken) {
        // Request Regions cannot contain ':', keeping these receipts outside every scraper's prefix.
        return ":CreateScraper::" + region + "::" + clientToken;
    }

    static Scraper copy(Scraper source) {
        Scraper copy = new Scraper();
        copy.setScraperId(source.getScraperId());
        copy.setArn(source.getArn());
        copy.setAlias(source.getAlias());
        copy.setRoleArn(source.getRoleArn());
        copy.setRoleId(source.getRoleId());
        copy.setStatus(source.getStatus());
        copy.setStatusReason(source.getStatusReason());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setLastModifiedAt(source.getLastModifiedAt());
        copy.setTags(source.getTags() == null ? null : Map.copyOf(source.getTags()));
        copy.setConfigurationBlob(source.getConfigurationBlob());
        copy.setSource(source.getSource());
        copy.setDestination(source.getDestination());
        copy.setRoleConfiguration(source.getRoleConfiguration());
        copy.setExporters(source.getExporters());
        copy.setCollectorSubnetId(source.getCollectorSubnetId());
        copy.setCollectorAddress(source.getCollectorAddress());
        copy.setOpenSearchDomainCreatedAt(source.getOpenSearchDomainCreatedAt());
        return copy;
    }

    /** The vendored default configuration, read once. */
    private static final class DefaultConfiguration {
        static final byte[] BYTES = load();

        private static byte[] load() {
            try (InputStream in = ApsScraperService.class.getClassLoader().getResourceAsStream(DEFAULT_CONFIGURATION)) {
                if (in == null) {
                    throw new IllegalStateException(DEFAULT_CONFIGURATION + " is missing from the classpath");
                }
                return JSON.readTree(in).path("configuration").asString().getBytes(StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("Could not read " + DEFAULT_CONFIGURATION, e);
            }
        }
    }
}

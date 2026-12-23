package io.floci.aws.services.mwaa;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.mwaa.model.CreateEnvironmentRequest;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.EnvironmentRuntime;
import io.floci.aws.services.mwaa.model.EnvironmentStatus;
import io.floci.aws.services.mwaa.model.InvokeRestApiRequest;
import io.floci.aws.services.mwaa.model.LoggingConfiguration;
import io.floci.aws.services.mwaa.model.NetworkConfiguration;
import io.floci.aws.services.mwaa.model.UpdateEnvironmentRequest;
import io.floci.aws.services.mwaa.proxy.AirflowRestResponse;
import io.floci.aws.services.mwaa.proxy.MwaaProxyManager;
import io.floci.aws.services.mwaa.proxy.MwaaWebProxy;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class MwaaService implements TagHandler, VpcDependencyProvider {

    private static final Logger LOG = Logger.getLogger(MwaaService.class);

    /**
     * Shape {@code MwaaEnvironmentManager.pythonTagFor} requires: at least a numeric
     * {@code major.minor}, an optional {@code .patch}. {@code supported-versions} is
     * operator-configurable, so a malformed entry (e.g. a stray {@code latest}) must be rejected
     * here as a clean {@code ValidationException} rather than reaching {@code pythonTagFor} and
     * surfacing as an internal {@code NumberFormatException} well after Postgres has already been
     * created for the environment.
     */
    private static final Pattern AIRFLOW_VERSION_PATTERN = Pattern.compile("\\d+\\.\\d+(\\.\\d+)?");

    /** S3 errors that mean the requirements object is not there (yet), rather than a fault. */
    private static final Set<String> MISSING_OBJECT_ERRORS = Set.of("NoSuchKey", "NoSuchVersion", "NoSuchBucket");
    private static final int REQUIREMENTS_INSTALL_THREADS = 2;

    /** Amazon MWAA's web login and CLI tokens are "valid for 60 seconds" (user guide). */
    static final Duration TOKEN_LIFETIME = Duration.ofSeconds(60);

    /** The most names a ListEnvironments page holds, {@code MaxResults}'s maximum, and the page without one. */
    private static final int MAX_LIST_RESULTS = 25;

    /** {@code RestApiPath}'s length and {@code RestApiMethod}'s values in the service model. */
    private static final int MAX_REST_API_PATH_LENGTH = 64;
    private static final List<String> REST_API_METHODS = List.of("GET", "PUT", "POST", "PATCH", "DELETE");

    private static final String MICRO_CLASS = "mw1.micro";

    /** The options Amazon MWAA does not let an environment set, which Airflow has since 3.2. */
    private static final List<String> UNSUPPORTED_OPTIONS = List.of("core.multi_team", "triggerer.queues_enabled");

    /** The states of an environment whose containers the startup restore brings back. */
    private static final Set<EnvironmentStatus> RESTORED_STATUSES = Set.of(EnvironmentStatus.CREATING,
            EnvironmentStatus.AVAILABLE, EnvironmentStatus.MAINTENANCE, EnvironmentStatus.UNAVAILABLE);

    private final StorageBackend<String, Environment> storage;
    /** The secrets each environment's metadata database was set up with, for its restart. */
    private final AccountAwareStorageBackend<EnvironmentRuntime> runtimeStorage;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final MwaaEnvironmentManager environmentManager;
    private final MwaaProxyManager proxyManager;
    private final PortAllocator portAllocator;
    private final S3Service s3Service;
    private final MwaaLogShipper logShipper;
    /** Runs DAG-sync reinstalls, which can take minutes, off the poller that syncs every environment. */
    private final Executor requirementsInstaller;
    private final Clock clock;

    private final ScheduledExecutorService readinessPoller = Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService dagSyncPoller = Executors.newSingleThreadScheduledExecutor();

    /** CreateCliToken tokens and the instant each one expires, per environment. In-memory only. */
    private final Map<String, Map<String, Instant>> cliTokensByEnvironment = new ConcurrentHashMap<>();

    /** CreateWebLoginToken tokens and the instant each one expires, per environment. In-memory only. */
    private final Map<String, Map<String, Instant>> webTokensByEnvironment = new ConcurrentHashMap<>();

    /** Last-synced DAG file state (S3 key relative to DagS3Path -> ETag), per environment. */
    private final Map<String, Map<String, String>> dagSyncState = new ConcurrentHashMap<>();

    /** Last-installed requirements.txt ETag, per environment. */
    private final Map<String, String> requirementsEtagByEnvironment = new ConcurrentHashMap<>();

    /** Environments whose bootstrap install the first DAG-sync pass still has to check. */
    private final Set<String> bootstrapInstallsToCheck = ConcurrentHashMap.newKeySet();

    /** Environments with a reinstall running, so a slow one is never started twice. */
    private final Set<String> requirementsInstallsInFlight = ConcurrentHashMap.newKeySet();

    /**
     * Environments the startup restore is bringing back, by account and storage key: the readiness poller leaves them
     * alone, and DeleteEnvironment leaves their removal to the restore.
     */
    private final Set<String> restoringEnvironments = ConcurrentHashMap.newKeySet();

    /** Orders the restore's reads and writes of an environment with DeleteEnvironment's. */
    private final StripedLocks storedEnvironmentLocks = new StripedLocks(256);

    @Inject
    public MwaaService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                       MwaaEnvironmentManager environmentManager, MwaaProxyManager proxyManager,
                       PortAllocator portAllocator, S3Service s3Service, MwaaLogShipper logShipper) {
        this(storageFactory, config, regionResolver, environmentManager, proxyManager, portAllocator, s3Service,
                logShipper,
                Executors.newFixedThreadPool(REQUIREMENTS_INSTALL_THREADS, runnable -> {
                    Thread thread = new Thread(runnable, "mwaa-requirements-install");
                    thread.setDaemon(true);
                    return thread;
                }),
                Clock.systemUTC());
    }

    MwaaService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                MwaaEnvironmentManager environmentManager, MwaaProxyManager proxyManager,
                PortAllocator portAllocator, S3Service s3Service, MwaaLogShipper logShipper,
                Executor requirementsInstaller, Clock clock) {
        this.storage = storageFactory.create("mwaa", "mwaa-environments.json",
                new TypeReference<Map<String, Environment>>() {
                });
        this.runtimeStorage = storageFactory.create("mwaa", "mwaa-environment-runtime.json",
                new TypeReference<Map<String, EnvironmentRuntime>>() {
                });
        this.config = config;
        this.regionResolver = regionResolver;
        this.environmentManager = environmentManager;
        this.proxyManager = proxyManager;
        this.portAllocator = portAllocator;
        this.s3Service = s3Service;
        this.logShipper = logShipper;
        this.requirementsInstaller = requirementsInstaller;
        this.clock = clock;
    }

    @PostConstruct
    public void init() {
        if (!config.services().mwaa().mock()) {
            startReadinessPoller();
            startDagSyncPoller();
        }
    }

    /**
     * Amazon MWAA keeps network interfaces in each subnet an environment names, so DeleteSubnet refuses one an
     * environment still uses, as it does here. A plain read of the caller's environments and of the addresses live
     * Airflow containers hold, which takes no lock of this service.
     */
    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        String accountId = regionResolver.getAccountId();
        return holdsLiveAddresses() && environmentManager.holdsSubnet(accountId, region, subnetId)
                || environmentsOf(accountId, region).stream()
                        .filter(environment -> environment.getStatus() != EnvironmentStatus.DELETED)
                        .map(Environment::getNetworkConfiguration)
                        .anyMatch(network -> network != null && network.getSubnetIds() != null
                                && network.getSubnetIds().contains(subnetId));
    }

    /** A VPC is only deleted once its subnets are, which {@link #hasSubnetDependency} guards; this adds live leases. */
    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return holdsLiveAddresses() && environmentManager.holdsVpc(regionResolver.getAccountId(), region, vpcId);
    }

    /** Mock mode runs no containers, so no Airflow container holds a VPC address there. */
    private boolean holdsLiveAddresses() {
        return !config.services().mwaa().mock();
    }

    private List<Environment> environmentsOf(String accountId, String region) {
        List<Environment> environments = storage instanceof AccountAwareStorageBackend<Environment> aware
                ? aware.scanForAccount(accountId, k -> true)
                : storage.scan(k -> true);
        return environments.stream().filter(environment -> region.equals(environmentRegion(environment))).toList();
    }

    @PreDestroy
    public void shutdown() {
        readinessPoller.shutdownNow();
        dagSyncPoller.shutdownNow();
        if (requirementsInstaller instanceof ExecutorService installer) {
            installer.shutdownNow();
        }
        if (config.services().mwaa().mock()) {
            return;
        }
        // First, so a restore still starting containers stops, and a start it overtakes removes its own.
        environmentManager.markShuttingDown();
        if (config.services().mwaa().keepRunningOnShutdown()) {
            return;
        }
        boolean keepVolumes = keepsEnvironmentsAcrossRestarts();
        for (Environment environment : allEnvironments()) {
            proxyManager.stopProxy(environmentIdentity(environment));
            if (keepVolumes) {
                // The next start brings the environment back on them, with its DAG runs, connections and variables.
                // By name too: an environment the startup restore has not reached yet holds no container IDs.
                environmentManager.stopContainers(environment);
            } else {
                environmentManager.stopEnvironment(environment);
            }
        }
    }

    /** Whether the environments are stored to come back after Floci restarts, rather than kept in memory alone. */
    private boolean keepsEnvironmentsAcrossRestarts() {
        return !"memory".equals(config.storage().mode());
    }

    /**
     * Brings the persisted environments' containers back after Floci restarts. Shutdown removes them, unless
     * {@code keep-running-on-shutdown} keeps them, so an environment read back from storage reported itself AVAILABLE
     * with nothing behind its webserver URL. Each environment reports {@code MAINTENANCE} at once, one still being
     * created {@code CREATING}, and its containers come back in the background, so Floci does not wait for them to
     * report itself ready; the readiness poller leaves an environment alone while its restore runs, and reports it
     * AVAILABLE once Airflow answers.
     *
     * <p>Containers that outlived Floci, kept running or left by a Floci that was killed, are taken over. Otherwise the
     * environment gets new ones on the volumes shutdown kept, with the secrets its metadata database was set up with,
     * so its DAG runs, connections and variables are back. One stored before Floci kept those secrets gets them back
     * from a container left under its name; with none left, its volumes went at shutdown and it gets new ones and
     * starts on empty volumes, or, when they are still there, is left as it is, unable to open its database. When
     * Docker cannot say which containers or volumes are left, the environment's restore fails, removing nothing. Its
     * web proxy comes back on the port its webserver URL names while that port is free. One whose containers do not
     * start is {@code UNAVAILABLE}, or {@code CREATE_FAILED} while it was being created, keeping its volumes; an
     * {@code UNAVAILABLE} one is tried again at the next start.
     * One deleted during its restore is {@code DELETING} until its containers have started and been removed, and is
     * gone then; one still {@code DELETING} at the next start is removed then. Every environment is tried, and the
     * ones that could not be restored fail the returned future together. A shutdown during the restore leaves the
     * environments not started yet as they are, for the next start.
     */
    public CompletableFuture<Void> restorePersistedRuntime() {
        if (config.services().mwaa().mock() || !(storage instanceof AccountAwareStorageBackend<Environment> aware)) {
            return CompletableFuture.completedFuture(null);
        }
        Set<String> unreclaimed = reclaimVpcAddresses();
        List<RestoringEnvironment> pending = new ArrayList<>();
        for (StoredEnvironment stored : storedEnvironments(aware)) {
            RestoringEnvironment restoring = prepareRestore(stored, unreclaimed);
            if (restoring != null) {
                pending.add(restoring);
            }
        }
        return CompletableFuture.runAsync(() -> {
            RuntimeException failure = null;
            for (RestoringEnvironment restoring : pending) {
                if (environmentManager.isShuttingDown()) {
                    // Environments not reached yet stay as they are, which the next start restores.
                    break;
                }
                try {
                    runRestore(restoring);
                } catch (RuntimeException restoreFailure) {
                    if (failure == null) {
                        failure = restoreFailure;
                    } else {
                        failure.addSuppressed(restoreFailure);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        });
    }

    /** Restores one environment as the account it belongs to, and ends its restore whatever comes of it. */
    private void runRestore(RestoringEnvironment restoring) {
        String name = restoring.environment().getName();
        try {
            // Its startup script and requirements are read from its own account's S3.
            RequestScopes.runAs(restoring.accountId(), restoring.region(), () -> restoreEnvironment(restoring));
        } catch (MwaaEnvironmentManager.ShuttingDownException e) {
            LOG.debugv("MWAA environment {0} not restored: {1}", name, e.getMessage());
        } catch (RuntimeException e) {
            throw new IllegalStateException("Could not restore MWAA environment " + name + " of account "
                    + restoring.accountId(), e);
        } finally {
            endRestore(restoring);
        }
    }

    /**
     * Gives the containers that outlived Floci back the VPC addresses they hold, before startup goes on, so EC2 hands
     * none of them to an instance: their leases were in memory. Each environment on its own, so one Docker cannot
     * answer for stops neither startup nor any other; it is returned, by its restoring key, for its restore to try
     * again before taking its containers over.
     */
    private Set<String> reclaimVpcAddresses() {
        Set<String> failures = new HashSet<>();
        for (Environment environment : allEnvironments()) {
            try {
                environmentManager.reclaimVpcAddress(environment);
            } catch (RuntimeException e) {
                LOG.warnv("Could not re-claim the VPC address of MWAA environment {0}''s Airflow container: {1}",
                        environment.getName(), e.getMessage());
                failures.add(restoringKey(environment));
            }
        }
        return failures;
    }

    /** Every stored environment once, by the account, Region and name it belongs to, legacy keys included. */
    private Set<StoredEnvironment> storedEnvironments(AccountAwareStorageBackend<Environment> aware) {
        Set<StoredEnvironment> stored = new LinkedHashSet<>();
        for (Environment environment : aware.scanAllAccounts()) {
            stored.add(new StoredEnvironment(environmentAccount(environment), environmentRegion(environment),
                    environment.getName()));
        }
        return stored;
    }

    /**
     * Marks an environment the restore brings back, under its lock, and holds its proxy port for it; null for one it
     * leaves as it is.
     */
    private RestoringEnvironment prepareRestore(StoredEnvironment stored, Set<String> unreclaimed) {
        String key = environmentKey(stored.region(), stored.name());
        synchronized (storedEnvironmentLock(stored.accountId(), key)) {
            // Read as DescribeEnvironment reads it, which moves a record stored under a legacy key onto its key.
            Environment environment = getStoredEnvironment(stored.accountId(), stored.region(), stored.name())
                    .orElse(null);
            if (environment == null) {
                return null;
            }
            EnvironmentStatus status = environment.getStatus();
            boolean deleting = status == EnvironmentStatus.DELETING;
            if (!deleting && !RESTORED_STATUSES.contains(status)) {
                return null;
            }
            environment.setAccountId(stored.accountId());
            RestoringEnvironment restoring = new RestoringEnvironment(stored.accountId(), key, stored.region(),
                    environment, status == EnvironmentStatus.CREATING,
                    unreclaimed.contains(restoringKey(stored.accountId(), key)));
            restoringEnvironments.add(restoring.lockKey());
            // One still DELETING was deleted during a restore Floci did not live to finish, or during its shutdown:
            // the delete stands.
            if (!deleting) {
                runtimeStorage.getForAccount(stored.accountId(), key)
                        .filter(runtime -> Objects.equals(runtime.getEnvironmentCreatedAt(),
                                environment.getCreatedAt()))
                        .ifPresent(runtime -> {
                            environment.setDbPassword(runtime.getDbPassword());
                            environment.setFernetKey(runtime.getFernetKey());
                            environment.setAirflowAdminPassword(runtime.getAirflowAdminPassword());
                        });
                int proxyPort = recordedProxyPort(environment);
                if (proxyPort > 0) {
                    // Held from now on, so an environment created during the restore does not take it.
                    portAllocator.markReserved(proxyPort);
                }
                environment.setProxyPort(proxyPort);
                if (!restoring.creating()) {
                    environment.setStatus(EnvironmentStatus.MAINTENANCE);
                }
                // Its first DAG sync once it is back compares the DAG volume with S3, as for a new environment.
                dagSyncState.remove(environmentIdentity(environment));
                putEnvironment(environment);
            }
            return restoring;
        }
    }

    /** The proxy port the environment's webserver URL names, or 0 for a URL that names none of the proxy range. */
    private int recordedProxyPort(Environment environment) {
        if (environment.getWebserverUrl() == null) {
            return 0;
        }
        int port;
        try {
            port = URI.create(environment.getWebserverUrl()).getPort();
        } catch (IllegalArgumentException e) {
            return 0;
        }
        return port >= config.services().mwaa().proxyBasePort() && port <= config.services().mwaa().proxyMaxPort()
                ? port : 0;
    }

    private void restoreEnvironment(RestoringEnvironment restoring) {
        Environment environment = restoring.environment();
        Object lock = storedEnvironmentLock(restoring.accountId(), restoring.key());
        EnvironmentStatus stored;
        synchronized (lock) {
            stored = storedStatus(restoring);
        }
        if (stored == null) {
            portAllocator.release(environment.getProxyPort());
            return;
        }
        if (stored == EnvironmentStatus.DELETING) {
            finishDelete(restoring);
            return;
        }
        try {
            startContainers(restoring);
        } catch (MwaaEnvironmentManager.ShuttingDownException e) {
            throw e;
        } catch (RuntimeException e) {
            failRestore(restoring);
            throw e;
        }
        RuntimeException proxyFailure = null;
        EnvironmentStatus storedNow;
        synchronized (lock) {
            storedNow = storedStatus(restoring);
            if (storedNow != null && storedNow != EnvironmentStatus.DELETING) {
                try {
                    startRestoredProxy(environment);
                    // Its restore ends here: from now on the poller reports it AVAILABLE, and a delete removes it.
                    restoringEnvironments.remove(restoring.lockKey());
                    putEnvironment(environment);
                    return;
                } catch (RuntimeException e) {
                    proxyFailure = e;
                }
            }
        }
        if (proxyFailure != null) {
            failRestore(restoring);
            throw proxyFailure;
        }
        if (storedNow == null) {
            // Its record went, or another environment took its name, with no delete of its own: only the containers
            // this restore kept or started go, by their IDs, leaving the name and the volumes to whoever has them.
            environmentManager.stopOwnContainers(environment);
            portAllocator.release(environment.getProxyPort());
            return;
        }
        // Deleted while its containers started: the delete finishes now they are there to remove.
        finishDelete(restoring);
    }

    /**
     * Takes over the environment's running containers, or starts new ones on the volumes and with the secrets it kept,
     * as CreateEnvironment starts them: the startup script runs and requirements.txt is installed before Airflow.
     */
    private void startContainers(RestoringEnvironment restoring) {
        Environment environment = restoring.environment();
        if (restoring.unreclaimed()) {
            // Once more: a restore that cannot re-claim it either fails, rather than taking a container over with an
            // address EC2 may hand out.
            environmentManager.reclaimVpcAddress(environment);
        }
        if (environmentManager.adoptRunningEnvironment(environment)) {
            keepSecrets(restoring);
            return;
        }
        if (!MwaaEnvironmentManager.hasSecrets(environment)) {
            // Stored before Floci kept the secrets: a container left under its name has them, and with none left
            // its volumes went at the shutdown then, so it gets new ones. Either way they are kept before anything
            // starts, so a start that fails part way, with that container gone, is tried again with them.
            if (!environmentManager.recoverSecrets(environment)) {
                environmentManager.giveNewSecrets(environment);
            }
            keepSecrets(restoring);
        }
        byte[] startupScriptContent = fetchStartupScript(environment);
        S3Object requirements = fetchRequirements(environment);
        if (requirements != null) {
            requirementsEtagByEnvironment.put(environmentIdentity(environment), requirements.getETag());
            bootstrapInstallsToCheck.add(environmentIdentity(environment));
        } else {
            // The new container has none of the packages the one before it had, so a file that returns is installed.
            requirementsEtagByEnvironment.remove(environmentIdentity(environment));
        }
        byte[] requirementsContent = requirements != null ? requirements.getData() : null;
        byte[] pluginsContent = restoring.creating() ? fetchPlugins(environment) : fetchPluginsIfPresent(environment);
        environmentManager.restartEnvironment(environment, environment.getAirflowVersion(), startupScriptContent,
                requirementsContent, pluginsContent);
    }

    /** Keeps the secrets the restore found or gave the environment, while its record is still the one it restores. */
    private void keepSecrets(RestoringEnvironment restoring) {
        synchronized (storedEnvironmentLock(restoring.accountId(), restoring.key())) {
            if (storedStatus(restoring) != null) {
                putRuntime(restoring.environment());
            }
        }
    }

    /**
     * Starts the restored environment's web proxy on the port its webserver URL names, or, when that port is taken or
     * the URL names none, on a new one its URL then names.
     */
    private void startRestoredProxy(Environment environment) {
        // The environment is the one its tokens were issued for, so those still unexpired keep working.
        Map<String, Instant> webTokens = webTokensByEnvironment.computeIfAbsent(environmentIdentity(environment),
                k -> new ConcurrentHashMap<>());
        int recorded = environment.getProxyPort();
        if (recorded > 0) {
            try {
                environment.setWebserverUrl(buildWebserverUrl(recorded));
                startWebProxy(environment, webTokens);
                return;
            } catch (RuntimeException e) {
                LOG.warnv("MWAA environment {0} gets a new webserver URL: its web proxy cannot listen on port {1} "
                        + "again: {2}", environment.getName(), String.valueOf(recorded), e.getMessage());
                portAllocator.release(recorded);
                environment.setProxyPort(0);
            }
        }
        int proxyPort = portAllocator.allocateForInProcessListener(
                config.services().mwaa().proxyBasePort(), config.services().mwaa().proxyMaxPort());
        environment.setProxyPort(proxyPort);
        environment.setWebserverUrl(buildWebserverUrl(proxyPort));
        try {
            startWebProxy(environment, webTokens);
        } catch (RuntimeException e) {
            portAllocator.release(proxyPort);
            environment.setProxyPort(0);
            throw e;
        }
    }

    /**
     * Ends a restore whose containers did not start: the ones that did go, the volumes stay, and the environment is
     * {@code UNAVAILABLE}, for the next start to try again. One that was still being created is {@code CREATE_FAILED},
     * which is not tried again, so its volumes and secrets go too. One deleted meanwhile is removed.
     */
    private void failRestore(RestoringEnvironment restoring) {
        Environment environment = restoring.environment();
        environmentManager.stopOwnContainers(environment);
        EnvironmentStatus storedNow;
        synchronized (storedEnvironmentLock(restoring.accountId(), restoring.key())) {
            storedNow = storedStatus(restoring);
            if (storedNow != null && storedNow != EnvironmentStatus.DELETING) {
                restoringEnvironments.remove(restoring.lockKey());
                environment.setStatus(restoring.creating()
                        ? EnvironmentStatus.CREATE_FAILED : EnvironmentStatus.UNAVAILABLE);
                putEnvironment(environment);
                if (restoring.creating()) {
                    environmentManager.stopEnvironment(environment);
                    runtimeStorage.deleteForAccount(restoring.accountId(), restoring.key());
                }
            }
        }
        if (storedNow == EnvironmentStatus.DELETING) {
            finishDelete(restoring);
        }
    }

    /** Finishes the delete of an environment deleted during its restore, or before it: as DeleteEnvironment does. */
    private void finishDelete(RestoringEnvironment restoring) {
        Environment environment = restoring.environment();
        removeRuntime(environment);
        synchronized (storedEnvironmentLock(restoring.accountId(), restoring.key())) {
            restoringEnvironments.remove(restoring.lockKey());
            if (storedStatus(restoring) == EnvironmentStatus.DELETING) {
                deleteEnvironment(environment);
            }
        }
        LOG.infov("Deleted MWAA environment {0}", environment.getName());
    }

    /**
     * Ends an environment's restore, if it has not ended already: the poller and DeleteEnvironment treat the
     * environment as any other again.
     */
    private void endRestore(RestoringEnvironment restoring) {
        synchronized (storedEnvironmentLock(restoring.accountId(), restoring.key())) {
            restoringEnvironments.remove(restoring.lockKey());
        }
    }

    /** The stored environment's status, or null when it is gone or another environment was created under its name. */
    private EnvironmentStatus storedStatus(RestoringEnvironment restoring) {
        return storage instanceof AccountAwareStorageBackend<Environment> aware
                ? aware.getForAccount(restoring.accountId(), restoring.key())
                        .filter(current -> Objects.equals(current.getCreatedAt(),
                                restoring.environment().getCreatedAt()))
                        .map(Environment::getStatus)
                        .orElse(null)
                : null;
    }

    private Object storedEnvironmentLock(String accountId, String key) {
        return storedEnvironmentLocks.lockFor(restoringKey(accountId, key));
    }

    private String restoringKey(Environment environment) {
        return restoringKey(environmentAccount(environment),
                environmentKey(environmentRegion(environment), environment.getName()));
    }

    private static String restoringKey(String accountId, String key) {
        return accountId + "/" + key;
    }

    /** A stored environment, by the account, Region and name it belongs to. */
    private record StoredEnvironment(String accountId, String region, String name) {
    }

    /**
     * An environment the restore brings back, with the account, storage key and Region it is stored under, whether it
     * was still being created, and whether the VPC address its kept container holds could not be re-claimed at startup.
     */
    private record RestoringEnvironment(String accountId, String key, String region, Environment environment,
                                        boolean creating, boolean unreclaimed) {
        String lockKey() {
            return restoringKey(accountId, key);
        }
    }

    public Environment createEnvironment(String name, CreateEnvironmentRequest request) {
        String accountId = regionResolver.getAccountId();
        String region = regionResolver.getRegion();
        if (getStoredEnvironment(accountId, region, name).isPresent()) {
            // CreateEnvironment's botocore model declares only ServiceUnavailableException,
            // ValidationException, and InternalServerException — no "already exists" shape — so an
            // SDK client can't map a ResourceAlreadyExistsException here.
            throw new AwsException("ValidationException",
                    "Environment already exists: " + name, 400);
        }

        String version = resolveAirflowVersion(request.getAirflowVersion());
        refuseUnsupportedOptions(version, request.getAirflowConfigurationOptions());
        String environmentClass = request.getEnvironmentClass() != null ? request.getEnvironmentClass() : "mw1.small";
        ServerCounts serverCounts = serverCounts(environmentClass, request.getSchedulers(), request.getMinWebservers(),
                request.getMaxWebservers(), ServerCounts.defaultsOf(environmentClass));

        String arn = AwsArnUtils.Arn.of("airflow", region, accountId, "environment/" + name).toString();

        Environment environment = new Environment();
        environment.setName(name);
        environment.setArn(arn);
        environment.setAccountId(accountId);
        environment.setCreatedAt(Instant.now());
        environment.setStatus(EnvironmentStatus.CREATING);
        environment.setExecutionRoleArn(request.getExecutionRoleArn());
        environment.setAirflowVersion(version);
        environment.setSourceBucketArn(request.getSourceBucketArn());
        environment.setDagS3Path(request.getDagS3Path());
        environment.setPluginsS3Path(request.getPluginsS3Path());
        environment.setPluginsS3ObjectVersion(request.getPluginsS3ObjectVersion());
        environment.setRequirementsS3Path(request.getRequirementsS3Path());
        environment.setRequirementsS3ObjectVersion(request.getRequirementsS3ObjectVersion());
        environment.setStartupScriptS3Path(request.getStartupScriptS3Path());
        environment.setStartupScriptS3ObjectVersion(request.getStartupScriptS3ObjectVersion());
        environment.setNetworkConfiguration(request.getNetworkConfiguration());
        environment.setLoggingConfiguration(request.getLoggingConfiguration());
        environment.setAirflowConfigurationOptions(request.getAirflowConfigurationOptions() != null
                ? new HashMap<>(request.getAirflowConfigurationOptions()) : new HashMap<>());
        environment.setEnvironmentClass(environmentClass);
        environment.setWebserverAccessMode(request.getWebserverAccessMode() != null
                ? request.getWebserverAccessMode() : "PUBLIC_ONLY");
        environment.setMaxWorkers(request.getMaxWorkers() != null ? request.getMaxWorkers() : 10);
        environment.setMinWorkers(request.getMinWorkers() != null ? request.getMinWorkers() : 1);
        serverCounts.setOn(environment);
        environment.setWeeklyMaintenanceWindowStart(request.getWeeklyMaintenanceWindowStart());
        environment.setTags(request.getTags() != null ? new HashMap<>(request.getTags()) : new HashMap<>());

        logShipper.configure(environment, null);

        if (config.services().mwaa().mock()) {
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            environment.setWebserverUrl(buildWebserverUrl(config.services().mwaa().proxyBasePort()));
        } else if (environmentManager.needsImagePull(version)) {
            startAfterImagePull(environment, accountId, region);
            return environment;
        } else {
            // proxyPort/provisioned tracked outside the try so the finally block below knows exactly
            // how far setup got, mirroring NeptuneService.createDbCluster's rollback shape: a partial
            // failure must never leak the reserved port or leave orphaned Postgres/Airflow containers
            // behind — regardless of which of the three steps below actually failed.
            int proxyPort = -1;
            boolean provisioned = false;
            try {
                byte[] startupScriptContent = fetchStartupScript(environment);
                S3Object requirements = fetchRequirements(environment);
                if (requirements != null) {
                    // The container's bootstrap installs this file, so the DAG-sync pass must not
                    // install it again unless that install failed. Recorded before the start, so no
                    // sync can run in between.
                    requirementsEtagByEnvironment.put(environmentIdentity(environment), requirements.getETag());
                    bootstrapInstallsToCheck.add(environmentIdentity(environment));
                }
                environmentManager.startEnvironment(environment, version, startupScriptContent,
                        requirements != null ? requirements.getData() : null, fetchPlugins(environment));
                proxyPort = portAllocator.allocateForInProcessListener(
                        config.services().mwaa().proxyBasePort(), config.services().mwaa().proxyMaxPort());
                environment.setProxyPort(proxyPort);
                environment.setWebserverUrl(buildWebserverUrl(proxyPort));
                Map<String, Instant> webTokens = new ConcurrentHashMap<>();
                webTokensByEnvironment.put(environmentIdentity(environment), webTokens);
                startWebProxy(environment, webTokens);
                putRuntime(environment);
                provisioned = true;
            } catch (Exception e) {
                LOG.errorv(e, "Failed to start MWAA environment {0}", name);
                environment.setStatus(EnvironmentStatus.CREATE_FAILED);
            } finally {
                if (!provisioned) {
                    rollbackFailedCreate(environment, proxyPort);
                }
            }
        }

        putEnvironment(environment);
        return environment;
    }

    /**
     * Stores the environment as {@code CREATING} and starts its containers in the background, as downloading their
     * images can outlast the caller's timeout, whose retry would then find the name taken. It starts as one whose
     * create Floci did not live to finish does: a delete meanwhile finishes once that start is through, and one that
     * does not start is {@code CREATE_FAILED}.
     */
    private void startAfterImagePull(Environment environment, String accountId, String region) {
        String key = environmentKey(region, environment.getName());
        try {
            environmentManager.prepareNewEnvironment(environment);
        } catch (RuntimeException e) {
            LOG.errorv(e, "Failed to start MWAA environment {0}", environment.getName());
            environment.setStatus(EnvironmentStatus.CREATE_FAILED);
            rollbackFailedCreate(environment, -1);
            putEnvironment(environment);
            return;
        }
        RestoringEnvironment starting = new RestoringEnvironment(accountId, key, region, environment, true, false);
        restoringEnvironments.add(starting.lockKey());
        webTokensByEnvironment.put(environmentIdentity(environment), new ConcurrentHashMap<>());
        putRuntime(environment);
        putEnvironment(environment);
        CompletableFuture.runAsync(() -> runRestore(starting), Thread::startVirtualThread).exceptionally(failure -> {
            LOG.errorv(failure, "Could not start MWAA environment {0}", environment.getName());
            return null;
        });
    }

    /**
     * Starts the web proxy that serves the environment's webserver URL, on the port the environment holds. The proxy
     * reads {@code webTokens}, the environment's own token map, not whatever the name maps to later: a token issued
     * while an earlier environment of this name was being deleted lands in that one's map, not in this.
     */
    private void startWebProxy(Environment environment, Map<String, Instant> webTokens) {
        String airflowContainerId = environment.getAirflowContainerId();
        String version = environment.getAirflowVersion();
        proxyManager.startProxy(environmentIdentity(environment), environment.getProxyPort(),
                environment.getAirflowInternalHost(), environment.getAirflowInternalPort(),
                this::isValidCliToken,
                cliCommand -> environmentManager.runAirflowCli(airflowContainerId, version, cliCommand),
                (proxyIdentity, token) -> isUnexpired(webTokens, token),
                new MwaaWebProxy.AirflowAccount(MwaaEnvironmentManager.AIRFLOW_ADMIN_USER,
                        environment.getAirflowAdminPassword(), version));
    }

    /**
     * Best-effort teardown for a create that didn't fully provision — stops the proxy (a no-op if it
     * never started, since {@link MwaaProxyManager#stopProxy} just finds nothing registered),
     * stops any containers {@code environmentManager.startEnvironment} did manage to start before
     * failing ({@link MwaaEnvironmentManager#stopEnvironment} null-checks each container id, so it's
     * safe even when only Postgres — or nothing — started), and always releases the reserved proxy
     * port. Mirrors {@code NeptuneService.rollbackDbCluster}.
     */
    private void rollbackFailedCreate(Environment environment, int proxyPort) {
        try {
            proxyManager.stopProxy(environmentIdentity(environment));
        } catch (Exception e) {
            LOG.warnv("Error stopping proxy while rolling back failed MWAA environment {0}: {1}",
                    environment.getName(), e.getMessage());
        }
        try {
            environmentManager.stopEnvironment(environment);
        } catch (Exception e) {
            LOG.warnv("Error stopping containers while rolling back failed MWAA environment {0}: {1}",
                    environment.getName(), e.getMessage());
        } finally {
            if (proxyPort >= 0) {
                portAllocator.release(proxyPort);
            }
        }
    }

    public Environment getEnvironment(String name) {
        Environment environment = getStoredEnvironment(regionResolver.getAccountId(), regionResolver.getRegion(), name)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No environment found for name: " + name, 404));
        // One stored before Floci kept the web server counts has none.
        ServerCounts.of(environment).setOn(environment);
        return environment;
    }

    /** One page of the names, in name order. */
    public PaginatedResult<String> listEnvironments(Integer maxResults, String nextToken) {
        return Pagination.paginate(listEnvironments(), name -> name,
                maxResults != null ? maxResults : MAX_LIST_RESULTS, nextToken,
                "mwaa:ListEnvironments:" + regionResolver.getAccountId() + ":" + regionResolver.getRegion(),
                token -> new AwsException("ValidationException", "Invalid NextToken.", 400));
    }

    List<String> listEnvironments() {
        String accountId = regionResolver.getAccountId();
        String region = regionResolver.getRegion();
        if (storage instanceof AccountAwareStorageBackend<Environment> aware) {
            migrateLegacyEnvironments(aware, accountId, region);
        }
        List<Environment> environments = storage instanceof AccountAwareStorageBackend<Environment> aware
                ? aware.scanForAccount(accountId, k -> true)
                : storage.scan(k -> true);
        return environments.stream()
                .filter(environment -> region.equals(environmentRegion(environment)))
                .map(Environment::getName)
                .collect(Collectors.toList());
    }

    public Environment updateEnvironment(String name, UpdateEnvironmentRequest request) {
        Environment environment = getEnvironment(name);

        if (request.getAirflowVersion() != null && !request.getAirflowVersion().equals(environment.getAirflowVersion())) {
            throw new AwsException("ValidationException",
                    "Updating AirflowVersion is not supported; it would require recreating the "
                            + "environment's Airflow container. Delete and recreate the environment instead.", 400);
        }
        if (request.getAirflowConfigurationOptions() != null) {
            throw new AwsException("ValidationException",
                    "Updating AirflowConfigurationOptions is not supported; it would require "
                            + "recreating the environment's Airflow container.", 400);
        }
        if (request.getRequirementsS3Path() != null
                && !request.getRequirementsS3Path().equals(environment.getRequirementsS3Path())) {
            throw new AwsException("ValidationException",
                    "Changing RequirementsS3Path via UpdateEnvironment is not supported; requirements "
                            + "are re-installed automatically on the next DAG-sync pass when the file's "
                            + "content changes at its existing path.", 400);
        }
        if (request.getStartupScriptS3Path() != null
                && !request.getStartupScriptS3Path().equals(environment.getStartupScriptS3Path())) {
            throw new AwsException("ValidationException",
                    "Updating StartupScriptS3Path is not supported; it only runs once, at container "
                            + "creation, so it would require recreating the environment's Airflow "
                            + "container. Delete and recreate the environment instead.", 400);
        }

        String environmentClass = request.getEnvironmentClass() != null
                ? request.getEnvironmentClass() : environment.getEnvironmentClass();
        // The counts of mw1.micro and of the larger classes do not fit each other.
        boolean countsFitClass = MICRO_CLASS.equals(environmentClass)
                == MICRO_CLASS.equals(environment.getEnvironmentClass());
        ServerCounts serverCounts = serverCounts(environmentClass, request.getSchedulers(), request.getMinWebservers(),
                request.getMaxWebservers(),
                countsFitClass ? ServerCounts.of(environment) : ServerCounts.defaultsOf(environmentClass));

        if (request.getExecutionRoleArn() != null) {
            environment.setExecutionRoleArn(request.getExecutionRoleArn());
        }
        if (request.getSourceBucketArn() != null) {
            if (!request.getSourceBucketArn().equals(environment.getSourceBucketArn())) {
                // The stored versions are of the files in the bucket before.
                environment.setPluginsS3ObjectVersion(null);
                environment.setRequirementsS3ObjectVersion(null);
                environment.setStartupScriptS3ObjectVersion(null);
            }
            environment.setSourceBucketArn(request.getSourceBucketArn());
        }
        if (request.getDagS3Path() != null) {
            environment.setDagS3Path(request.getDagS3Path());
        }
        if (request.getPluginsS3Path() != null) {
            if (!request.getPluginsS3Path().equals(environment.getPluginsS3Path())) {
                // The stored version is one of the file at the path before.
                environment.setPluginsS3ObjectVersion(null);
            }
            environment.setPluginsS3Path(request.getPluginsS3Path());
        }
        if (request.getPluginsS3ObjectVersion() != null) {
            environment.setPluginsS3ObjectVersion(request.getPluginsS3ObjectVersion());
        }
        if (request.getRequirementsS3ObjectVersion() != null) {
            environment.setRequirementsS3ObjectVersion(request.getRequirementsS3ObjectVersion());
        }
        if (request.getStartupScriptS3ObjectVersion() != null) {
            environment.setStartupScriptS3ObjectVersion(request.getStartupScriptS3ObjectVersion());
        }
        if (request.getNetworkConfiguration() != null) {
            // UpdateEnvironment's NetworkConfiguration holds only SecurityGroupIds: an environment's subnets, and so
            // its VPC, are fixed at creation, as Amazon MWAA has them.
            NetworkConfiguration network = new NetworkConfiguration();
            network.setSubnetIds(environment.getNetworkConfiguration() != null
                    ? environment.getNetworkConfiguration().getSubnetIds() : null);
            network.setSecurityGroupIds(request.getNetworkConfiguration().getSecurityGroupIds());
            environment.setNetworkConfiguration(network);
        }
        if (request.getLoggingConfiguration() != null) {
            LoggingConfiguration previous = environment.getLoggingConfiguration();
            environment.setLoggingConfiguration(request.getLoggingConfiguration());
            logShipper.configure(environment, previous);
        }
        if (request.getEnvironmentClass() != null) {
            environment.setEnvironmentClass(request.getEnvironmentClass());
        }
        if (request.getWebserverAccessMode() != null) {
            environment.setWebserverAccessMode(request.getWebserverAccessMode());
        }
        if (request.getMaxWorkers() != null) {
            environment.setMaxWorkers(request.getMaxWorkers());
        }
        if (request.getMinWorkers() != null) {
            environment.setMinWorkers(request.getMinWorkers());
        }
        serverCounts.setOn(environment);
        if (request.getWeeklyMaintenanceWindowStart() != null) {
            environment.setWeeklyMaintenanceWindowStart(request.getWeeklyMaintenanceWindowStart());
        }

        environment.setLastUpdate(new Environment.LastUpdate("SUCCESS", Instant.now()));
        putEnvironment(environment);
        return environment;
    }

    public Environment deleteEnvironment(String name) {
        Environment environment = getEnvironment(name);
        String accountId = regionResolver.getAccountId();
        String key = environmentKey(regionResolver.getRegion(), name);
        synchronized (storedEnvironmentLock(accountId, key)) {
            environment.setStatus(EnvironmentStatus.DELETING);
            if (restoringEnvironments.contains(restoringKey(accountId, key))) {
                // The startup restore is starting its containers, and finishes the delete once that start is through.
                // Until then the environment reads DELETING, as AWS reports one being deleted, and its name stays
                // taken.
                putEnvironment(environment);
                LOG.infov("Deleting MWAA environment {0} once its restore is through", name);
                return environment;
            }
        }
        removeRuntime(environment);
        deleteEnvironment(environment);
        return environment;
    }

    /** Removes what runs for the environment: its web proxy, containers and volumes, and what Floci holds for them. */
    private void removeRuntime(Environment environment) {
        if (!config.services().mwaa().mock()) {
            proxyManager.stopProxy(environmentIdentity(environment));
            environmentManager.stopEnvironment(environment);
            // Mirrors how Lambda/MSK/EC2/ECR release their allocated ports on cleanup — otherwise
            // repeated create/delete cycles exhaust the configured proxy port range even though no
            // MWAA proxy is actually running anymore.
            portAllocator.release(environment.getProxyPort());
        }
        String environmentIdentity = environmentIdentity(environment);
        cliTokensByEnvironment.remove(environmentIdentity);
        webTokensByEnvironment.remove(environmentIdentity);
        dagSyncState.remove(environmentIdentity);
        requirementsEtagByEnvironment.remove(environmentIdentity);
        bootstrapInstallsToCheck.remove(environmentIdentity);
        logShipper.forget(environment);
    }

    public Map<String, Object> createWebLoginToken(String name, String iamIdentity) {
        Environment environment = getEnvironment(name);
        String token = mintToken(webTokensByEnvironment, environment);
        return Map.of(
                "WebToken", token,
                "WebServerHostname", hostnameFromUrl(environment.getWebserverUrl()),
                "IamIdentity", iamIdentity,
                "AirflowIdentity", MwaaEnvironmentManager.AIRFLOW_ADMIN_USER);
    }

    boolean isValidWebToken(String environmentIdentity, String token) {
        Map<String, Instant> tokens = webTokensByEnvironment.get(environmentIdentity);
        return tokens != null && isUnexpired(tokens, token);
    }

    /** A new token for the environment, kept until it expires; the expired ones go. */
    private String mintToken(Map<String, Map<String, Instant>> tokensByEnvironment, Environment environment) {
        String token = generateToken();
        Map<String, Instant> tokens = tokensByEnvironment.computeIfAbsent(environmentIdentity(environment),
                k -> new ConcurrentHashMap<>());
        Instant now = clock.instant();
        tokens.values().removeIf(expiresAt -> !now.isBefore(expiresAt));
        tokens.put(token, now.plus(TOKEN_LIFETIME));
        return token;
    }

    private boolean isUnexpired(Map<String, Instant> tokens, String token) {
        Instant expiresAt = tokens.get(token);
        return expiresAt != null && clock.instant().isBefore(expiresAt);
    }

    public Map<String, Object> createCliToken(String name) {
        Environment environment = getEnvironment(name);
        String token = mintToken(cliTokensByEnvironment, environment);
        return Map.of(
                "CliToken", token,
                "WebServerHostname", hostnameFromUrl(environment.getWebserverUrl()));
    }

    boolean isValidCliToken(String environmentIdentity, String token) {
        Map<String, Instant> tokens = cliTokensByEnvironment.get(environmentIdentity);
        return tokens != null && isUnexpired(tokens, token);
    }

    /** An environment's schedulers, and its web servers at least and at most. */
    private record ServerCounts(int schedulers, int minWebservers, int maxWebservers) {

        /** "Defaults to 2 for all environment sizes except mw1.micro, which defaults to 1" (CreateEnvironment). */
        static ServerCounts defaultsOf(String environmentClass) {
            int count = MICRO_CLASS.equals(environmentClass) ? 1 : 2;
            return new ServerCounts(count, count, count);
        }

        /** The counts {@code environment} holds, with its class's default for one it does not. */
        static ServerCounts of(Environment environment) {
            return defaultsOf(environment.getEnvironmentClass()).with(environment.getSchedulers(),
                    environment.getMinWebservers(), environment.getMaxWebservers());
        }

        ServerCounts with(Integer schedulers, Integer minWebservers, Integer maxWebservers) {
            return new ServerCounts(schedulers != null ? schedulers : this.schedulers,
                    minWebservers != null ? minWebservers : this.minWebservers,
                    maxWebservers != null ? maxWebservers : this.maxWebservers);
        }

        void setOn(Environment environment) {
            environment.setSchedulers(schedulers);
            environment.setMinWebservers(minWebservers);
            environment.setMaxWebservers(maxWebservers);
        }
    }

    /**
     * The counts a request leaves an environment with, {@code omitted} holding those it does not name. "For
     * environments larger than mw1.micro, accepts values from 2 to 5" (CreateEnvironment), for each count.
     */
    private static ServerCounts serverCounts(String environmentClass, Integer schedulers, Integer minWebservers,
                                             Integer maxWebservers, ServerCounts omitted) {
        if (!MICRO_CLASS.equals(environmentClass)) {
            checkServerCount("Schedulers", schedulers, environmentClass);
            checkServerCount("MinWebservers", minWebservers, environmentClass);
            checkServerCount("MaxWebservers", maxWebservers, environmentClass);
        }
        ServerCounts counts = omitted.with(schedulers, minWebservers, maxWebservers);
        if (counts.minWebservers() > counts.maxWebservers()) {
            throw new AwsException("ValidationException", "MinWebservers (" + counts.minWebservers()
                    + ") must not be greater than MaxWebservers (" + counts.maxWebservers() + ").", 400);
        }
        return counts;
    }

    private static void checkServerCount(String member, Integer count, String environmentClass) {
        if (count != null && (count < 2 || count > 5)) {
            throw new AwsException("ValidationException", member + " must be from 2 to 5 for an environment of class "
                    + environmentClass + ".", 400);
        }
    }

    /**
     * Calls the environment's Airflow REST API and returns its answer, which Amazon MWAA reports as an error of its
     * own when Airflow answers with one. The path is relative to the API's root, {@code /api/v1} or on Airflow 3
     * {@code /api/v2}.
     */
    public Map<String, Object> invokeRestApi(String name, InvokeRestApiRequest request) {
        validateRestApiRequest(request);
        Environment environment = getEnvironment(name);
        if (config.services().mwaa().mock()) {
            throw new AwsException("ResourceNotFoundException", "Environment " + name
                    + " has no Airflow webserver: MWAA runs in mock mode", 404);
        }
        if (environment.getStatus() != EnvironmentStatus.AVAILABLE) {
            throw new AwsException("ResourceNotFoundException", "Environment " + name
                    + " is not available: its status is " + environment.getStatus(), 404);
        }
        AirflowRestResponse response;
        try {
            response = proxyManager.callRestApi(environmentIdentity(environment), request);
        } catch (IOException e) {
            LOG.warnv(e, "InvokeRestApi failed for MWAA environment {0}: {1}", name, e.getMessage());
            throw new AwsException("RestApiServerException", e.getMessage(), 400);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("RestApiStatusCode", response.statusCode());
        if (response.body() != null) {
            result.put("RestApiResponse", response.body());
        }
        if (response.statusCode() >= 400) {
            throw new AwsException(
                    response.statusCode() >= 500 ? "RestApiServerException" : "RestApiClientException",
                    "The Apache Airflow REST API answered HTTP " + response.statusCode(), 400, result);
        }
        return result;
    }

    private static void validateRestApiRequest(InvokeRestApiRequest request) {
        String path = request != null ? request.path() : null;
        String method = request != null ? request.method() : null;
        List<String> violations = new ArrayList<>();
        if (path == null) {
            violations.add(SmithyValidationErrors.notNull("path"));
        } else if (path.isEmpty() || path.length() > MAX_REST_API_PATH_LENGTH) {
            violations.add(SmithyValidationErrors.lengthOutOfRange("path", path, 1, MAX_REST_API_PATH_LENGTH));
        }
        if (method == null) {
            violations.add(SmithyValidationErrors.notNull("method"));
        } else if (!REST_API_METHODS.contains(method)) {
            violations.add(SmithyValidationErrors.notInEnum(method, "method", REST_API_METHODS));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        JsonNode queryParameters = request.queryParameters();
        if (queryParameters != null && !queryParameters.isNull() && !queryParameters.isObject()) {
            throw new AwsException("ValidationException", "QueryParameters must be a JSON object", 400);
        }
    }

    /** "You cannot set or override these options using the Amazon MWAA console or API" (user guide). */
    private static void refuseUnsupportedOptions(String airflowVersion, Map<String, String> options) {
        if (options == null || !MwaaEnvironmentManager.isAtLeast(airflowVersion, 3, 2)) {
            return;
        }
        for (String option : UNSUPPORTED_OPTIONS) {
            if (options.containsKey(option)) {
                throw new AwsException("ValidationException", "The Apache Airflow configuration option " + option
                        + " is not available in Amazon MWAA.", 400);
            }
        }
    }

    private String resolveAirflowVersion(String requested) {
        List<String> supported = config.services().mwaa().supportedVersions();
        String version = requested != null && !requested.isBlank() ? requested : defaultAirflowVersion(supported);
        if (!AIRFLOW_VERSION_PATTERN.matcher(version).matches() || !supported.contains(version)) {
            throw new AwsException("ValidationException",
                    "Unsupported AirflowVersion '" + version + "'. Supported versions: " + supported, 400);
        }
        return version;
    }

    /**
     * The configured default version or, when the configured list leaves it out, the latest version in the list: Amazon
     * MWAA's own default is the latest version it supports.
     */
    private String defaultAirflowVersion(List<String> supported) {
        String configured = config.services().mwaa().defaultVersion();
        if (supported.contains(configured)) {
            return configured;
        }
        return supported.stream()
                .filter(version -> AIRFLOW_VERSION_PATTERN.matcher(version).matches())
                .max((left, right) -> Arrays.compare(versionNumbers(left), versionNumbers(right)))
                .orElse(configured);
    }

    private static int[] versionNumbers(String version) {
        return Arrays.stream(version.split("\\.")).mapToInt(Integer::parseInt).toArray();
    }

    private String buildWebserverUrl(int proxyPort) {
        String scheme = config.tls().enabled() ? "https" : "http";
        String host = config.hostname().orElse("localhost");
        return scheme + "://" + host + ":" + proxyPort;
    }

    private static String hostnameFromUrl(String url) {
        if (url == null) {
            return "localhost";
        }
        String withoutScheme = url.replaceFirst("^[a-zA-Z]+://", "");
        int slash = withoutScheme.indexOf('/');
        return slash >= 0 ? withoutScheme.substring(0, slash) : withoutScheme;
    }

    private static String generateToken() {
        byte[] buf = new byte[24];
        new SecureRandom().nextBytes(buf);
        return Base64Url.encode(buf);
    }

    @Override
    public String serviceKey() {
        return "airflow";
    }

    @Override
    public String tagsBodyKey() {
        return "Tags";
    }

    /**
     * The tags MWAA holds on the environment the ARN names, read in place in the ARN's account and Region, a
     * pre-multi-account entry under its bare name included, so reading them leaves the store as it is; empty for any
     * other ARN, an environment MWAA does not hold, or an ARN naming it other than as MWAA made it.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "airflow")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith("environment/")) {
            return Map.of();
        }
        String name = parsed.resource().substring("environment/".length());
        String account = parsed.accountId();
        String region = parsed.region();
        return AccountAwareStorageBackend.readInAccount(storage, account, environmentKey(region, name))
                .or(() -> AccountAwareStorageBackend.readInAccount(storage, account, name))
                .filter(environment -> arn.equals(environment.getArn()))
                .map(Environment::getTags)
                .<Map<String, String>>map(LinkedHashMap::new)
                .orElse(Map.of());
    }

    @Override
    public Map<String, String> listTags(String region, String resourceArn) {
        Environment environment = findByArn(resourceArn);
        return environment.getTags() != null ? environment.getTags() : Map.of();
    }

    @Override
    public void tagResource(String region, String resourceArn, Map<String, String> tags) {
        Environment environment = findByArn(resourceArn);
        if (environment.getTags() == null) {
            environment.setTags(new HashMap<>());
        }
        environment.getTags().putAll(tags);
        putEnvironment(environment);
    }

    @Override
    public void untagResource(String region, String resourceArn, List<String> tagKeys) {
        Environment environment = findByArn(resourceArn);
        if (environment.getTags() != null && tagKeys != null) {
            tagKeys.forEach(environment.getTags()::remove);
        }
        putEnvironment(environment);
    }

    private Environment findByArn(String resourceArn) {
        if (resourceArn == null) {
            throw new AwsException("ValidationException", "Invalid resource ARN: " + resourceArn, 400);
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
            String name = arn.resource().startsWith("environment/")
                    ? arn.resource().substring("environment/".length())
                    : "";
            if (name.isBlank() || arn.region().isBlank() || arn.accountId().isBlank()
                    || !"airflow".equals(arn.service())) {
                throw new IllegalArgumentException("not an MWAA environment ARN");
            }
            if (!arn.accountId().equals(regionResolver.getAccountId())
                    || !arn.region().equals(regionResolver.getRegion())) {
                throw new AwsException("ResourceNotFoundException",
                        "No environment found for name: " + name, 404);
            }
            return getStoredEnvironment(arn.accountId(), arn.region(), name)
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "No environment found for name: " + name, 404));
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationException", "Invalid resource ARN: " + resourceArn, 400);
        }
    }

    private void startReadinessPoller() {
        readinessPoller.scheduleAtFixedRate(() -> {
            try {
                for (Environment environment : allEnvironments()) {
                    checkReadiness(environment);
                }
            } catch (Exception e) {
                LOG.error("Error in MWAA readiness poller", e);
            }
        }, 2, 3, TimeUnit.SECONDS);
    }

    // Package-private (not private) so MwaaServiceTest can exercise a single poll pass directly,
    // without waiting on the scheduled executor.
    void checkReadiness(Environment environment) {
        EnvironmentStatus status = environment.getStatus();
        if (restoringEnvironments.contains(restoringKey(environment))) {
            return;
        }
        if (status == EnvironmentStatus.AVAILABLE) {
            restartIfContainerExited(environment);
            return;
        }
        if (status != EnvironmentStatus.CREATING && status != EnvironmentStatus.MAINTENANCE) {
            return;
        }
        boolean ready = environmentManager.isReady(environment);
        boolean exited = !ready && environmentManager.hasAnyContainerExited(environment);

        // isReady()/hasAnyContainerExited() are blocking Docker/HTTP calls, long enough for a
        // concurrent DeleteEnvironment (which sets DELETING on this same Environment instance
        // before tearing down its containers) to have moved this environment past CREATING in the
        // meantime. Re-checking right before writing avoids resurrecting a just-deleted environment
        // into storage with a status decided from stale, pre-delete information.
        if (environment.getStatus() != status) {
            return;
        }
        if (ready) {
            LOG.infov("MWAA environment {0} is now AVAILABLE", environment.getName());
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            putEnvironment(environment);
        } else if (exited) {
            // docker start returns as soon as a container's entrypoint launches, so its Postgres or
            // Airflow container dying partway through never surfaces here on its own; without this
            // check the environment would poll dead containers and report CREATING forever instead
            // of the CREATE_FAILED a real failure should be. One whose containers came back after a
            // restart is UNAVAILABLE, as AWS reports an environment that did not return to its state.
            EnvironmentStatus failed = status == EnvironmentStatus.CREATING
                    ? EnvironmentStatus.CREATE_FAILED : EnvironmentStatus.UNAVAILABLE;
            LOG.errorv("MWAA environment {0}''s Postgres or Airflow container exited before "
                    + "becoming ready; marking {1}", environment.getName(), failed);
            environment.setStatus(failed);
            putEnvironment(environment);
        }
    }

    /**
     * Brings back an available environment whose Postgres or Airflow container died, out of memory for one, as Amazon
     * MWAA replaces a failed component: it reports {@code MAINTENANCE} while its containers start again on the volumes
     * and secrets it kept, off the poller, then {@code AVAILABLE}, or {@code UNAVAILABLE} when they do not come back.
     */
    private void restartIfContainerExited(Environment environment) {
        if (environmentManager.isShuttingDown() || !environmentManager.hasAnyContainerExited(environment)) {
            return;
        }
        StoredEnvironment stored = new StoredEnvironment(environmentAccount(environment),
                environmentRegion(environment), environment.getName());
        RestoringEnvironment restoring;
        synchronized (storedEnvironmentLock(stored.accountId(), environmentKey(stored.region(), stored.name()))) {
            // Deleted, or recreated under its name, while Docker was asked.
            boolean current = getStoredEnvironment(stored.accountId(), stored.region(), stored.name())
                    .filter(found -> Objects.equals(found.getCreatedAt(), environment.getCreatedAt()))
                    .filter(found -> found.getStatus() == EnvironmentStatus.AVAILABLE)
                    .isPresent();
            restoring = current ? prepareRestore(stored, Set.of()) : null;
        }
        if (restoring == null) {
            return;
        }
        LOG.warnv("MWAA environment {0}''s Postgres or Airflow container exited; starting them again",
                environment.getName());
        proxyManager.stopProxy(environmentIdentity(environment));
        CompletableFuture.runAsync(() -> runRestore(restoring)).exceptionally(failure -> {
            LOG.errorv(failure, "Could not start MWAA environment {0} again", environment.getName());
            return null;
        });
    }

    private void startDagSyncPoller() {
        int intervalSeconds = Math.max(1, config.services().mwaa().dagSyncIntervalSeconds());
        dagSyncPoller.scheduleAtFixedRate(() -> {
            try {
                syncDagsOfAvailableEnvironments();
            } catch (Exception e) {
                LOG.error("Error in MWAA DAG-sync poller", e);
            }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    }

    /**
     * One pass of the DAG-sync poller over every account's available environments, each synced as
     * the account that owns it, in its region, so its DAGs and requirements come from that account's S3.
     */
    void syncDagsOfAvailableEnvironments() {
        for (Environment environment : allEnvironments()) {
            if (environment.getStatus() != EnvironmentStatus.AVAILABLE) {
                continue;
            }
            try {
                RequestScopes.runAs(environmentAccount(environment), environmentRegion(environment),
                        () -> syncDags(environment));
            } catch (Exception e) {
                // A bad/unsyncable DAG or S3 error must never fail the environment itself:
                // only this poller pass for this one environment is affected.
                LOG.warnv("DAG sync failed for MWAA environment {0}: {1}",
                        environment.getName(), e.getMessage());
            }
        }
    }

    // Package-private (not private) so MwaaServiceTest can run a single sync pass directly.
    void syncDags(Environment environment) {
        if (environment.getSourceBucketArn() == null || environment.getDagS3Path() == null) {
            return;
        }
        String bucket = bucketNameFromArn(environment.getSourceBucketArn());
        String prefix = environment.getDagS3Path().endsWith("/")
                ? environment.getDagS3Path() : environment.getDagS3Path() + "/";

        List<S3Object> objects = listDagObjects(bucket, prefix);
        Map<String, String> currentByKey = new HashMap<>();
        for (S3Object obj : objects) {
            String relative = obj.getKey().substring(prefix.length());
            if (relative.isBlank()) {
                continue;
            }
            currentByKey.put(relative, obj.getETag());
        }

        String environmentIdentity = environmentIdentity(environment);
        Map<String, String> previous = dagSyncState.get(environmentIdentity);
        if (previous == null) {
            // The first pass since the environment's containers started, or came back after a restart on a DAG volume
            // that may hold files the S3 prefix no longer has, which no earlier pass of this Floci recorded. Each file
            // there counts as synced with an ETag S3 never gives, so one S3 still has is copied again and one it has
            // not is removed.
            previous = new HashMap<>();
            for (String relative : environmentManager.listDagFiles(environment)) {
                previous.put(relative, "");
            }
            synchronized (storedEnvironmentLock(environmentAccount(environment),
                    environmentKey(environmentRegion(environment), environment.getName()))) {
                // Its containers are being replaced since this pass began: what it copied may go with them, so the
                // first pass once they are back compares everything again.
                if (restoringEnvironments.contains(restoringKey(environment))) {
                    return;
                }
                dagSyncState.put(environmentIdentity, previous);
            }
        }
        for (Map.Entry<String, String> entry : currentByKey.entrySet()) {
            String relative = entry.getKey();
            String etag = entry.getValue();
            if (!etag.equals(previous.get(relative))) {
                try {
                    S3Object obj = s3Service.getObject(bucket, prefix + relative);
                    environmentManager.copyDagFile(environment, relative, obj.getData());
                } catch (Exception e) {
                    LOG.warnv("Skipping unsyncable DAG {0} for environment {1}: {2}",
                            relative, environment.getName(), e.getMessage());
                }
            }
        }
        for (String relative : new HashSet<>(previous.keySet())) {
            if (!currentByKey.containsKey(relative)) {
                environmentManager.removeDagFile(environment, relative);
            }
        }
        previous.clear();
        previous.putAll(currentByKey);

        syncRequirementsIfNeeded(environment);
    }

    /**
     * Every object under the DAG prefix, page by page: the sync removes from the container what this does not name,
     * so a DAG past the first page must not read as gone.
     */
    private List<S3Object> listDagObjects(String bucket, String prefix) {
        List<S3Object> objects = new ArrayList<>();
        String continuationToken = null;
        do {
            S3Service.ListObjectsResult page = s3Service.listObjectsWithPrefixes(bucket, prefix, null, 1000,
                    continuationToken, null);
            objects.addAll(page.objects());
            continuationToken = page.isTruncated() ? page.nextContinuationToken() : null;
        } while (continuationToken != null);
        return objects;
    }

    // installRequirements re-checks on every DAG-sync pass (rather than only at CreateEnvironment
    // time) so that updating requirements.txt in S3 after creation takes effect automatically,
    // matching how DAG file changes are already picked up. The install itself runs on
    // requirementsInstaller, one at a time per environment, so a slow pip never holds up the DAG
    // sync of every other environment.
    private void syncRequirementsIfNeeded(Environment environment) {
        if (!config.services().mwaa().installRequirements() || environment.getRequirementsS3Path() == null) {
            return;
        }
        String environmentIdentity = environmentIdentity(environment);
        if (bootstrapInstallsToCheck.remove(environmentIdentity)) {
            checkBootstrapInstall(environment, environmentIdentity);
        }
        try {
            S3Object requirements = fileFromS3(environment, environment.getRequirementsS3Path(),
                    environment.getRequirementsS3ObjectVersion());
            if (requirements.getETag().equals(requirementsEtagByEnvironment.get(environmentIdentity))
                    || !requirementsInstallsInFlight.add(environmentIdentity)) {
                return;
            }
            requirementsInstaller.execute(() -> reinstallRequirements(environment, environmentIdentity, requirements));
        } catch (Exception e) {
            LOG.warnv("Could not sync requirements.txt for environment {0}: {1}",
                    environment.getName(), e.getMessage());
        }
    }

    // A failed bootstrap install forgets the recorded ETag, so the same sync pass installs the file again.
    private void checkBootstrapInstall(Environment environment, String environmentIdentity) {
        Integer exitCode = environmentManager.lastRequirementsInstallExitCode(environment);
        if (exitCode != null && exitCode != 0) {
            LOG.warnv("pip install -r requirements.txt exited {0} while MWAA environment {1} started; "
                    + "installing it again", String.valueOf(exitCode), environment.getName());
            requirementsEtagByEnvironment.remove(environmentIdentity);
        }
    }

    private void reinstallRequirements(Environment environment, String environmentIdentity, S3Object requirements) {
        String containerId = environment.getAirflowContainerId();
        try {
            environmentManager.installRequirements(environment, requirements.getData());
            synchronized (storedEnvironmentLock(environmentAccount(environment),
                    environmentKey(environmentRegion(environment), environment.getName()))) {
                // A container that replaced this one during the install has none of its packages.
                if (environment.getStatus() == EnvironmentStatus.AVAILABLE
                        && Objects.equals(containerId, environment.getAirflowContainerId())) {
                    requirementsEtagByEnvironment.put(environmentIdentity, requirements.getETag());
                }
            }
        } finally {
            requirementsInstallsInFlight.remove(environmentIdentity);
        }
    }

    // Fetched at creation so the container installs requirements.txt before Airflow starts, the
    // order real MWAA uses. A missing object does not fail the environment, since the DAG-sync pass
    // installs the file once it appears; any other S3 error fails CreateEnvironment, as it does for
    // the startup script.
    private S3Object fetchRequirements(Environment environment) {
        if (!config.services().mwaa().installRequirements() || environment.getRequirementsS3Path() == null
                || environment.getSourceBucketArn() == null) {
            return null;
        }
        try {
            return fileFromS3(environment, environment.getRequirementsS3Path(),
                    environment.getRequirementsS3ObjectVersion());
        } catch (AwsException e) {
            if (!MISSING_OBJECT_ERRORS.contains(e.getErrorCode())) {
                throw e;
            }
            LOG.warnv("requirements.txt for environment {0} is not in S3 yet ({1}); the DAG-sync pass installs it "
                    + "once it is", environment.getName(), e.getErrorCode());
            return null;
        }
    }

    // Unlike DAG/requirements sync (which run periodically post-creation and must never fail the
    // environment over one bad object), the startup script only ever runs once, at container
    // creation — a missing/unreadable object here is a genuine configuration error, so it
    // propagates and fails CreateEnvironment, matching real MWAA gating environment creation on
    // a startup-script problem.
    private byte[] fetchStartupScript(Environment environment) {
        if (environment.getStartupScriptS3Path() == null) {
            return null;
        }
        if (environment.getSourceBucketArn() == null) {
            throw new AwsException("ValidationException",
                    "StartupScriptS3Path requires SourceBucketArn to be set", 400);
        }
        return fileFromS3(environment, environment.getStartupScriptS3Path(),
                environment.getStartupScriptS3ObjectVersion()).getData();
    }

    /** plugins.zip, or null when the environment has none. One that S3 does not have fails the caller. */
    private byte[] fetchPlugins(Environment environment) {
        if (environment.getPluginsS3Path() == null || environment.getSourceBucketArn() == null) {
            return null;
        }
        return fileFromS3(environment, environment.getPluginsS3Path(), environment.getPluginsS3ObjectVersion())
                .getData();
    }

    /** As {@link #fetchPlugins}, for an environment that exists already: it comes back without a file that is gone. */
    private byte[] fetchPluginsIfPresent(Environment environment) {
        try {
            return fetchPlugins(environment);
        } catch (AwsException e) {
            if (!MISSING_OBJECT_ERRORS.contains(e.getErrorCode())) {
                throw e;
            }
            LOG.warnv("MWAA environment {0} starts without its plugins: {1} is not in S3 ({2})",
                    environment.getName(), environment.getPluginsS3Path(), e.getErrorCode());
            return null;
        }
    }

    /** The file at the version the environment names, or its latest when it names none. */
    private S3Object fileFromS3(Environment environment, String path, String version) {
        String bucket = bucketNameFromArn(environment.getSourceBucketArn());
        return version == null ? s3Service.getObject(bucket, path) : s3Service.getObject(bucket, path, version);
    }

    private static String bucketNameFromArn(String sourceBucketArn) {
        int idx = sourceBucketArn.lastIndexOf(':');
        return idx >= 0 ? sourceBucketArn.substring(idx + 1) : sourceBucketArn;
    }

    private List<Environment> allEnvironments() {
        if (storage instanceof AccountAwareStorageBackend<Environment> aware) {
            return aware.scanAllAccounts();
        }
        return storage.scan(k -> true);
    }

    void putEnvironment(Environment environment) {
        String key = environmentKey(environmentRegion(environment), environment.getName());
        String accountId = environmentAccount(environment);
        if (accountId != null && storage instanceof AccountAwareStorageBackend<Environment> aware) {
            aware.getForAccountMigratingLegacyKeys(accountId, key, List.of(environment.getName()),
                    candidate -> accountId.equals(environmentAccount(candidate))
                            && environmentRegion(environment).equals(environmentRegion(candidate)),
                    isDefaultScope(accountId, environmentRegion(environment)));
            aware.putForAccount(accountId, key, environment);
        } else {
            storage.put(key, environment);
        }
    }

    private void deleteEnvironment(Environment environment) {
        String key = environmentKey(environmentRegion(environment), environment.getName());
        String accountId = environmentAccount(environment);
        if (accountId != null && storage instanceof AccountAwareStorageBackend<Environment> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            storage.delete(key);
        }
        runtimeStorage.deleteForAccount(accountId, key);
    }

    private void putRuntime(Environment environment) {
        runtimeStorage.putForAccount(environmentAccount(environment),
                environmentKey(environmentRegion(environment), environment.getName()),
                EnvironmentRuntime.of(environment));
    }

    private Optional<Environment> getStoredEnvironment(String accountId, String region, String name) {
        String key = environmentKey(region, name);
        if (storage instanceof AccountAwareStorageBackend<Environment> aware) {
            return aware.getForAccountMigratingLegacyKeys(accountId, key, List.of(name),
                    environment -> accountId.equals(environmentAccount(environment))
                            && region.equals(environmentRegion(environment)),
                    isDefaultScope(accountId, region));
        }
        return storage.get(key);
    }

    private void migrateLegacyEnvironments(AccountAwareStorageBackend<Environment> aware,
                                           String accountId, String region) {
        for (Environment legacy : aware.scanUnscopedLegacy(environment ->
                accountId.equals(environmentAccount(environment))
                        && region.equals(environmentRegion(environment)))) {
            migrateLegacyEnvironment(aware, accountId, region, legacy);
        }
        for (String legacyKey : aware.keysForAccount(accountId)) {
            if (legacyKey.contains("/")) {
                continue;
            }
            aware.getForAccount(accountId, legacyKey)
                    .filter(environment -> accountId.equals(environmentAccount(environment))
                            && region.equals(environmentRegion(environment)))
                    .ifPresent(environment -> migrateLegacyEnvironment(aware, accountId, region, environment));
        }
    }

    private void migrateLegacyEnvironment(AccountAwareStorageBackend<Environment> aware,
                                          String accountId, String region, Environment environment) {
        String key = environmentKey(region, environment.getName());
        aware.getForAccountMigratingLegacyKeys(accountId, key, List.of(environment.getName()),
                candidate -> accountId.equals(environmentAccount(candidate))
                        && region.equals(environmentRegion(candidate)),
                isDefaultScope(accountId, region)).ifPresent(value -> aware.putForAccount(accountId, key, value));
    }

    private boolean isDefaultScope(String accountId, String region) {
        return accountId.equals(regionResolver.getDefaultAccountId())
                && region.equals(regionResolver.getDefaultRegion());
    }

    private static String environmentKey(String region, String name) {
        return region + "/" + name;
    }

    String environmentIdentity(Environment environment) {
        return environmentAccount(environment) + "/" + environmentRegion(environment) + "/" + environment.getName();
    }

    private static String environmentAccount(Environment environment) {
        return MwaaEnvironmentManager.environmentAccount(environment);
    }

    private String environmentRegion(Environment environment) {
        return regionResolver.regionOf(environment.getArn());
    }

}

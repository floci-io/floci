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
import io.floci.aws.services.mwaa.model.DagFile;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.EnvironmentRuntime;
import io.floci.aws.services.mwaa.model.EnvironmentStatus;
import io.floci.aws.services.mwaa.model.IdentityCenterConfiguration;
import io.floci.aws.services.mwaa.model.InvokeRestApiRequest;
import io.floci.aws.services.mwaa.model.LoggingConfiguration;
import io.floci.aws.services.mwaa.model.NetworkConfiguration;
import io.floci.aws.services.mwaa.model.TeamConfig;
import io.floci.aws.services.mwaa.model.UpdateEnvironmentRequest;
import io.floci.aws.services.mwaa.proxy.AirflowRestResponse;
import io.floci.aws.services.mwaa.proxy.AirflowUser;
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
import java.util.TreeMap;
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
            EnvironmentStatus.AVAILABLE, EnvironmentStatus.MAINTENANCE, EnvironmentStatus.UNAVAILABLE,
            EnvironmentStatus.UPDATING, EnvironmentStatus.CREATING_SNAPSHOT, EnvironmentStatus.ROLLING_BACK,
            EnvironmentStatus.UPDATE_FAILED);

    /** The states of an environment whose containers were started and are not ready yet. */
    private static final Set<EnvironmentStatus> STARTING_STATUSES = Set.of(EnvironmentStatus.CREATING,
            EnvironmentStatus.MAINTENANCE, EnvironmentStatus.UPDATING, EnvironmentStatus.ROLLING_BACK);

    /** The states no update is taken in: one is in progress already, or the environment is going away. */
    private static final Set<EnvironmentStatus> UPDATE_REFUSED_STATUSES = Set.of(EnvironmentStatus.UPDATING,
            EnvironmentStatus.CREATING_SNAPSHOT, EnvironmentStatus.ROLLING_BACK, EnvironmentStatus.DELETING);
    /** The states an update can replace the containers in. */
    private static final Set<EnvironmentStatus> UPDATABLE_STATUSES = Set.of(EnvironmentStatus.AVAILABLE,
            EnvironmentStatus.UPDATE_FAILED, EnvironmentStatus.UNAVAILABLE);

    /** The errors the user guide's troubleshooting names for an update that fails. */
    private static final String COMPONENT_FAILURE = "AIRFLOW_COMPONENT_FAILURE";
    private static final String INCORRECT_CONFIGURATION = "INCORRECT_CONFIGURATION";
    /** {@code ErrorMessage}'s length in the service model. */
    private static final int MAX_ERROR_MESSAGE_LENGTH = 1024;
    /** How long Amazon MWAA's own images wait for a container to be healthy (entrypoint.py's max_timeout). */
    private static final Duration UPDATE_START_TIMEOUT = Duration.ofSeconds(1100);
    /** How long an environment is {@code PENDING} for its customer to create its VPC endpoints. */
    private static final Duration ENDPOINTS_TIMEOUT = Duration.ofHours(72);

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
    private final MwaaEventPublisher events;
    private final MwaaKmsKey kmsKeys;
    private final MwaaVpcEndpoints vpcEndpoints;
    private final MwaaIdentityCenter identityCenter;
    /** Runs DAG-sync reinstalls, which can take minutes, off the poller that syncs every environment. */
    private final Executor requirementsInstaller;
    private final Clock clock;

    private final ScheduledExecutorService readinessPoller = Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService dagSyncPoller = Executors.newSingleThreadScheduledExecutor();
    /** Apart from the DAG sync, whose interval is the user's to set and whose S3 reads can be slow. */
    private final ScheduledExecutorService roleSessionPoller = Executors.newSingleThreadScheduledExecutor();

    /** CreateCliToken tokens, per environment. In-memory only. */
    private final Map<String, Map<String, IssuedToken>> cliTokensByEnvironment = new ConcurrentHashMap<>();

    /** CreateWebLoginToken tokens, per environment. In-memory only. */
    private final Map<String, Map<String, IssuedToken>> webTokensByEnvironment = new ConcurrentHashMap<>();

    /** The ETag each DAG file was last synced with, per environment. */
    private final Map<String, Map<DagFile, String>> dagSyncState = new ConcurrentHashMap<>();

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
    private final Map<String, RestoringEnvironment> restoringEnvironments = new ConcurrentHashMap<>();

    /** Orders the restore's reads and writes of an environment with DeleteEnvironment's. */
    private final StripedLocks storedEnvironmentLocks = new StripedLocks(256);

    @Inject
    public MwaaService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                       MwaaEnvironmentManager environmentManager, MwaaProxyManager proxyManager,
                       PortAllocator portAllocator, S3Service s3Service, MwaaLogShipper logShipper,
                       MwaaEventPublisher events, MwaaKmsKey kmsKeys, MwaaVpcEndpoints vpcEndpoints,
                       MwaaIdentityCenter identityCenter) {
        this(storageFactory, config, regionResolver, environmentManager, proxyManager, portAllocator, s3Service,
                logShipper, events, kmsKeys, vpcEndpoints, identityCenter,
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
                MwaaEventPublisher events, MwaaKmsKey kmsKeys, MwaaVpcEndpoints vpcEndpoints,
                MwaaIdentityCenter identityCenter, Executor requirementsInstaller, Clock clock) {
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
        this.events = events;
        this.kmsKeys = kmsKeys;
        this.vpcEndpoints = vpcEndpoints;
        this.identityCenter = identityCenter;
        this.requirementsInstaller = requirementsInstaller;
        this.clock = clock;
    }

    @PostConstruct
    public void init() {
        startReadinessPoller();
        if (!config.services().mwaa().mock()) {
            startDagSyncPoller();
            startRoleSessionPoller();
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
        roleSessionPoller.shutdownNow();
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
            if (status == EnvironmentStatus.PENDING) {
                int heldPort = recordedProxyPort(environment);
                if (heldPort > 0) {
                    // Its URL is given out already, and its create goes on once its endpoints are there.
                    portAllocator.markReserved(heldPort);
                    environment.setProxyPort(heldPort);
                }
                return null;
            }
            if (!deleting && !RESTORED_STATUSES.contains(status)) {
                return null;
            }
            environment.setAccountId(stored.accountId());
            Optional<EnvironmentRuntime> kept = runtimeStorage.getForAccount(stored.accountId(), key)
                    .filter(runtime -> Objects.equals(runtime.getEnvironmentCreatedAt(), environment.getCreatedAt()));
            // Floci stopped during an update, or before it had gone back from one: it goes back now.
            boolean rollsBack = !deleting && updateUnfinished(environment)
                    && kept.map(EnvironmentRuntime::getUpdatingFrom).isPresent();
            RestoringEnvironment restoring = new RestoringEnvironment(stored.accountId(), key, stored.region(),
                    environment, status == EnvironmentStatus.CREATING,
                    unreclaimed.contains(restoringKey(stored.accountId(), key)),
                    rollsBack ? UpdateStep.ROLL_BACK : UpdateStep.NONE);
            restoringEnvironments.put(restoring.lockKey(), restoring);
            // One still DELETING was deleted during a restore Floci did not live to finish, or during its shutdown:
            // the delete stands.
            if (!deleting) {
                kept.ifPresent(runtime -> {
                    environment.setDbPassword(runtime.getDbPassword());
                    environment.setFernetKey(runtime.getFernetKey());
                    environment.setAirflowAdminPassword(runtime.getAirflowAdminPassword());
                    environment.setUpdatingFrom(rollsBack ? runtime.getUpdatingFrom() : null);
                    environment.setDatabaseSnapshot(runtime.getDatabaseSnapshot());
                });
                int proxyPort = recordedProxyPort(environment);
                if (proxyPort > 0) {
                    // Held from now on, so an environment created during the restore does not take it.
                    portAllocator.markReserved(proxyPort);
                }
                environment.setProxyPort(proxyPort);
                if (rollsBack) {
                    goBack(environment, COMPONENT_FAILURE, "Floci stopped before the update was over");
                } else if (!restoring.creating()) {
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
        if (restoring.step() == UpdateStep.APPLY) {
            proxyManager.stopProxy(environmentIdentity(environment));
        }
        try {
            startContainers(restoring);
        } catch (MwaaEnvironmentManager.ShuttingDownException e) {
            throw e;
        } catch (RuntimeException e) {
            if (rolledBack(restoring, e)) {
                return;
            }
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
                    noLongerRestoring(restoring);
                    putEnvironment(environment);
                    return;
                } catch (RuntimeException e) {
                    proxyFailure = e;
                }
            }
        }
        if (proxyFailure != null) {
            if (rolledBack(restoring, proxyFailure)) {
                return;
            }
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
     * Goes back from an update that could not start its containers, and starts them with the settings before it. False
     * for a start that applies no update, and for an environment deleted meanwhile.
     */
    private boolean rolledBack(RestoringEnvironment restoring, RuntimeException failure) {
        if (restoring.step() != UpdateStep.APPLY || environmentManager.isShuttingDown()) {
            return false;
        }
        Environment environment = restoring.environment();
        RestoringEnvironment goingBack = new RestoringEnvironment(restoring.accountId(), restoring.key(),
                restoring.region(), environment, false, false, UpdateStep.ROLL_BACK);
        synchronized (storedEnvironmentLock(restoring.accountId(), restoring.key())) {
            EnvironmentStatus stored = storedStatus(restoring);
            if (stored == null || stored == EnvironmentStatus.DELETING) {
                return false;
            }
            LOG.warnv(failure, "The update of MWAA environment {0} failed; rolling it back", environment.getName());
            goBack(environment, failure instanceof AwsException ? INCORRECT_CONFIGURATION : COMPONENT_FAILURE,
                    failure.getMessage());
            restoringEnvironments.put(goingBack.lockKey(), goingBack);
        }
        try {
            restoreEnvironment(goingBack);
        } finally {
            endRestore(goingBack);
        }
        return true;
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
        // An update replaces what runs, and so does going back from one.
        if (restoring.step() == UpdateStep.NONE && environmentManager.adoptRunningEnvironment(environment)) {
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
        byte[] pluginsContent = restoring.creating() || restoring.step() == UpdateStep.APPLY
                ? fetchPlugins(environment) : fetchPluginsIfPresent(environment);
        if (restoring.step() == UpdateStep.APPLY
                && !environment.getAirflowVersion().equals(environment.getUpdatingFrom().getAirflowVersion())) {
            changeVersion(restoring);
        }
        environmentManager.restartEnvironment(environment, environment.getAirflowVersion(), startupScriptContent,
                requirementsContent, pluginsContent);
        environment.setUpdateStartedAt(restoring.step() == UpdateStep.NONE ? null : clock.instant());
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
        Map<String, IssuedToken> webTokens = webTokensByEnvironment.computeIfAbsent(environmentIdentity(environment),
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
                noLongerRestoring(restoring);
                environment.setStatus(restoring.creating()
                        ? EnvironmentStatus.CREATE_FAILED : EnvironmentStatus.UNAVAILABLE);
                if (restoring.step() == UpdateStep.ROLL_BACK) {
                    // What it goes back to is kept, for the next start to try again.
                    environment.getLastUpdate().setStatus("FAILED");
                }
                putEnvironment(environment);
                if (restoring.creating()) {
                    environmentManager.stopEnvironment(environment);
                    dropRuntime(environment);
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
            noLongerRestoring(restoring);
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
            noLongerRestoring(restoring);
        }
    }

    /** Takes the environment out of the ones being started, unless a later start of it has taken this one's place. */
    private void noLongerRestoring(RestoringEnvironment restoring) {
        restoringEnvironments.computeIfPresent(restoring.lockKey(), (key, held) -> held == restoring ? null : held);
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

    /** What a start of the environment's containers is for: no update, applying one, or going back from one. */
    private enum UpdateStep { NONE, APPLY, ROLL_BACK }

    /**
     * An environment the restore brings back, with the account, storage key and Region it is stored under, whether it
     * was still being created, and whether the VPC address its kept container holds could not be re-claimed at startup.
     */
    private record RestoringEnvironment(String accountId, String key, String region, Environment environment,
                                        boolean creating, boolean unreclaimed, UpdateStep step) {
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
        kmsKeys.check(request.getKmsKey(), region);

        String arn = AwsArnUtils.Arn.of("airflow", region, accountId, "environment/" + name).toString();

        Environment environment = new Environment();
        environment.setName(name);
        environment.setArn(arn);
        environment.setAccountId(accountId);
        environment.setCreatedAt(clock.instant());
        environment.setStatus(EnvironmentStatus.CREATING);
        environment.setExecutionRoleArn(request.getExecutionRoleArn());
        environment.setKmsKey(request.getKmsKey());
        environment.setEndpointManagement(request.getEndpointManagement() != null
                ? request.getEndpointManagement() : MwaaVpcEndpoints.SERVICE);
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
        environment.setIdentityCenterConfiguration(request.getIdentityCenterConfiguration());
        MwaaIdentityCenter.check(environment);
        environment.setTeams(request.getTeams() != null ? new TreeMap<>(request.getTeams()) : null);
        MwaaTeams.check(environment);
        environment.setMaxWorkers(request.getMaxWorkers() != null ? request.getMaxWorkers() : 10);
        environment.setMinWorkers(request.getMinWorkers() != null ? request.getMinWorkers() : 1);
        serverCounts.setOn(environment);
        environment.setWeeklyMaintenanceWindowStart(request.getWeeklyMaintenanceWindowStart());
        environment.setTags(request.getTags() != null ? new HashMap<>(request.getTags()) : new HashMap<>());
        MwaaVpcEndpoints.nameServices(environment, region);

        boolean mock = config.services().mwaa().mock();
        boolean needsImagePull = !mock && environmentManager.needsImagePull(version);
        logShipper.configure(environment, null);
        List<String> grantIds = kmsKeys.attachGrants(environment);
        if (!grantIds.isEmpty()) {
            putRuntime(environment, grantIds);
        }
        environment.announceStatus();

        if (MwaaVpcEndpoints.areCustomers(environment)) {
            waitForVpcEndpoints(environment, mock);
        } else if (mock) {
            becomeAvailableInMockMode(environment);
        } else if (needsImagePull) {
            startInBackground(environment, accountId, region);
            return environment;
        } else {
            // provisioned is tracked outside the try so the finally block below knows whether
            // setup got through, mirroring NeptuneService.createDbCluster's rollback shape: a partial
            // failure must never leak the reserved port or leave orphaned Postgres/Airflow containers
            // behind — regardless of which of the three steps below actually failed.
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
                int proxyPort = portAllocator.allocateForInProcessListener(
                        config.services().mwaa().proxyBasePort(), config.services().mwaa().proxyMaxPort());
                environment.setProxyPort(proxyPort);
                environment.setWebserverUrl(buildWebserverUrl(proxyPort));
                Map<String, IssuedToken> webTokens = new ConcurrentHashMap<>();
                webTokensByEnvironment.put(environmentIdentity(environment), webTokens);
                startWebProxy(environment, webTokens);
                putRuntime(environment);
                provisioned = true;
            } catch (Exception e) {
                LOG.errorv(e, "Failed to start MWAA environment {0}", name);
                environment.setStatus(EnvironmentStatus.CREATE_FAILED);
            } finally {
                if (!provisioned) {
                    rollbackFailedCreate(environment);
                }
            }
        }

        putEnvironment(environment);
        return environment;
    }

    /**
     * Leaves the environment {@code PENDING}, with nothing running until its endpoints are there, which the readiness
     * poller looks for. It has its webserver URL already, as a stack's create is through now and reads it.
     */
    private void waitForVpcEndpoints(Environment environment, boolean mock) {
        int proxyPort = config.services().mwaa().proxyBasePort();
        if (!mock) {
            try {
                proxyPort = portAllocator.allocateForInProcessListener(proxyPort,
                        config.services().mwaa().proxyMaxPort());
            } catch (RuntimeException e) {
                LOG.errorv(e, "Failed to start MWAA environment {0}", environment.getName());
                environment.setStatus(EnvironmentStatus.CREATE_FAILED);
                dropRuntime(environment);
                return;
            }
            environment.setProxyPort(proxyPort);
        }
        environment.setWebserverUrl(buildWebserverUrl(proxyPort));
        environment.setStatus(EnvironmentStatus.PENDING);
    }

    private void becomeAvailableInMockMode(Environment environment) {
        environment.setStatus(EnvironmentStatus.AVAILABLE);
        environment.setWebserverUrl(buildWebserverUrl(config.services().mwaa().proxyBasePort()));
    }

    /**
     * Stores the environment as {@code CREATING} and starts its containers in the background, as downloading their
     * images can outlast the caller's timeout, whose retry would then find the name taken. It starts as one whose
     * create Floci did not live to finish does: a delete meanwhile finishes once that start is through, and one that
     * does not start is {@code CREATE_FAILED}.
     */
    private void startInBackground(Environment environment, String accountId, String region) {
        String key = environmentKey(region, environment.getName());
        try {
            environmentManager.prepareNewEnvironment(environment);
        } catch (RuntimeException e) {
            LOG.errorv(e, "Failed to start MWAA environment {0}", environment.getName());
            environment.setStatus(EnvironmentStatus.CREATE_FAILED);
            rollbackFailedCreate(environment);
            putEnvironment(environment);
            return;
        }
        RestoringEnvironment starting = new RestoringEnvironment(accountId, key, region, environment, true, false,
                UpdateStep.NONE);
        restoringEnvironments.put(starting.lockKey(), starting);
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
    private void startWebProxy(Environment environment, Map<String, IssuedToken> webTokens) {
        String airflowContainerId = environment.getAirflowContainerId();
        String version = environment.getAirflowVersion();
        proxyManager.startProxy(environmentIdentity(environment), environment.getProxyPort(),
                environment.getAirflowInternalHost(), environment.getAirflowInternalPort(),
                this::isValidCliToken,
                cliCommand -> environmentManager.runAirflowCli(airflowContainerId, version, cliCommand),
                (proxyIdentity, token) -> unexpired(webTokens, token).map(IssuedToken::user),
                new MwaaWebProxy.AirflowAccount(MwaaEnvironmentManager.AIRFLOW_ADMIN_USER,
                        environment.getAirflowAdminPassword(), version),
                MwaaIdentityCenter.isEnabled(environment)
                        ? identityCenter.signInTo(environment, environmentRegion(environment)) : null);
    }

    /**
     * Best-effort teardown for a create that didn't fully provision — stops the proxy (a no-op if it
     * never started, since {@link MwaaProxyManager#stopProxy} just finds nothing registered),
     * stops any containers {@code environmentManager.startEnvironment} did manage to start before
     * failing ({@link MwaaEnvironmentManager#stopEnvironment} null-checks each container id, so it's
     * safe even when only Postgres — or nothing — started), and always releases the reserved proxy
     * port. Mirrors {@code NeptuneService.rollbackDbCluster}.
     */
    private void rollbackFailedCreate(Environment environment) {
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
        }
        dropRuntime(environment);
    }

    /**
     * Takes the grants of an environment that was not created off its KMS key, and gives back the port it holds and
     * what Floci keeps beside it. It names no port after this, as its delete would release one another has by then.
     */
    private void dropRuntime(Environment environment) {
        int heldPort = environment.getProxyPort();
        if (heldPort > 0) {
            portAllocator.release(heldPort);
            environment.setProxyPort(0);
        }
        kmsKeys.retireGrants(environment, grantIdsOf(environment));
        runtimeStorage.deleteForAccount(environmentAccount(environment),
                environmentKey(environmentRegion(environment), environment.getName()));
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

    /**
     * Changes the settings the request names. A change to what the containers start with (the Airflow version, its
     * options, its IAM Identity Center, which teams it has, or one of the files read from S3) answers at once and replaces them in the
     * background: the environment is {@code UPDATING} until Airflow runs with it, or goes back to the settings before
     * and is {@code UPDATE_FAILED}. Any other change is in place when this returns.
     */
    public Environment updateEnvironment(String name, UpdateEnvironmentRequest request) {
        getEnvironment(name);
        String accountId = regionResolver.getAccountId();
        String key = environmentKey(regionResolver.getRegion(), name);
        RestoringEnvironment updating;
        Environment environment;
        synchronized (storedEnvironmentLock(accountId, key)) {
            environment = getEnvironment(name);
            Environment before = new Environment();
            before.copySettingsFrom(environment);
            EnvironmentStatus status = environment.getStatus();
            if (UPDATE_REFUSED_STATUSES.contains(status)) {
                throw updateRefused(environment);
            }
            Environment changed = new Environment();
            changed.copySettingsFrom(environment);
            applySettings(changed, request);
            boolean replaces = !config.services().mwaa().mock()
                    && (status == EnvironmentStatus.UNAVAILABLE || !startsAlike(before, changed));
            if (replaces && (!UPDATABLE_STATUSES.contains(status)
                    || restoringEnvironments.containsKey(restoringKey(accountId, key)))) {
                throw updateRefused(environment);
            }
            environment.copySettingsFrom(changed);
            MwaaVpcEndpoints.nameServices(environment, regionResolver.getRegion());
            if (request.getLoggingConfiguration() != null) {
                logShipper.configure(environment, before.getLoggingConfiguration());
            }
            String strategy = request.getWorkerReplacementStrategy() != null
                    ? request.getWorkerReplacementStrategy() : "FORCED";
            environment.setLastUpdate(new Environment.LastUpdate(replaces ? "PENDING" : "SUCCESS", clock.instant(),
                    strategy));
            if (!replaces) {
                if (status == EnvironmentStatus.UPDATE_FAILED) {
                    environment.setStatus(EnvironmentStatus.AVAILABLE);
                }
                putEnvironment(environment);
                return environment;
            }
            updating = new RestoringEnvironment(accountId, key, regionResolver.getRegion(), environment, false, false,
                    UpdateStep.APPLY);
            restoringEnvironments.put(updating.lockKey(), updating);
            environment.setUpdatingFrom(before);
            environment.setStatus(EnvironmentStatus.UPDATING);
            dagSyncState.remove(environmentIdentity(environment));
            putRuntime(environment);
            putEnvironment(environment);
        }
        runInBackground(updating);
        return environment;
    }

    private static AwsException updateRefused(Environment environment) {
        return new AwsException("ValidationException", "Environment " + environment.getName() + " is in "
                + environment.getStatus() + " status and cannot be updated.", 400);
    }

    /** Whether containers started with either settings are alike, down to the role, the login and the teams. */
    private static boolean startsAlike(Environment left, Environment right) {
        return Objects.equals(left.getAirflowVersion(), right.getAirflowVersion())
                && optionsOf(left).equals(optionsOf(right))
                && MwaaLogShipper.wantsDebug(left) == MwaaLogShipper.wantsDebug(right)
                && Objects.equals(left.getExecutionRoleArn(), right.getExecutionRoleArn())
                && Objects.equals(left.getIdentityCenterConfiguration(), right.getIdentityCenterConfiguration())
                && MwaaTeams.of(left).keySet().equals(MwaaTeams.of(right).keySet())
                && file(left, left.getRequirementsS3Path(), left.getRequirementsS3ObjectVersion())
                        .equals(file(right, right.getRequirementsS3Path(), right.getRequirementsS3ObjectVersion()))
                && file(left, left.getStartupScriptS3Path(), left.getStartupScriptS3ObjectVersion())
                        .equals(file(right, right.getStartupScriptS3Path(), right.getStartupScriptS3ObjectVersion()))
                && file(left, left.getPluginsS3Path(), left.getPluginsS3ObjectVersion())
                        .equals(file(right, right.getPluginsS3Path(), right.getPluginsS3ObjectVersion()));
    }

    private static Map<String, String> optionsOf(Environment environment) {
        return environment.getAirflowConfigurationOptions() != null
                ? environment.getAirflowConfigurationOptions() : Map.of();
    }

    /** What names a file of the environment in S3; nothing for one it does not have. */
    private static List<String> file(Environment environment, String path, String version) {
        return path == null ? List.of()
                : List.of(String.valueOf(environment.getSourceBucketArn()), path, String.valueOf(version));
    }

    /**
     * Whether Amazon MWAA updates an environment from one version to the other: within a major version in either
     * direction, and between Airflow 2 and 3 only by way of 2.11 (user guide, "Changing the Apache Airflow version").
     */
    private static void checkVersionChange(String from, String to) {
        boolean fromAirflow3 = MwaaEnvironmentManager.isAirflow3(from);
        if (fromAirflow3 == MwaaEnvironmentManager.isAirflow3(to)) {
            return;
        }
        if (!(fromAirflow3 ? to : from).startsWith("2.11.")) {
            throw new AwsException("ValidationException",
                    "Airflow version " + from + " does not support updates to version " + to, 400);
        }
    }

    /** Checks the request against the settings {@code environment} holds, and sets what it names on it. */
    private void applySettings(Environment environment, UpdateEnvironmentRequest request) {
        if (request.getAirflowVersion() != null
                && !request.getAirflowVersion().equals(environment.getAirflowVersion())) {
            String version = resolveAirflowVersion(request.getAirflowVersion());
            checkVersionChange(environment.getAirflowVersion(), version);
            environment.setAirflowVersion(version);
        }
        if (request.getAirflowConfigurationOptions() != null) {
            environment.setAirflowConfigurationOptions(new HashMap<>(request.getAirflowConfigurationOptions()));
        }
        refuseUnsupportedOptions(environment.getAirflowVersion(), environment.getAirflowConfigurationOptions());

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
        if (request.getRequirementsS3Path() != null) {
            if (!request.getRequirementsS3Path().equals(environment.getRequirementsS3Path())) {
                environment.setRequirementsS3ObjectVersion(null);
            }
            environment.setRequirementsS3Path(request.getRequirementsS3Path());
        }
        if (request.getRequirementsS3ObjectVersion() != null) {
            environment.setRequirementsS3ObjectVersion(request.getRequirementsS3ObjectVersion());
        }
        if (request.getStartupScriptS3Path() != null) {
            if (!request.getStartupScriptS3Path().equals(environment.getStartupScriptS3Path())) {
                environment.setStartupScriptS3ObjectVersion(null);
            }
            environment.setStartupScriptS3Path(request.getStartupScriptS3Path());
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
            environment.setLoggingConfiguration(request.getLoggingConfiguration());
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
        if (request.getIdentityCenterConfiguration() != null) {
            // Once an environment has it on it stays on, so an update only gives it other values.
            IdentityCenterConfiguration held = environment.getIdentityCenterConfiguration();
            environment.setIdentityCenterConfiguration(held == null ? request.getIdentityCenterConfiguration()
                    : held.with(request.getIdentityCenterConfiguration()));
        }
        MwaaIdentityCenter.check(environment);
        if (request.getTeams() != null) {
            environment.setTeams(MwaaTeams.with(MwaaTeams.of(environment), request.getTeams()));
        }
        MwaaTeams.check(environment);
    }

    /** Starts the environment's containers again off the caller's thread. */
    private void runInBackground(RestoringEnvironment restoring) {
        CompletableFuture.runAsync(() -> runRestore(restoring), Thread::startVirtualThread).exceptionally(failure -> {
            LOG.errorv(failure, "Could not start MWAA environment {0} again", restoring.environment().getName());
            return null;
        });
    }

    /**
     * Copies the metadata database for a failed update to go back to, then takes it down to an older version's schema.
     * A newer version brings the schema up itself as it starts.
     */
    private void changeVersion(RestoringEnvironment updating) {
        Environment environment = updating.environment();
        String from = environment.getUpdatingFrom().getAirflowVersion();
        String to = environment.getAirflowVersion();
        environmentManager.pullAirflowImage(to);
        // One that could not go back from the update before has no database running, and that one's copy to put back.
        environmentManager.ensureDatabase(environment);
        keepSecrets(updating);
        showUpdateStatus(updating, EnvironmentStatus.CREATING_SNAPSHOT);
        environmentManager.snapshotDatabase(environment, databaseSnapshotOf(environment));
        showUpdateStatus(updating, EnvironmentStatus.UPDATING);
        if (Arrays.compare(versionNumbers(to), versionNumbers(from)) < 0) {
            environmentManager.downgradeDatabase(environment, from, to);
        }
    }

    /** The name of the copy the last update makes: each update has its own, so none goes back to an earlier one's. */
    private static String databaseSnapshotOf(Environment environment) {
        return MwaaEnvironmentManager.SNAPSHOT_PREFIX + environment.getLastUpdate().getCreatedAt().toEpochMilli();
    }

    private void showUpdateStatus(RestoringEnvironment updating, EnvironmentStatus status) {
        synchronized (storedEnvironmentLock(updating.accountId(), updating.key())) {
            EnvironmentStatus stored = storedStatus(updating);
            if (stored != null && stored != EnvironmentStatus.DELETING) {
                updating.environment().setStatus(status);
                putEnvironment(updating.environment());
            }
        }
    }

    /** Puts back the settings from before a failed update, for the containers to start with again. */
    private void goBack(Environment environment, String errorCode, String message) {
        LoggingConfiguration attempted = environment.getLoggingConfiguration();
        environment.copySettingsFrom(environment.getUpdatingFrom());
        if (attempted != environment.getLoggingConfiguration()) {
            logShipper.configure(environment, attempted);
        }
        if (environment.getLastUpdate().getError() == null) {
            environment.getLastUpdate().setError(new Environment.UpdateError(errorCode, errorMessage(message)));
        }
        if (environment.getDatabaseSnapshot() == null) {
            environment.setDatabaseSnapshot(databaseSnapshotOf(environment));
        }
        putRuntime(environment);
        environment.setStatus(EnvironmentStatus.ROLLING_BACK);
        dagSyncState.remove(environmentIdentity(environment));
        putEnvironment(environment);
    }

    /** The message on one line, as long as the API lets it be. */
    private static String errorMessage(String message) {
        String line = message == null ? "" : message.replaceAll("\\s+", " ").strip();
        return line.isEmpty() ? "The environment could not be updated"
                : line.substring(0, Math.min(line.length(), MAX_ERROR_MESSAGE_LENGTH));
    }

    /** Rolls back an update whose containers started and then exited, or never became healthy. */
    private void rollBackStartedUpdate(Environment environment, String reason) {
        String accountId = environmentAccount(environment);
        String key = environmentKey(environmentRegion(environment), environment.getName());
        RestoringEnvironment restoring = new RestoringEnvironment(accountId, key, environmentRegion(environment),
                environment, false, false, UpdateStep.ROLL_BACK);
        synchronized (storedEnvironmentLock(accountId, key)) {
            if (storedStatus(restoring) != EnvironmentStatus.UPDATING || environmentManager.isShuttingDown()) {
                return;
            }
            restoringEnvironments.put(restoring.lockKey(), restoring);
            goBack(environment, COMPONENT_FAILURE, reason);
        }
        LOG.warnv("The update of MWAA environment {0} failed; rolling it back: {1}", environment.getName(), reason);
        proxyManager.stopProxy(environmentIdentity(environment));
        runInBackground(restoring);
    }

    /** An environment whose metrics are due, with the account and Region they are published in. */
    record MetricTarget(Environment environment, String accountId, String region) {
    }

    /** Every account's environments with a running Airflow, none in mock mode. */
    List<MetricTarget> metricTargets() {
        if (config.services().mwaa().mock()) {
            return List.of();
        }
        return allEnvironments().stream()
                .filter(environment -> isUp(environment) && environment.getAirflowContainerId() != null
                        && environment.getDbContainerId() != null)
                .map(environment -> new MetricTarget(environment, environmentAccount(environment),
                        environmentRegion(environment)))
                .toList();
    }

    private static boolean isUp(Environment environment) {
        return environment.getStatus() == EnvironmentStatus.AVAILABLE
                || environment.getStatus() == EnvironmentStatus.UPDATE_FAILED;
    }

    public Environment deleteEnvironment(String name) {
        Environment environment = getEnvironment(name);
        String accountId = regionResolver.getAccountId();
        String key = environmentKey(regionResolver.getRegion(), name);
        synchronized (storedEnvironmentLock(accountId, key)) {
            environment.setStatus(EnvironmentStatus.DELETING);
            putEnvironment(environment);
            if (restoringEnvironments.containsKey(restoringKey(accountId, key))) {
                // The startup restore is starting its containers, and finishes the delete once that start is through.
                // Until then the environment reads DELETING, as AWS reports one being deleted, and its name stays
                // taken.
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
        kmsKeys.retireGrants(environment, grantIdsOf(environment));
    }

    public Map<String, Object> createWebLoginToken(String name, String iamIdentity, AirflowUser user) {
        Environment environment = getEnvironment(name);
        String token = mintToken(webTokensByEnvironment, environment, user);
        return Map.of(
                "WebToken", token,
                "WebServerHostname", hostnameFromUrl(environment.getWebserverUrl()),
                "IamIdentity", iamIdentity,
                "AirflowIdentity", user.username());
    }

    boolean isValidWebToken(String environmentIdentity, String token) {
        Map<String, IssuedToken> tokens = webTokensByEnvironment.get(environmentIdentity);
        return tokens != null && unexpired(tokens, token).isPresent();
    }

    /** When a token expires, and whom it signs in to Airflow. */
    private record IssuedToken(Instant expiresAt, AirflowUser user) {
    }

    /** A new token for the environment, kept until it expires; the expired ones go. */
    private String mintToken(Map<String, Map<String, IssuedToken>> tokensByEnvironment, Environment environment,
                             AirflowUser user) {
        String token = generateToken();
        Map<String, IssuedToken> tokens = tokensByEnvironment.computeIfAbsent(environmentIdentity(environment),
                k -> new ConcurrentHashMap<>());
        Instant now = clock.instant();
        tokens.values().removeIf(issued -> !now.isBefore(issued.expiresAt()));
        tokens.put(token, new IssuedToken(now.plus(TOKEN_LIFETIME), user));
        return token;
    }

    private Optional<IssuedToken> unexpired(Map<String, IssuedToken> tokens, String token) {
        return Optional.ofNullable(tokens.get(token)).filter(issued -> clock.instant().isBefore(issued.expiresAt()));
    }

    public Map<String, Object> createCliToken(String name) {
        Environment environment = getEnvironment(name);
        String token = mintToken(cliTokensByEnvironment, environment, AirflowUser.ADMIN);
        return Map.of(
                "CliToken", token,
                "WebServerHostname", hostnameFromUrl(environment.getWebserverUrl()));
    }

    boolean isValidCliToken(String environmentIdentity, String token) {
        Map<String, IssuedToken> tokens = cliTokensByEnvironment.get(environmentIdentity);
        return tokens != null && unexpired(tokens, token).isPresent();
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
    public Map<String, Object> invokeRestApi(String name, InvokeRestApiRequest request, AirflowUser user) {
        validateRestApiRequest(request);
        Environment environment = getEnvironment(name);
        if (MwaaIdentityCenter.isEnabled(environment)) {
            throw new AwsException("ValidationException", "InvokeRestApi is not supported on environment " + name
                    + ", as it has IAM Identity Center integration enabled.", 400);
        }
        if (config.services().mwaa().mock()) {
            throw new AwsException("ResourceNotFoundException", "Environment " + name
                    + " has no Airflow webserver: MWAA runs in mock mode", 404);
        }
        if (!isUp(environment)) {
            throw new AwsException("ResourceNotFoundException", "Environment " + name
                    + " is not available: its status is " + environment.getStatus(), 404);
        }
        AirflowRestResponse response;
        try {
            response = proxyManager.callRestApi(environmentIdentity(environment), request, user);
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
                checkReadinessOfAll();
            } catch (Exception e) {
                LOG.error("Error in MWAA readiness poller", e);
            }
        }, 2, 3, TimeUnit.SECONDS);
    }

    /** One pass over every environment, in which one that cannot be checked holds up no other. */
    void checkReadinessOfAll() {
        for (Environment environment : allEnvironments()) {
            try {
                checkReadiness(environment);
            } catch (RuntimeException e) {
                LOG.errorv(e, "Could not check whether MWAA environment {0} is ready", environment.getName());
            }
        }
    }

    // Package-private (not private) so MwaaServiceTest can exercise a single poll pass directly,
    // without waiting on the scheduled executor.
    void checkReadiness(Environment environment) {
        EnvironmentStatus status = environment.getStatus();
        if (status == EnvironmentStatus.PENDING) {
            checkVpcEndpoints(environment);
            return;
        }
        if (config.services().mwaa().mock() || restoringEnvironments.containsKey(restoringKey(environment))) {
            return;
        }
        if (isUp(environment)) {
            restartIfContainerExited(environment);
            return;
        }
        if (!STARTING_STATUSES.contains(status)) {
            return;
        }
        boolean ready = environmentManager.isReady(environment);
        boolean exited = !ready && environmentManager.hasAnyContainerExited(environment);
        boolean overdue = !ready && !exited && startOverdue(environment, status);

        // isReady()/hasAnyContainerExited() are blocking Docker/HTTP calls, long enough for a
        // concurrent DeleteEnvironment (which sets DELETING on this same Environment instance
        // before tearing down its containers) to have moved this environment past CREATING in the
        // meantime. Re-checking right before writing avoids resurrecting a just-deleted environment
        // into storage with a status decided from stale, pre-delete information.
        if (environment.getStatus() != status) {
            return;
        }
        if (ready) {
            becomeReady(environment, status);
        } else if ((exited || overdue) && status == EnvironmentStatus.UPDATING) {
            rollBackStartedUpdate(environment, exited
                    ? "The Airflow or Postgres container exited before it was healthy"
                    : "Airflow was not healthy in time");
        } else if (exited || overdue) {
            // docker start returns as soon as a container's entrypoint launches, so its Postgres or
            // Airflow container dying partway through never surfaces here on its own; without this
            // check the environment would poll dead containers and report CREATING forever instead
            // of the CREATE_FAILED a real failure should be. One whose containers came back after a
            // restart is UNAVAILABLE, as AWS reports an environment that did not return to its state.
            EnvironmentStatus failed = status == EnvironmentStatus.CREATING
                    ? EnvironmentStatus.CREATE_FAILED : EnvironmentStatus.UNAVAILABLE;
            LOG.errorv("MWAA environment {0}''s Postgres or Airflow container exited, or took too long, before "
                    + "becoming ready; marking {1}", environment.getName(), failed);
            if (status == EnvironmentStatus.ROLLING_BACK) {
                environment.getLastUpdate().setStatus("FAILED");
            }
            environment.setStatus(failed);
            putEnvironment(environment);
        }
    }

    /**
     * Goes on with the create of an environment that waits for its customer's VPC endpoints once they are there, and
     * fails it after the 72 hours Amazon MWAA waits for them.
     */
    private void checkVpcEndpoints(Environment environment) {
        String accountId = environmentAccount(environment);
        String region = environmentRegion(environment);
        boolean mock = config.services().mwaa().mock();
        // An update can change which endpoints it needs, so they are looked for under the lock updates take.
        synchronized (storedEnvironmentLock(accountId, environmentKey(region, environment.getName()))) {
            // Deleted, or recreated under its name, since the poller read it.
            boolean current = getStoredEnvironment(accountId, region, environment.getName())
                    .filter(found -> Objects.equals(found.getCreatedAt(), environment.getCreatedAt()))
                    .filter(found -> found.getStatus() == EnvironmentStatus.PENDING)
                    .isPresent();
            if (!current || !mock && environmentManager.isShuttingDown()) {
                return;
            }
            if (!clock.instant().isBefore(environment.getCreatedAt().plus(ENDPOINTS_TIMEOUT))) {
                LOG.warnv("MWAA environment {0} is CREATE_FAILED: no VPC endpoints to its services in its subnets "
                        + "after {1} hours", environment.getName(), ENDPOINTS_TIMEOUT.toHours());
                environment.setStatus(EnvironmentStatus.CREATE_FAILED);
                dropRuntime(environment);
                putEnvironment(environment);
                return;
            }
            if (!vpcEndpoints.areCreated(environment, region)) {
                return;
            }
            LOG.infov("The VPC endpoints of MWAA environment {0} are there; creating it", environment.getName());
            environment.setStatus(EnvironmentStatus.CREATING);
            if (mock) {
                becomeAvailableInMockMode(environment);
                putEnvironment(environment);
            } else {
                startInBackground(environment, accountId, region);
            }
        }
    }

    /**
     * Ends the start of an environment Airflow answers for, and the update it was for. The update's old settings and
     * database copy go while the environment still refuses another one, which would otherwise lose its own.
     */
    private void becomeReady(Environment environment, EnvironmentStatus starting) {
        Object lock = storedEnvironmentLock(environmentAccount(environment),
                environmentKey(environmentRegion(environment), environment.getName()));
        boolean updated;
        synchronized (lock) {
            if (environment.getStatus() != starting) {
                return;
            }
            updated = environment.getUpdatingFrom() != null || updatePending(environment);
            if (updated) {
                environment.setUpdatingFrom(null);
                environment.setDatabaseSnapshot(null);
                putRuntime(environment);
            }
        }
        if (updated) {
            try {
                environmentManager.dropSnapshots(environment);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not remove the database copy of MWAA environment {0}; the next version change does",
                        environment.getName());
            }
        }
        synchronized (lock) {
            // Deleted while the copy was removed.
            if (environment.getStatus() != starting) {
                return;
            }
            // The error outlasts the rollback: Floci may stop before recording the outcome, and an environment whose
            // last update failed still is UPDATE_FAILED when its containers come back later.
            boolean rolledBack = starting == EnvironmentStatus.ROLLING_BACK || environment.getLastUpdate() != null
                    && environment.getLastUpdate().getError() != null;
            if (updated) {
                environment.getLastUpdate().setStatus(rolledBack ? "FAILED" : "SUCCESS");
            }
            environment.setStatus(rolledBack ? EnvironmentStatus.UPDATE_FAILED : EnvironmentStatus.AVAILABLE);
            putEnvironment(environment);
        }
        LOG.infov("MWAA environment {0} is now {1}", environment.getName(), environment.getStatus());
    }

    private static boolean updatePending(Environment environment) {
        return environment.getLastUpdate() != null && "PENDING".equals(environment.getLastUpdate().getStatus());
    }

    /**
     * Whether the environment was stored as being updated or going back. The old settings are stored first, so there
     * can be some for an update that Floci stopped before recording, and that changed nothing.
     */
    private static boolean updateUnfinished(Environment environment) {
        return updatePending(environment) || environment.getLastUpdate() != null
                && "FAILED".equals(environment.getLastUpdate().getStatus())
                && (environment.getStatus() == EnvironmentStatus.UNAVAILABLE
                        || environment.getStatus() == EnvironmentStatus.ROLLING_BACK);
    }

    /** Whether an update's containers, or those of going back from one, have had the time AWS gives them to start. */
    private boolean startOverdue(Environment environment, EnvironmentStatus status) {
        return (status == EnvironmentStatus.UPDATING || status == EnvironmentStatus.ROLLING_BACK)
                && environment.getUpdateStartedAt() != null
                && clock.instant().isAfter(environment.getUpdateStartedAt().plus(UPDATE_START_TIMEOUT));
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
                    .filter(MwaaService::isUp)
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

    private void startRoleSessionPoller() {
        long intervalSeconds = Math.max(1, environmentManager.executionRoleRenewalSeconds());
        roleSessionPoller.scheduleAtFixedRate(() -> {
            try {
                renewExecutionRoleSessions();
            } catch (Exception e) {
                LOG.warn("MWAA execution role session renewal failed", e);
            }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    }

    /**
     * Hands each environment with containers its role's session again once that has rotated. That includes one still
     * starting, whose startup script or package install can outlast a short session. One that fails is tried again at
     * the next pass, before the session it has ends.
     */
    void renewExecutionRoleSessions() {
        for (Environment environment : allEnvironments()) {
            if (!isUp(environment) && !STARTING_STATUSES.contains(environment.getStatus())
                    && environment.getStatus() != EnvironmentStatus.CREATING_SNAPSHOT) {
                continue;
            }
            try {
                environmentManager.renewExecutionRoleSession(environment);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not renew the execution role''s session of MWAA environment {0}",
                        environment.getName());
            }
        }
    }

    /**
     * One pass of the DAG-sync poller over every account's available environments, each synced as
     * the account that owns it, in its region, so its DAGs and requirements come from that account's S3.
     */
    void syncDagsOfAvailableEnvironments() {
        for (Environment environment : allEnvironments()) {
            if (!isUp(environment)) {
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
        String environmentIdentity = environmentIdentity(environment);
        Map<DagFile, String> previous = dagSyncState.get(environmentIdentity);
        if (previous == null) {
            // The first pass since the environment's containers started, or came back after a restart on a DAG volume
            // that may hold files the S3 prefix no longer has, which no earlier pass of this Floci recorded. Each file
            // there counts as synced with an ETag S3 never gives, so one S3 still has is copied again and one it has
            // not is removed.
            previous = new HashMap<>();
            for (DagFile file : environmentManager.listDagFiles(environment)) {
                previous.put(file, "");
            }
            synchronized (storedEnvironmentLock(environmentAccount(environment),
                    environmentKey(environmentRegion(environment), environment.getName()))) {
                // Its containers are being replaced since this pass began: what it copied may go with them, so the
                // first pass once they are back compares everything again.
                if (restoringEnvironments.containsKey(restoringKey(environment))) {
                    return;
                }
                dagSyncState.put(environmentIdentity, previous);
            }
        }
        for (Map.Entry<String, TeamConfig> team : MwaaTeams.of(environment).entrySet()) {
            try {
                syncDagFolder(environment, team.getKey(), team.getValue().sourceBucketArn(),
                        team.getValue().dagS3Path(), previous);
            } catch (AwsException e) {
                // A team's bucket that is gone holds up neither the other teams' DAGs nor the shared ones.
                LOG.warnv("DAG sync failed for team {0} of MWAA environment {1}: {2}", team.getKey(),
                        environment.getName(), e.getMessage());
            }
        }
        syncDagFolder(environment, null, environment.getSourceBucketArn(), environment.getDagS3Path(), previous);

        syncRequirementsIfNeeded(environment);
    }

    /** Brings one DAG folder of the environment, a team's or the shared one, to what its S3 prefix holds. */
    private void syncDagFolder(Environment environment, String team, String bucketArn, String path,
                               Map<DagFile, String> synced) {
        String bucket = bucketNameFromArn(bucketArn);
        String prefix = path.endsWith("/") ? path : path + "/";
        Map<DagFile, String> current = new HashMap<>();
        for (S3Object obj : listDagObjects(bucket, prefix)) {
            String relative = obj.getKey().substring(prefix.length());
            if (!relative.isBlank()) {
                current.put(new DagFile(team, relative), obj.getETag());
            }
        }
        current.forEach((file, etag) -> {
            if (!etag.equals(synced.get(file))) {
                try {
                    environmentManager.copyDagFile(environment, file,
                            s3Service.getObject(bucket, prefix + file.path()).getData());
                } catch (Exception e) {
                    LOG.warnv("Skipping unsyncable DAG {0} for environment {1}: {2}",
                            file, environment.getName(), e.getMessage());
                }
            }
        });
        for (DagFile file : List.copyOf(synced.keySet())) {
            if (Objects.equals(team, file.team()) && !current.containsKey(file)) {
                environmentManager.removeDagFile(environment, file);
                synced.remove(file);
            }
        }
        synced.putAll(current);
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
                if (isUp(environment)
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

    static String bucketNameFromArn(String sourceBucketArn) {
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
        sendStatusChanges(environment);
    }

    /** Sends EventBridge the statuses the stored environment went through, one caller at a time to keep their order. */
    private void sendStatusChanges(Environment environment) {
        synchronized (environment) {
            for (EnvironmentStatus status : environment.takeStatusChanges()) {
                sendStatus(environment, status);
            }
        }
    }

    private void sendStatus(Environment environment, EnvironmentStatus status) {
        events.statusChanged(environment, status, environmentAccount(environment), environmentRegion(environment));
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
        sendStatus(environment, EnvironmentStatus.DELETED);
    }

    private void putRuntime(Environment environment) {
        putRuntime(environment, grantIdsOf(environment));
    }

    private void putRuntime(Environment environment, List<String> grantIds) {
        EnvironmentRuntime runtime = EnvironmentRuntime.of(environment);
        runtime.setKmsGrantIds(grantIds.isEmpty() ? null : grantIds);
        runtimeStorage.putForAccount(environmentAccount(environment),
                environmentKey(environmentRegion(environment), environment.getName()), runtime);
    }

    /** The grants recorded for this environment, not for an earlier one of its name. */
    private List<String> grantIdsOf(Environment environment) {
        return runtimeStorage.getForAccount(environmentAccount(environment),
                        environmentKey(environmentRegion(environment), environment.getName()))
                .filter(runtime -> Objects.equals(runtime.getEnvironmentCreatedAt(), environment.getCreatedAt()))
                .map(EnvironmentRuntime::getKmsGrantIds).orElse(List.of());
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

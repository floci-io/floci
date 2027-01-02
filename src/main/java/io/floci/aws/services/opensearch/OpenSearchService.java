package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.AuthorizedPrincipal;
import io.floci.aws.services.opensearch.model.ClusterConfig;
import io.floci.aws.services.opensearch.model.CrossClusterConnection;
import io.floci.aws.services.opensearch.model.CrossClusterConnection.Peer;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.DomainEndpointOptions;
import io.floci.aws.services.opensearch.model.EbsOptions;
import io.floci.aws.services.opensearch.model.EncryptionAtRestOptions;
import io.floci.aws.services.opensearch.model.NodeToNodeEncryptionOptions;
import io.floci.aws.services.opensearch.model.OffPeakWindowOptions;
import io.floci.aws.services.opensearch.model.OpenSearchPackage;
import io.floci.aws.services.opensearch.model.SoftwareUpdateOptions;
import io.floci.aws.services.opensearch.model.VolumeOwnership;
import io.floci.aws.services.opensearch.model.VpcOptions;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

/**
 * Domain metadata, scoped to an account and a region the way AWS scopes it: a domain name is
 * unique within one account and region, and every lookup (describe, update, delete, list)
 * resolves inside the caller's region only. The storage key carries the region next to the
 * name; records persisted before the region joined the key are migrated onto it, taking the
 * region from the domain's ARN, which has always carried it.
 */
@ApplicationScoped
public class OpenSearchService implements ResourceProvider, StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(OpenSearchService.class);

    private static final String DEFAULT_ENGINE_VERSION = OpenSearchVersions.DEFAULT_VERSION;

    /**
     * How long shutdown waits for a create whose caller is waiting to end its start, which is when it has written what
     * became of its domain. It is longer than the five seconds Docker is given for one container to stop, so a stop at
     * that limit cannot outlast the wait and leave the write for a closed store.
     */
    private static final Duration INTERRUPTED_CREATE_DRAIN = Duration.ofSeconds(15);

    private final AccountAwareStorageBackend<Domain> domainStore;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final OpenSearchDomainManager domainManager;
    // Keeps the principals a domain access policy names by unique id; none outside a running emulator.
    private IamService iamService;
    private final OpenSearchConnectionStore connections;
    private final OpenSearchPackageStore packages;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor();
    // The account and storage key of each domain a createDomain is creating, from its existence
    // check to its save, so a concurrent create of the same name is refused and starts no container.
    private final Set<String> creating = ConcurrentHashMap.newKeySet();
    /**
     * The domains the startup restore is bringing back, by account and storage key, which the readiness poller leaves
     * alone: their records still name the endpoint they had before Floci restarted until the restore keeps their
     * container or starts a new one.
     */
    private final Set<String> restoringDomains = ConcurrentHashMap.newKeySet();
    /**
     * Monitors over one stored domain, by account and storage key. The restore reads a domain again, and ends its
     * restore, under its lock, under which {@code DeleteDomain} finds whether a restore is starting the domain's
     * container. If one is, the delete leaves the domain {@code Deleted} for the restore to finish once that start is
     * through, so the restore never writes a deleted domain back or leaves its container running.
     */
    private final StripedLocks storedDomainLocks = new StripedLocks(256);
    /** What {@link #awaitInterruptedCreates()} parks on while a create whose caller waits ends its start. */
    private final Object callerWaits = new Object();
    /**
     * What the first write of a domain in a VPC and the deletion of the service-linked role hold, so a deletion that
     * found no such domain ends before one is stored ({@link #deleteServiceRoleUnlessInUse}).
     */
    private final Object vpcDomainRoleLock = new Object();
    /**
     * The creates whose caller waits for its container, guarded by {@link #callerWaits}. A create is counted from
     * before it stores its record to after its start is through and its cleanup has written what became of its domain,
     * so a create no longer counted has made every write the storage shutdown must precede.
     */
    private int callerWaitedStarts;

    @Inject
    public OpenSearchService(StorageFactory storageFactory, EmulatorConfig config,
                             RegionResolver regionResolver, OpenSearchDomainManager domainManager,
                             OpenSearchConnectionStore connections, OpenSearchPackageStore packages,
                             IamService iamService) {
        this(storageFactory, config, regionResolver, domainManager, connections, packages);
        this.iamService = iamService;
    }

    public OpenSearchService(StorageFactory storageFactory, EmulatorConfig config,
                             RegionResolver regionResolver, OpenSearchDomainManager domainManager,
                             OpenSearchConnectionStore connections, OpenSearchPackageStore packages) {
        this.connections = connections;
        this.packages = packages;
        this.domainStore = storageFactory.create("opensearch", "opensearch-domains.json",
                new TypeReference<Map<String, Domain>>() {});
        this.config = config;
        this.regionResolver = regionResolver;
        this.domainManager = domainManager;
    }

    OpenSearchService(AccountAwareStorageBackend<Domain> domainStore, EmulatorConfig config,
                      RegionResolver regionResolver, OpenSearchDomainManager domainManager,
                      OpenSearchConnectionStore connections, OpenSearchPackageStore packages) {
        this.connections = connections;
        this.packages = packages;
        this.domainStore = domainStore;
        this.config = config;
        this.regionResolver = regionResolver;
        this.domainManager = domainManager;
    }

    /** Package-private for tests: the IAM that keeps the principals a domain access policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * Sets the access policy of {@code domain}, keeping each role or user it names by the unique id IAM holds it under
     * as it is saved, as the IAM User Guide says "the principal ID appears in resource-based policies" once one is
     * deleted.
     */
    private void setAccessPolicies(Domain domain, String accessPolicies) {
        domain.setAccessPolicies(accessPolicies);
        domain.setAccessPolicyPrincipalIds(iamService == null || accessPolicies == null ? null
                : iamService.keptPolicyPrincipals(accessPolicies));
    }

    /** The access policy of {@code domain} as it is shown, by the ids it keeps. */
    public String accessPoliciesAsKept(Domain domain) {
        return iamService == null || domain.getAccessPolicies() == null ? domain.getAccessPolicies()
                : iamService.resourcePolicyAsKept(domain.getAccessPolicies(), domain.getAccessPolicyPrincipalIds());
    }

    @PostConstruct
    public void init() {
        migrateLegacyDomainKeys();
        if (!config.services().opensearch().mock()) {
            startReadinessPoller();
        }
    }

    /**
     * Stops OpenSearch's background work, its domains' SigV4 fronts and their containers.
     * {@link OpenSearchShutdownHook} runs it among the emulator's shutdown steps rather than from a {@code PreDestroy}:
     * a create that shutdown interrupts writes what became of its domain, and the lifecycle's storage step closes the
     * store that write needs before bean destruction runs. Stopping a domain's container stores nothing of its own.
     */
    public void shutdown() {
        poller.shutdownNow();
        if (config.services().opensearch().mock()) {
            return;
        }
        // First, so a restore still starting containers stops, and a start it overtakes removes its own.
        domainManager.markShuttingDown();
        awaitInterruptedCreates();
        domainManager.stopSecurityFronts();
        if (!config.services().opensearch().keepRunningOnShutdown()) {
            for (Domain domain : allDomains()) {
                domainManager.stopDomain(domain);
            }
        }
    }

    /**
     * Waits, bounded, for the creates whose caller waits for its container to end theirs. A create refused by shutdown
     * clears its record, and one whose container Docker keeps leaves a record marked deleted. Both are writes, so they
     * belong before the storage shutdown, and each is through by the time the create leaves {@link #endCallerWait()},
     * which is what wakes this wait. A create Docker still holds once the wait is through keeps its record for the next
     * start, as a container Docker would not give up does. A startup restore is not waited for: shutdown refuses no
     * caller whose retry depends on what it writes, so a write of its left outstanding lands in its own worker's
     * failure rather than in a client's response.
     */
    private void awaitInterruptedCreates() {
        long deadline = System.nanoTime() + INTERRUPTED_CREATE_DRAIN.toNanos();
        synchronized (callerWaits) {
            while (callerWaitedStarts > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    LOG.warnv("{0} OpenSearch create(s) still ending after {1}s: their cleanup may reach a closed"
                            + " store", callerWaitedStarts, INTERRUPTED_CREATE_DRAIN.toSeconds());
                    return;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(callerWaits, remaining);
                } catch (InterruptedException e) {
                    // EmulatorLifecycle keeps its shutdown steps on an un-interrupted thread on purpose, so the writes
                    // still to come are not refused for it; the wait ends and the remaining steps run.
                    LOG.debugv("Shutdown stopped waiting for {0} OpenSearch create(s) to finish their cleanup",
                            callerWaitedStarts);
                    return;
                }
            }
        }
    }

    /** Counts a create whose caller waits for its container, before it stores the record shutdown must beat. */
    private void beginCallerWait() {
        synchronized (callerWaits) {
            callerWaitedStarts++;
        }
    }

    /**
     * Ends a counted create and wakes {@link #awaitInterruptedCreates()} once none is left. Runs after the create's
     * last write, so a create no longer counted cannot be the one that writes to a closed store.
     */
    private void endCallerWait() {
        synchronized (callerWaits) {
            callerWaitedStarts--;
            if (callerWaitedStarts == 0) {
                callerWaits.notifyAll();
            }
        }
    }

    /**
     * Brings the persisted domains' containers back after Floci restarts. Shutdown removes them, unless
     * {@code keep-running-on-shutdown} keeps them, so a domain read back from storage named an endpoint nothing
     * answered on. Each domain goes back to {@code Processing} at once, and the containers come back in the
     * background, so Floci does not wait for them to report itself ready; the readiness poller leaves a domain alone
     * while its restore runs, and reports it ready once its container answers.
     *
     * <p>A container that outlived Floci, kept running or left by a Floci that was killed, is kept, found by the ID
     * the record names. Otherwise the domain gets a new container, as {@code CreateDomain} starts one, on the data it
     * kept: its Docker volume or data directory, so its indices are back. A domain with no reachable Docker daemon is
     * not processing and reports an AWS-shaped endpoint, as one created then does. A domain deleted during its restore
     * is {@code Deleted} until its container has started and been removed, as AWS reports a domain being deleted, and
     * is gone then; one still {@code Deleted} at the next start has its container and data removed then. Every domain
     * is tried, and the ones that could not be restored fail the returned future together. A shutdown during the
     * restore leaves the domains not started yet as they are, for the next start.
     */
    public CompletableFuture<Void> restorePersistedRuntime() {
        if (config.services().opensearch().mock()) {
            return CompletableFuture.completedFuture(null);
        }
        // Records stored before domains were keyed by Region move onto their keys first, as at startup.
        migrateLegacyDomainKeys();
        List<RestoringDomain> pending = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<Domain> entry
                : domainStore.scanAllAccountEntries(key -> key.contains("::"))) {
            RestoringDomain restoring = prepareRestore(entry.accountId(), entry.key());
            if (restoring != null) {
                pending.add(restoring);
            }
        }
        return CompletableFuture.runAsync(() -> {
            RuntimeException failure = null;
            for (RestoringDomain restoring : pending) {
                if (domainManager.isShuttingDown()) {
                    // Domains not reached yet stay as they are, which the next start restores.
                    break;
                }
                Domain domain = restoring.domain();
                try {
                    restoreDomain(restoring);
                } catch (OpenSearchDomainManager.ShuttingDownException e) {
                    LOG.debugv("OpenSearch domain {0} not restored: {1}", domain.getDomainName(), e.getMessage());
                } catch (RuntimeException e) {
                    RuntimeException restoreFailure = new IllegalStateException("Could not restore OpenSearch domain "
                            + domain.getDomainName() + " of account " + restoring.accountId(), e);
                    if (failure == null) {
                        failure = restoreFailure;
                    } else {
                        failure.addSuppressed(restoreFailure);
                    }
                } finally {
                    endRestore(restoring);
                }
            }
            if (failure != null) {
                throw failure;
            }
        });
    }

    /** Marks a domain the restore brings back, under its lock; null for one it leaves as it is. */
    private RestoringDomain prepareRestore(String accountId, String key) {
        synchronized (storedDomainLock(accountId, key)) {
            Domain domain = domainStore.getForAccount(accountId, key).orElse(null);
            if (domain == null) {
                return null;
            }
            String region;
            try {
                region = AwsArnUtils.parse(domain.getArn()).region();
            } catch (IllegalArgumentException e) {
                LOG.warnv("Not restoring OpenSearch domain {0}: its ARN {1} cannot be parsed",
                        domain.getDomainName(), domain.getArn());
                return null;
            }
            RestoringDomain restoring = new RestoringDomain(accountId, key, region, domain, false);
            restoringDomains.add(restoring.lockKey());
            // A domain still Deleted was deleted during a restore Floci did not live to finish: the delete stands.
            if (!domain.isDeleted()) {
                domain.setProcessing(true);
                domainStore.putForAccount(accountId, key, domain);
            }
            return restoring;
        }
    }

    /**
     * Stores the domain as processing and starts its container in the background, as downloading the image can outlast
     * the caller's timeout, whose retry would then find the name taken. A delete meanwhile finishes once that start is
     * through, as during a restore. A domain whose container does not start is removed, so its name is free again, as
     * after a create that fails while the caller waits.
     */
    private void startAfterImagePull(Domain domain, String accountId, String key, String region) {
        RestoringDomain starting = storeStarting(domain, accountId, key, region);
        CompletableFuture.runAsync(() -> {
            try {
                restoreDomain(starting);
            } catch (OpenSearchDomainManager.ShuttingDownException e) {
                LOG.debugv("OpenSearch domain {0} not started: {1}", domain.getDomainName(), e.getMessage());
            } catch (RuntimeException e) {
                LOG.errorv(e, "Could not start OpenSearch domain {0}", domain.getDomainName());
            } finally {
                endRestore(starting);
            }
        }, Thread::startVirtualThread);
    }

    /**
     * Stores the domain as processing, then starts its container while the caller waits, so a read or a retry meanwhile
     * finds the domain, as it does on AWS. It ends as a start after an image download does: a delete meanwhile finishes
     * once the start is through, and a container that does not start leaves no domain, the failure reaching the caller.
     * Shutdown differs: the caller is refused the create with no domain of its own to retry on, so
     * {@link #forgetInterruptedCreate} frees the name it was refused under. The create is counted while its caller
     * waits, from before that first write to after the last one, so {@link #awaitInterruptedCreates()} hands the
     * storage shutdown to a create that has written everything it was going to.
     */
    private void startWhileCallerWaits(Domain domain, String accountId, String key, String region) {
        beginCallerWait();
        try {
            RestoringDomain starting = storeStarting(domain, accountId, key, region);
            try {
                restoreDomain(starting);
            } catch (OpenSearchDomainManager.ShuttingDownException e) {
                forgetInterruptedCreate(starting);
                throw e;
            } finally {
                endRestore(starting);
            }
        } finally {
            endCallerWait();
        }
    }

    /**
     * Clears what a create that shutdown overtook leaves behind. The caller is refused the create, so a record kept
     * under its name would read as a domain coming up for a client that has none, and come back as one when Floci
     * starts again. The record is marked deleted before its container goes, as a container Docker would not start is,
     * so a process that exits mid-removal leaves a {@code Deleted} record, naming the container and its data for the
     * next start to finish off. A create whose record went, or whose name was taken again meanwhile, has no name of
     * its own to clear.
     */
    private void forgetInterruptedCreate(RestoringDomain starting) {
        Domain domain = starting.domain();
        boolean ours;
        synchronized (storedDomainLock(starting.accountId(), starting.key())) {
            ours = storedDeleted(starting) != null;
            if (ours) {
                domain.setDeleted(true);
                domainStore.putForAccount(starting.accountId(), starting.key(), domain);
            }
        }
        if (!ours) {
            // Its record went, or another domain took its name: only the container this create can prove is its own
            // goes, by its ID, leaving the name and what answers to it to whoever has them now.
            domainManager.stopDomain(domain);
            return;
        }
        try {
            finishDelete(starting);
        } catch (RuntimeException e) {
            // The record stays Deleted, naming whatever is outstanding for the next start to finish off, and the
            // caller learns the create was refused by shutdown rather than by a cleanup that could not finish.
            LOG.warnv(e, "Could not finish the create of OpenSearch domain {0} that shutdown interrupted",
                    domain.getDomainName());
        }
    }

    private RestoringDomain storeStarting(Domain domain, String accountId, String key, String region) {
        RestoringDomain starting = new RestoringDomain(accountId, key, region, domain, true);
        restoringDomains.add(starting.lockKey());
        storeCreated(domain, accountId, key);
        return starting;
    }

    /** The first write of a domain being created, under {@link #vpcDomainRoleLock} for one in a VPC. */
    private void storeCreated(Domain domain, String accountId, String key) {
        if (domain.getVpcOptions() == null) {
            domainStore.putForAccount(accountId, key, domain);
            return;
        }
        synchronized (vpcDomainRoleLock) {
            domainStore.putForAccount(accountId, key, domain);
        }
    }

    private void restoreDomain(RestoringDomain restoring) {
        Domain domain = restoring.domain();
        Object lock = storedDomainLock(restoring.accountId(), restoring.key());
        Boolean deleted;
        synchronized (lock) {
            deleted = storedDeleted(restoring);
        }
        if (deleted == null) {
            return;
        }
        if (deleted) {
            finishDelete(restoring);
            return;
        }
        boolean running;
        try {
            running = restoring.created() ? domainManager.tryStartDomain(domain)
                    : domainManager.adoptRunningDomain(domain) || domainManager.tryRestartDomain(domain);
        } catch (OpenSearchDomainManager.ShuttingDownException e) {
            throw e;
        } catch (RuntimeException e) {
            // A container Docker would not start: a new domain goes, and one from before has none behind it, as when
            // no daemon is reachable.
            Boolean deletedNow;
            synchronized (lock) {
                deletedNow = storedDeleted(restoring);
                if (Boolean.FALSE.equals(deletedNow) && restoring.created()) {
                    domain.setDeleted(true);
                    domainStore.putForAccount(restoring.accountId(), restoring.key(), domain);
                    deletedNow = true;
                } else if (Boolean.FALSE.equals(deletedNow)) {
                    restoringDomains.remove(restoring.lockKey());
                    reportNoContainer(domain, restoring.region());
                    domainStore.putForAccount(restoring.accountId(), restoring.key(), domain);
                }
            }
            if (Boolean.TRUE.equals(deletedNow)) {
                finishDelete(restoring);
            }
            throw e;
        }
        Boolean deletedNow;
        synchronized (lock) {
            deletedNow = storedDeleted(restoring);
            if (Boolean.FALSE.equals(deletedNow)) {
                // Its restore ends here: from now on the poller reports it ready, and a delete removes the container.
                restoringDomains.remove(restoring.lockKey());
                if (!running) {
                    reportNoContainer(domain, restoring.region());
                }
                domainStore.putForAccount(restoring.accountId(), restoring.key(), domain);
                return;
            }
        }
        if (deletedNow == null) {
            // Its record went, or another domain took its name, with no delete of its own: only the container this
            // restore kept or started goes, by its ID, leaving the name, the record and the data to whoever has them.
            domainManager.stopDomain(domain);
            return;
        }
        // Deleted while its container started: the delete finishes now the container is there to remove.
        finishDelete(restoring);
    }

    /** A domain with no container behind it, as {@link #createDomain} reports one with no Docker daemon reachable. */
    private static void reportNoContainer(Domain domain, String region) {
        domain.setProcessing(false);
        domain.setEndpoint(synthesizedEndpoint(domain, region));
    }

    /**
     * Finishes the delete of a domain deleted during its restore: its container and data go, then its record. While
     * Docker keeps the container this throws, and the record stays {@code Deleted}, naming it, for the next start.
     */
    private void finishDelete(RestoringDomain restoring) {
        Domain domain = restoring.domain();
        domainManager.removeDomainContainers(domain);
        domainManager.removeDomainStorage(domain);
        synchronized (storedDomainLock(restoring.accountId(), restoring.key())) {
            restoringDomains.remove(restoring.lockKey());
            if (Boolean.TRUE.equals(storedDeleted(restoring))) {
                domainStore.deleteForAccount(restoring.accountId(), restoring.key());
            }
        }
        LOG.infov("Deleted OpenSearch domain: {0}", domain.getDomainName());
    }

    /**
     * Ends a domain's restore, if it has not ended already: the poller and {@code DeleteDomain} treat the domain as any
     * other again.
     */
    private void endRestore(RestoringDomain restoring) {
        synchronized (storedDomainLock(restoring.accountId(), restoring.key())) {
            restoringDomains.remove(restoring.lockKey());
        }
    }

    /**
     * Whether the stored domain is deleted, or null when it is gone or another domain was created under its name.
     */
    private Boolean storedDeleted(RestoringDomain restoring) {
        return storedDeleted(restoring.accountId(), restoring.key(), restoring.domain());
    }

    /** Whether the stored record of this very domain reads Deleted; null when it is gone or was created again. */
    private Boolean storedDeleted(String accountId, String key, Domain domain) {
        return domainStore.getForAccount(accountId, key)
                .filter(current -> Objects.equals(current.getCreatedAt(), domain.getCreatedAt()))
                .map(Domain::isDeleted)
                .orElse(null);
    }

    private Object storedDomainLock(String accountId, String key) {
        return storedDomainLocks.lockFor(accountId + "/" + key);
    }

    /** A domain the restore brings back, with the account, storage key and Region it is stored under. */
    private record RestoringDomain(String accountId, String key, String region, Domain domain, boolean created) {
        String lockKey() {
            return accountId + "/" + key;
        }
    }

    /**
     * Bag of optional configuration blocks parsed by {@link OpenSearchController}
     * and round-tripped on Describe. Any field can be null when the request
     * omitted the corresponding block — the service treats null as "leave the
     * existing value untouched" on update and "feature unset" on create.
     */
    public record DomainOptions(
            VpcOptions vpcOptions,
            AdvancedSecurityOptions advancedSecurityOptions,
            EncryptionAtRestOptions encryptionAtRestOptions,
            NodeToNodeEncryptionOptions nodeToNodeEncryptionOptions,
            DomainEndpointOptions domainEndpointOptions,
            Map<String, String> advancedOptions,
            String ipAddressType,
            OffPeakWindowOptions offPeakWindowOptions,
            SoftwareUpdateOptions softwareUpdateOptions) {

        public static final DomainOptions EMPTY = new DomainOptions(null, null, null, null, null);

        public DomainOptions(VpcOptions vpcOptions, AdvancedSecurityOptions advancedSecurityOptions,
                             EncryptionAtRestOptions encryptionAtRestOptions,
                             NodeToNodeEncryptionOptions nodeToNodeEncryptionOptions,
                             DomainEndpointOptions domainEndpointOptions) {
            this(vpcOptions, advancedSecurityOptions, encryptionAtRestOptions, nodeToNodeEncryptionOptions,
                    domainEndpointOptions, null, null, null, null);
        }
    }

    /** AWS's address type for a domain whose request names none. */
    static final String DEFAULT_IP_ADDRESS_TYPE = "ipv4";
    /**
     * The start AWS gives an off-peak window the request leaves unset: 10:00 P.M., which AWS
     * reads as the Region's local time. Floci keeps no time zone per Region and reports it in UTC.
     */
    static final long DEFAULT_OFF_PEAK_START_HOURS = 22;

    public Domain createDomain(String domainName, String engineVersion, ClusterConfig clusterConfig,
                                EbsOptions ebsOptions, Map<String, String> tags, String region) {
        return createDomain(domainName, engineVersion, clusterConfig, ebsOptions, tags, null,
                DomainOptions.EMPTY, region);
    }

    public Domain createDomain(String domainName, String engineVersion, ClusterConfig clusterConfig,
                                EbsOptions ebsOptions, Map<String, String> tags, String accessPolicies,
                                DomainOptions options, String region) {
        validateDomainName(domainName);
        OpenSearchVersions.validate(engineVersion);
        validateOptions(options);

        String accountId = regionResolver.getAccountId();
        Domain domain = new Domain();
        domain.setDomainName(domainName);
        domain.setDomainId(accountId + "/" + domainName);
        domain.setAccountId(accountId);
        domain.setRegion(region);
        domain.setArn(AwsArnUtils.Arn.of("es", region, accountId, "domain/" + domainName).toString());
        domain.setEngineVersion(engineVersion != null ? engineVersion : DEFAULT_ENGINE_VERSION);
        setAccessPolicies(domain, accessPolicies);
        domain.setProcessing(false);
        domain.setDeleted(false);
        domain.setEndpoint("");
        domain.setCreatedAt(Instant.now());
        domain.setVolumeId(String.format("%06x", new SecureRandom().nextInt(0xFFFFFF)));
        // Stamp the volume name now, with the current prefix, so it is persisted rather than
        // recomputed later. Only records predating this field fall back to the legacy name.
        domain.setDockerVolumeName(ContainerStorageHelper.resourceName(
                config, "opensearch", domain.getVolumeId(), domain.getDomainName()));
        // The ownership marker travels with the name, so deletion removes what was persisted
        // instead of recomputing ownership against whatever configuration holds at delete time.
        // A configured data volume overwrites both when startDomain mounts operator storage.
        domain.setVolumeOwnership(VolumeOwnership.FLOCI_MANAGED);

        applyClusterConfig(domain.getClusterConfig(), clusterConfig);
        applyEbsOptions(domain.getEbsOptions(), ebsOptions);
        if (tags != null) {
            domain.setTags(tags);
        }
        applyDomainOptions(domain, options);
        keepSecurityPluginSecrets(domain);
        applyCreateDefaults(domain);

        String creatingKey = accountId + "/" + storageKey(region, domainName);
        if (!creating.add(creatingKey)) {
            throw domainAlreadyExists(domainName);
        }
        try {
            if (findDomain(accountId, region, domainName).isPresent()) {
                throw domainAlreadyExists(domainName);
            }
            if (config.services().opensearch().mock()) {
                domain.setProcessing(false);
                domain.setEndpoint(synthesizedEndpoint(domain, region));
            } else if (domainManager.needsImagePull(domain)) {
                domain.setProcessing(true);
                startAfterImagePull(domain, accountId, storageKey(region, domainName), region);
                return domain;
            } else {
                domain.setProcessing(true);
                startWhileCallerWaits(domain, accountId, storageKey(region, domainName), region);
                LOG.infov("Created OpenSearch domain: {0}", domainName);
                return domain;
            }
            storeCreated(domain, accountId, storageKey(region, domainName));
        } finally {
            creating.remove(creatingKey);
        }
        LOG.infov("Created OpenSearch domain: {0}", domainName);
        return domain;
    }

    /**
     * The endpoint reported for a domain with no container behind it. Two cases reach this: the
     * service is mocked, and no Docker daemon is reachable, which is the only condition under which
     * {@link OpenSearchDomainManager#tryStartDomain} returns false rather than rethrowing.
     *
     * <p>It reports an AWS-shaped endpoint in place of a blank one,
     * {@code search-<domain>-<suffix>.<region>.es.<dnsSuffix>}, or {@code vpc-<domain>-...} for a domain in a
     * VPC, taking the DNS suffix from the region's partition rather than assuming the commercial one, with the
     * name suffix derived from the domain name so it survives a restart. A domain reporting {@code Processing false} alongside
     * {@code Endpoint ""} describes a state AWS never returns, and a client that reads the endpoint
     * to address the domain gets an empty string to connect to.
     */
    private static String synthesizedEndpoint(Domain domain, String region) {
        String domainName = domain.getDomainName();
        String suffix = Integer.toHexString(domainName.hashCode() & 0x7fffffff);
        String prefix = domain.getVpcOptions() != null ? "vpc-" : "search-";
        return prefix + domainName + "-" + suffix + "." + region + ".es."
                + AwsRegions.dnsSuffixFor(region);
    }

    public Domain describeDomain(String domainName, String region) {
        return findDomain(regionResolver.getAccountId(), region, domainName)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Domain not found: " + domainName, 409));
    }

    /** The domain called {@code domainName} in the caller's account and {@code region}, empty when there is none. */
    public Optional<Domain> findDomain(String domainName, String region) {
        return findDomain(regionResolver.getAccountId(), region, domainName);
    }

    /**
     * The endpoint a client reaches the domain at, as {@code host:port} or a URL: its SigV4 front's while it has one,
     * otherwise its node's, or the one reported for a domain with no container.
     */
    public String clientEndpoint(Domain domain) {
        return domainManager.clientEndpoint(domain);
    }

    /** The domain an ARN names in the caller's account, empty when there is none. */
    public Optional<Domain> findDomainByArn(String arn) {
        return findDomainForAccount(regionResolver.getAccountId(), arn);
    }

    /** The domain an ARN names in {@code accountId}, for work outside a request; empty when there is none. */
    public Optional<Domain> findDomainForAccount(String accountId, String arn) {
        try {
            return Optional.of(findByArn(arn, accountId));
        } catch (AwsException e) {
            return Optional.empty();
        }
    }

    /**
     * Changes who can create VPC endpoints for a domain of the caller. False, and nothing changed, when there is no
     * such domain or it is being deleted.
     */
    boolean changeAuthorizedPrincipals(String domainName, String region,
                                       UnaryOperator<List<AuthorizedPrincipal>> change) {
        String accountId = regionResolver.getAccountId();
        String key = storageKey(region, domainName);
        synchronized (storedDomainLock(accountId, key)) {
            Optional<Domain> domain = findDomain(accountId, region, domainName).filter(found -> !found.isDeleted());
            domain.ifPresent(found -> {
                found.setAuthorizedPrincipals(change.apply(found.getAuthorizedPrincipals()));
                domainStore.putForAccount(accountId, key, found);
            });
            return domain.isPresent();
        }
    }

    public List<Domain> describeDomains(List<String> domainNames, String region) {
        return domainNames.stream()
                .map(name -> describeDomain(name, region))
                .toList();
    }

    /**
     * Runs {@code deleteRole}, the deletion of the account's service-linked role, unless a domain of the caller's
     * account uses a VPC: AWS keeps the role while one does, and the request is refused. It holds what the first write
     * of a domain in a VPC holds, so none is stored between the scan and the deletion.
     */
    public void deleteServiceRoleUnlessInUse(Runnable deleteRole) {
        synchronized (vpcDomainRoleLock) {
            findVpcDomain().ifPresent(domain -> {
                throw new AwsException("ValidationException", "The service-linked role is in use by the VPC domain "
                        + domain.getDomainName() + ". Delete the VPC domains before the role.", 400);
            });
            deleteRole.run();
        }
    }

    /** A domain of the caller's account that uses a VPC, in any Region; empty when none does. */
    private Optional<Domain> findVpcDomain() {
        String accountId = regionResolver.getAccountId();
        migrateLegacyDomainKeys(accountId);
        return domainStore.scanForAccount(accountId, key -> true).stream()
                .filter(d -> !d.isDeleted() && d.getVpcOptions() != null)
                .findFirst();
    }

    public List<Domain> listDomainNames(String engineType, String region) {
        String accountId = regionResolver.getAccountId();
        migrateLegacyDomainKeys(accountId);
        return domainStore.scanForAccount(accountId, key -> key.startsWith(region + "::")).stream()
                .filter(d -> !d.isDeleted())
                .filter(d -> engineType == null || engineType.isBlank()
                        || matchesEngineType(d.getEngineVersion(), engineType))
                .toList();
    }

    public Domain updateDomainConfig(String domainName, String engineVersion,
                                      ClusterConfig clusterConfig, EbsOptions ebsOptions, String region) {
        return updateDomainConfig(domainName, engineVersion, clusterConfig, ebsOptions, null,
                DomainOptions.EMPTY, region);
    }

    public Domain updateDomainConfig(String domainName, String engineVersion,
                                      ClusterConfig clusterConfig, EbsOptions ebsOptions,
                                      String accessPolicies, DomainOptions options, String region) {
        return updateDomainConfig(domainName, engineVersion, clusterConfig, ebsOptions, accessPolicies, options,
                region, false);
    }

    /**
     * As above; with {@code dryRun}, returns the domain as it is after every check the update makes, and changes
     * nothing. AWS looks the domain up before it answers a dry run (measured in us-east-1).
     */
    public Domain updateDomainConfig(String domainName, String engineVersion,
                                      ClusterConfig clusterConfig, EbsOptions ebsOptions,
                                      String accessPolicies, DomainOptions options, String region, boolean dryRun) {
        Domain domain = describeDomain(domainName, region);
        OpenSearchVersions.validate(engineVersion);
        validateOptions(options);
        String version = engineVersion == null || engineVersion.isBlank() ? domain.getEngineVersion() : engineVersion;
        // A connection is created, and a package associated, under the same monitors, so each sees the domain before
        // the update or after it.
        synchronized (connections) {
            synchronized (packages.lock(regionResolver.getAccountId(), region)) {
                requireConnectionsHold(domain, version, options);
                requirePluginsHold(domain, version, options);
                if (dryRun) {
                    return domain;
                }
                setEngineVersion(domain, version);
                applyDomainOptions(domain, options);
                if (accessPolicies != null) {
                    setAccessPolicies(domain, accessPolicies);
                }
                applyClusterConfig(domain.getClusterConfig(), clusterConfig);
                applyEbsOptions(domain.getEbsOptions(), ebsOptions);
                // The Security plugin's user database was written at the domain's first start; an update's password
                // is dropped unused, like every password.
                takeMasterUserPassword(domain);

                putDomain(domain);
            }
        }
        return domain;
    }

    /** Copies only the fields the request supplied (non-null) onto {@code existing}. */
    private static void applyClusterConfig(ClusterConfig existing, ClusterConfig supplied) {
        if (supplied == null) {
            return;
        }
        if (supplied.getInstanceType() != null) {
            existing.setInstanceType(supplied.getInstanceType());
        }
        if (supplied.getInstanceCount() != null && supplied.getInstanceCount() > 0) {
            existing.setInstanceCount(supplied.getInstanceCount());
        }
        if (supplied.isDedicatedMasterEnabled() != null) {
            existing.setDedicatedMasterEnabled(supplied.isDedicatedMasterEnabled());
        }
        if (supplied.isZoneAwarenessEnabled() != null) {
            existing.setZoneAwarenessEnabled(supplied.isZoneAwarenessEnabled());
        }
        if (supplied.getAvailabilityZoneCount() != null) {
            existing.setAvailabilityZoneCount(supplied.getAvailabilityZoneCount());
        }
        if (supplied.getDedicatedMasterType() != null) {
            existing.setDedicatedMasterType(supplied.getDedicatedMasterType());
        }
        if (supplied.getDedicatedMasterCount() != null) {
            existing.setDedicatedMasterCount(supplied.getDedicatedMasterCount());
        }
    }

    /** Copies only the fields the request supplied (non-null) onto {@code existing}. */
    private static void applyEbsOptions(EbsOptions existing, EbsOptions supplied) {
        if (supplied == null) {
            return;
        }
        if (supplied.isEbsEnabled() != null) {
            existing.setEbsEnabled(supplied.isEbsEnabled());
        }
        if (supplied.getVolumeType() != null) {
            existing.setVolumeType(supplied.getVolumeType());
        }
        if (supplied.getVolumeSize() != null && supplied.getVolumeSize() > 0) {
            existing.setVolumeSize(supplied.getVolumeSize());
        }
        if (supplied.getIops() != null) {
            existing.setIops(supplied.getIops());
        }
        if (supplied.getThroughput() != null) {
            existing.setThroughput(supplied.getThroughput());
        }
    }

    public Domain deleteDomain(String domainName, String region) {
        Domain domain = describeDomain(domainName, region);
        String accountId = regionResolver.getAccountId();
        String key = storageKey(region, domainName);
        boolean restoring;
        boolean deletedBefore;
        synchronized (storedDomainLock(accountId, key)) {
            deletedBefore = domain.isDeleted();
            if (!connections.unlessConnected(new Peer(accountId, domainName, region),
                    () -> domain.setDeleted(true))) {
                throw new AwsException("ValidationException", "Domain " + domainName
                        + " has cross-cluster connections. Delete them before the domain.", 400);
            }
            restoring = restoringDomains.contains(accountId + "/" + key);
            if (restoring) {
                // The startup restore is starting its container, and finishes the delete once that start is through.
                // Until then the domain reads Deleted, as AWS reports a domain being deleted, and its name stays taken.
                domainStore.putForAccount(accountId, key, domain);
            }
        }
        if (restoring) {
            packages.releaseDomain(accountId, region, domainName);
            LOG.infov("Deleting OpenSearch domain {0} once its restore is through", domainName);
            return domain;
        }
        if (deletedBefore && !config.services().opensearch().mock()) {
            packages.releaseDomain(accountId, region, domainName);
            return retryDelete(accountId, key, domain);
        }
        if (!config.services().opensearch().mock()) {
            domainManager.stopDomain(domain);
            domainManager.removeDomainStorage(domain);
        }
        domainStore.deleteForAccount(accountId, key);
        packages.releaseDomain(accountId, region, domainName);
        LOG.infov("Deleted OpenSearch domain: {0}", domainName);
        return domain;
    }

    /**
     * Retries a delete the restore could not finish, Docker keeping the container: removed the same confirmed way, or
     * left {@code Deleted}, naming the container, for another delete or the next start. One retry runs at a time, under
     * the domain's lock, on the record still stored: a retry that waited finds it gone, so it never removes, by name,
     * the container of a domain created again since.
     */
    private Domain retryDelete(String accountId, String key, Domain domain) {
        synchronized (storedDomainLock(accountId, key)) {
            Domain current = domainStore.getForAccount(accountId, key).orElse(null);
            if (current == null || !Objects.equals(current.getCreatedAt(), domain.getCreatedAt())) {
                return domain;
            }
            try {
                domainManager.removeDomainContainers(current);
            } catch (RuntimeException e) {
                LOG.warnv("OpenSearch domain {0} is still being deleted: {1}", current.getDomainName(), e.getMessage());
                return current;
            }
            domainManager.removeDomainStorage(current);
            domainStore.deleteForAccount(accountId, key);
            LOG.infov("Deleted OpenSearch domain: {0}", current.getDomainName());
            return current;
        }
    }

    /** Gives the domain a new map, its tags with {@code tags} added, one tag call at a time. */
    public synchronized void addTags(String arn, Map<String, String> tags) {
        Domain domain = findByArn(arn);
        Map<String, String> merged = new HashMap<>(domain.getTags());
        merged.putAll(tags);
        domain.setTags(merged);
        putDomain(domain);
    }

    public Map<String, String> listTags(String arn) {
        return findByArn(arn).getTags();
    }

    /** Gives the domain a new map, its tags without {@code tagKeys}, one tag call at a time. */
    public synchronized void removeTags(String arn, List<String> tagKeys) {
        Domain domain = findByArn(arn);
        Map<String, String> kept = new HashMap<>(domain.getTags());
        tagKeys.forEach(kept::remove);
        domain.setTags(kept);
        putDomain(domain);
    }

    @Override
    public String namespace() {
        return "es";
    }

    /** A request names a domain by its name, which its ARN carries whole, so there is nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the domain whose ARN is {@code arn}, in the request's account, where the tag handlers read: an ARN of
     * another account names none. Read in place under the key the ARN gives, or the name a domain was stored under
     * before its key named the Region, a record from before storage was account-aware included, as {@link #findByArn}
     * finds it, and matched on the whole ARN. A tag call stores a new map, so the read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "es")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        if (!account.equals(regionResolver.getAccountId()) || !parsed.resource().startsWith("domain/")) {
            return Map.of();
        }
        String domainName = parsed.resource().substring("domain/".length());
        Map<String, String> tags = new LinkedHashMap<>();
        AccountAwareStorageBackend.readInAccount(domainStore, account, storageKey(parsed.region(), domainName))
                .or(() -> AccountAwareStorageBackend.readInAccount(domainStore, account, domainName))
                .filter(domain -> arn.equals(domain.getArn()))
                .ifPresent(domain -> domain.getTags().forEach((key, value) -> {
                    if (key != null && value != null) {
                        tags.put(key, value);
                    }
                }));
        return tags;
    }

    public Domain upgradeDomain(String domainName, String targetVersion, String region) {
        Domain domain;
        synchronized (connections) {
            synchronized (packages.lock(regionResolver.getAccountId(), region)) {
                domain = requireUpgradable(domainName, targetVersion, region);
                setEngineVersion(domain, targetVersion);
                putDomain(domain);
            }
        }
        return domain;
    }

    /** The domain, once {@code targetVersion} is known to be a version it can be upgraded to; nothing is changed. */
    public Domain requireUpgradable(String domainName, String targetVersion, String region) {
        Domain domain = describeDomain(domainName, region);
        if (targetVersion == null || targetVersion.isBlank()) {
            throw new AwsException("ValidationException",
                    "TargetVersion is required for UpgradeDomain.", 400);
        }
        OpenSearchVersions.validateUpgrade(domain.getEngineVersion(), targetVersion);
        requireConnectionsHold(domain, targetVersion, DomainOptions.EMPTY);
        requirePluginsHold(domain, targetVersion, DomainOptions.EMPTY);
        return domain;
    }

    private void setEngineVersion(Domain domain, String version) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
        packages.upgradePlugins(arn.accountId(), arn.region(), domain.getDomainName(), version,
                Instant.now().toEpochMilli());
        domain.setEngineVersion(version);
    }

    /**
     * Refuses a change that the domain's custom plugins do not allow. AWS replaces each on an upgrade with the package
     * of the same name for the new version, without which the upgrade fails, and needs both encryptions and HTTPS for
     * them.
     */
    private void requirePluginsHold(Domain domain, String version, DomainOptions options) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
        List<OpenSearchPackage> plugins = packages.plugins(arn.accountId(), arn.region(), domain.getDomainName());
        if (!plugins.isEmpty() && (options.nodeToNodeEncryptionOptions() != null
                && !options.nodeToNodeEncryptionOptions().isEnabled()
                || options.encryptionAtRestOptions() != null && !options.encryptionAtRestOptions().isEnabled()
                || options.domainEndpointOptions() != null && !options.domainEndpointOptions().isEnforceHttps())) {
            throw new AwsException("ValidationException", "Domain " + domain.getDomainName() + " has custom plugins,"
                    + " which need node-to-node encryption, encryption at rest and EnforceHTTPS.", 400);
        }
        for (OpenSearchPackage plugin : plugins) {
            if (!version.equals(plugin.engineVersion()) && packages.successor(plugin, version).isEmpty()) {
                throw new AwsException("ValidationException", "Plugin " + plugin.name() + " has no package for "
                        + version + ". Create one with the same name before the upgrade.", 400);
            }
        }
    }

    /**
     * Refuses a change after which the domain's cross-cluster connections would no longer be allowed: AWS upgrades a
     * domain only when it stays compatible with the domains it is connected to, and does not turn node-to-node
     * encryption off again.
     */
    private void requireConnectionsHold(Domain domain, String version, DomainOptions options) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
        Peer self = new Peer(arn.accountId(), domain.getDomainName(), arn.region());
        List<CrossClusterConnection> live = connections.live(self);
        if (live.isEmpty()) {
            return;
        }
        if (options.nodeToNodeEncryptionOptions() != null && !options.nodeToNodeEncryptionOptions().isEnabled()
                || options.advancedSecurityOptions() != null && !options.advancedSecurityOptions().isEnabled()) {
            throw new AwsException("ValidationException", "Domain " + domain.getDomainName() + " has cross-cluster"
                    + " connections, which need node-to-node encryption and fine-grained access control.", 400);
        }
        for (CrossClusterConnection connection : live) {
            boolean outbound = self.equals(connection.local());
            Peer other = outbound ? connection.remote() : connection.local();
            String otherVersion = findDomainForAccount(other.ownerId(), regionResolver.buildArn("es", other.region(),
                    other.ownerId(), "domain/" + other.domainName())).map(Domain::getEngineVersion).orElse(version);
            Optional<String> problem = OpenSearchVersions.connectionProblem(outbound ? version : otherVersion,
                    outbound ? otherVersion : version, !self.region().equals(other.region()));
            if (problem.isPresent()) {
                throw new AwsException("ValidationException", "Connection " + connection.id()
                        + " would be incompatible after the upgrade. " + problem.get(), 400);
            }
        }
    }

    /**
     * Resolves a domain inside one account and region, migrating a pre-region-scoping record
     * stored under the bare name onto the region-scoped key when the domain's own ARN proves
     * it belongs to this account and region.
     */
    private Optional<Domain> findDomain(String accountId, String region, String domainName) {
        return domainStore.getForAccountMigratingLegacyKeys(accountId, storageKey(region, domainName),
                List.of(domainName), domain -> ownsDomain(domain, accountId, region));
    }

    /**
     * Resolves the domain an ARN names, the way the tag operations address domains. The ARN
     * carries the account, region and name, so it names exactly one key; a stored record
     * matches only when its own ARN is the one asked for.
     */
    private Domain findByArn(String arn) {
        return findByArn(arn, regionResolver.getAccountId());
    }

    /** {@link #findByArn(String)} in {@code accountId}. */
    private Domain findByArn(String arn, String accountId) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw domainNotFoundForArn(arn);
        }
        if (!"es".equals(parsed.service()) || !parsed.resource().startsWith("domain/")) {
            throw domainNotFoundForArn(arn);
        }
        if (AwsArnUtils.isForeignAccount(parsed, accountId)) {
            throw domainNotFoundForArn(arn);
        }
        String domainName = parsed.resource().substring("domain/".length());
        return domainStore.getForAccountMigratingLegacyKeys(
                        parsed.accountId(), storageKey(parsed.region(), domainName),
                        List.of(domainName), domain -> arn.equals(domain.getArn()))
                .orElseThrow(() -> domainNotFoundForArn(arn));
    }

    private static AwsException domainNotFoundForArn(String arn) {
        return new AwsException("ResourceNotFoundException",
                "Domain not found for ARN: " + arn, 409);
    }

    /**
     * Whether a stored record is the domain the account and region name: its ARN must be an
     * OpenSearch ARN carrying exactly that account and region.
     */
    private static boolean ownsDomain(Domain domain, String accountId, String region) {
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
            return "es".equals(arn.service()) && accountId.equals(arn.accountId())
                    && region.equals(arn.region());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Whether a stored record's ARN is an OpenSearch ARN naming exactly this account. The
     * migration's ownership proof: the destination region comes from the same ARN, so proving
     * the account is enough there.
     */
    private static boolean ownsAccount(Domain domain, String accountId) {
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
            return "es".equals(arn.service()) && accountId.equals(arn.accountId());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static AwsException domainAlreadyExists(String domainName) {
        return new AwsException("ResourceAlreadyExistsException",
                "Domain with name " + domainName + " already exists.", 409);
    }

    private static String storageKey(String region, String domainName) {
        return region + "::" + domainName;
    }

    private void validateDomainName(String name) {
        if (name == null || name.length() < 3 || name.length() > 28) {
            throw new AwsException("ValidationException",
                    "Domain name must be between 3 and 28 characters.", 400);
        }
        if (!name.matches("[a-z][a-z0-9\\-]*")) {
            throw new AwsException("ValidationException",
                    "Domain name must start with a lowercase letter and contain only lowercase letters, numbers, and hyphens.", 400);
        }
    }

    /**
     * Cross-block validation: only the cases where a wrong combination is
     * deterministically rejected by AWS land here. Per-field syntax checks
     * stay in the controller's parsers.
     */
    private void validateOptions(DomainOptions options) {
        if (options == null) {
            return;
        }
        VpcOptions vpc = options.vpcOptions();
        if (vpc != null && !vpc.getSubnetIds().isEmpty() && vpc.getSubnetIds().stream().anyMatch(String::isBlank)) {
            throw new AwsException("ValidationException",
                    "VPCOptions.SubnetIds may not contain blank entries.", 400);
        }
        AdvancedSecurityOptions adv = options.advancedSecurityOptions();
        if (adv != null && adv.isEnabled() && adv.isInternalUserDatabaseEnabled()) {
            // AWS rejects internal user db without a master user — keep
            // emulator-side parity so Terraform plans surface the same error.
            if (adv.getMasterUserOptions() == null
                    || adv.getMasterUserOptions().getMasterUserName() == null
                    || adv.getMasterUserOptions().getMasterUserName().isBlank()) {
                throw new AwsException("ValidationException",
                        "AdvancedSecurityOptions.MasterUserOptions.MasterUserName is required "
                                + "when InternalUserDatabaseEnabled=true.", 400);
            }
        }
        DomainEndpointOptions deo = options.domainEndpointOptions();
        if (deo != null && deo.isCustomEndpointEnabled()
                && (deo.getCustomEndpoint() == null || deo.getCustomEndpoint().isBlank())) {
            throw new AwsException("ValidationException",
                    "DomainEndpointOptions.CustomEndpoint is required when CustomEndpointEnabled=true.", 400);
        }
    }

    /**
     * Keeps what the domain's Security plugin first starts from when fine-grained access control applies to it: the
     * master, an internal user with its password's bcrypt hash or an IAM ARN, and the key the domain's SigV4 front
     * signs its tokens with. The password itself is never kept.
     */
    private void keepSecurityPluginSecrets(Domain domain) {
        String password = takeMasterUserPassword(domain);
        if (!OpenSearchSecurityPlugin.requested(domain, config)) {
            return;
        }
        AdvancedSecurityOptions.MasterUserOptions master = domain.getAdvancedSecurityOptions().getMasterUserOptions();
        if (domain.getAdvancedSecurityOptions().isInternalUserDatabaseEnabled()) {
            if (password == null || password.isEmpty()) {
                // AWS models the password as optional, so the request stands; there is no user database to start
                // from.
                LOG.warnv("OpenSearch domain {0} enables fine-grained access control with an internal master user"
                        + " but no master password, so it runs without the Security plugin", domain.getDomainName());
                return;
            }
            domain.setSecurityPluginMasterUser(master.getMasterUserName());
            domain.setMasterUserPasswordHash(OpenSearchSecurityPlugin.hashPassword(password));
        } else {
            domain.setSecurityPluginMasterArn(master.getMasterUserArn());
        }
        domain.setSecurityPluginSigningKey(OpenSearchSecurityPlugin.newSigningKey());
    }

    /** The master password a request gave, cleared from the domain's options, which are stored; null when none. */
    private static String takeMasterUserPassword(Domain domain) {
        AdvancedSecurityOptions options = domain.getAdvancedSecurityOptions();
        if (options == null || options.getMasterUserOptions() == null) {
            return null;
        }
        String password = options.getMasterUserOptions().getMasterUserPassword();
        options.getMasterUserOptions().setMasterUserPassword(null);
        return password;
    }

    /** Copy non-null fields from {@code options} onto {@code domain}. Null leaves the field untouched. */
    private void applyDomainOptions(Domain domain, DomainOptions options) {
        if (options == null) {
            return;
        }
        if (options.vpcOptions() != null) {
            domain.setVpcOptions(options.vpcOptions());
        }
        if (options.advancedSecurityOptions() != null) {
            domain.setAdvancedSecurityOptions(options.advancedSecurityOptions());
        }
        if (options.encryptionAtRestOptions() != null) {
            domain.setEncryptionAtRestOptions(options.encryptionAtRestOptions());
        }
        if (options.nodeToNodeEncryptionOptions() != null) {
            domain.setNodeToNodeEncryptionOptions(options.nodeToNodeEncryptionOptions());
        }
        if (options.domainEndpointOptions() != null) {
            domain.setDomainEndpointOptions(options.domainEndpointOptions());
        }
        if (options.advancedOptions() != null) {
            domain.setAdvancedOptions(new HashMap<>(options.advancedOptions()));
        }
        if (options.ipAddressType() != null) {
            domain.setIpAddressType(options.ipAddressType());
        }
        if (options.offPeakWindowOptions() != null) {
            OffPeakWindowOptions supplied = options.offPeakWindowOptions();
            OffPeakWindowOptions current = domain.getOffPeakWindowOptions() != null
                    ? domain.getOffPeakWindowOptions() : new OffPeakWindowOptions();
            if (supplied.getEnabled() != null) {
                current.setEnabled(supplied.getEnabled());
            }
            if (supplied.getStartHours() != null) {
                current.setStartHours(supplied.getStartHours());
                current.setStartMinutes(supplied.getStartMinutes() != null ? supplied.getStartMinutes() : 0L);
            }
            domain.setOffPeakWindowOptions(current);
        }
        if (options.softwareUpdateOptions() != null
                && options.softwareUpdateOptions().getAutoSoftwareUpdateEnabled() != null) {
            domain.setSoftwareUpdateOptions(options.softwareUpdateOptions());
        }
    }

    /**
     * The settings a new domain reports when its request leaves them out, as AWS fills them: an
     * {@code ipv4} address type, an enabled off-peak window starting at 10:00 P.M., and automatic
     * software updates off.
     */
    private static void applyCreateDefaults(Domain domain) {
        if (domain.getIpAddressType() == null) {
            domain.setIpAddressType(DEFAULT_IP_ADDRESS_TYPE);
        }
        OffPeakWindowOptions offPeak = domain.getOffPeakWindowOptions();
        if (offPeak == null) {
            offPeak = new OffPeakWindowOptions(true, null, null);
            domain.setOffPeakWindowOptions(offPeak);
        }
        if (offPeak.getEnabled() == null) {
            offPeak.setEnabled(true);
        }
        if (offPeak.getStartHours() == null) {
            offPeak.setStartHours(DEFAULT_OFF_PEAK_START_HOURS);
            offPeak.setStartMinutes(0L);
        }
        if (domain.getSoftwareUpdateOptions() == null) {
            domain.setSoftwareUpdateOptions(new SoftwareUpdateOptions(false));
        }
    }

    private boolean matchesEngineType(String engineVersion, String engineType) {
        if ("Elasticsearch".equalsIgnoreCase(engineType)) {
            return engineVersion != null && engineVersion.startsWith("Elasticsearch");
        }
        return engineVersion == null || engineVersion.startsWith("OpenSearch");
    }

    private void startReadinessPoller() {
        poller.scheduleWithFixedDelay(this::pollReadiness, 3, 3, TimeUnit.SECONDS);
    }

    void pollReadiness() {
        try {
            for (Domain domain : allDomains()) {
                if (domain.isProcessing() && !restoringDomains.contains(restoringKey(domain))
                        && domainManager.isReady(domain)) {
                    markReady(domain);
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("OpenSearch readiness poll failed; will retry", e);
        }
    }

    /** Marks the domain ready unless a delete removed or began deleting it since the poll read it. */
    private void markReady(Domain domain) {
        Optional<DomainKey> stored = domainKey(domain);
        if (stored.isEmpty()) {
            return;
        }
        DomainKey where = stored.get();
        synchronized (storedDomainLock(where.accountId(), where.key())) {
            if (!Boolean.FALSE.equals(storedDeleted(where.accountId(), where.key(), domain))) {
                return;
            }
            domain.setProcessing(false);
            domainStore.putForAccount(where.accountId(), where.key(), domain);
        }
        LOG.infov("OpenSearch domain {0} is ready at {1}", domain.getDomainName(), domain.getEndpoint());
    }

    private List<Domain> allDomains() {
        return domainStore.scanAllAccounts();
    }

    /** The account and storage key the domain's ARN names; empty, with a warning, for an unparsable ARN. */
    private static Optional<DomainKey> domainKey(Domain domain) {
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
            return Optional.of(new DomainKey(arn.accountId(), storageKey(arn.region(), domain.getDomainName())));
        } catch (IllegalArgumentException e) {
            LOG.warnv("OpenSearch domain {0} has an ARN {1} that cannot be parsed",
                    domain.getDomainName(), domain.getArn());
            return Optional.empty();
        }
    }

    private static String restoringKey(Domain domain) {
        return domainKey(domain).map(DomainKey::lockKey).orElse("");
    }

    private record DomainKey(String accountId, String key) {
        String lockKey() {
            return accountId + "/" + key;
        }
    }

    /**
     * Persists a domain under the key its ARN names, so the poller writes a record back to the
     * account and region that own it rather than to whatever account the background thread
     * happens to run under. A record whose ARN cannot be parsed is left un-persisted.
     */
    private void putDomain(Domain domain) {
        domainKey(domain).ifPresent(where -> domainStore.putForAccount(where.accountId(), where.key(), domain));
    }

    /**
     * Moves records persisted before domains were keyed by region, one account partition at a
     * time, from the bare domain name onto the region-scoped key. The destination region comes
     * from the domain's ARN, which has always carried it, so a pre-scoping domain stays in its
     * own region; a record whose ARN cannot be parsed is left where it is.
     */
    private void migrateLegacyDomainKeys() {
        domainStore.migrateLegacyEntriesInAllAccounts(key -> !key.contains("::"),
                this::legacyDomainDestinationKey, (accountId, domain) -> ownsAccount(domain, accountId));
    }

    private void migrateLegacyDomainKeys(String accountId) {
        domainStore.migrateLegacyEntries(accountId, key -> !key.contains("::"),
                this::legacyDomainDestinationKey, domain -> ownsAccount(domain, accountId));
    }

    /**
     * The region-scoped key for a legacy record, or null to leave it untouched when its ARN
     * cannot be parsed.
     */
    private String legacyDomainDestinationKey(Domain domain) {
        try {
            return storageKey(AwsArnUtils.parse(domain.getArn()).region(), domain.getDomainName());
        } catch (IllegalArgumentException e) {
            LOG.warnv("Leaving OpenSearch domain {0} under its pre-region-scoping key: "
                    + "its ARN {1} cannot be parsed", domain.getDomainName(), domain.getArn());
            return null;
        }
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Domain domain : domainStore.scan(key -> true)) {
            if (domain.isDeleted() || domain.getArn() == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(domain.getArn());
            resources.add(new ExplorerResource(
                    domain.getArn(), "es:domain", "es",
                    parsed.region(), parsed.accountId(),
                    domain.getCreatedAt() != null ? domain.getCreatedAt() : Instant.now(),
                    domain.getTags() != null ? domain.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("es:domain", "es", true));
    }
}

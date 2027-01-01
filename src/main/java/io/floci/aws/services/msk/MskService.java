package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.msk.model.BrokerNodeGroupInfo;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.ConfigurationInfo;
import io.floci.aws.services.msk.model.ConfigurationRevision;
import io.floci.aws.services.msk.model.ConfigurationRevisionDetail;
import io.floci.aws.services.msk.model.ConfigurationState;
import io.floci.aws.services.msk.model.CreateClusterRequest;
import io.floci.aws.services.msk.model.CreateClusterV2Request;
import io.floci.aws.services.msk.model.EncryptionInTransit;
import io.floci.aws.services.msk.model.EncryptionInfo;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.MskClusterPolicy;
import io.floci.aws.services.msk.model.MskConfiguration;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
public class MskService implements ResourceProvider, Resettable {

    private static final Logger LOG = Logger.getLogger(MskService.class);
    private static final String DEFAULT_KAFKA_VERSION = "3.6.0";
    private static final String DEFAULT_ENHANCED_MONITORING = "DEFAULT";
    private static final String DEFAULT_CLIENT_BROKER_ENCRYPTION = "TLS";
    private static final String PROVISIONED_CLUSTER_TYPE = "PROVISIONED";
    private static final String SERVERLESS_CLUSTER_TYPE = "SERVERLESS";
    private static final int MAX_PAGE = 100;
    private static final int MAX_CLUSTER_NAME_LENGTH = 64;
    // Floor only, deliberately no ceiling. The SDK/CLI reference carries an __integerMin1Max15
    // shape for numberOfBrokerNodes, but the REST API reference documents no minimum or maximum
    // for it - on a page that does give ranges for its neighbours (volumeSize 1-16384,
    // revision min 1) - and the quota page allows 30 brokers per ZooKeeper cluster and 60 per
    // KRaft cluster, both adjustable upward. Capping at 15 would reject clusters real MSK
    // accepts and turn a converging-on-the-wrong-number bug into an outright apply failure for
    // every count from 16 up. An emulator that accepts a little more than AWS costs nobody
    // anything; one that rejects a valid request blocks real work.
    private static final int MIN_BROKER_NODES = 1;
    private static final int MIN_EBS_VOLUME_SIZE = 1;
    private static final int MAX_EBS_VOLUME_SIZE = 16384;
    private static final Set<String> ENHANCED_MONITORING_VALUES =
            Set.of("DEFAULT", "PER_BROKER", "PER_TOPIC_PER_BROKER", "PER_TOPIC_PER_PARTITION");
    private static final Set<String> STORAGE_MODE_VALUES = Set.of("LOCAL", "TIERED");
    private static final Set<String> CLIENT_BROKER_VALUES = Set.of("TLS", "TLS_PLAINTEXT", "PLAINTEXT");
    private static final Set<String> REBALANCING_STATUS_VALUES = Set.of("PAUSED", "ACTIVE");
    private final StorageBackend<String, MskCluster> storage;
    private final StorageBackend<String, MskConfiguration> configurationStorage;
    /** Each cluster's policy, by the cluster's ARN. */
    private final StorageBackend<String, MskClusterPolicy> policyStorage;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final RedpandaManager redpandaManager;
    private final MskBrokerAddresses brokerAddresses;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor();
    private final Object configurationUpdateLock = new Object();
    /** Clusters whose broker the startup restore has not started yet, by ARN: the readiness poller leaves them alone. */
    private final Set<String> restoringClusters = ConcurrentHashMap.newKeySet();
    /** Orders the restore's start of a cluster's broker with DeleteCluster, a reset and shutdown. */
    private final StripedLocks clusterLocks = new StripedLocks(256);
    private volatile boolean shuttingDown;
    // Keeps the principals a cluster policy names by unique id; none outside a running emulator.
    private IamService iamService;

    @Inject
    public MskService(StorageFactory storageFactory, EmulatorConfig config,
                      RegionResolver regionResolver, RedpandaManager redpandaManager,
                      MskBrokerAddresses brokerAddresses, IamService iamService) {
        this(storageFactory, config, regionResolver, redpandaManager, brokerAddresses);
        this.iamService = iamService;
    }

    public MskService(StorageFactory storageFactory, EmulatorConfig config,
                      RegionResolver regionResolver, RedpandaManager redpandaManager,
                      MskBrokerAddresses brokerAddresses) {
        this.storage = storageFactory.create("msk", "msk-clusters.json", new TypeReference<Map<String, MskCluster>>() {});
        this.configurationStorage = storageFactory.create("msk", "msk-configurations.json",
                new TypeReference<Map<String, MskConfiguration>>() {});
        this.policyStorage = storageFactory.create("msk", "msk-cluster-policies.json",
                new TypeReference<Map<String, MskClusterPolicy>>() {});
        this.config = config;
        this.regionResolver = regionResolver;
        this.redpandaManager = redpandaManager;
        this.brokerAddresses = brokerAddresses;
    }

    @PostConstruct
    public void init() {
        startReadinessPoller();
    }

    @PreDestroy
    public void shutdown() {
        poller.shutdown();
        shuttingDown = true;
        stopClusterContainers();
    }

    /**
     * Stops every cluster's broker, its node exporter first, as a reset is about to wipe the records that name their
     * containers: one left running would be no cluster's, with nothing left to remove it by.
     */
    @Override
    public void beforeReset() {
        // A restore still running starts none of the brokers it has left: their clusters are about to go.
        restoringClusters.clear();
        stopClusterContainers();
    }

    /** Nothing beyond the clusters' storage, which the reset wipes. */
    @Override
    public void clear() {
    }

    /**
     * Brings the persisted clusters' brokers back after Floci restarts. Shutdown removes them, so a cluster read back
     * from storage reported itself {@code ACTIVE} with nothing behind its bootstrap brokers. Each cluster goes to
     * {@code REBOOTING_BROKER} at once, one still being created stays {@code CREATING}, and its broker starts in the
     * background on the volume it kept, so its topics and their records are back; the readiness poller then reports it
     * {@code ACTIVE}. Its bootstrap brokers are read again, as the broker may get another host port. A cluster whose
     * broker does not start is {@code FAILED}, and tried again at the next start. Every cluster is tried, and the ones
     * that could not be restored fail the returned future together.
     */
    public CompletableFuture<Void> restorePersistedRuntime() {
        if (config.services().msk().mock()) {
            return CompletableFuture.completedFuture(null);
        }
        List<String> pending = new ArrayList<>();
        for (MskCluster scanned : allClusters()) {
            String clusterArn = scanned.getClusterArn();
            synchronized (clusterLocks.lockFor(clusterArn)) {
                // Read again under the lock, so one deleted since the scan is not stored back.
                MskCluster cluster = storedCluster(clusterArn).orElse(null);
                if (cluster == null || cluster.getState() == ClusterState.DELETING) {
                    continue;
                }
                restoringClusters.add(clusterArn);
                pending.add(clusterArn);
                if (cluster.getState() != ClusterState.CREATING) {
                    cluster.setState(ClusterState.REBOOTING_BROKER);
                    putCluster(cluster);
                }
            }
        }
        return CompletableFuture.runAsync(() -> {
            RuntimeException failure = null;
            for (String clusterArn : pending) {
                try {
                    AwsArnUtils.Arn arn = AwsArnUtils.parse(clusterArn);
                    RequestScopes.runAs(arn.accountId(), arn.region(), () -> restoreCluster(clusterArn));
                } catch (RuntimeException e) {
                    RuntimeException restoreFailure =
                            new IllegalStateException("Could not restore MSK cluster " + clusterArn, e);
                    if (failure == null) {
                        failure = restoreFailure;
                    } else {
                        failure.addSuppressed(restoreFailure);
                    }
                } finally {
                    restoringClusters.remove(clusterArn);
                }
            }
            if (failure != null) {
                throw failure;
            }
        });
    }

    private void restoreCluster(String clusterArn) {
        synchronized (clusterLocks.lockFor(clusterArn)) {
            MskCluster cluster = storedCluster(clusterArn).orElse(null);
            // Deleted or reset during the restore, or left as it is for the next start.
            if (cluster == null || shuttingDown || !restoringClusters.contains(clusterArn)) {
                return;
            }
            String previousContainerId = cluster.getContainerId();
            try {
                startBroker(cluster);
                // Only a cluster created without Docker, which never had a broker, is ACTIVE without one.
                if (cluster.getState() == ClusterState.ACTIVE && previousContainerId != null) {
                    throw new IllegalStateException("No Docker daemon is reachable to start its broker");
                }
            } catch (RuntimeException e) {
                cluster.setState(ClusterState.FAILED);
                if (!Objects.equals(previousContainerId, cluster.getContainerId())) {
                    removeStartedBroker(cluster, e);
                }
                throw e;
            } finally {
                putCluster(cluster);
            }
        }
    }

    /** Removes the broker a failed restore had started, with the host port it held. */
    private void removeStartedBroker(MskCluster cluster, RuntimeException failure) {
        try {
            redpandaManager.stopContainer(cluster);
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /** The cluster in the account its ARN names, where one stored before clusters had an account is moved first. */
    private Optional<MskCluster> storedCluster(String clusterArn) {
        if (!(storage instanceof AccountAwareStorageBackend<MskCluster> aware)) {
            return storage.get(clusterArn);
        }
        String accountId = AwsArnUtils.parse(clusterArn).accountId();
        Optional<MskCluster> stored = aware.getForAccountMigratingLegacy(accountId, clusterArn,
                cluster -> clusterArn.equals(cluster.getClusterArn()));
        stored.filter(cluster -> cluster.getAccountId() == null).ifPresent(cluster -> cluster.setAccountId(accountId));
        return stored;
    }

    public MskCluster createCluster(String clusterName) {
        return createCluster(clusterName, DEFAULT_KAFKA_VERSION);
    }

    public MskCluster createCluster(String clusterName, String kafkaVersion) {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName(clusterName);
        request.setKafkaVersion(kafkaVersion);
        return createCluster(request);
    }

    public MskCluster createCluster(CreateClusterRequest request) {
        validateCreateRequest(request);
        String clusterName = request.getClusterName();
        if (storage.scan(k -> true).stream().anyMatch(c -> isCurrentRegion(c)
                && c.getClusterName().equals(clusterName))) {
            throw new AwsException("ConflictException", "Cluster already exists: " + clusterName, 409);
        }

        String accountId = regionResolver.getAccountId();
        String clusterArn = AwsArnUtils.Arn.of("kafka", regionResolver.getRegion(), accountId,
                "cluster/" + clusterName + "/" + UUID.randomUUID()).toString();

        String kafkaVersion = request.getKafkaVersion();
        String resolvedKafkaVersion = (kafkaVersion == null || kafkaVersion.isBlank()) ? DEFAULT_KAFKA_VERSION : kafkaVersion;
        MskCluster cluster = new MskCluster(clusterArn, clusterName, resolvedKafkaVersion);
        cluster.setClusterType(PROVISIONED_CLUSTER_TYPE);
        cluster.setAccountId(accountId);
        cluster.setResourceRegion(regionResolver.getRegion());
        cluster.setVolumeId(String.format("%06x", new SecureRandom().nextInt(0xFFFFFF)));
        // Stamp the volume name now, with the current prefix, so it is persisted rather than
        // recomputed later. Only records predating this field fall back to the legacy name.
        cluster.setDockerVolumeName(ContainerStorageHelper.resourceName(
                config, "msk", cluster.getVolumeId(), cluster.getClusterName()));

        if (request.getNumberOfBrokerNodes() != null) {
            cluster.setNumberOfBrokerNodes(request.getNumberOfBrokerNodes());
        }
        cluster.setTags(request.getTags());
        cluster.setBrokerNodeGroupInfo(request.getBrokerNodeGroupInfo());
        cluster.setClientAuthentication(request.getClientAuthentication());
        cluster.setLoggingInfo(request.getLoggingInfo());
        cluster.setOpenMonitoring(request.getOpenMonitoring());
        cluster.setStorageMode(request.getStorageMode());
        cluster.setRebalancing(request.getRebalancing());

        // AWS applies these server-side when the member is absent, and echoes the resolved
        // value back on Describe. Leaving them unset instead is what keeps a terraform plan
        // permanently dirty: the provider's schema defaults them, so a null in the response
        // reads as a drift against config the user never wrote.
        cluster.setEnhancedMonitoring(request.getEnhancedMonitoring() != null
                ? request.getEnhancedMonitoring() : DEFAULT_ENHANCED_MONITORING);
        cluster.setEncryptionInfo(withEncryptionDefaults(request.getEncryptionInfo()));

        // configurationInfo is a request-only member: the response carries the configuration
        // on currentBrokerSoftwareInfo instead (see BrokerSoftwareInfo).
        ConfigurationInfo configurationInfo = request.getConfigurationInfo();
        if (configurationInfo != null) {
            cluster.getCurrentBrokerSoftwareInfo().setConfigurationArn(configurationInfo.getArn());
            cluster.getCurrentBrokerSoftwareInfo().setConfigurationRevision(configurationInfo.getRevision());
        }

        startNewCluster(cluster);
        return cluster;
    }

    public MskCluster createCluster(CreateClusterV2Request request) {
        // A CreateClusterV2 request carries exactly one of provisioned/serverless. A serverless
        // request used to be flattened into a provisioned cluster, which then reported itself as
        // provisioned and echoed broker metadata the caller never asked for.
        if (request.getServerless() != null) {
            if (request.getProvisioned() != null) {
                throw badRequest("serverless",
                        "Exactly one of provisioned and serverless must be specified.");
            }
            return createServerlessCluster(request);
        }

        CreateClusterRequest merged = new CreateClusterRequest();
        merged.setClusterName(request.getClusterName());
        merged.setTags(request.getTags());
        if (request.getProvisioned() != null) {
            merged.setKafkaVersion(request.getProvisioned().getKafkaVersion());
            // A malformed numberOfBrokerNodes carries no int value to copy (see BrokerCount),
            // so its "malformed" state has to be propagated explicitly rather than lost when
            // getNumberOfBrokerNodes() returns null the same way "absent" would.
            if (request.getProvisioned().isNumberOfBrokerNodesMalformed()) {
                merged.markNumberOfBrokerNodesMalformed();
            } else {
                merged.setNumberOfBrokerNodes(request.getProvisioned().getNumberOfBrokerNodes());
            }
            merged.setBrokerNodeGroupInfo(request.getProvisioned().getBrokerNodeGroupInfo());
            merged.setEncryptionInfo(request.getProvisioned().getEncryptionInfo());
            merged.setClientAuthentication(request.getProvisioned().getClientAuthentication());
            merged.setEnhancedMonitoring(request.getProvisioned().getEnhancedMonitoring());
            merged.setLoggingInfo(request.getProvisioned().getLoggingInfo());
            merged.setConfigurationInfo(request.getProvisioned().getConfigurationInfo());
            merged.setOpenMonitoring(request.getProvisioned().getOpenMonitoring());
            merged.setStorageMode(request.getProvisioned().getStorageMode());
            merged.setRebalancing(request.getProvisioned().getRebalancing());
        }
        return createCluster(merged);
    }

    /**
     * Stores a new cluster and starts its broker. When an image it runs has to be downloaded first the start goes on
     * in the background, as the download can outlast the caller's timeout, whose retry would then find the name taken.
     * The lock is not held during the download, so the cluster can be deleted meanwhile. One whose broker does not
     * start then is {@code FAILED}.
     */
    private void startNewCluster(MskCluster cluster) {
        String clusterArn = cluster.getClusterArn();
        if (config.services().msk().mock() || !redpandaManager.needsImagePull(cluster)) {
            startBroker(cluster);
            storage.put(clusterArn, cluster);
            return;
        }
        restoringClusters.add(clusterArn);
        storage.put(clusterArn, cluster);
        CompletableFuture.runAsync(() -> {
            try {
                redpandaManager.pullImages(cluster);
                RequestScopes.runAs(cluster.getAccountId(), cluster.getResourceRegion(),
                        () -> restoreCluster(clusterArn));
            } catch (RuntimeException e) {
                LOG.errorv(e, "Could not start the broker of MSK cluster {0}", cluster.getClusterName());
                failCluster(clusterArn);
            } finally {
                restoringClusters.remove(clusterArn);
            }
        }, Thread::startVirtualThread);
    }

    private void failCluster(String clusterArn) {
        synchronized (clusterLocks.lockFor(clusterArn)) {
            storedCluster(clusterArn).ifPresent(cluster -> {
                cluster.setState(ClusterState.FAILED);
                putCluster(cluster);
            });
        }
    }

    private void startBroker(MskCluster cluster) {
        if (config.services().msk().mock()) {
            cluster.setState(ClusterState.ACTIVE);
            cluster.setBootstrapBrokers("localhost:9092");
        } else if (!redpandaManager.tryStartContainer(cluster)) {
            LOG.warnv("MSK cluster {0} created without a backing Kafka broker: no Docker daemon "
                    + "is reachable. Metadata operations work; producing and consuming do not "
                    + "until a daemon appears.", cluster.getClusterName());
            cluster.setState(ClusterState.ACTIVE);
            cluster.setBootstrapBrokers("localhost:9092");
        } else if (MskBrokerAddresses.runsNodeExporter(cluster)) {
            startOpenMonitoring(cluster);
        }
    }

    /**
     * Runs the node exporter the cluster's open monitoring asks for beside its broker and serves its brokers in their
     * VPC, where a scraper reaches them by name. A failure leaves the cluster without it, logged: its broker serves
     * Kafka all the same.
     */
    private void startOpenMonitoring(MskCluster cluster) {
        try {
            cluster.setNodeExporterContainerId(redpandaManager.startNodeExporter(cluster));
            if (brokerAddresses.inVpc(cluster)) {
                redpandaManager.siblingBroker(cluster).ifPresentOrElse(
                        broker -> brokerAddresses.serve(cluster, broker.address()),
                        () -> LOG.warnv("The brokers of MSK cluster {0} are not served in their VPC: its broker has "
                                + "no address on Floci''s network", cluster.getClusterName()));
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "MSK cluster {0} runs without its open monitoring node exporter",
                    cluster.getClusterName());
        }
    }

    /**
     * Rejects the CreateCluster input AWS rejects.
     *
     * <p>Scoped to the members AWS documents an actual constraint for, plus {@code clusterName},
     * whose absence used to build an ARN containing {@code cluster/null/<uuid>} and store a
     * cluster that could never be addressed by name.
     *
     * <p>Deliberately NOT enforced: the *presence* of {@code kafkaVersion},
     * {@code numberOfBrokerNodes} and {@code brokerNodeGroupInfo}, which real MSK requires.
     * The emulator has always defaulted those, and tightening it would reject minimal fixtures
     * across the suite for no emulation benefit - a separate, deliberate break rather than
     * something to slip into a metadata round-trip fix.
     */
    private void validateCreateRequest(CreateClusterRequest request) {
        String clusterName = request.getClusterName();
        if (clusterName == null || clusterName.isBlank()) {
            throw badRequest("clusterName", "clusterName is required.");
        }
        if (clusterName.length() > MAX_CLUSTER_NAME_LENGTH) {
            throw badRequest("clusterName",
                    "clusterName must be between 1 and " + MAX_CLUSTER_NAME_LENGTH + " characters.");
        }

        // A fractional or otherwise non-integral numberOfBrokerNodes (e.g. 2.7, or a literal
        // like 1.0000000000000001 that only looks whole once collapsed into a double) is
        // malformed rather than something to round - see BrokerCountDeserializer/BrokerCount.
        if (request.isNumberOfBrokerNodesMalformed()) {
            throw badRequest("numberOfBrokerNodes", "numberOfBrokerNodes must be a whole number.");
        }

        Integer brokerNodes = request.getNumberOfBrokerNodes();
        if (brokerNodes != null && brokerNodes < MIN_BROKER_NODES) {
            throw badRequest("numberOfBrokerNodes",
                    "numberOfBrokerNodes must be at least " + MIN_BROKER_NODES + ".");
        }

        BrokerNodeGroupInfo nodeGroup = request.getBrokerNodeGroupInfo();
        if (nodeGroup != null && nodeGroup.getStorageInfo() != null
                && nodeGroup.getStorageInfo().getEbsStorageInfo() != null) {
            Integer volumeSize = nodeGroup.getStorageInfo().getEbsStorageInfo().getVolumeSize();
            if (volumeSize != null && (volumeSize < MIN_EBS_VOLUME_SIZE || volumeSize > MAX_EBS_VOLUME_SIZE)) {
                throw badRequest("volumeSize",
                        "volumeSize must be between " + MIN_EBS_VOLUME_SIZE + " and " + MAX_EBS_VOLUME_SIZE + ".");
            }
        }

        ConfigurationInfo configurationInfo = request.getConfigurationInfo();
        if (configurationInfo != null && configurationInfo.getRevision() != null
                && configurationInfo.getRevision() < 1) {
            throw badRequest("configurationInfo.revision", "configurationInfo.revision must be at least 1.");
        }

        validateEnum("enhancedMonitoring", request.getEnhancedMonitoring(), ENHANCED_MONITORING_VALUES);
        validateEnum("storageMode", request.getStorageMode(), STORAGE_MODE_VALUES);
        if (request.getEncryptionInfo() != null && request.getEncryptionInfo().getEncryptionInTransit() != null) {
            validateEnum("encryptionInfo.encryptionInTransit.clientBroker",
                    request.getEncryptionInfo().getEncryptionInTransit().getClientBroker(), CLIENT_BROKER_VALUES);
        }
        if (request.getRebalancing() != null) {
            validateEnum("rebalancing.status", request.getRebalancing().getStatus(), REBALANCING_STATUS_VALUES);
        }
    }

    private void validateEnum(String field, String value, Set<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            throw badRequest(field,
                    field + " must be one of " + String.join(", ", new TreeSet<>(allowed)) + ".");
        }
    }

    // MSK's Error schema is two members - message and invalidParameter, "the parameter that
    // caused the error" - so a validation failure names the member it rejected.
    static AwsException badRequest(String invalidParameter, String message) {
        return new AwsException("BadRequestException", message, 400,
                Map.of("invalidParameter", invalidParameter));
    }

    /**
     * Fills in the encryption-in-transit defaults AWS applies when CreateCluster omits them:
     * {@code clientBroker} defaults to TLS and {@code inCluster} to true. An
     * explicitly supplied value is never overwritten. {@code encryptionAtRest} is left alone -
     * real MSK creates a KMS key for you there, which the emulator has no equivalent of, so
     * inventing an ARN would be worse than omitting the member.
     */
    private EncryptionInfo withEncryptionDefaults(EncryptionInfo requested) {
        EncryptionInfo encryptionInfo = requested != null ? requested : new EncryptionInfo();
        EncryptionInTransit inTransit = encryptionInfo.getEncryptionInTransit();
        if (inTransit == null) {
            inTransit = new EncryptionInTransit();
            encryptionInfo.setEncryptionInTransit(inTransit);
        }
        if (inTransit.getClientBroker() == null) {
            inTransit.setClientBroker(DEFAULT_CLIENT_BROKER_ENCRYPTION);
        }
        if (inTransit.getInCluster() == null) {
            inTransit.setInCluster(true);
        }
        return encryptionInfo;
    }

    /**
     * Serverless clusters have no broker node group, instance type or broker count to speak of -
     * AWS manages that - so none of the provisioned metadata is stored or echoed for them. The
     * emulated Kafka endpoint behind the cluster is the same either way.
     */
    private MskCluster createServerlessCluster(CreateClusterV2Request request) {
        String clusterName = request.getClusterName();
        if (clusterName == null || clusterName.isBlank()) {
            throw badRequest("clusterName", "clusterName is required.");
        }
        if (clusterName.length() > MAX_CLUSTER_NAME_LENGTH) {
            throw badRequest("clusterName",
                    "clusterName must be between 1 and " + MAX_CLUSTER_NAME_LENGTH + " characters.");
        }
        if (storage.scan(k -> true).stream().anyMatch(c -> isCurrentRegion(c)
                && c.getClusterName().equals(clusterName))) {
            throw new AwsException("ConflictException", "Cluster already exists: " + clusterName, 409);
        }

        String accountId = regionResolver.getAccountId();
        String clusterArn = AwsArnUtils.Arn.of("kafka", regionResolver.getRegion(), accountId,
                "cluster/" + clusterName + "/" + UUID.randomUUID()).toString();

        MskCluster cluster = new MskCluster(clusterArn, clusterName, DEFAULT_KAFKA_VERSION);
        cluster.setClusterType(SERVERLESS_CLUSTER_TYPE);
        cluster.setServerless(request.getServerless());
        cluster.setTags(request.getTags());
        cluster.setAccountId(accountId);
        cluster.setResourceRegion(regionResolver.getRegion());
        cluster.setVolumeId(String.format("%06x", new SecureRandom().nextInt(0xFFFFFF)));
        // Stamp the volume name now, with the current prefix, so it is persisted rather than
        // recomputed later. Only records predating this field fall back to the legacy name.
        cluster.setDockerVolumeName(ContainerStorageHelper.resourceName(
                config, "msk", cluster.getVolumeId(), cluster.getClusterName()));

        // Provisioned-only members must not surface on a serverless cluster.
        cluster.setNumberOfBrokerNodes(0);
        cluster.setZookeeperConnectString(null);
        cluster.setCurrentBrokerSoftwareInfo(null);

        startNewCluster(cluster);
        return cluster;
    }

    public boolean isServerless(MskCluster cluster) {
        return SERVERLESS_CLUSTER_TYPE.equals(cluster.getClusterType());
    }

    /**
     * DescribeCluster for the v1 API, which predates serverless: its ClusterInfo has no way to
     * represent one, and real MSK answers a v1 describe of a serverless cluster with a
     * BadRequestException pointing the caller at DescribeClusterV2.
     */
    public MskCluster describeClusterV1(String clusterArn) {
        MskCluster cluster = describeCluster(clusterArn);
        if (isServerless(cluster)) {
            throw new AwsException("BadRequestException",
                    "This operation cannot be performed on serverless clusters. Use DescribeClusterV2 instead.", 400);
        }
        return cluster;
    }

    /** ListClusters for the v1 API, which likewise cannot represent serverless clusters. */
    public List<MskCluster> listProvisionedClusters() {
        return storage.scan(k -> true).stream().filter(this::isCurrentRegion)
                .filter(c -> !isServerless(c)).toList();
    }

    public MskCluster describeCluster(String clusterArn) {
        return storage.get(clusterArn).filter(this::isCurrentRegion)
                .orElseThrow(() -> new AwsException("NotFoundException", "Cluster not found: " + clusterArn, 404));
    }

    public List<MskCluster> listClusters() {
        return storage.scan(k -> true).stream().filter(this::isCurrentRegion).toList();
    }

    public void deleteCluster(String clusterArn) {
        synchronized (clusterLocks.lockFor(clusterArn)) {
            MskCluster cluster = describeCluster(clusterArn);

            cluster.setState(ClusterState.DELETING);
            if (!config.services().msk().mock()) {
                brokerAddresses.discard(cluster);
                redpandaManager.stopContainer(cluster);
                redpandaManager.removeClusterStorage(cluster);
            }
            storage.delete(clusterArn);
            policyStorage.delete(clusterArn);
        }
    }

    /**
     * PutClusterPolicy: keeps the cluster's policy ({@link MskClusterPolicies#check(String, MskCluster)}) under a new
     * version, which it answers. Updating a policy takes the version it replaces, which the MSK developer guide
     * requires ("If you're updating the policy, the currentVersion field is required"), and one that is no longer the
     * current version is refused, as the put would otherwise drop a change made since the caller read the policy. So is
     * one given when the cluster has no policy, which no version is current for: a put naming a policy deleted since it
     * was read would otherwise bring it back. A version given is at least one character long, the API reference's
     * {@code MinLength: 1} on the request's {@code currentVersion}.
     */
    public String putClusterPolicy(String clusterArn, String currentVersion, String policy) {
        synchronized (clusterLocks.lockFor(clusterArn)) {
            MskClusterPolicies.check(policy, describeCluster(clusterArn));
            if (currentVersion != null && currentVersion.isEmpty()) {
                throw badRequest("currentVersion", "currentVersion must be at least 1 character long.");
            }
            Optional<MskClusterPolicy> kept = policyStorage.get(clusterArn);
            if (kept.isPresent() && currentVersion == null) {
                throw badRequest("currentVersion", "currentVersion is required to update the cluster policy.");
            }
            if (currentVersion != null && (kept.isEmpty() || !kept.get().getCurrentVersion().equals(currentVersion))) {
                throw badRequest("currentVersion", "currentVersion is not the cluster policy's current version.");
            }
            String version = MskClusterPolicies.newVersion();
            MskClusterPolicy stored = new MskClusterPolicy(policy, version);
            stored.setPolicyPrincipalIds(iamService == null ? null : iamService.keptPolicyPrincipals(policy));
            policyStorage.put(clusterArn, stored);
            return version;
        }
    }

    /** Package-private for tests: the IAM that keeps the principals a cluster policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * The document of {@code policy} as it is shown and decided, by the ids it keeps: a role or user deleted since by
     * its unique id, as the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    public String policyAsKept(MskClusterPolicy policy) {
        return iamService == null || policy.getPolicy() == null ? policy.getPolicy()
                : iamService.resourcePolicyAsKept(policy.getPolicy(), policy.getPolicyPrincipalIds());
    }

    /** GetClusterPolicy: the cluster's policy and its version, or a NotFoundException when it has none. */
    public MskClusterPolicy getClusterPolicy(String clusterArn) {
        describeCluster(clusterArn);
        return policyStorage.get(clusterArn).orElseThrow(() -> new AwsException("NotFoundException",
                "Cluster policy not found: " + clusterArn, 404));
    }

    /**
     * The policy of a cluster of {@code accountId}, as it is decided by the ids it keeps ({@link #policyAsKept}), for
     * IAM policy evaluation of a caller of any account ({@link MskResourcePolicyProvider}).
     */
    public Optional<MskClusterPolicy> clusterPolicyForAccount(String accountId, String clusterArn) {
        Optional<MskClusterPolicy> stored = policyStorage instanceof AccountAwareStorageBackend<MskClusterPolicy> aware
                ? aware.getForAccount(accountId, clusterArn) : policyStorage.get(clusterArn);
        return stored.map(policy -> new MskClusterPolicy(policyAsKept(policy), policy.getCurrentVersion()));
    }

    /** DeleteClusterPolicy: removes the cluster's policy, or a NotFoundException when it has none. */
    public void deleteClusterPolicy(String clusterArn) {
        synchronized (clusterLocks.lockFor(clusterArn)) {
            getClusterPolicy(clusterArn);
            policyStorage.delete(clusterArn);
        }
    }

    /**
     * ListNodes: the cluster's brokers, by broker id, a page of them. A serverless cluster has none to list, and is
     * refused as the v1 API refuses it ({@link #describeClusterV1}).
     */
    public PaginatedResult<BrokerNode> listNodes(String clusterArn, Integer maxResults, String nextToken) {
        MskCluster cluster = describeClusterV1(clusterArn);
        List<BrokerNode> nodes = MskBrokerAddresses.brokerIds(cluster).stream()
                .map(brokerId -> new BrokerNode(cluster, brokerId,
                        MskBrokerAddresses.subnetOf(cluster, brokerId),
                        MskBrokerAddresses.brokerHost(cluster, brokerId),
                        brokerAddresses.address(cluster, brokerId).orElse(null)))
                .toList();
        return Pagination.paginate(nodes, node -> String.format("%05d", node.brokerId()), maxResults, nextToken,
                MAX_PAGE, "BadRequestException");
    }

    /**
     * A broker of {@code cluster}, as ListNodes reports it.
     *
     * @param clientSubnet the client subnet it is in, null for a cluster that names none
     * @param endpoint     its DNS name
     * @param address      its address in its subnet, null while it is not served there
     */
    public record BrokerNode(MskCluster cluster, int brokerId, String clientSubnet, String endpoint,
                             String address) {
    }

    public String getBootstrapBrokers(String clusterArn) {
        MskCluster cluster = describeCluster(clusterArn);
        String brokers = cluster.getBootstrapBrokers();
        if (brokers == null || cluster.getState() == ClusterState.FAILED) {
            throw new AwsException("BadRequestException",
                    "You can't get bootstrap broker nodes for a cluster in " + cluster.getState() + " state.", 400);
        }
        return brokers;
    }

    public MskConfiguration createConfiguration(String name, String description,
                                                 List<String> kafkaVersions, String serverProperties) {
        if (name == null || name.isBlank()) {
            throw new AwsException("BadRequestException", "name is required.", 400);
        }
        if (!name.matches("[0-9A-Za-z][0-9A-Za-z-]*")) {
            throw new AwsException("BadRequestException",
                    "Configuration name must match the pattern \"^[0-9A-Za-z][0-9A-Za-z-]{0,}$\".", 400);
        }
        // Only an absent member (null) is rejected. A zero-length blob is a legitimate value
        // meaning "no property overrides": Terraform modules that build serverProperties by
        // joining a map defaulting to {} send exactly that, and real MSK accepts it.
        if (serverProperties == null) {
            throw new AwsException("BadRequestException", "serverProperties is required.", 400);
        }
        if (configurationStorage.scan(k -> true).stream()
                .filter(this::isCurrentRegion)
                .anyMatch(c -> c.getName().equals(name))) {
            throw new AwsException("ConflictException", "Configuration already exists: " + name, 409);
        }

        String accountId = regionResolver.getAccountId();
        String arn = AwsArnUtils.Arn.of("kafka", regionResolver.getRegion(), accountId,
                "configuration/" + name + "/" + UUID.randomUUID()).toString();

        MskConfiguration configuration = new MskConfiguration(arn, name, description, kafkaVersions, serverProperties);
        configuration.setAccountId(accountId);

        configurationStorage.put(arn, configuration);
        LOG.infov("Created MSK configuration: {0}", name);
        return configuration;
    }

    public MskConfiguration describeConfiguration(String arn) {
        // Real MSK reports an unknown configuration ARN as BadRequestException (400), not
        // NotFoundException. The message prefix is a compatibility contract: terraform-provider-aws
        // (and the Pulumi provider bridging it) substring-matches "Configuration ARN does not exist"
        // to detect that a configuration is gone, so its post-delete waiter can complete.
        return configurationStorage.get(arn).filter(this::isCurrentRegion)
                .orElseThrow(() -> new AwsException("BadRequestException",
                        "Configuration ARN does not exist: " + arn, 400));
    }

    public PaginatedResult<MskConfiguration> listConfigurations(Integer maxResults, String nextToken) {
        List<MskConfiguration> all = configurationStorage.scan(k -> true).stream().filter(this::isCurrentRegion).toList();
        return Pagination.paginate(all, MskConfiguration::getArn, maxResults, nextToken, MAX_PAGE, "BadRequestException");
    }

    public MskConfiguration deleteConfiguration(String arn) {
        // Shares updateConfiguration's lock so the two can't interleave: without it, a delete
        // could remove the entry while an in-flight update still holds its pre-delete read,
        // then that update's own put(arn, ...) at the end of its critical section would put the
        // "deleted" configuration right back, resurrecting it.
        synchronized (configurationUpdateLock) {
            MskConfiguration configuration = describeConfiguration(arn);
            configuration.setState(ConfigurationState.DELETING);
            configurationStorage.delete(arn);
            LOG.infov("Deleted MSK configuration: {0}", configuration.getName());
            return configuration;
        }
    }

    public MskConfiguration updateConfiguration(String arn, String description, String serverProperties) {
        // Same absent-vs-empty distinction as createConfiguration: "" is a valid revision
        // body that clears every override, only a missing member is an error.
        if (serverProperties == null) {
            throw new AwsException("BadRequestException", "serverProperties is required.", 400);
        }

        // Read-modify-write on the shared configuration: two concurrent updates for the same
        // ARN could otherwise derive the same "next revision" number before either persists,
        // silently overwriting one request's serverProperties under the other's revision key.
        synchronized (configurationUpdateLock) {
            MskConfiguration configuration = describeConfiguration(arn);
            if (configuration.getState() != ConfigurationState.ACTIVE) {
                throw new AwsException("BadRequestException",
                        "Configuration must be ACTIVE to update: " + arn, 400);
            }
            ConfigurationRevision latestRevision = configuration.getLatestRevision();
            if (latestRevision == null) {
                // MskConfiguration now maps a pre-revision-history entry onto revision 1 as
                // it loads, so this no longer catches every configuration written before the
                // schema changed - only one with no revision data at all to build on (a
                // hand-edited store, or an entry whose latestRevision was explicitly null).
                throw new AwsException("BadRequestException",
                        "Configuration has no revision history and cannot be updated: " + arn, 400);
            }

            long newRevisionNumber = latestRevision.getRevision() + 1;
            configuration.addRevision(new ConfigurationRevision(newRevisionNumber, Instant.now(), description), serverProperties);

            configurationStorage.put(arn, configuration);
            LOG.infov("Updated MSK configuration {0} to revision {1}", configuration.getName(), newRevisionNumber);
            return configuration;
        }
    }

    public PaginatedResult<ConfigurationRevision> listConfigurationRevisions(String arn, Integer maxResults, String nextToken) {
        // Snapshot revisions under the same lock updateConfiguration writes under. Now that
        // MskConfiguration's collections are concurrent-safe this is no longer what prevents a
        // torn read - getRevisions() copies a CopyOnWriteArrayList, which cannot tear on its
        // own. It is kept so every reader of revision state serializes against an in-flight
        // update the same way, rather than leaving describeConfigurationRevision - which reads
        // both collections and does need them to agree - as the only one holding the lock.
        List<ConfigurationRevision> revisions;
        synchronized (configurationUpdateLock) {
            revisions = describeConfiguration(arn).getRevisions();
        }
        return Pagination.paginate(revisions,
                revision -> String.format("%019d", revision.getRevision()),
                maxResults, nextToken, MAX_PAGE, "BadRequestException");
    }

    public ConfigurationRevisionDetail describeConfigurationRevision(String arn, long revision) {
        ConfigurationRevision found;
        String serverProperties;
        synchronized (configurationUpdateLock) {
            MskConfiguration configuration = describeConfiguration(arn);
            found = configuration.getRevisions().stream()
                    .filter(r -> r.getRevision() == revision)
                    .findFirst()
                    .orElseThrow(() -> new AwsException("NotFoundException",
                            "Revision not found: " + revision + " for configuration " + arn, 404));
            serverProperties = configuration.getServerPropertiesByRevision().get(revision);
        }
        return new ConfigurationRevisionDetail(arn, found.getCreationTime(), found.getDescription(),
                revision, serverProperties);
    }

    // ── Tags (ListTagsForResource / TagResource / UntagResource on /v1/tags/{arn}) ──────────
    //
    // MSK tags both clusters and configurations, and the tag path carries only an ARN, so the
    // resource type is resolved by looking the ARN up in each store rather than by parsing it.
    // An unknown ARN is a 404 here, which is what the tags path documents - unlike
    // DescribeConfiguration, whose 400 is a deliberate terraform-provider contract.

    public Map<String, String> listTagsForResource(String arn) {
        requireTaggable(arn);
        MskCluster cluster = storage.get(arn).filter(this::isCurrentRegion).orElse(null);
        if (cluster != null) {
            return cluster.getTags() != null ? cluster.getTags() : Map.of();
        }
        MskConfiguration configuration = configurationStorage.get(arn).filter(this::isCurrentRegion).orElse(null);
        if (configuration != null) {
            return configuration.getTags() != null ? configuration.getTags() : Map.of();
        }
        throw taggedResourceNotFound(arn);
    }

    /**
     * The tags MSK holds on the cluster the ARN names, read in place in the ARN's account, a pre-multi-account entry of
     * the default account included, so reading them leaves the store as it is; empty for any other resource, or one MSK
     * does not hold. A configuration's are not read: AWS gives it no tags, so no condition key reads them.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "kafka")) {
            return Map.of();
        }
        String account = AwsArnUtils.parse(arn).accountId();
        return AccountAwareStorageBackend.readInAccount(storage, account, arn).map(MskCluster::getTags)
                .<Map<String, String>>map(LinkedHashMap::new)
                .orElse(Map.of());
    }

    public void tagResource(String arn, Map<String, String> tags) {
        requireTaggable(arn);
        MskCluster cluster = storage.get(arn).filter(this::isCurrentRegion).orElse(null);
        if (cluster != null) {
            cluster.setTags(merged(cluster.getTags(), tags));
            storage.put(arn, cluster);
            return;
        }
        MskConfiguration configuration = configurationStorage.get(arn).filter(this::isCurrentRegion).orElse(null);
        if (configuration != null) {
            configuration.setTags(merged(configuration.getTags(), tags));
            configurationStorage.put(arn, configuration);
            return;
        }
        throw taggedResourceNotFound(arn);
    }

    public void untagResource(String arn, List<String> tagKeys) {
        requireTaggable(arn);
        MskCluster cluster = storage.get(arn).filter(this::isCurrentRegion).orElse(null);
        if (cluster != null) {
            cluster.setTags(without(cluster.getTags(), tagKeys));
            storage.put(arn, cluster);
            return;
        }
        MskConfiguration configuration = configurationStorage.get(arn).filter(this::isCurrentRegion).orElse(null);
        if (configuration != null) {
            configuration.setTags(without(configuration.getTags(), tagKeys));
            configurationStorage.put(arn, configuration);
            return;
        }
        throw taggedResourceNotFound(arn);
    }

    // Copies rather than mutating in place: a tag map that arrived through CreateCluster can be
    // an immutable Map (Map.of, or whatever Jackson handed us), which putAll/remove would
    // reject at runtime.
    private Map<String, String> merged(Map<String, String> existing, Map<String, String> added) {
        Map<String, String> result = new HashMap<>(existing != null ? existing : Map.of());
        if (added != null) {
            result.putAll(added);
        }
        return result;
    }

    private Map<String, String> without(Map<String, String> existing, List<String> tagKeys) {
        Map<String, String> result = new HashMap<>(existing != null ? existing : Map.of());
        if (tagKeys != null) {
            tagKeys.forEach(result::remove);
        }
        return result;
    }

    /**
     * Refuses a configuration's ARN on the tag operations, as AWS does: it tags no MSK configuration and answers
     * "Invalid input resource arn". {@code floci.services.msk.configuration-tags} keeps Floci's earlier tagging of them.
     */
    private void requireTaggable(String arn) {
        if (!config.services().msk().configurationTags() && AwsArnUtils.isArnFor(arn, "kafka")
                && AwsArnUtils.parse(arn).resource().startsWith("configuration/")) {
            throw new AwsException("BadRequestException", "Invalid input resource arn", 400);
        }
    }

    private AwsException taggedResourceNotFound(String arn) {
        return new AwsException("NotFoundException", "Resource " + arn + " does not exist.", 404);
    }

    private void startReadinessPoller() {
        poller.scheduleAtFixedRate(() -> {
            try {
                for (MskCluster cluster : allClusters()) {
                    checkReadiness(cluster);
                }
            } catch (Exception e) {
                LOG.error("Error in MSK readiness poller", e);
            }
        }, 1, 2, TimeUnit.SECONDS);
    }

    void checkReadiness(MskCluster cluster) {
        if (!isStarting(cluster) || config.services().msk().mock()
                || restoringClusters.contains(cluster.getClusterArn())) {
            return;
        }
        boolean ready = redpandaManager.isReady(cluster);
        if (!ready && !redpandaManager.hasBrokerExited(cluster)) {
            return;
        }
        synchronized (clusterLocks.lockFor(cluster.getClusterArn())) {
            // Read again under the lock: the broker was asked outside it, and the cluster may be deleted since.
            MskCluster current = storedCluster(cluster.getClusterArn()).orElse(null);
            if (current == null || !isStarting(current)) {
                return;
            }
            if (ready) {
                LOG.infov("MSK Cluster {0} is now ACTIVE", current.getClusterName());
                current.setState(ClusterState.ACTIVE);
            } else {
                LOG.errorv("The broker of MSK cluster {0} exited before it was ready; the cluster is FAILED",
                        current.getClusterName());
                current.setState(ClusterState.FAILED);
            }
            putCluster(current);
        }
    }

    private static boolean isStarting(MskCluster cluster) {
        return cluster.getState() == ClusterState.CREATING || cluster.getState() == ClusterState.REBOOTING_BROKER;
    }

    private void stopClusterContainers() {
        if (!config.services().msk().mock()) {
            for (MskCluster cluster : allClusters()) {
                // Read again under the lock: a restore may just have started this cluster's broker, and served it in
                // its VPC after the teardown before this removed every relay.
                synchronized (clusterLocks.lockFor(cluster.getClusterArn())) {
                    storedCluster(cluster.getClusterArn()).ifPresent(stored -> {
                        brokerAddresses.discard(stored);
                        redpandaManager.stopContainer(stored);
                    });
                }
            }
        }
    }

    private List<MskCluster> allClusters() {
        if (storage instanceof AccountAwareStorageBackend<MskCluster> aware) {
            return aware.scanAllAccounts();
        }
        return storage.scan(k -> true);
    }

    public Optional<MskCluster> getClusterForAccount(String accountId, String clusterArn) {
        if (storage instanceof AccountAwareStorageBackend<MskCluster> aware) {
            return aware.getForAccount(accountId, clusterArn);
        }
        return storage.get(clusterArn);
    }

    private void putCluster(MskCluster cluster) {
        if (cluster.getAccountId() != null && storage instanceof AccountAwareStorageBackend<MskCluster> aware) {
            aware.putForAccount(cluster.getAccountId(), cluster.getClusterArn(), cluster);
        } else {
            storage.put(cluster.getClusterArn(), cluster);
        }
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (MskCluster cluster : storage.scan(k -> true).stream().filter(this::isCurrentRegion).toList()) {
            String arn = cluster.getClusterArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "kafka:cluster", "kafka",
                    parsed.region(), parsed.accountId(),
                    cluster.getCreationTime() != null ? cluster.getCreationTime() : Instant.now(),
                    cluster.getTags() != null ? cluster.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("kafka:cluster", "kafka", true));
    }

    /**
     * Configurations are regional like clusters. Their ARN has always carried the region they were
     * created in, so it decides; there are no older records to keep visible.
     */
    private boolean isCurrentRegion(MskConfiguration configuration) {
        return regionResolver.getRegion().equals(AwsArnUtils.regionOrDefault(configuration.getArn(), null));
    }

    private boolean isCurrentRegion(MskCluster cluster) {
        if (cluster.getResourceRegion() != null) {
            return regionResolver.getRegion().equals(cluster.getResourceRegion());
        }
        // Older records have no request-region marker and their ARN always used the configured
        // default. Keep them visible until they are recreated so an upgrade does not hide or
        // strand persisted clusters whose original request region was not stored.
        return true;
    }
}

package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.UserDataPipeline;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.ec2.Ec2InstanceLaunchListener;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ipv4Cidrs;
import io.floci.aws.services.ec2.SecurityGroupPolicy;
import io.floci.aws.services.ec2.VpcRouters;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.CertificateAuthority;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.aws.services.eks.model.CreateFargateProfileRequest;
import io.floci.aws.services.eks.model.CreateNodeGroupRequest;
import io.floci.aws.services.eks.model.ElasticLoadBalancing;
import io.floci.aws.services.eks.model.EncryptionConfig;
import io.floci.aws.services.eks.model.FargateProfile;
import io.floci.aws.services.eks.model.FargateProfileStatus;
import io.floci.aws.services.eks.model.KubernetesNetworkConfig;
import io.floci.aws.services.eks.model.KubernetesPolicyRule;
import io.floci.aws.services.eks.model.LogSetup;
import io.floci.aws.services.eks.model.Logging;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.NodegroupScalingConfig;
import io.floci.aws.services.eks.model.NodegroupStatus;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.eks.model.Provider;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateClusterConfigRequest;
import io.floci.aws.services.eks.model.UpdateClusterVersionRequest;
import io.floci.aws.services.eks.model.UpdateNodegroupVersionRequest;
import io.floci.aws.services.eks.model.UpdateParam;
import io.floci.aws.services.eks.model.UpgradePolicy;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class EksService implements TagHandler, ResourceProvider, Ec2InstanceLaunchListener {

    private static final Logger LOG = Logger.getLogger(EksService.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private record UserDataClaim(String userData, CompletableFuture<UserDataPipeline.ExecutionResult> future) {}
    private record ClusterCreateClaim(JsonNode request, CompletableFuture<Cluster> result) {}

    public static final List<String> ALL_LOG_TYPES = List.of(
            "api", "audit", "authenticator", "controllerManager", "scheduler"
    );

    /** The AWS charset for EKS cluster names. It admits no dot, which the Docker-name account
     *  qualifier relies on — see EksClusterManager#accountQualifiedName. */
    static final String CLUSTER_NAME_REGEX = "[0-9A-Za-z][A-Za-z0-9\\-_]*";

    /** Separates the Region from the cluster name in a storage key; see {@link #clusterKey(String, String)}. */
    private static final String KEY_SEPARATOR = "::";

    private static final String CLUSTER_SG_DESCRIPTION =
            "EKS created security group applied to ENI that is attached to EKS Control Plane master nodes, as well as any managed workloads.";

    private final StorageBackend<String, Cluster> storage;
    private final StorageBackend<String, Nodegroup> nodeGroupStorage;
    private final StorageBackend<String, FargateProfile> fargateProfileStorage;
    private final StorageBackend<String, String> deletedFargateArns;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final EksClusterManager clusterManager;
    private final Ec2Service ec2Service;
    private final EksOidcService oidcService;
    private final EksAccessEntryService accessEntries;
    private final EksPodIdentityAssociationService podIdentityAssociations;
    private final EksAddonService addons;
    /** Looked up when used: the reconciler depends on this service. */
    private final jakarta.enterprise.inject.Instance<EksAutoModeCleanup> autoModeCleanups;
    private final AutoScalingService autoScaling;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor();
    /**
     * Renews the nodes Floci registered, apart from the readiness poller, so a slow readiness check or finalize
     * doesn't delay a heartbeat; each cluster's renewal runs on a thread of its own ({@link #nodeRenewals}).
     */
    private final ScheduledExecutorService nodeRenewer = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService nodeRenewals = Executors.newVirtualThreadPerTaskExecutor();
    private final ExecutorService versionUpdates = Executors.newVirtualThreadPerTaskExecutor();
    /** By ARN, the version update that has yet to replace the cluster's node: the poller leaves the cluster alone. */
    private final Map<String, String> clustersChangingVersion = new ConcurrentHashMap<>();
    /** By ARN, when a cluster whose node a version update replaced is given up on if it is still not ready. */
    private final Map<String, Instant> versionUpdateDeadlines = new ConcurrentHashMap<>();
    /** The clusters, by ARN, whose renewal still runs: the next one is skipped, not queued behind it. */
    private final Set<String> renewingClusters = ConcurrentHashMap.newKeySet();
    /** How often the nodes Floci registered are renewed: a kubelet renews its node Lease every 10 seconds. */
    static final long NODE_LEASE_RENEW_SECONDS = 10;
    private final Map<String, UserDataClaim> appliedClusterUserData = new ConcurrentHashMap<>();
    private final Map<String, Object> nodeGroupCapacityLocks = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Boolean>> pendingFirstNodeGroups = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> nodeGroupsAwaitingNodes = new ConcurrentHashMap<>();
    // Storage hands every caller the same live Cluster, and Cluster keeps identity equality.
    private final Set<Cluster> clustersBeingDeleted = ConcurrentHashMap.newKeySet();
    /** Held by every tag change, so two of them on one resource cannot lose one another's tags. */
    private final Object tagLock = new Object();
    private final Set<String> restoringClusters = ConcurrentHashMap.newKeySet();
    /** {@code <account>/<cluster key>} of each cluster a CreateCluster call is building. */
    private final Set<String> clustersBeingCreated = ConcurrentHashMap.newKeySet();
    private final Map<String, ClusterCreateClaim> pendingClusterCreates = new ConcurrentHashMap<>();

    @Inject
    public EksService(StorageFactory storageFactory, EmulatorConfig config,
            RegionResolver regionResolver, EksClusterManager clusterManager, Ec2Service ec2Service,
            EksOidcService oidcService, EksAccessEntryService accessEntries,
            EksPodIdentityAssociationService podIdentityAssociations,
            EksAddonService addons, AutoScalingService autoScaling,
            jakarta.enterprise.inject.Instance<EksAutoModeCleanup> autoModeCleanups) {
        this.storage = storageFactory.create("eks", "eks-clusters.json",
                new TypeReference<Map<String, Cluster>>() {
                });
        this.nodeGroupStorage = storageFactory.create("eks", "eks-nodegroups.json",
                new TypeReference<Map<String, Nodegroup>>() {
                });
        this.fargateProfileStorage = storageFactory.create("eks", "eks-fargate-profiles.json",
                new TypeReference<Map<String, FargateProfile>>() {
                });
        this.deletedFargateArns = storageFactory.create("eks", "eks-deleted-fargate-arns.json",
                new TypeReference<Map<String, String>>() {});
        this.config = config;
        this.regionResolver = regionResolver;
        this.clusterManager = clusterManager;
        this.ec2Service = ec2Service;
        this.oidcService = oidcService;
        this.accessEntries = accessEntries;
        this.podIdentityAssociations = podIdentityAssociations;
        this.addons = addons;
        this.autoScaling = autoScaling;
        this.autoModeCleanups = autoModeCleanups;
        if (this.clusterManager != null) {
            this.clusterManager.setEc2Service(this.ec2Service);
            this.clusterManager.setNodeExitHandler(this::onNodeExit);
        }
    }

    /**
     * A cluster's node container exited without Floci stopping it, k3s crashing say: its node is started again, as
     * EKS brings its control plane back. Under the cluster's capacity lock, which DeleteCluster and the first node
     * group's node replacement hold, so a cluster being deleted, or gone, is left alone instead of being brought back.
     */
    void onNodeExit(EksClusterManager.NodeExit exit) {
        Cluster cluster = exit.cluster();
        String accountId = allClusterEntries().stream()
                .filter(entry -> entry.value() != null && entry.value().getArn() != null
                        && entry.value().getArn().equals(cluster.getArn()))
                .map(AccountAwareStorageBackend.AccountEntry::accountId).findFirst().orElse(null);
        if (accountId == null) {
            LOG.infov("The k3s node of EKS cluster {0} exited after its cluster was deleted; it isn''t started again",
                    cluster.getName());
            return;
        }
        String key = clusterKey(cluster);
        synchronized (capacityLock(accountId, key)) {
            synchronized (clustersBeingDeleted) {
                if (isClusterDeleting(accountId, cluster) || findClusterForAccount(accountId, key).isEmpty()) {
                    LOG.infov("The k3s node of EKS cluster {0} exited while its cluster is deleted; it isn''t "
                            + "started again", cluster.getName());
                    return;
                }
            }
            clusterManager.restartExitedNode(exit);
        }
    }

    /** As above, with no EKS Auto Mode load balancers to delete with a cluster. */
    public EksService(StorageFactory storageFactory, EmulatorConfig config,
            RegionResolver regionResolver, EksClusterManager clusterManager, Ec2Service ec2Service,
            EksOidcService oidcService, EksAccessEntryService accessEntries,
            EksPodIdentityAssociationService podIdentityAssociations,
            EksAddonService addons, AutoScalingService autoScaling) {
        this(storageFactory, config, regionResolver, clusterManager, ec2Service,
                oidcService, accessEntries, podIdentityAssociations, addons, autoScaling, null);
    }

    public EksService(StorageFactory storageFactory, EmulatorConfig config,
            RegionResolver regionResolver, EksClusterManager clusterManager, Ec2Service ec2Service,
            EksOidcService oidcService, EksAccessEntryService accessEntries,
            EksPodIdentityAssociationService podIdentityAssociations,
            EksAddonService addons) {
        this(storageFactory, config, regionResolver, clusterManager, ec2Service,
                oidcService, accessEntries, podIdentityAssociations, addons, null);
    }

    public EksService(StorageFactory storageFactory, EmulatorConfig config,
            RegionResolver regionResolver, EksClusterManager clusterManager, Ec2Service ec2Service,
            EksOidcService oidcService, EksAccessEntryService accessEntries,
            EksPodIdentityAssociationService podIdentityAssociations) {
        this(storageFactory, config, regionResolver, clusterManager, ec2Service,
                oidcService, accessEntries, podIdentityAssociations, null);
    }

    public EksService(StorageFactory storageFactory, EmulatorConfig config,
            RegionResolver regionResolver, EksClusterManager clusterManager, Ec2Service ec2Service,
            EksOidcService oidcService, EksAccessEntryService accessEntries) {
        this(storageFactory, config, regionResolver, clusterManager, ec2Service,
                oidcService, accessEntries, null, null);
    }

    /** Called at boot so this lazily created bean runs {@link #init()}, which restarts persisted clusters. */
    public void restorePersistedRuntime() {
        int persistedClusters = allClusterEntries().size();
        if (persistedClusters > 0) {
            LOG.infov("Found {0} persisted EKS cluster record(s)", persistedClusters);
        }
    }

    @PostConstruct
    public void init() {
        migrateLegacyKeys();
        backfillOidcIdentities();
        backfillClusterSecurityGroups();
        backfillLogging();
        if (clusterManager != null && ec2Service != null) {
            clusterManager.addNodeRegistrationListener(nodeInst -> {
                String reg = nodeInst.getRegion() != null ? nodeInst.getRegion() : regionResolver.getRegion();
                ec2Service.restoreAttachedVolumesForInstance(reg, nodeInst);
            });
        }
        if (clusterManager != null && autoScaling != null) {
            clusterManager.addNodeRegistrationListener(this::addNodeToNodeGroupAutoScalingGroups);
        }
        restoreNodeGroupAutoScalingGroups();
        if (!config.services().eks().mock()) {
            restorePersistedClusters();
        } else {
            restoreMockJoinedInstances();
        }
        startReadinessPoller();
    }

    /**
     * Re-latches persisted clusters onto their k3s containers after a restart (#2609). Without
     * this, a cluster restored from {@code eks-clusters.json} reported ACTIVE but its container
     * was never restarted after a Docker daemon reboot, so every kubectl/deploy against it failed.
     * A surviving container is adopted (and started if stopped); a missing one is recreated
     * against the cluster's retained data volume. Restored clusters go back to CREATING so the
     * readiness poller re-verifies the API server and re-extracts the certificate authority
     * before marking them ACTIVE again.
     */
    private void restorePersistedClusters() {
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : allClusterEntries()) {
            Cluster cluster = entry.value();
            if (cluster.getContainerId() != null
                    || (cluster.getStatus() != ClusterStatus.ACTIVE
                            && cluster.getStatus() != ClusterStatus.CREATING
                            && cluster.getStatus() != ClusterStatus.UPDATING)) {
                continue;
            }
            // Cluster.accountId is @JsonIgnore, so a reloaded record carries none — the owning
            // account must come from the storage key, or a non-default account's cluster would be
            // written back under the default account (stale owner record + duplicate). Rehydrate
            // it on the record too, so the readiness poller's later put lands under the owner.
            if (cluster.getAccountId() == null) {
                cluster.setAccountId(entry.accountId());
            }
            // A persisted name that predates create-time validation may violate the AWS charset —
            // in particular contain a dot, which could spell out another account's qualified
            // Docker name and cross-bind its container. Such a record is never restored; the
            // cluster must be deleted and recreated under a valid name.
            if (cluster.getName() == null || !cluster.getName().matches(CLUSTER_NAME_REGEX)) {
                LOG.errorv("Not restoring EKS cluster \"{0}\" (account {1}): its persisted name "
                        + "violates the AWS charset and could alias another account''s Docker "
                        + "resources. Delete it and recreate it under a valid name.",
                        cluster.getName(), entry.accountId());
                cluster.setStatus(ClusterStatus.FAILED);
                putClusterForAccount(entry.accountId(), cluster);
                settleRestoredNodeGroups(entry.accountId(), cluster);
                continue;
            }
            boolean interruptedUpdate = versionUpdateInProgress(entry.accountId(), cluster).isPresent();
            try {
                LOG.infov("Restoring k3s container for persisted EKS cluster {0}", cluster.getName());
                cluster.setStatus(ClusterStatus.CREATING);
                cluster.setPodCidr(EksClusterManager.DEFAULT_POD_CIDR);
                if (cluster.getNodeInstanceType() == null) {
                    firstNodeGroup(clusterKey(cluster), entry.accountId()).ifPresent(group ->
                            cluster.setNodeInstanceType(selectedNodeInstanceType(group)));
                }
                clusterManager.restoreCluster(cluster);
                restoreJoinedInstances(entry.accountId(), cluster);
                if (interruptedUpdate) {
                    versionUpdateDeadlines.put(cluster.getArn(), Instant.now().plus(versionUpdateReadyTimeout));
                }
            } catch (Exception e) {
                if (interruptedUpdate) {
                    finishVersionUpdate(entry.accountId(), cluster, "Floci restarted during the update and could not "
                            + "restore the cluster's node: " + e.getMessage());
                }
                if (!clusterManager.isDockerReachable()) {
                    // Same degradation as create: a restored cluster is metadata that stands on
                    // its own, and FAILED is reserved for errors AWS would also report.
                    LOG.warnv("No Docker daemon is reachable from Floci; restored EKS cluster {0} "
                            + "comes back as metadata only.", cluster.getName());
                    markMetadataOnlyActive(cluster);
                } else {
                    LOG.errorv("Failed to restore k3s container for EKS cluster {0}: {1}",
                            cluster.getName(), e.getMessage());
                    cluster.setStatus(ClusterStatus.FAILED);
                }
            }
            putClusterForAccount(entry.accountId(), cluster);
            settleRestoredNodeGroups(entry.accountId(), cluster);
        }
    }

    /**
     * The ACTIVE clusters, in every account, that have EKS Auto Mode's load balancing capability on and a running
     * node: the ones whose LoadBalancer Services get a load balancer.
     */
    List<AccountAwareStorageBackend.AccountEntry<Cluster>> runningClusters() {
        return allClusterEntries().stream().filter(entry -> entry.value() != null
                && entry.value().getStatus() == ClusterStatus.ACTIVE && entry.value().getContainerId() != null).toList();
    }

    private List<AccountAwareStorageBackend.AccountEntry<Cluster>> allClusterEntries() {
        if (storage instanceof AccountAwareStorageBackend<Cluster> aware) {
            return aware.scanAllAccountEntries(k -> true).stream().peek(entry -> {
                if (entry.value() != null && entry.value().getAccountId() == null) {
                    entry.value().setAccountId(entry.accountId());
                }
            }).toList();
        }
        return storage.scan(k -> true).stream()
                .map(cluster -> new AccountAwareStorageBackend.AccountEntry<>(
                        cluster.getAccountId() != null ? cluster.getAccountId() : regionResolver.getAccountId(),
                        cluster.getName(), cluster))
                .toList();
    }

    /** Every account's cluster stored under {@code key}, read with one get per account rather than a scan. */
    private List<AccountAwareStorageBackend.AccountEntry<Cluster>> clusterEntries(String key) {
        if (storage instanceof AccountAwareStorageBackend<Cluster> aware) {
            return aware.findAllAccountEntries(key);
        }
        return allClusterEntries().stream().filter(entry -> key.equals(clusterKey(entry.value()))).toList();
    }

    private boolean isClusterDeleting(String accountId, Cluster cluster) {
        return cluster != null && cluster.getName() != null
                && (cluster.getStatus() == ClusterStatus.DELETING
                || clustersBeingDeleted.stream().anyMatch(c -> clusterKey(cluster).equals(clusterKey(c))
                && (accountId == null || c.getAccountId() == null || accountId.equals(c.getAccountId()))));
    }

    private void saveClusterIfNotDeleting(String accountId, String clusterKey, Consumer<Cluster> mutator) {
        synchronized (clustersBeingDeleted) {
            Cluster current = findClusterForAccount(accountId, clusterKey).orElse(null);
            if (current != null && !isClusterDeleting(accountId, current)) {
                if (current.getAccountId() == null) {
                    current.setAccountId(accountId);
                }
                mutator.accept(current);
                putClusterForAccount(accountId, current);
            }
        }
    }

    private void restoreJoinedInstances(String accountId, Cluster cluster) {
        if (cluster == null || cluster.getJoinedInstanceIds() == null || ec2Service == null
                || isClusterDeleting(accountId, cluster) || findClusterForAccount(accountId, clusterKey(cluster)).isEmpty()) {
            return;
        }
        if (cluster.getAccountId() == null) {
            cluster.setAccountId(accountId);
        }
        Set<String> prunedInstanceIds = new HashSet<>();
        for (Map.Entry<String, String> instEntry : new ArrayList<>(cluster.getJoinedInstanceIds().entrySet())) {
            if (isClusterDeleting(accountId, cluster) || findClusterForAccount(accountId, clusterKey(cluster)).isEmpty()) {
                return;
            }
            String instId = instEntry.getKey();
            String reg = instEntry.getValue();
            RequestScopes.runAs(accountId, reg, () -> {
                Instance inst = ec2Service.getInstance(reg, instId).orElse(null);
                // One shutting down is on its way out too: joining it again would bring back the node it took away.
                if (inst == null || (inst.getState() != null && ("terminated".equals(inst.getState().getName())
                        || "shutting-down".equals(inst.getState().getName())))) {
                    cluster.getJoinedInstanceIds().remove(instId);
                    prunedInstanceIds.add(instId);
                } else {
                    try {
                        clusterManager.joinInstance(cluster, inst);
                    } catch (Exception e) {
                        LOG.warnv("Failed to re-join instance {0} on restore of cluster {1}: {2}",
                                instId, cluster.getName(), e.getMessage());
                    }
                }
            });
        }
        if (!prunedInstanceIds.isEmpty()) {
            saveClusterIfNotDeleting(accountId, clusterKey(cluster), current -> {
                if (current.getJoinedInstanceIds() != null) {
                    prunedInstanceIds.forEach(current.getJoinedInstanceIds()::remove);
                }
            });
        }
    }

    private void restoreMockJoinedInstances() {
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : allClusterEntries()) {
            restoreJoinedInstances(entry.accountId(), entry.value());
        }
    }

    private Optional<Nodegroup> firstNodeGroup(String clusterKey, String accountId) {
        String prefix = clusterKey + "/";
        List<Nodegroup> groups;
        if (nodeGroupStorage instanceof AccountAwareStorageBackend<Nodegroup> aware) {
            groups = aware.scanAllAccountEntries(key -> key.startsWith(prefix)).stream()
                    .filter(entry -> accountId.equals(entry.accountId()))
                    .map(AccountAwareStorageBackend.AccountEntry::value).toList();
        } else {
            groups = nodeGroupStorage.scan(key -> key.startsWith(prefix));
        }
        return groups.stream().filter(group -> group.getStatus() == NodegroupStatus.ACTIVE)
                .min(Comparator.comparing(Nodegroup::getCreatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Nodegroup::getNodegroupName));
    }

    List<Nodegroup> listNodeGroupsForCluster(String clusterKey, String accountId) {
        String prefix = clusterKey + "/";
        if (nodeGroupStorage instanceof AccountAwareStorageBackend<Nodegroup> aware) {
            return aware.scanAllAccountEntries(key -> key.startsWith(prefix)).stream()
                    .filter(entry -> accountId == null || accountId.equals(entry.accountId()))
                    .map(AccountAwareStorageBackend.AccountEntry::value).toList();
        }
        return nodeGroupStorage.scan(key -> key.startsWith(prefix));
    }

    /**
     * Gives clusters persisted before IRSA support an OIDC issuer and signing key. Without this,
     * a cluster restored from {@code eks-clusters.json} would report no
     * {@code identity.oidc.issuer}, and token minting and the JWKS routes would fail for it until
     * it was recreated.
     */
    private void backfillOidcIdentities() {
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : allClusterEntries()) {
            Cluster cluster = entry.value();
            // Runs at startup with no request context, and Cluster.accountId is @JsonIgnore so a
            // reloaded record carries none — the owning account comes from the storage key and is
            // passed explicitly, or the account-scoped put()/get() would resolve to the default
            // account and strand a cluster (and its signing key) owned by any other one.
            String accountId = entry.accountId();
            if (cluster.getAccountId() == null) {
                cluster.setAccountId(accountId);
            }

            if (cluster.getIdentity() != null && cluster.getIdentity().getOidc() != null
                    && cluster.getIdentity().getOidc().getIssuer() != null) {
                oidcService.ensureKeyForAccount(accountId, clusterKey(cluster),
                        cluster.getIdentity().getOidc().getIssuer());
                continue;
            }
            // The cluster's own region, from its ARN: the issuer must match the one create mints there.
            String issuer = oidcService.newIssuerUrl(regionResolver.regionOf(cluster.getArn()));
            cluster.setIdentity(new ClusterIdentity(new OidcIdentity(issuer)));
            oidcService.ensureKeyForAccount(accountId, clusterKey(cluster), issuer);
            putClusterForAccount(accountId, cluster);
            LOG.infov("Backfilled IRSA OIDC issuer for existing EKS cluster {0} in account {1}",
                    cluster.getName(), accountId);
        }
    }

    void putClusterForAccount(String accountId, Cluster cluster) {
        if (storage instanceof AccountAwareStorageBackend<Cluster> aware) {
            aware.putForAccount(accountId, clusterKey(cluster), cluster);
            return;
        }
        storage.put(clusterKey(cluster), cluster);
    }

    /**
     * Deletes {@code accountId}'s cluster {@code clusterName} found as
     * {@link #findAuthenticationCluster(String, String)} finds it: in the request's Region, or the
     * account's only cluster of that name.
     */
    void deleteClusterForAccount(String accountId, String clusterName) {
        String key = findAuthenticationCluster(accountId, clusterName).map(this::clusterKey)
                .orElse(requestClusterKey(clusterName));
        synchronized (capacityLock(accountId, key)) {
            deleteClusterForAccountHoldingCapacity(accountId, key, clusterName);
        }
    }

    private void deleteClusterForAccountHoldingCapacity(String accountId, String clusterKey, String clusterName) {
        Cluster cluster = findClusterForAccount(accountId, clusterKey).orElse(null);
        if (cluster != null) {
            if (cluster.getAccountId() == null) {
                cluster.setAccountId(accountId);
            }
            clustersBeingDeleted.add(cluster);
            cluster.setStatus(ClusterStatus.DELETING);
        }
        try {
            clearAppliedClusterUserData(cluster, clusterName);
            if (cluster != null) {
                deleteNodeGroupAutoScalingGroups(accountId, cluster);
            }
            if (cluster == null || cluster.getArn() == null) {
                String fallbackArn = AwsArnUtils.Arn.of("eks", regionOfKey(clusterKey), accountId,
                        "cluster/" + clusterName).toString();
                appliedClusterUserData.remove(fallbackArn);
            }
            synchronized (clustersBeingDeleted) {
                if (storage instanceof AccountAwareStorageBackend<Cluster> aware) {
                    aware.deleteForAccount(accountId, clusterKey);
                } else {
                    storage.delete(clusterKey);
                }
            }
            nodeGroupsAwaitingNodes.remove(capacityKey(accountId, clusterKey));
        } finally {
            if (cluster != null) {
                clustersBeingDeleted.remove(cluster);
            }
        }
    }

    private void clearAppliedClusterUserData(Cluster cluster, String fallbackName) {
        if (cluster != null) {
            if (cluster.getArn() != null) {
                appliedClusterUserData.remove(cluster.getArn());
            }
            if (cluster.getName() != null) {
                appliedClusterUserData.remove(cluster.getName());
            }
        }
        if (fallbackName != null) {
            appliedClusterUserData.remove(fallbackName);
        }
    }

    private SecurityGroup createClusterSecurityGroup(String region, String clusterName, String vpcId) {
        String suffix = randomHex(8);
        String groupName = "eks-cluster-sg-" + clusterName + "-" + suffix;
        SecurityGroup sg = ec2Service.createSecurityGroup(region, groupName, CLUSTER_SG_DESCRIPTION, vpcId);
        try {
            List<Tag> tags = List.of(
                    new Tag("Name", groupName),
                    new Tag(EksClusterManager.CLUSTER_OWNERSHIP_TAG_PREFIX + clusterName, "owned"),
                    new Tag("aws:eks:cluster-name", clusterName)
            );
            ec2Service.createSystemTags(region, List.of(sg.getGroupId()), tags);

            UserIdGroupPair selfPair = new UserIdGroupPair();
            selfPair.setGroupId(sg.getGroupId());

            IpPermission selfIngress = new IpPermission();
            selfIngress.setIpProtocol("-1");
            selfIngress.setUserIdGroupPairs(List.of(selfPair));
            ec2Service.authorizeSecurityGroupIngress(region, sg.getGroupId(), List.of(selfIngress));

            IpPermission selfEgress = new IpPermission();
            selfEgress.setIpProtocol("-1");
            selfEgress.setUserIdGroupPairs(List.of(selfPair));
            ec2Service.authorizeSecurityGroupEgress(region, sg.getGroupId(), List.of(selfEgress));

            return sg;
        } catch (RuntimeException e) {
            try {
                ec2Service.deleteSecurityGroup(region, sg.getGroupId());
            } catch (Exception cleanupEx) {
                LOG.warnv("Failed to clean up cluster security group {0} after configuration failure: {1}",
                        sg.getGroupId(), cleanupEx.getMessage());
            }
            throw e;
        }
    }

    /** Ends the cluster's node instance in EC2, which goes with the cluster: its stored copy and its volumes' attachments. */
    private void endClusterNodeInstance(Cluster cluster) {
        if (ec2Service == null || clusterManager == null) {
            return;
        }
        String region = resolveClusterRegion(cluster);
        ec2Service.endClusterNodeInstance(cluster.getAccountId(), region,
                clusterManager.deriveClusterNodeInstanceId(cluster, region, cluster.getAccountId()));
    }

    private void deleteClusterSecurityGroup(Cluster cluster) {
        if (ec2Service == null || cluster.getResourcesVpcConfig() == null) {
            return;
        }
        String sgId = cluster.getResourcesVpcConfig().getClusterSecurityGroupId();
        if (sgId == null || sgId.isBlank()) {
            return;
        }
        String region = resolveClusterRegion(cluster);
        try {
            ec2Service.deleteSecurityGroup(region, sgId);
        } catch (AwsException e) {
            if ("InvalidGroup.NotFound".equals(e.getErrorCode())) {
                LOG.debugv("Cluster security group {0} already gone, treating as deleted", sgId);
            } else {
                throw e;
            }
        }
    }

    void backfillClusterSecurityGroups() {
        if (ec2Service == null) {
            return;
        }
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : allClusterEntries()) {
            Cluster cluster = entry.value();
            String accountId = entry.accountId();
            if (cluster.getAccountId() == null) {
                cluster.setAccountId(accountId);
            }

            ResourcesVpcConfig vpcConfig = cluster.getResourcesVpcConfig();
            if (vpcConfig == null) {
                continue;
            }
            if (vpcConfig.getClusterSecurityGroupId() != null && !vpcConfig.getClusterSecurityGroupId().isBlank()) {
                continue;
            }
            if (vpcConfig.getVpcId() == null || vpcConfig.getVpcId().isBlank()) {
                continue;
            }

            try {
                RequestScopes.runAs(accountId, () -> {
                    String region = resolveClusterRegion(cluster);
                    SecurityGroup sg = createClusterSecurityGroup(region, cluster.getName(), vpcConfig.getVpcId());
                    vpcConfig.setClusterSecurityGroupId(sg.getGroupId());
                    putClusterForAccount(accountId, cluster);
                    LOG.infov("Backfilled cluster security group {0} for existing EKS cluster {1} in account {2}",
                            sg.getGroupId(), cluster.getName(), accountId);
                });
            } catch (Exception e) {
                LOG.warnv("Could not backfill cluster security group for existing EKS cluster {0} in account {1}: {2}",
                        cluster.getName(), accountId, e.getMessage());
            }
        }
    }

    void backfillLogging() {
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : allClusterEntries()) {
            Cluster cluster = entry.value();
            if (cluster.getLogging() != null) {
                continue;
            }
            String accountId = entry.accountId();
            if (cluster.getAccountId() == null) {
                cluster.setAccountId(accountId);
            }
            cluster.setLogging(defaultLogging());
            putClusterForAccount(accountId, cluster);
            LOG.infov("Backfilled default logging for existing EKS cluster {0} in account {1}",
                    cluster.getName(), accountId);
        }
    }

    private String resolveClusterRegion(Cluster cluster) {
        if (cluster.getArn() != null && !cluster.getArn().isBlank()) {
            try {
                return AwsArnUtils.parse(cluster.getArn()).region();
            } catch (IllegalArgumentException ignored) {
                // Not a valid ARN, fall back to configured region
            }
        }
        return config != null ? config.defaultRegion() : regionResolver.getRegion();
    }

    /**
     * The account-relative key a cluster is stored under, {@code <region>::<name>}. Cluster names are
     * unique only within a Region of an account (#7966), so the key carries the Region; node groups
     * and Fargate profiles are stored under it followed by {@code /<child name>}. Neither a Region
     * nor a cluster name holds a colon or a slash, so keys never run into one another.
     */
    static String clusterKey(String region, String clusterName) {
        return region + KEY_SEPARATOR + clusterName;
    }

    /** The key {@code cluster} is stored under, in the Region its ARN names. */
    String clusterKey(Cluster cluster) {
        return clusterKey(resolveClusterRegion(cluster), cluster.getName());
    }

    private String requestClusterKey(String clusterName) {
        return clusterKey(regionResolver.getRegion(), clusterName);
    }

    private static String regionOfKey(String clusterKey) {
        return clusterKey.substring(0, clusterKey.indexOf(KEY_SEPARATOR));
    }

    /**
     * The Region that qualifies a new cluster's Docker names, or null for the unqualified name. A
     * cluster in the default Region keeps the name it always had, so its container, volume and
     * {@code endpoint-mode=network} DNS name do not change, unless the request's account already has
     * a cluster of that name in another Region: that one may hold the unqualified name.
     */
    private String dockerNameRegion(String region, String name) {
        if (!region.equals(config.defaultRegion())) {
            return region;
        }
        String suffix = KEY_SEPARATOR + name;
        return storage.scan(key -> key.endsWith(suffix)).isEmpty() ? null : region;
    }

    /**
     * Moves records persisted before cluster names became Regional (#7966) from keys built on the
     * bare cluster name onto Region-qualified ones. The Region comes from each record's ARN, which
     * has always carried it. A cluster's OIDC signing key moves with it, so tokens it signed before
     * the upgrade still verify. Docker names are untouched: a migrated cluster has no
     * {@link Cluster#getDockerNameRegion()}, so it keeps its containers and volume.
     */
    private void migrateLegacyKeys() {
        migrateLegacyEntries(storage, this::clusterKey);
        migrateLegacyEntries(nodeGroupStorage, group -> group.getClusterName() == null ? null
                : nodeGroupKey(clusterKey(regionResolver.regionOf(group.getNodegroupArn()),
                        group.getClusterName()), group.getNodegroupName()));
        migrateLegacyEntries(fargateProfileStorage, profile -> profile.getClusterName() == null ? null
                : fargateProfileKey(clusterKey(regionResolver.regionOf(profile.getFargateProfileArn()),
                        profile.getClusterName()), profile.getFargateProfileName()));
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : allClusterEntries()) {
            Cluster cluster = entry.value();
            if (cluster.getName() != null && cluster.getIdentity() != null && cluster.getIdentity().getOidc() != null) {
                oidcService.migrateLegacyKey(entry.accountId(), cluster.getName(), clusterKey(cluster),
                        cluster.getIdentity().getOidc().getIssuer());
            }
        }
    }

    private <V> void migrateLegacyEntries(StorageBackend<String, V> store, Function<V, String> destinationKey) {
        if (!(store instanceof AccountAwareStorageBackend<V> aware)) {
            for (String key : new ArrayList<>(store.keys())) {
                if (key.contains(KEY_SEPARATOR)) {
                    continue;
                }
                store.get(key).ifPresent(value -> {
                    String destination = destinationKey.apply(value);
                    if (destination != null && !destination.equals(key)) {
                        if (store.get(destination).isEmpty()) {
                            store.put(destination, value);
                        }
                        store.delete(key);
                    }
                });
            }
            return;
        }
        aware.migrateLegacyEntriesInAllAccounts(key -> !key.contains(KEY_SEPARATOR), destinationKey);
    }

    private static String randomHex(int len) {
        byte[] bytes = new byte[(len + 1) / 2];
        ThreadLocalRandom.current().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes).substring(0, len);
    }

    @PreDestroy
    public void shutdown() {
        poller.shutdownNow();
        nodeRenewer.shutdownNow();
        nodeRenewals.shutdownNow();
        versionUpdates.shutdownNow();
        if (!config.services().eks().mock()) {
            boolean keepRunning = config.services().eks().keepRunningOnShutdown();
            for (Cluster cluster : allClusters()) {
                try {
                    if (keepRunning) {
                        clusterManager.detachCluster(cluster);
                    } else {
                        clusterManager.stopCluster(cluster);
                    }
                } catch (RuntimeException e) {
                    LOG.warnv("Could not clean up EKS cluster {0} during shutdown: {1}",
                            cluster.getName(), e.getMessage());
                }
            }
        }
    }

    public Cluster createCluster(CreateClusterRequest request) {
        return createCluster(request, null);
    }

    Cluster createCluster(CreateClusterRequest request, JsonNode rawRequest) {
        return createCluster(request, rawRequest, accessEntries == null ? null : accessEntries.requestPrincipal());
    }

    /**
     * As {@link #createCluster(CreateClusterRequest)}, for work that runs after the request that set it off, such as a
     * CloudFormation stack's: {@code creatorPrincipalArn} is the IAM user or role it acts for, the cluster's creator,
     * or null for another caller.
     */
    public Cluster createClusterFor(CreateClusterRequest request, String creatorPrincipalArn) {
        return createCluster(request, null, creatorPrincipalArn);
    }

    private Cluster createCluster(CreateClusterRequest request, JsonNode rawRequest, String creatorPrincipalArn) {
        String name = request.getName();
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterException", "Cluster name is required", 400);
        }
        // The AWS constraint on EKS cluster names. Enforcing it also guarantees no name can
        // contain the dot EksClusterManager uses to account-qualify Docker names, so a
        // default-account cluster name can never spell out another account's qualified name
        // and collide with its container or data volume.
        if (name.length() > 100 || !name.matches(CLUSTER_NAME_REGEX)) {
            throw new AwsException("InvalidParameterException",
                    "Value '" + name + "' at 'name' failed to satisfy constraint: Member must "
                            + "satisfy regular expression pattern: ^" + CLUSTER_NAME_REGEX + "$",
                    400);
        }
        String token = request.getClientRequestToken();
        if (token == null) {
            return createClusterWithNameReservation(request, name, null, creatorPrincipalArn);
        }
        JsonNode requestSnapshot = MAPPER.valueToTree(request);
        if (rawRequest != null) {
            includeUnmodeledRequestFields(requestSnapshot, rawRequest);
        }
        String tokenKey = regionResolver.getAccountId() + "/" + regionResolver.getRegion() + "/" + token;
        ClusterCreateClaim claim = new ClusterCreateClaim(requestSnapshot, new CompletableFuture<>());
        ClusterCreateClaim pending = pendingClusterCreates.putIfAbsent(tokenKey, claim);
        if (pending != null) {
            requireMatchingClusterRequest(pending.request(), requestSnapshot);
            try {
                return pending.result().join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException cause) {
                    throw cause;
                }
                if (e.getCause() instanceof Error cause) {
                    throw cause;
                }
                throw e;
            }
        }
        try {
            Optional<Cluster> existing = storage.scan(key -> key.startsWith(regionResolver.getRegion() + KEY_SEPARATOR))
                    .stream().filter(cluster -> token.equals(cluster.getClientRequestToken())).findFirst();
            Cluster cluster;
            if (existing.isPresent()) {
                cluster = existing.get();
                requireMatchingClusterRequest(cluster.getCreateRequest(), requestSnapshot);
            } else {
                cluster = createClusterWithNameReservation(request, name, requestSnapshot, creatorPrincipalArn);
            }
            claim.result().complete(cluster);
            return cluster;
        } catch (RuntimeException | Error e) {
            claim.result().completeExceptionally(e);
            throw e;
        } finally {
            pendingClusterCreates.remove(tokenKey, claim);
        }
    }

    private static void includeUnmodeledRequestFields(JsonNode bound, JsonNode raw) {
        if (!(bound instanceof ObjectNode object) || !raw.isObject()) {
            return;
        }
        raw.properties().iterator().forEachRemaining(field -> {
            JsonNode value = object.get(field.getKey());
            if (value == null || (value.isNull() && !field.getValue().isNull())) {
                object.set(field.getKey(), field.getValue().deepCopy());
            } else {
                includeUnmodeledRequestFields(value, field.getValue());
            }
        });
    }

    private static void requireMatchingClusterRequest(JsonNode original, JsonNode retry) {
        if (!retry.equals(original)) {
            throw new AwsException("InvalidParameterException",
                    EksAddonService.TOKEN_REUSED, 400);
        }
    }

    private Cluster createClusterWithNameReservation(CreateClusterRequest request, String name,
                                                     JsonNode requestSnapshot, String creatorPrincipalArn) {
        // Cluster names are unique only within a Region of an account (#7966). The key stays reserved
        // until the cluster is stored, so a concurrent create of the same name is refused, not let
        // through to overwrite this one.
        String reservation = regionResolver.getAccountId() + "/" + requestClusterKey(name);
        if (!clustersBeingCreated.add(reservation)) {
            throw new AwsException("ResourceInUseException", "Cluster already exists: " + name, 409);
        }
        try {
            if (storage.get(requestClusterKey(name)).isPresent()) {
                throw new AwsException("ResourceInUseException",
                        "Cluster already exists: " + name, 409);
            }
            return createReservedCluster(request, name, requestSnapshot, creatorPrincipalArn);
        } finally {
            clustersBeingCreated.remove(reservation);
        }
    }

    /**
     * Refuses the EKS Auto Mode configurations AWS refuses, with its errors. Its compute, block storage
     * and load balancing capabilities "must all be enabled or disabled in the same request", and node
     * pools launch their nodes with the node role, so a compute configuration naming pools names it.
     */
    private static void validateAutoMode(ComputeConfig compute, StorageConfig storage,
                                         KubernetesNetworkConfig network) {
        requireCapabilitiesTogether(compute, storage, elasticLoadBalancing(network));
        requireNodePoolsWithRole(compute);
    }

    /** The compute, block storage and load balancing capabilities are on together or off together. */
    private static void requireCapabilitiesTogether(ComputeConfig compute, StorageConfig storage,
                                                    ElasticLoadBalancing loadBalancing) {
        boolean computeEnabled = compute != null && Boolean.TRUE.equals(compute.enabled());
        boolean blockStorageEnabled = StorageConfig.blockStorageOn(storage);
        boolean loadBalancingEnabled = ElasticLoadBalancing.loadBalancingOn(loadBalancing);
        if (computeEnabled != blockStorageEnabled || computeEnabled != loadBalancingEnabled) {
            throw new AwsException("InvalidParameterException", "For EKS Auto Mode, please ensure that all "
                    + "required configs, including computeConfig, kubernetesNetworkConfig, and blockStorage are "
                    + "all either fully enabled or fully disabled.", 400);
        }
    }

    /** Node pools launch their nodes with the node role, so a compute configuration naming pools names it. */
    private static void requireNodePoolsWithRole(ComputeConfig compute) {
        if (compute == null) {
            return;
        }
        if (compute.nodePools() != null && compute.nodePools().stream().anyMatch(Objects::isNull)) {
            throw new AwsException("InvalidParameterException", "nodePools must not contain null", 400);
        }
        boolean hasNodePools = compute.nodePools() != null && !compute.nodePools().isEmpty();
        boolean hasNodeRole = compute.nodeRoleArn() != null && !compute.nodeRoleArn().isEmpty();
        if (hasNodePools && !hasNodeRole) {
            throw new AwsException("InvalidParameterException",
                    "When Compute Config nodeRoleArn is null or empty, nodePool list cannot be populated", 400);
        }
        if (hasNodeRole && !hasNodePools) {
            throw new AwsException("InvalidParameterException",
                    "When Compute Config nodeRoleArn is not null or empty, nodePool value(s) must be provided.", 400);
        }
    }

    private Cluster createReservedCluster(CreateClusterRequest request, String name, JsonNode requestSnapshot,
                                          String creatorPrincipalArn) {
        AccessConfig requestedAccess = request.getAccessConfig();
        String authenticationMode = requestedAccess == null || requestedAccess.authenticationMode() == null
                ? "CONFIG_MAP" : requestedAccess.authenticationMode();
        if (!AUTHENTICATION_MODE_RANK.containsKey(authenticationMode)) {
            throw new AwsException("InvalidParameterException", "Invalid authenticationMode", 400);
        }
        validateAutoMode(request.getComputeConfig(), request.getStorageConfig(), request.getKubernetesNetworkConfig());
        UpgradePolicy requestedPolicy = request.getUpgradePolicy();
        UpgradePolicy upgradePolicy = requestedPolicy == null || requestedPolicy.supportType() == null
                ? UpgradePolicy.DEFAULT : new UpgradePolicy(requireSupportType(requestedPolicy.supportType()));
        AccessConfig accessConfig = new AccessConfig(authenticationMode,
                requestedAccess == null || requestedAccess.bootstrapClusterCreatorAdminPermissions() == null
                        || requestedAccess.bootstrapClusterCreatorAdminPermissions());
        String region = regionResolver.getRegion();
        String resolvedVpcId = validateSubnetsAndResolveVpcId(region, request.getResourcesVpcConfig());
        String accountId = regionResolver.getAccountId();
        String arn = AwsArnUtils.Arn.of("eks", region, accountId, "cluster/" + name).toString();

        Cluster cluster = new Cluster();
        cluster.setName(name);
        cluster.setClientRequestToken(request.getClientRequestToken());
        cluster.setCreateRequest(requestSnapshot);
        cluster.setAccessConfig(accessConfig);
        cluster.setCreatorPrincipalArn(creatorPrincipalArn);
        // The ID EKS stores with the creator's entry, read now: the principal IAM has under the ARN later may be
        // another one, created again under the same name.
        cluster.setCreatorPrincipalId(accessEntries == null ? null
                : accessEntries.principalId(creatorPrincipalArn).orElse(null));
        cluster.setComputeConfig(request.getComputeConfig());
        cluster.setCreatedWithAutoModeCompute(EksClusterManager.computeOn(cluster));
        cluster.setStorageConfig(request.getStorageConfig());
        cluster.setUpgradePolicy(upgradePolicy);
        cluster.setDeletionProtection(Boolean.TRUE.equals(request.getDeletionProtection()));
        cluster.setArn(arn);
        cluster.setAccountId(accountId);
        cluster.setCreatedAt(Instant.now());
        cluster.setDockerNameRegion(dockerNameRegion(region, name));

        if (request.getVersion() != null && !request.getVersion().isBlank()) {
            String requestedVersion = request.getVersion().trim();
            Matcher matcher = K8S_VERSION_PATTERN.matcher(requestedVersion);
            if (!matcher.matches()) {
                throw new AwsException("InvalidParameterException",
                        "The specified parameter version is not valid: " + requestedVersion, 400);
            }
            int minor = Integer.parseInt(matcher.group(1));
            if (minor < MIN_SUPPORTED_K8S_MINOR) {
                throw new AwsException("InvalidParameterException",
                        "Unsupported Kubernetes version '" + requestedVersion + "'. Supported versions are 1."
                                + MIN_SUPPORTED_K8S_MINOR + " and above.", 400);
            }
            cluster.setVersion(requestedVersion);
            cluster.setExplicitVersion(true);
        } else {
            cluster.setVersion(DEFAULT_K8S_VERSION);
            cluster.setExplicitVersion(false);
        }
        if (UpgradePolicy.STANDARD.equals(upgradePolicy.supportType()) && !inStandardSupport(cluster)) {
            throw new AwsException("InvalidParameterException", "The requested Kubernetes version \""
                    + cluster.getVersion() + "\" is only supported under extended support. Please change the "
                    + "supportType to extended support to create the cluster.", 400);
        }

        cluster.setRoleArn(request.getRoleArn());

        List<String> clusterArgs;
        try {
            clusterArgs = EksClusterArgs.parseAndValidateClusterArgs(request.getTags(), name);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", e.getMessage(), 400);
        }
        if (!clusterArgs.isEmpty()) {
            cluster.setClusterArgs(clusterArgs);
        }
        cluster.setTags(request.getTags() != null ? ReservedTags.stripReservedTags(request.getTags()) : new HashMap<>());

        // The checks below run before the cluster security group is created, so a request they refuse
        // leaves no group behind for a stack's VPC rollback to trip over.
        String ipFamily = resolveIpFamily(request.getKubernetesNetworkConfig());
        ResourcesVpcConfig vpcConfig = buildVpcConfigResponse(request.getResourcesVpcConfig(), resolvedVpcId, ipFamily);
        String vpcCidr = resolveClusterVpcCidr(region, vpcConfig.getVpcId());
        KubernetesNetworkConfig networkConfig = buildNetworkConfig(request.getKubernetesNetworkConfig(), vpcCidr);
        Logging logging = buildLogging(request.getLogging());
        List<EncryptionConfig> encryptionConfig = buildEncryptionConfig(request.getEncryptionConfig());
        SecurityGroup clusterSg = null;
        if (ec2Service != null && !vpcConfig.getVpcId().isBlank()) {
            try {
                clusterSg = createClusterSecurityGroup(region, name, vpcConfig.getVpcId());
                vpcConfig.setClusterSecurityGroupId(clusterSg.getGroupId());
            } catch (AwsException e) {
                if ("InvalidVpcID.NotFound".equals(e.getErrorCode())) {
                    throw new AwsException("InvalidParameterException",
                            "VPC '" + vpcConfig.getVpcId() + "' does not exist", 400);
                }
                throw e;
            }
        }
        cluster.setResourcesVpcConfig(vpcConfig);
        cluster.setKubernetesNetworkConfig(networkConfig);
        cluster.setPodCidr(EksClusterManager.DEFAULT_POD_CIDR);
        cluster.setLogging(logging);
        cluster.setEncryptionConfig(encryptionConfig);
        cluster.setStatus(ClusterStatus.CREATING);
        cluster.setPlatformVersion("eks.1");
        cluster.setCertificateAuthority(new CertificateAuthority(""));

        boolean madeNodeEntry = false;
        try {
            String issuer = oidcService.newIssuerUrl(region);
            cluster.setIdentity(new ClusterIdentity(new OidcIdentity(issuer)));
            oidcService.ensureKey(clusterKey(region, name), issuer);

            if (config.services().eks().mock()) {
                markMetadataOnlyActive(cluster);
            } else {
                try {
                    if (!clusterManager.tryStartCluster(cluster)) {
                        // No Docker daemon: the k3s control plane cannot run, but the cluster record is
                        // metadata that stands on its own. FAILED is reserved for provisioning errors
                        // AWS would also report, and would strand every IaC apply that polls for ACTIVE.
                        markMetadataOnlyActive(cluster);
                    }
                } catch (Exception e) {
                    LOG.errorv("Failed to start k3s container for cluster {0}: {1}", name, e.getMessage());
                    cluster.setStatus(ClusterStatus.FAILED);
                }
            }

            // The entries and the cluster appear together, under the lock a delete removes entries under, so no
            // reader sees an Auto Mode cluster without its node's entry, nor a cluster without its creator's.
            synchronized (clustersBeingDeleted) {
                madeNodeEntry = true;
                makeAutoModeNodeEntry(cluster);
                makeCreatorEntry(cluster);
                storage.put(clusterKey(region, name), cluster);
            }
        } catch (RuntimeException e) {
            if (madeNodeEntry) {
                // A create that failed once it began making the node's entry leaves none behind; the cluster is new.
                // A cleanup that fails too is logged, so the security group still goes and the create's error stays.
                try {
                    accessEntries.deleteClusterEntries(cluster);
                } catch (RuntimeException cleanupEx) {
                    LOG.warnv("Failed to clean up the access entries of cluster {0} after its creation failed: {1}",
                            name, cleanupEx.getMessage());
                }
            }
            if (clusterSg != null) {
                try {
                    ec2Service.deleteSecurityGroup(region, clusterSg.getGroupId());
                } catch (Exception cleanupEx) {
                    LOG.warnv("Failed to clean up cluster security group {0} after cluster creation failure: {1}",
                            clusterSg.getGroupId(), cleanupEx.getMessage());
                }
            }
            throw e;
        }

        return cluster;
    }

    /**
     * Marks a cluster ACTIVE with no Kubernetes API server behind it, the shape used by mock mode
     * and by a Floci that cannot reach a Docker daemon. Every EKS API Floci implements is control
     * plane (clusters, nodegroups, Fargate profiles, tags) and keeps working; the empty
     * certificateAuthority is what tells a caller no real cluster is listening on the endpoint.
     */
    private void markMetadataOnlyActive(Cluster cluster) {
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setEndpoint("https://localhost:" + config.services().eks().apiServerBasePort());
    }

    /**
     * {@code accountId}'s cluster {@code name} in {@code region}, for callers that act outside the
     * account's request context, such as the k3s API server calling Floci's webhooks.
     */
    public Optional<Cluster> findAuthenticationCluster(String accountId, String region, String name) {
        return findClusterForAccount(accountId, clusterKey(region, name));
    }

    /**
     * {@code accountId}'s cluster {@code name} for a caller that does not name its Region: the one in
     * the request's Region, or else the account's only cluster of that name. Empty when the name is
     * in several Regions and none is the request's, since the caller cannot be told which it meant.
     */
    public Optional<Cluster> findAuthenticationCluster(String accountId, String name) {
        Optional<Cluster> inRequestRegion = findClusterForAccount(accountId, requestClusterKey(name));
        if (inRequestRegion.isPresent()) {
            return inRequestRegion;
        }
        String suffix = KEY_SEPARATOR + name;
        List<Cluster> named = storage instanceof AccountAwareStorageBackend<Cluster> aware
                ? aware.scanForAccount(accountId, key -> key.endsWith(suffix))
                : storage.scan(key -> key.endsWith(suffix));
        return named.size() == 1 ? Optional.of(named.getFirst()) : Optional.empty();
    }

    /**
     * {@code accountId}'s cluster {@code name} that was created before cluster names became Regional,
     * for a route such a cluster registered without a Region in it. Names were unique within an
     * account then, and a later cluster sharing the name is always Region-qualified in Docker, so at
     * most one cluster of the name has no {@link Cluster#getDockerNameRegion()}: the one that
     * registered the route. Preferring the request's Region instead could pick a newer same-named
     * cluster in the default Region.
     */
    public Optional<Cluster> findPreRegionalCluster(String accountId, String name) {
        String suffix = KEY_SEPARATOR + name;
        List<Cluster> unqualified = (storage instanceof AccountAwareStorageBackend<Cluster> aware
                ? aware.scanForAccount(accountId, key -> key.endsWith(suffix))
                : storage.scan(key -> key.endsWith(suffix))).stream()
                .filter(cluster -> cluster.getDockerNameRegion() == null)
                .toList();
        return unqualified.size() == 1 ? Optional.of(unqualified.getFirst()) : Optional.empty();
    }

    /**
     * The cluster a {@code _floci/eks/clusters/<name>/...} route names. Those routes are often called
     * unsigned, so a {@code region} the route carries wins; without one the request's Region is tried
     * first and then the account's only cluster of that name, as
     * {@link #findAuthenticationCluster(String, String)} does.
     */
    public Cluster findClusterForFlociRoute(String name, String region) {
        String accountId = regionResolver.getAccountId();
        return (region == null || region.isBlank()
                ? findAuthenticationCluster(accountId, name)
                : findAuthenticationCluster(accountId, region, name))
                .orElseThrow(() -> clusterNotFound(name));
    }

    /** The Region of {@code cluster}, from its ARN. */
    public String clusterRegion(Cluster cluster) {
        return resolveClusterRegion(cluster);
    }

    private Optional<Cluster> findClusterForAccount(String accountId, String clusterKey) {
        return storage instanceof AccountAwareStorageBackend<Cluster> aware && accountId != null
                ? aware.getForAccount(accountId, clusterKey) : storage.get(clusterKey);
    }

    /**
     * The ARN of what an EKS route names in the caller's account, looked up as its handler looks it up: the
     * cluster {@code clusterName} when {@code collection} is null, or else the node group, Fargate profile,
     * add-on, access entry or Pod Identity association {@code name} in that cluster, by the route's
     * collection segment, or for the update {@code name} the add-on it was made to. Empty when there is none,
     * or the handler would refuse the lookup. Deleted add-ons and Fargate profiles retain their ARN for scoped IAM deletion waiters.
     */
    public Optional<String> findResourceArn(String clusterName, String collection, String name) {
        Optional<Cluster> cluster = storage.get(requestClusterKey(clusterName));
        if (cluster.isEmpty() || collection == null) {
            return cluster.map(Cluster::getArn);
        }
        try {
            return Optional.ofNullable(switch (collection) {
                case "node-groups" -> describeNodeGroup(clusterName, name).getNodegroupArn();
                case "fargate-profiles" -> fargateAuthorizationArn(cluster.get(), name).orElse(null);
                case "addons" -> addons.authorizationArn(cluster.get(), name).orElse(null);
                case "access-entries" -> accessEntries.describe(cluster.get(), name).accessEntryArn();
                case "pod-identity-associations" -> podIdentityAssociations.describe(cluster.get(), name).associationArn();
                case "updates" -> {
                    String addon = addons.updateAddonName(cluster.get(), name);
                    yield addon == null ? null : addons.describe(cluster.get(), addon).addonArn();
                }
                default -> null;
            });
        } catch (AwsException expected) {
            // The handler answers this lookup with the same error, so the route names no resource to act on.
            return Optional.empty();
        }
    }

    static final List<String> DEFAULT_PUBLIC_ACCESS_CIDRS = List.of("0.0.0.0/0");
    /** EKS's default for an IPv6 cluster: {@code 0.0.0.0/0} "and additionally {@code ::/0}" (API reference). */
    static final List<String> DEFAULT_IPV6_PUBLIC_ACCESS_CIDRS = List.of("0.0.0.0/0", "::/0");

    /** EKS's default {@code publicAccessCidrs} for a cluster of {@code ipFamily}: every address of its families. */
    static List<String> defaultPublicAccessCidrs(String ipFamily) {
        return "ipv6".equals(ipFamily) ? DEFAULT_IPV6_PUBLIC_ACCESS_CIDRS : DEFAULT_PUBLIC_ACCESS_CIDRS;
    }

    /** As {@link #defaultPublicAccessCidrs(String)}, for a stored cluster's {@code ipFamily}. */
    public static List<String> defaultPublicAccessCidrs(Cluster cluster) {
        KubernetesNetworkConfig network = cluster == null ? null : cluster.getKubernetesNetworkConfig();
        return defaultPublicAccessCidrs(network == null ? null : network.getIpFamily());
    }

    private static final Map<String, Integer> AUTHENTICATION_MODE_RANK =
            Map.of("CONFIG_MAP", 0, "API_AND_CONFIG_MAP", 1, "API", 2);

    /**
     * UpdateClusterConfig for {@code resourcesVpcConfig} endpoint access, {@code logging},
     * {@code accessConfig.authenticationMode} and {@code upgradePolicy}. AWS accepts more members and lets the subnets
     * and security groups change; floci applies these four families and refuses a different subnet or security group
     * list.
     * Each family the request names is stored as its own {@link Update} and all are returned in order. The
     * REST endpoint refuses a request naming more than one family, as EKS does, so it returns the only one. The
     * request is kept with the first update, and a repeat of its {@code clientRequestToken} returns that update.
     * The cluster is written through the delete-safe writer, so a concurrent delete is not undone.
     */
    public synchronized List<Update> updateClusterConfig(String name, UpdateClusterConfigRequest request) {
        Cluster cluster = requireClusterInRequestRegion(name);
        EksAddonService.requireActiveCluster(cluster);
        if (request == null || (request.resourcesVpcConfig() == null && request.logging() == null
                && request.accessConfig() == null && request.upgradePolicy() == null && !request.changesAutoMode()
                && request.deletionProtection() == null)) {
            throw new AwsException("InvalidParameterException", "UpdateClusterConfig supports resourcesVpcConfig, "
                    + "logging, accessConfig, upgradePolicy, deletionProtection and the EKS Auto Mode configuration only", 400);
        }
        Optional<Update> replayed = replayedUpdate(request.clientRequestToken(),
                token -> addons.findConfigUpdateByToken(cluster, token),
                previous -> updateParametersMatch(previous.request(), request));
        if (replayed.isPresent()) {
            // A retry of a request that makes the node's entry finishes it, should the first attempt not have;
            // a retry of any other update leaves the entries as they are.
            if (request.changesAutoMode() || (request.accessConfig() != null
                    && request.accessConfig().authenticationMode() != null)) {
                ensureAutoModeNodeEntry(cluster);
            }
            return List.of(replayed.get());
        }
        // Validated whole before anything is written, so a refused request changes nothing.
        ResourcesVpcConfig vpc = cluster.getResourcesVpcConfig();
        ResourcesVpcConfig requestedVpc = request.resourcesVpcConfig();
        Boolean storedPublic = vpc == null || vpc.getEndpointPublicAccess() == null ? Boolean.TRUE : vpc.getEndpointPublicAccess();
        Boolean storedPrivate = vpc == null || vpc.getEndpointPrivateAccess() == null ? Boolean.FALSE : vpc.getEndpointPrivateAccess();
        List<String> storedCidrs = vpc == null || vpc.getPublicAccessCidrs() == null
                ? defaultPublicAccessCidrs(cluster) : vpc.getPublicAccessCidrs();
        Boolean publicAccess = storedPublic;
        Boolean privateAccess = storedPrivate;
        List<String> cidrs = storedCidrs;
        String egressMode = requestedVpc == null ? null : requireEgressMode(requestedVpc.getControlPlaneEgressMode());
        boolean vpcChanged = requestedVpc != null && requireVpcResourcesChange(requestedVpc, vpc);
        // A resourcesVpcConfig naming none of the VPC resources or the egress mode is about endpoints.
        boolean endpointRequested = requestedVpc != null && (requestedVpc.getEndpointPublicAccess() != null
                || requestedVpc.getEndpointPrivateAccess() != null || requestedVpc.getPublicAccessCidrs() != null
                || (requestedVpc.getSubnetIds() == null && requestedVpc.getSecurityGroupIds() == null
                        && egressMode == null));
        if (requestedVpc != null) {
            if (egressMode != null && "AWS_MANAGED".equals(egressMode)
                    && vpc != null && "CUSTOMER_ROUTED".equals(vpc.getControlPlaneEgressMode())) {
                throw new AwsException("InvalidParameterException", "controlPlaneEgressMode cannot be changed back to "
                        + "AWS_MANAGED once the cluster is set to CUSTOMER_ROUTED", 400);
            }
            if (Stream.of(endpointRequested, vpcChanged, egressMode != null).filter(b -> b).count() > 1) {
                throw new AwsException("InvalidParameterException", "Only one type of update can be allowed.", 400);
            }
            publicAccess = requestedVpc.getEndpointPublicAccess() != null
                    ? requestedVpc.getEndpointPublicAccess() : publicAccess;
            privateAccess = requestedVpc.getEndpointPrivateAccess() != null
                    ? requestedVpc.getEndpointPrivateAccess() : privateAccess;
            // The stored cluster's ipFamily, as CreateCluster checks the same list against the requested one.
            KubernetesNetworkConfig stored = cluster.getKubernetesNetworkConfig();
            requireValidPublicAccessCidrs(requestedVpc.getPublicAccessCidrs(),
                    stored == null || stored.getIpFamily() == null ? "ipv4" : stored.getIpFamily());
            cidrs = requestedVpc.getPublicAccessCidrs() != null ? requestedVpc.getPublicAccessCidrs() : cidrs;
            if (endpointRequested) {
                requireEndpointChange(vpc != null, storedPublic, storedPrivate, storedCidrs, publicAccess, privateAccess, cidrs);
            }
        }
        Boolean requestedProtection = request.deletionProtection();
        if (requestedProtection != null && requestedProtection == cluster.isDeletionProtection()) {
            throw new AwsException("InvalidParameterException",
                    "No changes needed for the deletionProtection provided", 400);
        }
        Logging logging = request.logging() == null || request.logging().getClusterLogging() == null
                ? null : buildLogging(mergedLogging(cluster.getLogging(), request.logging()));
        if (logging != null && enabledLogTypes(logging).equals(enabledLogTypes(cluster.getLogging()))) {
            throw new AwsException("InvalidParameterException", "No changes needed for the logging config provided", 400);
        }
        String mode = cluster.getAccessConfig() == null || cluster.getAccessConfig().authenticationMode() == null
                ? "CONFIG_MAP" : cluster.getAccessConfig().authenticationMode();
        String requestedMode = request.accessConfig() == null ? null : request.accessConfig().authenticationMode();
        if (requestedMode != null) {
            requireForwardAuthenticationMode(mode, requestedMode);
        }
        String requestedSupportType = request.upgradePolicy() == null || request.upgradePolicy().supportType() == null
                ? null : requireSupportType(request.upgradePolicy().supportType());
        // Extended support can be turned on at any time, and off only while the version is in standard support.
        if (UpgradePolicy.STANDARD.equals(requestedSupportType) && !inStandardSupport(cluster)) {
            throw new AwsException("InvalidParameterException", "The Kubernetes version \"" + cluster.getVersion()
                    + "\" is not in standard support. Please update the cluster to a version in standard support to "
                    + "change the supportType", 400);
        }
        AutoMode nextAutoMode = request.changesAutoMode() ? requireAutoModeChange(cluster, request) : null;
        // Read before the write below, which may change this very object.
        boolean blockStorageWasOn = StorageConfig.blockStorageOn(cluster.getStorageConfig());
        // Read inside the write below, from the copy it replaces, so a concurrent update can't hide a change.
        boolean[] computeWasOn = new boolean[1];
        boolean loadBalancingWasOn = ElasticLoadBalancing.loadBalancingOn(
                elasticLoadBalancing(cluster.getKubernetesNetworkConfig()));

        if (requestedMode != null && "CONFIG_MAP".equals(mode)) {
            // Moving off CONFIG_MAP turns access entries on, which gives the cluster's creator its entry, as the user
            // guide says ("only the access entry for the original cluster creator is automatically created upon
            // enabling access entries"). A later move, from API_AND_CONFIG_MAP to API, makes none: an entry removed
            // then stays removed. Made before the mode is saved, so a failed write leaves the cluster on CONFIG_MAP
            // for the same request to make it again; once saved, nothing makes it twice.
            Cluster enabling = cluster.copy();
            enabling.setAccessConfig(new AccessConfig(requestedMode, cluster.getAccessConfig() == null
                    ? null : cluster.getAccessConfig().bootstrapClusterCreatorAdminPermissions()));
            ensureCreatorEntry(enabling);
        }
        Boolean finalPublicAccess = publicAccess;
        Boolean finalPrivateAccess = privateAccess;
        List<String> finalCidrs = cidrs;
        List<Update> updates = new ArrayList<>();
        String accountId = regionResolver.getAccountId();
        boolean[] saved = {false};
        Cluster[] savedCluster = {null};
        saveClusterIfNotDeleting(accountId, clusterKey(cluster), current -> {
            saved[0] = true;
            computeWasOn[0] = EksClusterManager.computeOn(current);
            savedCluster[0] = current;
            ResourcesVpcConfig currentVpc = current.getResourcesVpcConfig();
            if (vpcChanged && currentVpc != null) {
                List<UpdateParam> params = new ArrayList<>();
                if (requestedVpc.getSubnetIds() != null) {
                    currentVpc.setSubnetIds(requestedVpc.getSubnetIds());
                    params.add(new UpdateParam("Subnets", json(requestedVpc.getSubnetIds())));
                }
                if (requestedVpc.getSecurityGroupIds() != null) {
                    currentVpc.setSecurityGroupIds(requestedVpc.getSecurityGroupIds());
                    params.add(new UpdateParam("SecurityGroups", json(requestedVpc.getSecurityGroupIds())));
                }
                updates.add(addons.recordUpdate(current, "VpcConfigUpdate", params, null,
                        updates.isEmpty() ? request : null));
            }
            if (egressMode != null && currentVpc != null) {
                currentVpc.setControlPlaneEgressMode(egressMode);
                updates.add(addons.recordUpdate(current, "ControlPlaneEgressUpdate",
                        List.of(new UpdateParam("ControlPlaneEgressMode", egressMode)), null,
                        updates.isEmpty() ? request : null));
            }
            if (requestedProtection != null) {
                current.setDeletionProtection(requestedProtection);
                updates.add(addons.recordUpdate(current, "DeletionProtectionUpdate",
                        List.of(new UpdateParam("DeletionProtection", String.valueOf(requestedProtection))), null,
                        updates.isEmpty() ? request : null));
            }
            if (endpointRequested && currentVpc != null) {
                currentVpc.setEndpointPublicAccess(finalPublicAccess);
                currentVpc.setEndpointPrivateAccess(finalPrivateAccess);
                currentVpc.setPublicAccessCidrs(finalCidrs);
                List<UpdateParam> params = new ArrayList<>();
                params.add(new UpdateParam("EndpointPublicAccess", String.valueOf(finalPublicAccess)));
                params.add(new UpdateParam("EndpointPrivateAccess", String.valueOf(finalPrivateAccess)));
                if (requestedVpc.getPublicAccessCidrs() != null) {
                    params.add(new UpdateParam("PublicAccessCidrs", json(finalCidrs)));
                }
                updates.add(addons.recordUpdate(current, "EndpointAccessUpdate", params, null, updates.isEmpty() ? request : null));
            }
            if (logging != null) {
                current.setLogging(logging);
                updates.add(addons.recordUpdate(current, "LoggingUpdate",
                        List.of(new UpdateParam("ClusterLogging", json(logging))), null,
                        updates.isEmpty() ? request : null));
            }
            if (requestedMode != null) {
                current.setAccessConfig(new AccessConfig(requestedMode,
                        current.getAccessConfig() == null ? null : current.getAccessConfig().bootstrapClusterCreatorAdminPermissions()));
                updates.add(addons.recordUpdate(current, "AccessConfigUpdate",
                        List.of(new UpdateParam("AuthenticationMode", requestedMode)), null,
                        updates.isEmpty() ? request : null));
            }
            if (requestedSupportType != null) {
                UpgradePolicy policy = new UpgradePolicy(requestedSupportType);
                current.setUpgradePolicy(policy);
                updates.add(addons.recordUpdate(current, "UpgradePolicyUpdate",
                        List.of(new UpdateParam("UpgradePolicy", json(policy))), null,
                        updates.isEmpty() ? request : null));
            }
            if (nextAutoMode != null) {
                updates.add(addons.recordUpdate(current, "AutoModeUpdate", applyAutoMode(current, nextAutoMode, request), null,
                        updates.isEmpty() ? request : null));
            }
        });
        if (!saved[0]) {
            throw clusterNotFound(name);
        }
        if (updates.isEmpty()) {
            throw new AwsException("InvalidParameterException", "UpdateClusterConfig supports resourcesVpcConfig, "
                    + "deletionProtection, logging, accessConfig.authenticationMode, upgradePolicy.supportType and the EKS Auto Mode "
                    + "configuration only", 400);
        }
        if (endpointRequested && !config.services().eks().mock() && clusterManager != null) {
            // An endpoint update changes the access (requireEndpointChange): its node answers the private endpoint, or
            // stops, its name resolves, or no longer, and port 443 serves the public endpoint to whom it allows.
            clusterManager.endpointAccessChanged(savedCluster[0], !finalPrivateAccess.equals(storedPrivate));
        }
        if (nextAutoMode != null && StorageConfig.blockStorageOn(nextAutoMode.storage()) != blockStorageWasOn
                && !config.services().eks().mock() && clusterManager != null && cluster.getContainerId() != null) {
            // The running node gets the block storage provisioner, or loses it, as it would when it next starts.
            Cluster updated = requireClusterInRequestRegion(name);
            clusterManager.applyBlockStorage(cluster.getContainerId(), updated);
            clusterManager.blockStorageDriverChanged(updated);
        }
        if (nextAutoMode != null && ElasticLoadBalancing.loadBalancingOn(nextAutoMode.loadBalancing()) != loadBalancingWasOn
                && !config.services().eks().mock() && clusterManager != null && cluster.getContainerId() != null) {
            replaceNodeForServiceLb(requireClusterInRequestRegion(name));
        }
        if (nextAutoMode != null && !config.services().eks().mock() && clusterManager != null) {
            // The node pools the update names, or none once compute is off, as Auto Mode keeps them. A node replaced
            // above got them as it started; this one, or the replacement, gets the same again.
            Cluster updated = requireClusterInRequestRegion(name);
            if (updated.getContainerId() != null) {
                clusterManager.applyCompute(updated.getContainerId(), updated);
                // Auto Mode's nodes may now run the pods the node ran, or no longer.
                clusterManager.applyControlPlaneTaint(updated, updated.getContainerId());
            }
            if (nextAutoMode.computeOn() && !computeWasOn[0]) {
                // Auto Mode runs the EKS Pod Identity Agent built in: a node standing for its nodes answers on its address.
                clusterManager.autoModeComputeTurnedOn(updated);
            }
        }
        if ((nextAutoMode != null && nextAutoMode.computeOn()) || requestedMode != null) {
            // Turning compute on, or moving off CONFIG_MAP while it is on, gives the node role its entry.
            ensureAutoModeNodeEntry(requireClusterInRequestRegion(name));
        }
        LOG.infov("Updated the configuration of EKS cluster {0}: {1}", cluster.getName(),
                updates.stream().map(Update::type).toList());
        return updates;
    }

    /**
     * UpdateClusterVersion: moves the control plane one minor version up. Answers with the update {@code InProgress}
     * and the cluster {@code UPDATING}, as EKS does; the node is then replaced on its data volume in the background,
     * and the readiness poller ends the update once the new API server answers. A cluster with no node, in mock mode or
     * without a Docker daemon, is updated at once. Rolling back to the previous version is refused.
     */
    public Update updateClusterVersion(String name, UpdateClusterVersionRequest request) {
        if (request == null || request.version() == null || request.version().isBlank()) {
            throw new AwsException("InvalidParameterException", "version is required", 400);
        }
        Cluster found = requireClusterInRequestRegion(name);
        String accountId = regionResolver.getAccountId();
        String key = clusterKey(found);
        synchronized (capacityLock(accountId, key)) {
            Cluster cluster = requireClusterInRequestRegion(name);
            Optional<Update> replayed = replayedUpdate(request.clientRequestToken(),
                    token -> addons.findVersionUpdateByToken(cluster, token),
                    previous -> previous.versionRequest().equals(request));
            if (replayed.isPresent()) {
                return replayed.get();
            }
            EksAddonService.requireActiveCluster(cluster);
            requireNextMinorVersion(cluster, request.version(), accountId);
            boolean runsNode = !config.services().eks().mock() && clusterManager != null
                    && cluster.getContainerId() != null;
            if (runsNode) {
                requireNodeCanChangeVersion(cluster, request.version());
            }
            Update update = addons.startVersionUpdate(cluster, request);
            if (runsNode) {
                clustersChangingVersion.put(cluster.getArn(), update.id());
            }
            saveClusterIfNotDeleting(accountId, key, current -> {
                if (runsNode) {
                    current.setStatus(ClusterStatus.UPDATING);
                } else {
                    current.setVersion(request.version());
                    current.setExplicitVersion(true);
                }
            });
            if (runsNode) {
                String region = clusterRegion(cluster);
                String arn = cluster.getArn();
                versionUpdates.execute(() -> {
                    try {
                        RequestScopes.runAs(accountId, region,
                                () -> replaceNodeForVersion(accountId, key, request.version(), update.id()));
                    } finally {
                        // Only its own: the cluster may have been made again and have an update of its own.
                        clustersChangingVersion.remove(arn, update.id());
                    }
                });
            } else {
                addons.finishVersionUpdate(cluster, null);
            }
            LOG.infov("Updating EKS cluster {0} to Kubernetes {1}", name, request.version());
            return update;
        }
    }

    private void requireNextMinorVersion(Cluster cluster, String version, String accountId) {
        int next = requestedMinorVersion(version);
        int current = minorVersion(cluster.getVersion());
        if (next == current - 1) {
            throw new AwsException("InvalidParameterException",
                    "Floci does not support rolling a cluster back to its previous Kubernetes version yet", 400);
        }
        if (next != current + 1) {
            throw new AwsException("InvalidParameterException", "Unsupported Kubernetes minor version update from "
                    + cluster.getVersion() + " to " + version, 400);
        }
        if (!EksClusterManager.SUPPORTED_K8S_VERSIONS.containsKey(version)) {
            throw new AwsException("InvalidParameterException", "unsupported Kubernetes version", 400);
        }
        // Kubernetes lets a kubelet be up to three minor versions older than the API server.
        List<String> tooOld = nodeGroupStorage.scan(k -> k.startsWith(clusterKey(cluster) + "/")).stream()
                .filter(group -> group.getAccountId() == null || accountId.equals(group.getAccountId()))
                .filter(group -> group.getVersion() != null && K8S_VERSION_PATTERN.matcher(group.getVersion()).matches()
                        && next - minorVersion(group.getVersion()) > MAX_KUBELET_MINOR_SKEW)
                .map(Nodegroup::getNodegroupName).sorted().toList();
        if (!tooOld.isEmpty()) {
            throw new AwsException("InvalidRequestException", "Node groups " + tooOld + " must be updated before the "
                    + "cluster is updated to Kubernetes " + version, 400);
        }
    }

    /** Refuses before the node stops: k3s cannot go back on its data, and one image for all versions changes nothing. */
    private void requireNodeCanChangeVersion(Cluster cluster, String version) {
        String running = clusterManager.runningVersion(cluster).orElseThrow(() -> new AwsException("ServerException",
                "Could not read the Kubernetes version the cluster's node runs", 500));
        if (!running.equals(cluster.getVersion())) {
            throw new AwsException("InvalidRequestException", "The cluster reports Kubernetes " + cluster.getVersion()
                    + " but its node runs " + running + ", so Floci cannot update it. Create the cluster with a "
                    + "version to update it later", 400);
        }
        if (!clusterManager.hasImageForVersion(cluster, version)) {
            throw new AwsException("InvalidRequestException", "The configured image is the same for Kubernetes "
                    + version + ": put %s in floci.services.eks.image-template to update clusters", 400);
        }
    }

    /** The update an earlier request with this token made, when it asked for the same; for anything else, a refusal. */
    private static Optional<Update> replayedUpdate(String token,
                                                   Function<String, Optional<EksAddonService.StoredUpdate>> findByToken,
                                                   Predicate<EksAddonService.StoredUpdate> sameRequest) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        Optional<EksAddonService.StoredUpdate> previous = findByToken.apply(token);
        if (previous.isPresent() && !sameRequest.test(previous.get())) {
            throw new AwsException("InvalidParameterException", EksAddonService.TOKEN_REUSED, 400);
        }
        return previous.map(EksAddonService.StoredUpdate::update);
    }

    private static int requestedMinorVersion(String version) {
        Matcher requested = K8S_VERSION_PATTERN.matcher(version);
        if (!requested.matches() || requested.group(1).length() > 3) {
            throw new AwsException("InvalidParameterException",
                    "The specified parameter version is not valid: " + version, 400);
        }
        return Integer.parseInt(requested.group(1));
    }

    private static int minorVersion(String version) {
        return Integer.parseInt(version.substring(version.indexOf('.') + 1));
    }

    /**
     * Swaps the node under the lock a delete and a node group's capacity change wait on. The image is pulled before,
     * so neither waits for the pull, and without it the node is left alone. The readiness poller ends the update once
     * the node, new or restored, is ready.
     */
    private void replaceNodeForVersion(String accountId, String key, String version, String updateId) {
        Cluster found = findClusterForAccount(accountId, key).orElse(null);
        if (found == null) {
            return;
        }
        RuntimeException pullFailure = null;
        try {
            clusterManager.pullVersionImage(found, version);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not pull the image of Kubernetes {0} for EKS cluster {1}", version, found.getName());
            pullFailure = e;
        }
        synchronized (capacityLock(accountId, key)) {
            Cluster cluster = findClusterForAccount(accountId, key).orElse(null);
            // Deleted meanwhile, and maybe made again under its name with an update of its own.
            if (cluster == null || cluster.getStatus() != ClusterStatus.UPDATING
                    || isClusterDeleting(accountId, cluster)
                    || !updateId.equals(clustersChangingVersion.get(cluster.getArn()))) {
                return;
            }
            if (pullFailure != null) {
                addons.finishVersionUpdate(cluster, "Could not pull the image of Kubernetes " + version + ": "
                        + pullFailure.getMessage());
                cluster.setStatus(ClusterStatus.ACTIVE);
                putClusterForAccount(accountId, cluster);
                return;
            }
            try {
                if (!clusterManager.replaceNodeForVersion(cluster, version)) {
                    LOG.warnv("EKS cluster {0} keeps Kubernetes {1}: its node could not be replaced with one of {2}",
                            cluster.getName(), cluster.getVersion(), version);
                }
                cluster.setFinalizePending(true);
                versionUpdateDeadlines.put(cluster.getArn(), Instant.now().plus(versionUpdateReadyTimeout));
            } catch (RuntimeException e) {
                LOG.errorv(e, "EKS cluster {0} could not recover after its update to Kubernetes {1}",
                        cluster.getName(), version);
                addons.finishVersionUpdate(cluster, "The cluster could not recover after its node was replaced: "
                        + e.getMessage());
                cluster.setStatus(ClusterStatus.FAILED);
            }
            putClusterForAccount(accountId, cluster);
        }
    }

    private static boolean updateParametersMatch(UpdateClusterConfigRequest existing, UpdateClusterConfigRequest request) {
        if (existing == null) {
            return false;
        }
        ResourcesVpcConfig a = existing.resourcesVpcConfig();
        ResourcesVpcConfig b = request.resourcesVpcConfig();
        boolean sameVpc = a == null || b == null ? a == b
                : Objects.equals(a.getSubnetIds(), b.getSubnetIds())
                        && Objects.equals(a.getSecurityGroupIds(), b.getSecurityGroupIds())
                        && Objects.equals(a.getEndpointPublicAccess(), b.getEndpointPublicAccess())
                        && Objects.equals(a.getEndpointPrivateAccess(), b.getEndpointPrivateAccess())
                        && Objects.equals(a.getPublicAccessCidrs(), b.getPublicAccessCidrs())
                        && Objects.equals(a.getControlPlaneEgressMode(), b.getControlPlaneEgressMode());
        return sameVpc && Objects.equals(existing.deletionProtection(), request.deletionProtection())
                && Objects.equals(existing.logging(), request.logging())
                && Objects.equals(existing.accessConfig(), request.accessConfig())
                && Objects.equals(existing.upgradePolicy(), request.upgradePolicy())
                && Objects.equals(existing.computeConfig(), request.computeConfig())
                && Objects.equals(existing.storageConfig(), request.storageConfig())
                && Objects.equals(elasticLoadBalancing(existing.kubernetesNetworkConfig()),
                        elasticLoadBalancing(request.kubernetesNetworkConfig()));
    }

    private static ElasticLoadBalancing elasticLoadBalancing(KubernetesNetworkConfig network) {
        return network == null ? null : network.getElasticLoadBalancing();
    }

    /** The cluster's EKS Auto Mode configuration: its compute, block storage and load balancing capabilities. */
    private record AutoMode(ComputeConfig compute, StorageConfig storage, ElasticLoadBalancing loadBalancing) {

        boolean computeOn() {
            return compute != null && Boolean.TRUE.equals(compute.enabled());
        }

        /** What it turns on, for telling whether a request changes it: off, or on with its pools and role. */
        List<Object> state() {
            if (!computeOn()) {
                return List.of(false);
            }
            return List.of(true, compute.nodePools() == null ? Set.of() : Set.copyOf(compute.nodePools()),
                    String.valueOf(compute.nodeRoleArn()),
                    StorageConfig.blockStorageOn(storage),
                    ElasticLoadBalancing.loadBalancingOn(loadBalancing));
        }
    }

    /**
     * EKS makes the node role's access entry, of type {@code EC2} with {@code AmazonEKSAutoNodePolicy}, once the
     * cluster's EKS Auto Mode compute capability is on (measured on AWS for CreateCluster).
     */
    private void ensureAutoModeNodeEntry(Cluster cluster) {
        ComputeConfig compute = cluster.getComputeConfig();
        if (accessEntries == null || compute == null || !Boolean.TRUE.equals(compute.enabled())) {
            return;
        }
        // A cluster being deleted, or gone, gets no entry: its delete removes entries under this lock.
        synchronized (clustersBeingDeleted) {
            if (!isClusterDeleting(cluster.getAccountId(), cluster)
                    && findClusterForAccount(cluster.getAccountId(), clusterKey(cluster)).isPresent()) {
                makeAutoModeNodeEntry(cluster);
            }
        }
    }

    /**
     * Makes the STANDARD access entry an AWS service makes for its own service-linked role {@code roleArn} on
     * {@code accountId}'s {@code cluster}, with the Kubernetes {@code rules} the service gives it, read again under the
     * lock a delete removes entries under, as the node role's is: a cluster being deleted, or gone, gets none, so no
     * entry outlives its cluster.
     */
    public void ensureServiceLinkedRoleEntry(String accountId, Cluster cluster, String roleArn,
                                             List<KubernetesPolicyRule> rules) {
        if (accessEntries == null) {
            return;
        }
        synchronized (clustersBeingDeleted) {
            findClusterForAccount(accountId, clusterKey(cluster))
                    .filter(current -> !isClusterDeleting(accountId, current))
                    .ifPresent(current -> accessEntries.ensureServiceLinkedRoleEntry(current, roleArn, rules));
        }
    }

    /** As {@link #ensureAutoModeNodeEntry}, for the entry of the cluster's creator. */
    private void ensureCreatorEntry(Cluster cluster) {
        if (accessEntries == null) {
            return;
        }
        synchronized (clustersBeingDeleted) {
            if (!isClusterDeleting(cluster.getAccountId(), cluster)
                    && findClusterForAccount(cluster.getAccountId(), clusterKey(cluster)).isPresent()) {
                makeCreatorEntry(cluster);
            }
        }
    }

    private void makeCreatorEntry(Cluster cluster) {
        if (accessEntries != null) {
            accessEntries.ensureCreatorEntry(cluster);
        }
    }

    private void makeAutoModeNodeEntry(Cluster cluster) {
        ComputeConfig compute = cluster.getComputeConfig();
        if (accessEntries != null && compute != null && Boolean.TRUE.equals(compute.enabled())) {
            accessEntries.ensureAutoModeNodeEntry(cluster, compute.nodeRoleArn());
        }
    }

    private static AutoMode autoMode(Cluster cluster) {
        return new AutoMode(cluster.getComputeConfig(), cluster.getStorageConfig(),
                elasticLoadBalancing(cluster.getKubernetesNetworkConfig()));
    }

    /**
     * The cluster's EKS Auto Mode configuration once {@code request} applies, refusing the changes AWS refuses. A
     * member the request omits keeps its stored value, so the three capabilities are checked together as they will
     * be stored. Node pools and the node role are checked as the request names them, as {@code CreateCluster}
     * checks them: AWS's own example turns off the built-in pools with {@code "nodePools": []} and no role. The
     * node role can't change while the compute capability is on (botocore's ComputeConfigRequest: "This value
     * cannot be changed after the compute capability of EKS Auto Mode is enabled"), so a request that omits it
     * keeps it. A request that changes nothing is refused with the error EKS answers it.
     */
    private static AutoMode requireAutoModeChange(Cluster cluster, UpdateClusterConfigRequest request) {
        AutoMode current = autoMode(cluster);
        ComputeConfig requested = request.computeConfig();
        if (requested != null) {
            requireNodePoolsWithRole(requested);
            String role = requested.nodeRoleArn();
            if (current.computeOn() && Boolean.TRUE.equals(requested.enabled()) && role != null && !role.isEmpty()
                    && !role.equals(current.compute().nodeRoleArn())) {
                throw new AwsException("InvalidParameterException",
                        "nodeRoleArn cannot be changed after the compute capability of EKS Auto Mode is enabled", 400);
            }
        }
        AutoMode next = nextAutoMode(cluster, requested, request.storageConfig(),
                elasticLoadBalancing(request.kubernetesNetworkConfig()));
        requireCapabilitiesTogether(next.compute(), next.storage(), next.loadBalancing());
        if (current.state().equals(next.state())) {
            throw new AwsException("InvalidRequestException",
                    "No changes needed for EKS Auto Mode configuration provided", 400);
        }
        return next;
    }

    /** The configuration an update leaves: a member it leaves null keeps the stored one; see {@link #keepingNodeRole}. */
    private static AutoMode nextAutoMode(Cluster cluster, ComputeConfig compute, StorageConfig storage,
                                         ElasticLoadBalancing loadBalancing) {
        AutoMode current = autoMode(cluster);
        return new AutoMode(compute == null ? current.compute() : keepingNodeRole(cluster, compute),
                storage != null ? storage : current.storage(),
                loadBalancing != null ? loadBalancing : current.loadBalancing());
    }

    /**
     * The compute configuration an update leaves {@code cluster} with: while the compute capability stays on, one
     * that names no node role keeps the cluster's, which can't change while it is on.
     */
    public static ComputeConfig keepingNodeRole(Cluster cluster, ComputeConfig requested) {
        ComputeConfig live = cluster.getComputeConfig();
        boolean staysOn = live != null && Boolean.TRUE.equals(live.enabled()) && Boolean.TRUE.equals(requested.enabled());
        String role = requested.nodeRoleArn();
        return staysOn && (role == null || role.isEmpty())
                ? new ComputeConfig(requested.enabled(), requested.nodePools(), live.nodeRoleArn()) : requested;
    }

    /**
     * Whether an UpdateClusterConfig naming these EKS Auto Mode members changes {@code cluster}'s configuration; it
     * answers one that doesn't "No changes needed". A member left null keeps the stored one. The three capabilities
     * are first checked to be on or off together, as UpdateClusterConfig checks them, since a configuration with
     * compute off compares as off whatever the other two are. UpdateClusterConfig checks the rest.
     */
    public static boolean changesAutoMode(Cluster cluster, ComputeConfig compute, StorageConfig storage,
                                          ElasticLoadBalancing loadBalancing) {
        AutoMode next = nextAutoMode(cluster, compute, storage, loadBalancing);
        requireCapabilitiesTogether(next.compute(), next.storage(), next.loadBalancing());
        return !autoMode(cluster).state().equals(next.state());
    }

    private static void storeAutoMode(Cluster cluster, AutoMode autoMode) {
        cluster.setComputeConfig(autoMode.compute());
        cluster.setStorageConfig(autoMode.storage());
        if (cluster.getKubernetesNetworkConfig() != null) {
            cluster.getKubernetesNetworkConfig().setElasticLoadBalancing(autoMode.loadBalancing());
        }
    }

    /** Stores {@code next}, and returns the Auto Mode members the request names as the update's parameters. */
    private static List<UpdateParam> applyAutoMode(Cluster cluster, AutoMode next, UpdateClusterConfigRequest request) {
        if (next.computeOn() && !EksClusterManager.computeOn(cluster)
                && cluster.getCreatedWithAutoModeCompute() == null) {
            // Compute turns on for a cluster stored before Floci recorded how it was created: it had none.
            cluster.setCreatedWithAutoModeCompute(false);
        }
        storeAutoMode(cluster, next);
        List<UpdateParam> params = new ArrayList<>();
        if (request.computeConfig() != null) {
            params.add(new UpdateParam("ComputeConfig", json(request.computeConfig())));
        }
        if (request.storageConfig() != null) {
            params.add(new UpdateParam("StorageConfig", json(request.storageConfig())));
        }
        ElasticLoadBalancing loadBalancing = elasticLoadBalancing(request.kubernetesNetworkConfig());
        if (loadBalancing != null) {
            params.add(new UpdateParam("KubernetesNetworkConfig", json(Map.of("elasticLoadBalancing", loadBalancing))));
        }
        return params;
    }

    /** The cluster's current settings with the request applied on top, in the shape createCluster validates. */
    private static Logging mergedLogging(Logging current, Logging requested) {
        List<LogSetup> merged = new ArrayList<>();
        if (current != null && current.getClusterLogging() != null) {
            merged.addAll(current.getClusterLogging());
        }
        merged.addAll(requested.getClusterLogging());
        return new Logging(merged);
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new AwsException("InternalFailure", "Could not serialize the update parameter", 500);
        }
    }

    /**
     * Puts back values an update changed, with no AWS rules applied: a stack rollback may move the
     * authentication mode backwards, which UpdateClusterConfig refuses.
     */
    public synchronized void restoreClusterConfig(String name, ResourcesVpcConfig endpoint, Logging logging,
                                                  String authenticationMode, UpgradePolicy upgradePolicy) {
        Cluster cluster = requireClusterInRequestRegion(name);
        Cluster[] accessChanged = {null};
        boolean[] privateChanged = {false};
        saveClusterIfNotDeleting(regionResolver.getAccountId(), clusterKey(cluster), current -> {
            if (endpoint != null && current.getResourcesVpcConfig() != null) {
                // Unset values read as EKS's defaults: private off, public on, every address.
                ResourcesVpcConfig stored = current.getResourcesVpcConfig();
                privateChanged[0] = Boolean.TRUE.equals(stored.getEndpointPrivateAccess())
                        != Boolean.TRUE.equals(endpoint.getEndpointPrivateAccess());
                if (privateChanged[0]
                        || Boolean.FALSE.equals(stored.getEndpointPublicAccess())
                        != Boolean.FALSE.equals(endpoint.getEndpointPublicAccess())
                        || !Objects.equals(Objects.requireNonNullElse(stored.getPublicAccessCidrs(),
                                defaultPublicAccessCidrs(current)), Objects.requireNonNullElse(
                                endpoint.getPublicAccessCidrs(), defaultPublicAccessCidrs(current)))) {
                    accessChanged[0] = current;
                }
                current.getResourcesVpcConfig().setEndpointPublicAccess(endpoint.getEndpointPublicAccess());
                current.getResourcesVpcConfig().setEndpointPrivateAccess(endpoint.getEndpointPrivateAccess());
                current.getResourcesVpcConfig().setPublicAccessCidrs(endpoint.getPublicAccessCidrs());
                if (endpoint.getSubnetIds() != null) {
                    current.getResourcesVpcConfig().setSubnetIds(endpoint.getSubnetIds());
                }
                if (endpoint.getSecurityGroupIds() != null) {
                    current.getResourcesVpcConfig().setSecurityGroupIds(endpoint.getSecurityGroupIds());
                }
            }
            if (logging != null) {
                current.setLogging(logging);
            }
            if (authenticationMode != null && current.getAccessConfig() != null) {
                current.setAccessConfig(new AccessConfig(authenticationMode,
                        current.getAccessConfig().bootstrapClusterCreatorAdminPermissions()));
            }
            if (upgradePolicy != null) {
                current.setUpgradePolicy(upgradePolicy);
            }
        });
        if (accessChanged[0] != null && !config.services().eks().mock() && clusterManager != null) {
            clusterManager.endpointAccessChanged(accessChanged[0], privateChanged[0]);
        }
    }

    /**
     * Puts back the EKS Auto Mode configuration an update changed, with no AWS rules applied: a stack rollback
     * restores the node role an update may not change and a configuration UpdateClusterConfig would answer "No
     * changes needed" to.
     */
    public synchronized void restoreAutoMode(String name, ComputeConfig compute, StorageConfig storage,
                                             ElasticLoadBalancing loadBalancing) {
        Cluster cluster = requireClusterInRequestRegion(name);
        saveClusterIfNotDeleting(regionResolver.getAccountId(), clusterKey(cluster),
                current -> storeAutoMode(current, new AutoMode(compute, storage, loadBalancing)));
    }

    /** The log types a {@link Logging} setting enables; empty for a null setting. */
    public static Set<String> enabledLogTypes(Logging logging) {
        Set<String> enabled = new HashSet<>();
        if (logging != null && logging.getClusterLogging() != null) {
            for (LogSetup setup : logging.getClusterLogging()) {
                if (setup != null && setup.getTypes() != null && Boolean.TRUE.equals(setup.getEnabled())) {
                    enabled.addAll(setup.getTypes());
                }
            }
        }
        return enabled;
    }

    /** EKS refuses an endpoint update that leaves both endpoints off or changes nothing. */
    private static void requireEndpointChange(boolean stored, Boolean storedPublic, Boolean storedPrivate,
                                              List<String> storedCidrs, Boolean publicAccess, Boolean privateAccess,
                                              List<String> cidrs) {
        if (Boolean.FALSE.equals(publicAccess) && Boolean.FALSE.equals(privateAccess)) {
            throw new AwsException("InvalidParameterException",
                    "You must enable private access to disable public access", 400);
        }
        if (stored && publicAccess.equals(storedPublic) && privateAccess.equals(storedPrivate)
                && new HashSet<>(cidrs).equals(new HashSet<>(storedCidrs))) {
            throw new AwsException("InvalidParameterException",
                    "Cluster is already at the desired configuration with endpointPrivateAccess: " + privateAccess
                            + " , endpointPublicAccess: " + publicAccess
                            + ", and Public Endpoint Restrictions: [" + String.join(",", cidrs) + "]", 400);
        }
    }

    /**
     * Checks the subnets and security groups of an UpdateClusterConfig as EKS does (at least two subnets, all
     * in the cluster's VPC, at most five security groups) and returns whether either list is named, which records an update even when it matches the stored one.
     */
    private boolean requireVpcResourcesChange(ResourcesVpcConfig requested, ResourcesVpcConfig stored) {
        List<String> subnets = requested.getSubnetIds();
        List<String> groups = requested.getSecurityGroupIds();
        if (subnets != null) {
            if (new HashSet<>(subnets).size() < 2) {
                throw new AwsException("InvalidParameterException",
                        "resourcesVpcConfig.subnetIds must specify at least 2 subnets", 400);
            }
            String vpcId = validateSubnetsAndResolveVpcId(regionResolver.getRegion(), requested);
            if (stored != null && stored.getVpcId() != null && !stored.getVpcId().isBlank()
                    && !stored.getVpcId().equals(vpcId)) {
                throw new AwsException("InvalidParameterException",
                        "Subnets must be in the cluster's VPC " + stored.getVpcId(), 400);
            }
        }
        if (groups != null && groups.size() > 5) {
            throw new AwsException("InvalidParameterException",
                    "resourcesVpcConfig.securityGroupIds must specify at most 5 security groups", 400);
        }
        return subnets != null || groups != null;
    }

    /**
     * Whether the cluster's Kubernetes version is in standard support now. A cluster that named no version is: AWS gives
     * it a version in standard support, while Floci reports {@link #DEFAULT_K8S_VERSION} for it.
     */
    private static boolean inStandardSupport(Cluster cluster) {
        return !cluster.isExplicitVersion() || EksVersionCalendar.inStandardSupport(cluster.getVersion(), Instant.now());
    }

    private static final List<String> EGRESS_MODES = List.of("AWS_MANAGED", "CUSTOMER_ROUTED", "CUSTOMER_ISOLATED");

    private static String requireEgressMode(String mode) {
        if (mode != null && !EGRESS_MODES.contains(mode)) {
            throw new AwsException("InvalidParameterException", "Invalid controlPlaneEgressMode '" + mode
                    + "'. Valid values: AWS_MANAGED | CUSTOMER_ROUTED | CUSTOMER_ISOLATED", 400);
        }
        return mode;
    }

    private static String requireSupportType(String supportType) {
        if (!UpgradePolicy.SUPPORT_TYPES.contains(supportType)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid supportType '" + supportType + "'. Valid values: STANDARD | EXTENDED", 400);
        }
        return supportType;
    }

    private static void requireForwardAuthenticationMode(String current, String requested) {
        Integer to = AUTHENTICATION_MODE_RANK.get(requested);
        if (to == null) {
            throw new AwsException("InvalidParameterException", "Invalid authenticationMode", 400);
        }
        Integer from = AUTHENTICATION_MODE_RANK.get(current);
        // EKS moves the mode one step forward only: CONFIG_MAP, API_AND_CONFIG_MAP, API.
        if (from == null || to != from + 1) {
            throw new AwsException("InvalidParameterException",
                    "Unsupported authentication mode update from " + current + " to " + requested, 400);
        }
    }

    /** The error every operation answers a cluster it does not hold with. */
    private static AwsException clusterNotFound(String name) {
        return new AwsException("ResourceNotFoundException", "No cluster found for name: " + name + ".", 404);
    }

    /**
     * The cluster as a response reports it. Defaults go on a copy: the store hands back the live
     * object, and a write on read would race updateClusterConfig, which holds a monitor reads do not.
     * Returns the stored instance itself when no default applies, so callers must treat the result
     * as read-only.
     */
    public static Cluster withReportedDefaults(Cluster cluster) {
        ResourcesVpcConfig vpc = cluster.getResourcesVpcConfig();
        boolean noMode = vpc != null && vpc.getControlPlaneEgressMode() == null;
        if (cluster.getLogging() != null && !noMode) {
            return cluster;
        }
        Cluster shown = cluster.copy();
        if (shown.getLogging() == null) {
            shown.setLogging(defaultLogging());
        }
        // A record stored before the mode existed reports what AWS reports for a cluster that named none.
        if (noMode) {
            ResourcesVpcConfig v = vpc.copy();
            v.setControlPlaneEgressMode("AWS_MANAGED");
            shown.setResourcesVpcConfig(v);
        }
        return shown;
    }

    /**
     * The host name of the cluster's private endpoint, {@code <id>.gr7.<region>.eks.<dnsSuffix>}, with the 32 hex
     * characters of its OIDC issuer's id, as EKS names an endpoint after the id its issuer carries. Floci's DNS
     * resolves it to the cluster's address in its VPC (see {@link EksClusterManager#resolveAuthoritative}). Empty for a
     * cluster without an issuer.
     */
    public static Optional<String> privateEndpointHost(Cluster cluster) {
        String issuer = cluster.getIdentity() == null || cluster.getIdentity().getOidc() == null
                ? null : cluster.getIdentity().getOidc().getIssuer();
        if (issuer == null || cluster.getArn() == null) {
            return Optional.empty();
        }
        String id = issuer.substring(issuer.lastIndexOf('/') + 1);
        String region = AwsArnUtils.regionOrDefault(cluster.getArn(), null);
        if (id.isEmpty() || region == null) {
            return Optional.empty();
        }
        return Optional.of(id + ".gr7." + region + ".eks." + AwsRegions.dnsSuffixFor(region));
    }

    /**
     * The cluster's private endpoint, {@code https://<privateEndpointHost>}, while private access is on and its node
     * has an address in its VPC; empty for a cluster not started yet, or a node outside its VPC, which answers none.
     */
    public static Optional<String> privateEndpoint(Cluster cluster) {
        ResourcesVpcConfig vpc = cluster.getResourcesVpcConfig();
        String nodeAddress = cluster.getNodePrivateIp();
        if (cluster.getEndpoint() == null || vpc == null || !Boolean.TRUE.equals(vpc.getEndpointPrivateAccess())
                || nodeAddress == null || nodeAddress.isBlank()) {
            return Optional.empty();
        }
        return privateEndpointHost(cluster).map(host -> "https://" + host);
    }

    /**
     * The endpoint {@code caller} is given: the private endpoint ({@link #privateEndpoint}) when it is in the
     * cluster's VPC, whose clients reach the node's address; else the endpoint Floci publishes on the Docker host,
     * which every other client reaches, public access on or off. A caller no VPC source claims, the Docker host among
     * them, gets the published one, and so does a caller in another VPC.
     */
    public static String reportedEndpoint(Cluster cluster, Optional<ClientVpc> caller) {
        return reportedEndpoint(cluster, caller.orElse(null), other -> false);
    }

    /**
     * As above; a caller in another VPC gets the private endpoint too when {@code reachesNode} holds for it, as for
     * one whose traffic reaches the node through a VPC peering connection or a transit gateway
     * ({@link #reachesNodeThroughRouter}).
     * {@code caller} is null for one no VPC source claims.
     */
    public static String reportedEndpoint(Cluster cluster, ClientVpc caller, Predicate<ClientVpc> reachesNode) {
        Optional<String> privateEndpoint = privateEndpoint(cluster);
        if (privateEndpoint.isPresent() && caller != null && cluster.getArn() != null) {
            if (inClusterVpc(cluster, caller) || reachesNode.test(caller)) {
                return privateEndpoint.get();
            }
        }
        return cluster.getEndpoint();
    }

    /**
     * The endpoint a stack's {@code Endpoint} attribute holds: the endpoint name while every caller is given it
     * ({@link EksClusterManager#endpointNameForEveryCaller}), else the endpoint published on the Docker host, since a
     * stack's outputs are read from the host.
     */
    public String stackEndpoint(Cluster cluster) {
        Optional<String> named = clusterManager == null ? Optional.empty()
                : clusterManager.endpointNameForEveryCaller(cluster);
        return named.orElse(cluster.getEndpoint());
    }

    /** Whether {@code client} is in the cluster's VPC, in its account and Region; false for a null client. */
    public static boolean inClusterVpc(Cluster cluster, ClientVpc client) {
        ResourcesVpcConfig vpc = cluster.getResourcesVpcConfig();
        if (client == null || vpc == null || vpc.getVpcId() == null || cluster.getArn() == null) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(cluster.getArn());
        return arn.accountId().equals(client.accountId()) && arn.region().equals(client.region())
                && vpc.getVpcId().equals(client.vpcId());
    }

    /**
     * Whether the traffic of {@code caller}, a client at {@code callerAddress} in another VPC of the cluster's Region,
     * reaches the cluster's node through a VPC peering connection or a transit gateway, both ways, by the routes Floci
     * programs; or, from any Region, through two peered transit gateways. The caller is a running EC2 instance there
     * whose most specific route to the node's address, among those its namespace holds from Floci's last programming
     * that succeeded ({@link Ec2Service#programmedRoutesOf}), goes to a router's tunnel on its VPC's network. The most
     * specific route back to the instance's private address, among the routes the node holds from Floci's last
     * programming that succeeded ({@link EksClusterManager#programmedVpcRoutes}, from the tables of every subnet of the
     * cluster), goes to the same router's tunnel on the cluster's VPC's network. That router is an active peering
     * connection's, or a transit gateway's whose route tables, as its router runs them, carry the instance's traffic to
     * the node and the node's back ({@link Ec2Service#transitGatewayCarriesBothWays}); either is one a route of the
     * cluster's VPC goes to. From a VPC of any Region, the two routers may also be those of two transit gateways peered
     * with each other, one a route of the caller's VPC goes to, the other one a route of the cluster's VPC goes to,
     * whose route tables carry the traffic over their peering attachment both ways
     * ({@link Ec2Service#transitGatewayCarriesBothWaysOverPeering}). A caller that isn't an EC2 instance (an ECS task,
     * in which Floci programs no routes, or a node of another cluster, whose routes aren't looked up here), a node not
     * programmed yet, a blackhole, or a route to anything else leaves the caller with the published endpoint.
     */
    public boolean reachesNodeThroughRouter(Cluster cluster, ClientVpc caller, String callerAddress) {
        ResourcesVpcConfig vpc = cluster.getResourcesVpcConfig();
        String nodeAddress = cluster.getNodePrivateIp();
        if (ec2Service == null || caller == null || callerAddress == null || vpc == null || vpc.getVpcId() == null
                || nodeAddress == null || cluster.getArn() == null) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(cluster.getArn());
        boolean sameRegion = arn.region().equals(caller.region());
        if ((sameRegion && caller.vpcId().equals(vpc.getVpcId())) || clusterManager == null) {
            return false;
        }
        // The routes the node holds, as last programmed: without them there is no way back over the tunnel.
        Optional<List<EksVpcRouteProgramming.VpcRouteEntry>> nodeRoutes = clusterManager.programmedVpcRoutes(cluster);
        if (nodeRoutes.isEmpty()) {
            return false;
        }
        Optional<Long> to = addressValue(nodeAddress);
        if (to.isEmpty()) {
            return false;
        }
        try {
            Optional<Instance> instance = ec2Service.instanceAt(caller.accountId(), caller.region(), caller.vpcId(),
                    callerAddress.trim());
            // Over the tunnel the node sees the instance's address in its VPC, whichever address it called Floci from.
            Optional<Long> from = instance.flatMap(found -> addressValue(found.getPrivateIpAddress()));
            if (from.isEmpty()) {
                return false;
            }
            Optional<String> out = ec2Service.programmedRoutesOf(instance.get())
                    .flatMap(routes -> tunnelRouterFor(routes.stream()
                            .map(entry -> new EksVpcRouteProgramming.VpcRouteEntry(entry.destinationCidrBlock(),
                                    entry.gatewayIp(), entry.tunnel()))
                            .toList(), to.get()));
            if (out.isEmpty()) {
                return false;
            }
            Optional<String> back = tunnelRouterFor(nodeRoutes.get(), from.get());
            if (back.isEmpty()) {
                return false;
            }
            List<RouteTable> clusterTables = ec2Service.describeRouteTables(arn.accountId(), arn.region(), List.of(),
                    Map.of("vpc-id", List.of(vpc.getVpcId())));
            List<Route> clusterRoutes = clusterTables.stream()
                    .flatMap(table -> table.getRoutes() == null ? Stream.<Route>empty() : table.getRoutes().stream())
                    .toList();
            VpcRouters.Side callerSide = new VpcRouters.Side(caller.accountId(), caller.region(), caller.vpcId());
            VpcRouters.Side clusterSide = new VpcRouters.Side(arn.accountId(), arn.region(), vpc.getVpcId());
            // The active connection whose router has those two addresses: routes of the cluster's VPC go to it. A
            // deleted one keeps its router until its removal runs, and its tunnel goes with it.
            boolean throughPeering = sameRegion && routerTargets(clusterRoutes, Route::getVpcPeeringConnectionId)
                    .anyMatch(id -> ec2Service.isVpcPeeringConnectionActive(id)
                            && routerHas(side -> ec2Service.vpcPeeringRouterAddress(id, side.accountId(),
                                    side.region(), side.vpcId()), callerSide, out.get(), clusterSide, back.get()));
            if (throughPeering) {
                return true;
            }
            // The transit gateway whose router has those two addresses, and whose route tables send the instance's
            // traffic into the cluster's VPC's attachment and the node's back into the caller's.
            boolean throughGateway = sameRegion && routerTargets(clusterRoutes, Route::getTransitGatewayId)
                    .anyMatch(id -> routerHas(side -> ec2Service.transitGatewayRouterAddress(id, side.accountId(),
                                    side.region(), side.vpcId()), callerSide, out.get(), clusterSide, back.get())
                            && ec2Service.transitGatewayCarriesBothWays(id, callerSide, from.get(), clusterSide,
                                    to.get()));
            if (throughGateway) {
                return true;
            }
            // Two peered transit gateways, in any Regions: the instance's route goes to the router of a gateway a
            // route of its VPC goes to, the node's back to that of one a route of the cluster's VPC goes to, and both
            // gateways' route tables carry it over their peering attachment, both ways.
            List<Route> callerRoutes = ec2Service.describeRouteTables(caller.accountId(), caller.region(), List.of(),
                            Map.of("vpc-id", List.of(caller.vpcId()))).stream()
                    .flatMap(table -> table.getRoutes() == null ? Stream.<Route>empty() : table.getRoutes().stream())
                    .toList();
            List<String> clusterGateways = routerTargets(clusterRoutes, Route::getTransitGatewayId)
                    .filter(id -> ec2Service.transitGatewayRouterAddress(id, clusterSide.accountId(),
                            clusterSide.region(), clusterSide.vpcId()).filter(back.get()::equals).isPresent())
                    .toList();
            return routerTargets(callerRoutes, Route::getTransitGatewayId)
                    .filter(id -> ec2Service.transitGatewayRouterAddress(id, callerSide.accountId(),
                            callerSide.region(), callerSide.vpcId()).filter(out.get()::equals).isPresent())
                    .anyMatch(id -> clusterGateways.stream().anyMatch(peer -> ec2Service
                            .availableTransitGatewayPeerings(caller.region(), id, arn.region(), peer).stream()
                            .anyMatch(attachmentId -> ec2Service.transitGatewayCarriesBothWaysOverPeering(id,
                                    callerSide, from.get(), attachmentId, peer, clusterSide, to.get()))));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not tell whether {0} reaches EKS cluster {1} through a peering connection or a"
                    + " transit gateway;"
                    + " it is given the published endpoint", callerAddress, cluster.getName());
            return false;
        }
    }

    /**
     * The distinct ids {@code target} reads off {@code routes}: the peering connections, or the transit gateways, whose
     * routers they go to.
     */
    private static Stream<String> routerTargets(List<Route> routes, Function<Route, String> target) {
        return routes.stream().map(target).filter(id -> id != null && !id.isBlank()).distinct();
    }

    /**
     * Whether the router whose address on a VPC's network {@code addressOn} gives is at {@code out} on the network of
     * {@code callerSide} and at {@code back} on that of {@code clusterSide}.
     */
    private static boolean routerHas(Function<VpcRouters.Side, Optional<String>> addressOn,
                                     VpcRouters.Side callerSide, String out, VpcRouters.Side clusterSide,
                                     String back) {
        return addressOn.apply(callerSide).filter(out::equals).isPresent()
                && addressOn.apply(clusterSide).filter(back::equals).isPresent();
    }

    private static Optional<Long> addressValue(String address) {
        return VpcRoutes.isValidIpv4Address(address)
                ? Cidr4.parse(address.trim() + "/32").map(Cidr4::network) : Optional.empty();
    }

    /**
     * The router a route of {@code routes} takes {@code address} to: the address of the most specific route that holds
     * it, when that route goes over a peering connection's or a transit gateway's tunnel; empty for any other route,
     * or none.
     */
    private static Optional<String> tunnelRouterFor(List<EksVpcRouteProgramming.VpcRouteEntry> routes, long address) {
        return Cidr4.mostSpecific(routes, EksVpcRouteProgramming.VpcRouteEntry::destinationCidrBlock, address)
                .filter(EksVpcRouteProgramming.VpcRouteEntry::tunnel)
                .map(EksVpcRouteProgramming.VpcRouteEntry::gatewayIp);
    }

    /** The cluster {@code name} in the request's Region. */
    public Cluster describeCluster(String name) {
        Cluster cluster = storage.get(requestClusterKey(name))
                .orElseThrow(() -> clusterNotFound(name));
        return cluster;
    }

    @Override
    public void onInstanceLaunched(String accountId, String region, Instance instance) {
        extractInstanceClusterName(instance).ifPresent(name ->
                RequestScopes.runAs(accountId, region, () -> {
                    try {
                        Cluster cluster = describeCluster(name);
                        validateInstanceRegion(cluster, instance);
                        saveClusterIfNotDeleting(accountId, clusterKey(cluster), current ->
                                clusterManager.recordJoinedInstanceId(current, instance));
                    } catch (AwsException e) {
                        LOG.warnv("Cannot join instance {0} to cluster {1}: {2}",
                                instance.getInstanceId(), name, e.getMessage());
                    } catch (Exception e) {
                        LOG.warnv("Failed to join instance {0} to cluster {1}: {2}",
                                instance.getInstanceId(), name, e.getMessage());
                    }
                }));
    }

    private Optional<String> extractInstanceClusterName(Instance instance) {
        return (instance != null && instance.getUserData() != null && !instance.getUserData().isBlank())
                ? EksBootstrapUserData.extractClusterName(instance.getUserData()) : Optional.empty();
    }

    void joinInstance(String clusterName, Instance instance) {
        Cluster cluster = describeCluster(clusterName);
        validateInstanceRegion(cluster, instance);
        clusterManager.joinInstance(cluster, instance);
        storage.put(clusterKey(cluster), cluster);
    }

    void joinInstance(String clusterName, String instanceId) {
        String region = resolveClusterRegion(describeCluster(clusterName));
        Instance instance = ec2Service != null ? ec2Service.getInstance(region, instanceId).orElse(null) : null;
        if (instance == null) {
            throw new AwsException("InvalidInstanceID.NotFound", "The instance ID '" + instanceId + "' does not exist", 400);
        }
        joinInstance(clusterName, instance);
    }

    private void validateInstanceRegion(Cluster cluster, Instance instance) {
        String clusterReg = resolveClusterRegion(cluster);
        String instReg = instance.getRegion();
        if (instReg == null && instance.getPlacement() != null) {
            instReg = AvailabilityZoneIds.regionOf(instance.getPlacement().getAvailabilityZone());
        }
        if (instReg != null && !instReg.equals(clusterReg)) {
            throw new AwsException("InvalidParameterException", "Cannot join instance " + instance.getInstanceId()
                    + " in region " + instReg + " to cluster " + cluster.getName() + " in region " + clusterReg, 400);
        }
    }

    List<Instance> getJoinedInstances(String clusterName) {
        return clusterManager.getJoinedInstances(describeCluster(clusterName));
    }

    boolean isInstanceJoined(String clusterName, String instanceId) {
        return clusterManager.isInstanceJoined(describeCluster(clusterName), instanceId);
    }

    public List<String> listClusters() {
        // Clusters are stored per account; like AWS, a request only sees its own Region's clusters.
        String region = regionResolver.getRegion();
        return storage.scan(k -> true).stream()
                .filter(cluster -> region.equals(resolveClusterRegion(cluster)))
                .map(Cluster::getName)
                .collect(Collectors.toList());
    }

    /**
     * Pages the node group names of {@code clusterName}, as {@code ListNodegroups} does. The page
     * size follows the action's 1-100 range, and the internal lookups (such as the one behind
     * {@code ListUpdates}) keep using the unpaged {@link #listNodeGroups(String)}.
     */
    public PaginatedResult<String> listNodeGroups(String clusterName, Integer maxResults, String nextToken) {
        int limit = EksAccessEntryService.pageSize(maxResults);
        List<String> names = listNodeGroups(clusterName);
        return Pagination.paginate(names, name -> name, limit, nextToken,
                "nodegroups:" + regionResolver.getAccountId() + ":" + regionResolver.getRegion() + ":" + clusterName,
                token -> new AwsException("InvalidParameterException", "Invalid nextToken", 400));
    }

    public PaginatedResult<String> listClusters(Integer maxResults, String nextToken, List<String> include) {
        validateListClustersInclude(include);
        int limit = EksAccessEntryService.pageSize(maxResults);
        List<String> names = listClusters().stream().sorted().toList();
        return Pagination.paginate(names, name -> name, limit, nextToken, "clusters:" + regionResolver.getAccountId() + ":" + regionResolver.getRegion(),
                token -> new AwsException("InvalidParameterException", "Invalid nextToken", 400));
    }

    private static void validateListClustersInclude(List<String> include) {
        if (include == null || include.isEmpty()) {
            return;
        }
        for (String value : include) {
            if (value != null && !value.isEmpty() && !"all".equals(value)) {
                throw new AwsException("InvalidParameterException",
                        "Invalid include parameter value: '" + value + "'. Valid value is 'all'.", 400);
            }
        }
    }

    /**
     * Returns the cluster {@code name} when it is in the request's Region, and answers
     * ResourceNotFoundException for a cluster in another Region, as AWS does: cluster names
     * are Regional, so a request must not reach a cluster created in a different Region of the account.
     * Applied by the API handlers only; Floci's own restore and node-join paths act on any Region.
     */
    public Cluster requireClusterInRequestRegion(String name) {
        return requireInRequestRegion(describeCluster(name), name);
    }

    /** The partition of the request's Region, for an ARN that names no Region, such as an access policy's. */
    public String requestPartition() {
        return regionResolver.partitionForRegion(regionResolver.getRegion());
    }

    private Cluster requireInRequestRegion(Cluster cluster, String name) {
        if (!regionResolver.getRegion().equals(resolveClusterRegion(cluster))) {
            throw clusterNotFound(name);
        }
        return cluster;
    }

    public Cluster deleteCluster(String name) {
        return deleteCluster(name, false);
    }

    /**
     * Deletes the cluster {@code name} only when it is in the request's Region, as the DeleteCluster
     * API does. The Region is checked on the cluster the delete reads under its lock, so a cluster
     * deleted and created again under the same name in another Region meanwhile is not removed.
     */
    public Cluster deleteClusterInRequestRegion(String name) {
        return deleteCluster(name, true);
    }

    private Cluster deleteCluster(String name, boolean inRequestRegion) {
        // A first node group replacing the node holds this lock while the swap runs; deleting
        // meanwhile would find no container to stop and have its cluster written back. Read the
        // cluster only once the lock is held: a delete that waited may find it gone.
        synchronized (capacityLock(regionResolver.getAccountId(), requestClusterKey(name))) {
            Cluster cluster = storage.get(requestClusterKey(name))
                    .orElseThrow(() -> clusterNotFound(name));
            if (inRequestRegion) {
                requireInRequestRegion(cluster, name);
            }
            if (cluster.getAccountId() == null) {
                cluster.setAccountId(regionResolver.getAccountId());
            }
            Cluster deleted = deleteClusterHoldingCapacity(name, cluster);
            nodeGroupsAwaitingNodes.remove(capacityKey(regionResolver.getAccountId(), requestClusterKey(name)));
            return deleted;
        }
    }

    private Cluster deleteClusterHoldingCapacity(String name, Cluster cluster) {
        // One delete at a time per cluster, so a delete that fails cannot restore the status or
        // state of a cluster another delete is tearing down. Deletes from other threads already
        // wait on the capacity lock; this refuses one nested on the same thread.
        // Protection is read in the monitor updateClusterConfig writes under, so a protection update cannot land
        // between the check and the claim.
        synchronized (clustersBeingDeleted) {
            boolean protectedNow = findClusterForAccount(cluster.getAccountId(), clusterKey(cluster))
                    .orElse(cluster).isDeletionProtection();
            if (protectedNow) {
                throw new AwsException("InvalidRequestException",
                        "Cluster " + name + " cannot be deleted while DeletionProtection is enabled.", 400);
            }
            if (!clustersBeingDeleted.add(cluster)) {
                throw new AwsException("ResourceInUseException",
                        "Cluster is already being deleted: " + name, 409);
            }
        }
        try {
            ClusterStatus previousStatus = cluster.getStatus();
            cluster.setStatus(ClusterStatus.DELETING);
            if (!config.services().eks().mock()) {
                try {
                    clusterManager.stopCluster(cluster);
                } catch (RuntimeException e) {
                    // The cluster record is kept for a retry, so it must not stay stuck in DELETING.
                    cluster.setStatus(previousStatus);
                    throw e;
                }
            }
            endClusterNodeInstance(cluster);
            // Auto Mode's instances hold the cluster security group, so they go before it does.
            deleteAutoModeResources(cluster);
            deleteClusterSecurityGroup(cluster);
            deleteNodeGroupAutoScalingGroups(cluster.getAccountId(), cluster);
            if (podIdentityAssociations != null) {
                podIdentityAssociations.deleteClusterAssociations(cluster);
            }
            if (addons != null) {
                addons.deleteClusterAddons(cluster);
            }
            String deletedPrefix = deletedFargatePrefix(cluster);
            deletedFargateArns.keys().stream().filter(key -> key.startsWith(deletedPrefix))
                    .toList().forEach(deletedFargateArns::delete);
            synchronized (clustersBeingDeleted) {
                // Under the lock ensureAutoModeNodeEntry takes, so an entry it makes meanwhile goes too, and before
                // the record, so a delete whose entry cleanup fails can be retried.
                accessEntries.deleteClusterEntries(cluster);
                storage.delete(clusterKey(cluster));
                clearAppliedClusterUserData(cluster, name);
                oidcService.deleteKey(clusterKey(cluster));
            }
            return cluster;
        } finally {
            clustersBeingDeleted.remove(cluster);
        }
    }

    /**
     * What the cluster's EKS Auto Mode capabilities made outside it go with it, as on AWS: the load balancers, and
     * the compute capability's instances and instance profiles. Each cleanup runs even when another fails; a
     * failure is then thrown, so the cluster record stays and a retried delete finishes the cleanup, as a cluster
     * security group that can't be deleted keeps it.
     */
    private void deleteAutoModeResources(Cluster cluster) {
        if (autoModeCleanups == null) {
            return;
        }
        String region = clusterRegion(cluster);
        RuntimeException failure = null;
        for (EksAutoModeCleanup cleanup : autoModeCleanups) {
            try {
                RequestScopes.runAs(cluster.getAccountId(), region, () -> cleanup.clusterDeleted(cluster, region));
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode resources of cluster {0} were not all deleted: {1}", cluster.getName(),
                        e.getMessage());
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    public Nodegroup createNodeGroup(String clusterName, CreateNodeGroupRequest request) {
        Nodegroup nodegroup = new Nodegroup();
        nodegroup.setNodegroupName(request.getNodegroupName());
        nodegroup.setVersion(request.getVersion());
        nodegroup.setReleaseVersion(request.getReleaseVersion());
        nodegroup.setSubnets(request.getSubnets());
        nodegroup.setNodeRole(request.getNodeRole());
        nodegroup.setAmiType(request.getAmiType());
        nodegroup.setCapacityType(request.getCapacityType());
        nodegroup.setDiskSize(request.getDiskSize());
        nodegroup.setInstanceTypes(request.getInstanceTypes());
        nodegroup.setScalingConfig(request.getScalingConfig());
        nodegroup.setUpdateConfig(request.getUpdateConfig());
        nodegroup.setRemoteAccess(request.getRemoteAccess());
        nodegroup.setTaints(request.getTaints());
        nodegroup.setLaunchTemplate(request.getLaunchTemplate());
        nodegroup.setNodeRepairConfig(request.getNodeRepairConfig());
        nodegroup.setWarmPoolConfig(request.getWarmPoolConfig());
        nodegroup.setLabels(request.getLabels());
        nodegroup.setTags(request.getTags());
        nodegroup.setClientRequestToken(request.getClientRequestToken());
        return createNodeGroup(clusterName, nodegroup);
    }

    public Nodegroup createNodeGroup(String clusterName, Nodegroup request) {
        Cluster cluster = describeCluster(clusterName);

        String nodegroupName = request.getNodegroupName();
        if (nodegroupName == null || nodegroupName.isBlank()) {
            throw new AwsException("InvalidParameterException", "Nodegroup name is required", 400);
        }
        if (request.getNodeRole() == null || request.getNodeRole().isBlank()) {
            throw new AwsException("InvalidParameterException", "nodeRole is required", 400);
        }
        if (request.getSubnets() == null || request.getSubnets().isEmpty()) {
            throw new AwsException("InvalidParameterException", "subnets are required", 400);
        }

        String clusterKey = clusterKey(cluster);
        String storageKey = nodeGroupKey(clusterKey, nodegroupName);
        if (nodeGroupStorage.get(storageKey).isPresent()) {
            throw new AwsException("ResourceInUseException",
                    "Nodegroup already exists: " + nodegroupName, 409);
        }

        String region = resolveClusterRegion(cluster);
        LaunchTemplateData launchTemplateData = validateLaunchTemplate(region, request.getLaunchTemplate());

        String accountId = regionResolver.getAccountId();
        String id = UUID.randomUUID().toString();
        String arn = AwsArnUtils.Arn.of("eks", region, accountId,
                "nodegroup/" + clusterName + "/" + nodegroupName + "/" + id).toString();

        Instant now = Instant.now();
        Nodegroup nodeGroup = new Nodegroup();
        nodeGroup.setNodegroupName(nodegroupName);
        nodeGroup.setNodegroupArn(arn);
        nodeGroup.setClusterName(clusterName);
        nodeGroup.setAccountId(accountId);
        nodeGroup.setCreatedAt(now);
        nodeGroup.setModifiedAt(now);
        String resolvedVersion = request.getVersion() != null ? request.getVersion() : cluster.getVersion();
        nodeGroup.setVersion(resolvedVersion);
        String amiType = request.getAmiType() != null ? request.getAmiType() : "AL2_x86_64";
        nodeGroup.setReleaseVersion(defaultReleaseVersion(request.getReleaseVersion(), launchTemplateData,
                resolvedVersion, amiType));
        nodeGroup.setStatus(NodegroupStatus.ACTIVE);
        nodeGroup.setCapacityType(request.getCapacityType() != null ? request.getCapacityType() : "ON_DEMAND");
        nodeGroup.setScalingConfig(request.getScalingConfig() != null ? request.getScalingConfig() : defaultScalingConfig());
        nodeGroup.setInstanceTypes(request.getInstanceTypes() != null ? request.getInstanceTypes() : List.of("t3.medium"));
        nodeGroup.setSubnets(request.getSubnets() != null ? request.getSubnets() : List.of());
        nodeGroup.setAmiType(amiType);
        nodeGroup.setNodeRole(request.getNodeRole());
        nodeGroup.setDiskSize(request.getDiskSize() != null ? request.getDiskSize() : 20);
        nodeGroup.setResources(defaultNodeGroupResources(nodegroupName));
        nodeGroup.setHealth(defaultNodeGroupHealth());
        nodeGroup.setUpdateConfig(request.getUpdateConfig() != null ? request.getUpdateConfig() : defaultUpdateConfig());
        // Echoed back verbatim, and left unset when absent: EKS omits these rather than returning
        // an explicit null, and a null is drift to a caller diffing against its declared config.
        nodeGroup.setRemoteAccess(request.getRemoteAccess());
        nodeGroup.setTaints(request.getTaints());
        nodeGroup.setLaunchTemplate(request.getLaunchTemplate());
        nodeGroup.setNodeRepairConfig(request.getNodeRepairConfig());
        nodeGroup.setWarmPoolConfig(request.getWarmPoolConfig());
        nodeGroup.setLabels(request.getLabels() != null ? new HashMap<>(request.getLabels()) : null);
        nodeGroup.setTags(request.getTags() != null ? new HashMap<>(request.getTags()) : new HashMap<>());

        String capacityKey = capacityKey(accountId, clusterKey);
        Object capacityLock = capacityLock(accountId, clusterKey);
        boolean hasUserData = launchTemplateData != null && launchTemplateData.getUserData() != null
                && !launchTemplateData.getUserData().isBlank();
        Cluster currentCluster;
        CompletableFuture<Boolean> pendingFirst;
        boolean ownsPendingFirst = false;
        synchronized (capacityLock) {
            if (nodeGroupStorage.get(storageKey).isPresent()) {
                throw new AwsException("ResourceInUseException",
                        "Nodegroup already exists: " + nodegroupName, 409);
            }
            currentCluster = describeCluster(clusterName);
            pendingFirst = pendingFirstNodeGroups.get(capacityKey);
            boolean nodesAwaited = hasNodeGroupsAwaitingNodes(capacityKey);
            boolean firstGroup = firstNodeGroup(clusterKey, accountId).isEmpty() && pendingFirst == null && !nodesAwaited;
            boolean awaitingNodes = nodesAwaited;
            if (firstGroup && !config.services().eks().mock() && clusterManager != null) {
                awaitingNodes = applyFirstNodeGroupCapacity(clusterName, nodegroupName, currentCluster, nodeGroup)
                        || awaitingNodes;
                if (currentCluster.getContainerId() != null && currentCluster.getStatus() == ClusterStatus.ACTIVE) {
                    LOG.infov("EKS cluster {0} is already running; nodegroup {1} node labels and taints are not applied to the running node",
                            clusterName, nodegroupName);
                }
            } else if (!firstGroup && pendingFirst == null
                    && !config.services().eks().mock() && clusterManager != null) {
                if (currentCluster.getNodeInstanceType() == null) {
                    firstNodeGroup(clusterKey, accountId).ifPresent(group ->
                            currentCluster.setNodeInstanceType(selectedNodeInstanceType(group)));
                    storage.put(clusterKey, currentCluster);
                }
                if (!nodeGroup.getInstanceTypes().isEmpty()
                        && !nodeGroup.getInstanceTypes().contains(currentCluster.getNodeInstanceType())) {
                    LOG.warnv("EKS cluster {0} has one shared node; nodegroup {1} cannot change its capacity from {2}",
                            clusterName, nodegroupName, currentCluster.getNodeInstanceType());
                }
                firstNodeGroup(clusterKey, accountId).ifPresent(first -> {
                    if (!nodegroupName.equals(first.getNodegroupName())) {
                        LOG.warnv(
                                "EKS cluster {0} has one shared node; nodegroup {1} metadata (labels/taints) is not applied to the node (already represented by nodegroup {2})",
                                clusterName, nodegroupName, first.getNodegroupName());
                    }
                });
            }

            if (nodeGroup.getStatus() == NodegroupStatus.ACTIVE && (hasUserData || pendingFirst != null || awaitingNodes)) {
                nodeGroup.setStatus(NodegroupStatus.CREATING);
                if (firstGroup && hasUserData) {
                    pendingFirst = new CompletableFuture<>();
                    ownsPendingFirst = true;
                }
            }
            if (hasUserData && nodeGroup.getStatus() == NodegroupStatus.CREATING) {
                nodeGroup.setBootstrapPending(true);
            }
            if (awaitingNodes && nodeGroup.getStatus() == NodegroupStatus.CREATING) {
                awaitNodes(capacityKey, nodegroupName);
            }
            nodeGroupStorage.put(storageKey, nodeGroup);
            if (pendingFirst == null && (nodeGroup.getStatus() != NodegroupStatus.CREATING || !hasUserData)) {
                // Finish a synchronous create under the swap's lock before a waiting delete removes the cluster.
                // With no user data to run and no first node group to wait for, nothing happens outside the lock,
                // so one awaiting its nodes finishes here too: released and taken again, the lock would let a delete
                // waiting on the swap in between, and the node group would get no Auto Scaling group while the delete
                // removed one never made.
                storeNodeGroupWithAutoScalingGroup(accountId, currentCluster, storageKey, nodeGroup);
                if (nodeGroup.getStatus() == NodegroupStatus.ACTIVE) {
                    applyControlPlaneTaint(clusterName);
                }
                return nodeGroup;
            }
            if (ownsPendingFirst) {
                pendingFirstNodeGroups.put(capacityKey, pendingFirst);
            }
        }
        Runnable released = capacityLockReleasedHook;
        if (released != null) {
            released.run();
        }
        if (nodeGroup.getStatus() == NodegroupStatus.CREATING && hasUserData) {
            try {
                applyNodeGroupUserData(currentCluster, nodegroupName, launchTemplateData.getUserData(), nodeGroup);
                nodeGroup.setBootstrapPending(false);
            } catch (Throwable e) {
                synchronized (capacityLock) {
                    if (nodeGroupStorage.get(storageKey)
                            .filter(saved -> arn.equals(saved.getNodegroupArn())).isPresent()) {
                        nodeGroupStorage.delete(storageKey);
                    }
                    forgetNodeGroupAwaitingNodes(capacityKey, nodegroupName);
                    if (ownsPendingFirst) {
                        pendingFirstNodeGroups.remove(capacityKey, pendingFirst);
                        pendingFirst.complete(false);
                    }
                }
                throw e;
            }
        }
        if (pendingFirst != null && !ownsPendingFirst) {
            pendingFirst.join();
        }
        synchronized (capacityLock) {
            boolean stored = false;
            try {
                if (nodeGroupStorage.get(storageKey)
                        .filter(saved -> arn.equals(saved.getNodegroupArn())).isPresent()) {
                    if (nodeGroup.getStatus() == NodegroupStatus.CREATING) {
                        if (!ownsPendingFirst && !isAwaitingNodes(capacityKey, nodegroupName)
                                && firstNodeGroup(clusterKey, accountId).isEmpty()
                                && !config.services().eks().mock() && clusterManager != null) {
                            Cluster refreshedCluster = describeCluster(clusterName);
                            if (applyFirstNodeGroupCapacity(clusterName, nodegroupName, refreshedCluster, nodeGroup)) {
                                awaitNodes(capacityKey, nodegroupName);
                            }
                        }
                        if (nodeGroup.getStatus() == NodegroupStatus.CREATING
                                && !isAwaitingNodes(capacityKey, nodegroupName)) {
                            nodeGroup.setStatus(NodegroupStatus.ACTIVE);
                        }
                    }
                    storeNodeGroupWithAutoScalingGroup(accountId, currentCluster, storageKey, nodeGroup);
                    stored = true;
                    if (nodeGroup.getStatus() == NodegroupStatus.ACTIVE) {
                        applyControlPlaneTaint(clusterName);
                    }
                }
            } finally {
                if (ownsPendingFirst) {
                    pendingFirstNodeGroups.remove(capacityKey, pendingFirst);
                    pendingFirst.complete(stored && nodeGroup.getStatus() == NodegroupStatus.ACTIVE);
                }
            }
        }
        return nodeGroup;
    }

    private void storeNodeGroupWithAutoScalingGroup(String accountId, Cluster cluster, String storageKey,
                                                    Nodegroup nodeGroup) {
        // The node group is already stored, so a node registering meanwhile finds it.
        createNodeGroupAutoScalingGroup(accountId, cluster, nodeGroup);
        nodeGroupStorage.put(storageKey, nodeGroup);
    }

    /**
     * Keeps the running node's control plane taint in step with the cluster's node groups: the node runs user pods
     * only while it stands for a node group's nodes. A cluster not running yet gets it when it is finalized.
     */
    private void applyControlPlaneTaint(String clusterName) {
        if (config.services().eks().mock() || clusterManager == null) {
            return;
        }
        Cluster cluster = describeCluster(clusterName);
        if (cluster.getStatus() == ClusterStatus.ACTIVE && cluster.getContainerId() != null) {
            clusterManager.applyControlPlaneTaint(cluster, cluster.getContainerId());
        }
    }

    /**
     * Load balancing turned on or off by UpdateClusterConfig takes effect at once, as on AWS: k3s's ServiceLB is a
     * server flag, so the node is replaced on its data volume to start with ServiceLB off or on, and its pods restart,
     * as they do on AWS, where turning it off terminates Auto Mode's instances. The readiness poller verifies the new
     * node, as it does one replaced for capacity. A replacement that fails keeps the old node, logged.
     */
    private void replaceNodeForServiceLb(Cluster cluster) {
        try {
            if (!clusterManager.replaceNodeForServiceLb(cluster)) {
                LOG.warnv("EKS cluster {0} keeps its node, which still runs ServiceLB as before, until it is replaced",
                        cluster.getName());
            }
            // Set only now, as for a capacity change: before the swap the poller would verify the old container.
            cluster.setFinalizePending(true);
        } catch (RuntimeException e) {
            cluster.setStatus(ClusterStatus.FAILED);
            LOG.errorv("EKS cluster {0} could not recover after its load balancing changed: {1}", cluster.getName(),
                    e.getMessage());
        }
        storage.put(clusterKey(cluster), cluster);
    }

    /**
     * Changes the shared node's capacity for the first node group. Answers true when a new node was started
     * for it, which the node group then reports as CREATING until the readiness poller finalizes that node.
     */
    private boolean applyFirstNodeGroupCapacity(String clusterName, String nodegroupName,
                                                 Cluster currentCluster, Nodegroup nodeGroup) {
        String selectedType = selectedNodeInstanceType(nodeGroup);
        String previousType = EksClusterManager.nodeInstanceType(currentCluster);
        currentCluster.setNodeInstanceType(selectedType);
        boolean replacedNode = false;
        if (currentCluster.getContainerId() != null && !selectedType.equals(previousType)) {
            try {
                if (clusterManager.restartForNodeCapacity(currentCluster, previousType)) {
                    replacedNode = true;
                } else {
                    nodeGroup.setStatus(NodegroupStatus.CREATE_FAILED);
                    nodeGroup.setHealth(failedNodeGroupHealth(nodegroupName,
                            "Could not apply node capacity; the previous node was restored"));
                }
                // Set only now: before the swap the poller would verify the old container, still
                // answering while it stops. A failed swap restarts the previous node, so it is
                // verified too.
                currentCluster.setFinalizePending(true);
            } catch (RuntimeException e) {
                currentCluster.setNodeInstanceType(previousType);
                currentCluster.setStatus(ClusterStatus.FAILED);
                nodeGroup.setStatus(NodegroupStatus.CREATE_FAILED);
                nodeGroup.setHealth(failedNodeGroupHealth(nodegroupName, e.getMessage()));
                LOG.errorv("EKS cluster {0} could not recover after node capacity change: {1}",
                        clusterName, e.getMessage());
            }
        }
        storage.put(clusterKey(currentCluster), currentCluster);
        return replacedNode;
    }

    private void awaitNodes(String capacityKey, String nodegroupName) {
        nodeGroupsAwaitingNodes.computeIfAbsent(capacityKey, key -> ConcurrentHashMap.newKeySet()).add(nodegroupName);
    }

    private boolean hasNodeGroupsAwaitingNodes(String capacityKey) {
        Set<String> awaiting = nodeGroupsAwaitingNodes.get(capacityKey);
        return awaiting != null && !awaiting.isEmpty();
    }

    private boolean isAwaitingNodes(String capacityKey, String nodegroupName) {
        Set<String> awaiting = nodeGroupsAwaitingNodes.get(capacityKey);
        return awaiting != null && awaiting.contains(nodegroupName);
    }

    private void forgetNodeGroupAwaitingNodes(String capacityKey, String nodegroupName) {
        nodeGroupsAwaitingNodes.computeIfPresent(capacityKey, (key, awaiting) -> {
            awaiting.remove(nodegroupName);
            return awaiting.isEmpty() ? null : awaiting;
        });
    }

    /**
     * Reports the node groups that waited for a replaced node as ACTIVE once the readiness poller has verified it,
     * as EKS reports them ACTIVE once their nodes are up, and applies the control plane taint to the verified node.
     * A group whose launch template user data is still running is left to its create call: once that bootstrap ends,
     * the create call finds the node already verified and reports the group ACTIVE itself.
     */
    private void activateNodeGroupsAwaitingNodes(String accountId, Cluster cluster) {
        String clusterKey = clusterKey(cluster);
        String capacityKey = capacityKey(accountId, clusterKey);
        boolean activated = false;
        synchronized (capacityLock(accountId, clusterKey)) {
            Set<String> awaiting = nodeGroupsAwaitingNodes.remove(capacityKey);
            if (awaiting == null) {
                return;
            }
            for (Nodegroup nodeGroup : listNodeGroupsForCluster(clusterKey, accountId)) {
                if (nodeGroup.getStatus() == NodegroupStatus.CREATING && !nodeGroup.isBootstrapPending()
                        && awaiting.contains(nodeGroup.getNodegroupName())) {
                    nodeGroup.setStatus(NodegroupStatus.ACTIVE);
                    putNodeGroupForAccount(accountId, nodeGroupKey(clusterKey, nodeGroup.getNodegroupName()), nodeGroup);
                    activated = true;
                }
            }
        }
        if (activated && cluster.getContainerId() != null) {
            clusterManager.applyControlPlaneTaint(cluster, cluster.getContainerId());
        }
    }

    /**
     * A node group still CREATING after a restart has no create call left to finish it. One whose launch template
     * user data was running fails, as a restart cannot resume that bootstrap. Any other waits for the restored node,
     * or settles with its cluster when there is no node to wait for.
     */
    private void settleRestoredNodeGroups(String accountId, Cluster cluster) {
        String clusterKey = clusterKey(cluster);
        for (Nodegroup nodeGroup : listNodeGroupsForCluster(clusterKey, accountId)) {
            if (nodeGroup.getStatus() != NodegroupStatus.CREATING) {
                continue;
            }
            if (nodeGroup.isBootstrapPending()) {
                nodeGroup.setBootstrapPending(false);
                nodeGroup.setStatus(NodegroupStatus.CREATE_FAILED);
                nodeGroup.setHealth(failedNodeGroupHealth(nodeGroup.getNodegroupName(),
                        "Floci restarted before the launch template user data of this node group finished, "
                                + "and cannot resume it"));
            } else if (cluster.getStatus() == ClusterStatus.CREATING) {
                awaitNodes(capacityKey(accountId, clusterKey), nodeGroup.getNodegroupName());
                continue;
            } else {
                nodeGroup.setStatus(cluster.getStatus() == ClusterStatus.FAILED
                        ? NodegroupStatus.CREATE_FAILED : NodegroupStatus.ACTIVE);
            }
            putNodeGroupForAccount(accountId, nodeGroupKey(clusterKey, nodeGroup.getNodegroupName()), nodeGroup);
        }
    }

    private String selectedNodeInstanceType(Nodegroup group) {
        String requestedType = group.getInstanceTypes() == null || group.getInstanceTypes().isEmpty()
                ? null : group.getInstanceTypes().getFirst();
        String selectedType = clusterManager.selectNodeInstanceType(requestedType);
        return selectedType != null ? selectedType : EksClusterManager.DEFAULT_NODE_INSTANCE_TYPE;
    }

    /**
     * The release a node group reports: the one requested, else the custom AMI its launch template
     * names, else the release of the recommended EKS optimized AMI for its version and AMI type.
     */
    private String defaultReleaseVersion(String requested, LaunchTemplateData launchTemplateData,
                                         String kubernetesVersion, String amiType) {
        if (requested != null) {
            return requested;
        }
        if (launchTemplateData != null && launchTemplateData.getImageId() != null
                && !launchTemplateData.getImageId().isBlank()) {
            return launchTemplateData.getImageId();
        }
        return EksAmiReleaseVersions.recommended(clusterManager == null ? null : clusterManager.imageCatalog(),
                kubernetesVersion, amiType).orElse(kubernetesVersion + "-eks-1");
    }

    private LaunchTemplateData validateLaunchTemplate(String region, Object launchTemplateObj) {
        if (!(launchTemplateObj instanceof Map<?, ?> map)) {
            return null;
        }

        String id = asNonBlankString(map.get("id"));
        String name = asNonBlankString(map.get("name"));
        String version = asNonBlankString(map.get("version"));

        if ((id != null && name != null) || (id == null && name == null)) {
            throw new AwsException("InvalidParameterException",
                    "You must specify either the launch template ID or the launch template name in the request, but not both.",
                    400);
        }

        try {
            return ec2Service.resolveLaunchTemplateData(region, id, name, version);
        } catch (AwsException e) {
            switch (e.getErrorCode()) {
                case "InvalidLaunchTemplateId.NotFound", "InvalidLaunchTemplateName.NotFoundException" ->
                    throw new AwsException("InvalidParameterException",
                            "Launch template could not be found : " + e.getMessage(), 400);
                case "InvalidLaunchTemplateVersion.NotFound", "InvalidLaunchTemplateVersion.Malformed" ->
                    throw new AwsException("InvalidParameterException", e.getMessage(), 400);
                default -> throw e;
            }
        }
    }

    private static String asNonBlankString(Object val) {
        if (val == null) {
            return null;
        }
        String s = val.toString().trim();
        return s.isEmpty() ? null : s;
    }

    public Nodegroup describeNodeGroup(String clusterName, String nodegroupName) {
        describeCluster(clusterName);
        return nodeGroupStorage.get(nodeGroupKey(requestClusterKey(clusterName), nodegroupName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No nodegroup found for name: " + nodegroupName, 404));
    }

    public List<String> listNodeGroups(String clusterName) {
        describeCluster(clusterName);
        String prefix = requestClusterKey(clusterName) + "/";
        return nodeGroupStorage.scan(key -> key.startsWith(prefix)).stream()
                .map(Nodegroup::getNodegroupName)
                .collect(Collectors.toList());
    }

    /** Serializes node group capacity changes and cluster deletion; taken before clustersBeingDeleted. */
    private Object capacityLock(String accountId, String clusterKey) {
        return nodeGroupCapacityLocks.computeIfAbsent(capacityKey(accountId, clusterKey), ignored -> new Object());
    }

    private static String capacityKey(String accountId, String clusterKey) {
        return accountId + "/" + clusterKey;
    }

    /**
     * UpdateNodegroupVersion: moves a node group to a Kubernetes version, an AMI release or a launch template version.
     * Only what the node group reports changes. Its nodes are the cluster's one shared node, which already runs the
     * control plane's version, so none is replaced and the update is complete at once.
     */
    public Update updateNodegroupVersion(String clusterName, String nodegroupName,
                                         UpdateNodegroupVersionRequest requested) {
        UpdateNodegroupVersionRequest request = requested != null ? requested
                : new UpdateNodegroupVersionRequest(null, null, null, null, null);
        Cluster found = requireClusterInRequestRegion(clusterName);
        String key = clusterKey(found);
        synchronized (capacityLock(regionResolver.getAccountId(), key)) {
            Cluster cluster = requireClusterInRequestRegion(clusterName);
            Nodegroup nodeGroup = describeNodeGroup(clusterName, nodegroupName);
            Optional<Update> replayed = replayedUpdate(request.clientRequestToken(),
                    token -> addons.findNodegroupUpdateByToken(cluster, nodegroupName, token),
                    previous -> previous.nodegroupRequest().equals(request));
            if (replayed.isPresent()) {
                return replayed.get();
            }
            EksAddonService.requireActiveCluster(cluster);
            if (nodeGroup.getStatus() != NodegroupStatus.ACTIVE) {
                throw new AwsException("ResourceInUseException",
                        "Nodegroup must be ACTIVE, but was " + nodeGroup.getStatus(), 409);
            }

            String region = resolveClusterRegion(cluster);
            validateLaunchTemplate(region, request.launchTemplate());
            LaunchTemplate template = request.launchTemplate() == null ? null
                    : requireSameLaunchTemplate(region, nodeGroup, request.launchTemplate());
            LaunchTemplateData templateData = template == null ? null : template.getData();
            requireCustomAmiFromTemplate(nodeGroup, templateData, request);

            String current = nodeGroup.getVersion() != null ? nodeGroup.getVersion() : cluster.getVersion();
            String version = request.version() != null ? request.version() : current;
            if (request.version() != null) {
                requireNodeGroupVersion(cluster, nodeGroup, version);
            }
            requireReleaseOfVersion(request.releaseVersion(), version);
            // A launch template without a custom AMI changes the nodes' configuration, not their AMI.
            boolean keepsRelease = template != null && !usesCustomAmi(templateData)
                    && request.version() == null && request.releaseVersion() == null;
            String release = keepsRelease ? nodeGroup.getReleaseVersion()
                    : defaultReleaseVersion(request.releaseVersion(), templateData, version, nodeGroup.getAmiType());

            List<UpdateParam> params = new ArrayList<>();
            if (template == null || request.version() != null || request.releaseVersion() != null) {
                params.add(new UpdateParam("Version", version));
                params.add(new UpdateParam("ReleaseVersion", release));
            }
            if (template != null) {
                String templateVersion = template.getLatestVersionNumber();
                params.add(new UpdateParam("LaunchTemplateName", template.getLaunchTemplateName()));
                params.add(new UpdateParam("LaunchTemplateVersion", templateVersion));
                nodeGroup.setLaunchTemplate(withVersion((Map<?, ?>) nodeGroup.getLaunchTemplate(), templateVersion));
            }
            nodeGroup.setVersion(version);
            nodeGroup.setReleaseVersion(release);
            nodeGroup.setModifiedAt(Instant.now());
            nodeGroupStorage.put(nodeGroupKey(key, nodegroupName), nodeGroup);
            LOG.infov("Updated nodegroup {0} of EKS cluster {1} to Kubernetes {2}, release {3}", nodegroupName,
                    clusterName, version, release);
            return addons.recordNodegroupVersionUpdate(cluster, nodegroupName, params, request);
        }
    }

    /** Up to the control plane's version, and back to the previous one, as a cluster rollback needs. */
    private static void requireNodeGroupVersion(Cluster cluster, Nodegroup nodeGroup, String version) {
        int next = requestedMinorVersion(version);
        int controlPlane = minorVersion(cluster.getVersion());
        if (next > controlPlane) {
            throw new AwsException("InvalidParameterException", "Nodegroup Kubernetes version " + version
                    + " is newer than the cluster's version " + cluster.getVersion(), 400);
        }
        int current = nodeGroup.getVersion() != null && K8S_VERSION_PATTERN.matcher(nodeGroup.getVersion()).matches()
                ? minorVersion(nodeGroup.getVersion()) : next;
        boolean tooFarBack = next < current && (next < current - 1 || next < controlPlane - 1);
        if (tooFarBack || controlPlane - next > MAX_KUBELET_MINOR_SKEW) {
            throw new AwsException("InvalidParameterException", "Unsupported Kubernetes version update of a nodegroup "
                    + "from " + nodeGroup.getVersion() + " to " + version, 400);
        }
        if (!EksClusterManager.SUPPORTED_K8S_VERSIONS.containsKey(version)) {
            throw new AwsException("InvalidParameterException", "unsupported Kubernetes version", 400);
        }
    }

    /** Amazon Linux releases and Floci's own start with their Kubernetes version; Bottlerocket's do not name it. */
    private static void requireReleaseOfVersion(String release, String version) {
        Matcher named = release == null ? null : RELEASE_OF_VERSION.matcher(release);
        if (named != null && named.matches() && !named.group(1).equals(version)) {
            throw new AwsException("InvalidParameterException", "Requested release version " + release
                    + " is not valid for kubernetes version " + version, 400);
        }
    }

    /** A custom AMI comes from the launch template only, and a node group never switches between having one and not. */
    private static void requireCustomAmiFromTemplate(Nodegroup nodeGroup, LaunchTemplateData templateData,
                                                     UpdateNodegroupVersionRequest request) {
        if (!usesCustomAmi(templateData) && !usesCustomAmi(nodeGroup)) {
            return;
        }
        String field = request.version() != null ? "kubernetesVersion"
                : request.releaseVersion() != null ? "releaseVersion" : null;
        if (field != null) {
            throw new AwsException("InvalidParameterException",
                    "You cannot specify the field " + field + " when using custom AMIs.", 400);
        }
        if (templateData == null) {
            throw new AwsException("InvalidParameterException",
                    "A nodegroup with a custom AMI is updated with a new version of its launch template", 400);
        }
        if (!usesCustomAmi(templateData)) {
            throw new AwsException("InvalidParameterException", "The launch template version must specify an AMI, "
                    + "because nodegroup " + nodeGroup.getNodegroupName() + " uses a custom AMI", 400);
        }
        if (!usesCustomAmi(nodeGroup)) {
            throw new AwsException("InvalidParameterException", "The launch template version must not specify an AMI, "
                    + "because nodegroup " + nodeGroup.getNodegroupName() + " does not use a custom AMI", 400);
        }
    }

    private static boolean usesCustomAmi(LaunchTemplateData templateData) {
        return templateData != null && templateData.getImageId() != null && !templateData.getImageId().isBlank();
    }

    /** A node group with a custom AMI reports the AMI as its release, see {@link #defaultReleaseVersion}. */
    private static boolean usesCustomAmi(Nodegroup nodeGroup) {
        return nodeGroup.getReleaseVersion() != null && nodeGroup.getReleaseVersion().startsWith("ami-");
    }

    /**
     * The launch template the request names, which must be the one the node group was created with, at the version it
     * names. {@code $Latest}, {@code $Default} and no version become the number they stand for now, which
     * {@link LaunchTemplate#getLatestVersionNumber} of the copy holds.
     */
    private LaunchTemplate requireSameLaunchTemplate(String region, Nodegroup nodeGroup, Map<?, ?> requested) {
        if (!(nodeGroup.getLaunchTemplate() instanceof Map<?, ?> created)) {
            throw new AwsException("InvalidParameterException", "Nodegroup " + nodeGroup.getNodegroupName()
                    + " was not created with a launch template, so it cannot be updated with one", 400);
        }
        String version = asNonBlankString(requested.get("version"));
        LaunchTemplate template = ec2Service.describeLaunchTemplateVersions(region,
                asNonBlankString(requested.get("id")), asNonBlankString(requested.get("name")),
                List.of(version != null ? version : "$Default")).getFirst();
        if (!template.getLaunchTemplateId().equals(asNonBlankString(created.get("id")))
                && !template.getLaunchTemplateName().equals(asNonBlankString(created.get("name")))) {
            throw new AwsException("InvalidParameterException", "Nodegroup " + nodeGroup.getNodegroupName()
                    + " can only be updated with the launch template it was created with", 400);
        }
        return template;
    }

    /** Keeps the id or name the node group was created with, which a caller compares with its own configuration. */
    private static Map<String, Object> withVersion(Map<?, ?> launchTemplate, String version) {
        Map<String, Object> updated = new HashMap<>();
        launchTemplate.forEach((member, value) -> updated.put(String.valueOf(member), value));
        updated.put("version", version);
        return updated;
    }

    public Nodegroup deleteNodeGroup(String clusterName, String nodegroupName) {
        String clusterKey = requestClusterKey(clusterName);
        Object capacityLock = capacityLock(regionResolver.getAccountId(), clusterKey);
        Nodegroup nodeGroup;
        synchronized (capacityLock) {
            nodeGroup = describeNodeGroup(clusterName, nodegroupName);
            deleteNodeGroupAutoScalingGroup(regionResolver.getAccountId(), regionOfKey(clusterKey), nodeGroup);
            nodeGroup.setStatus(NodegroupStatus.DELETING);
            nodeGroup.setModifiedAt(Instant.now());
            nodeGroupStorage.delete(nodeGroupKey(clusterKey, nodegroupName));
            if (addons != null) {
                addons.deleteNodegroupUpdates(requireClusterInRequestRegion(clusterName), nodegroupName);
            }
            forgetNodeGroupAwaitingNodes(capacityKey(regionResolver.getAccountId(), clusterKey), nodegroupName);
        }
        applyControlPlaneTaint(clusterName);
        return nodeGroup;
    }

    public synchronized FargateProfile createFargateProfile(String clusterName, CreateFargateProfileRequest request) {
        Cluster cluster = describeCluster(clusterName);

        String fargateProfileName = request.getFargateProfileName();
        if (fargateProfileName == null || fargateProfileName.isBlank()) {
            throw new AwsException("InvalidParameterException", "Fargate profile name is required", 400);
        }
        if (request.getPodExecutionRoleArn() == null || request.getPodExecutionRoleArn().isBlank()) {
            throw new AwsException("InvalidParameterException", "podExecutionRoleArn is required", 400);
        }

        String storageKey = fargateProfileKey(clusterKey(cluster), fargateProfileName);
        if (fargateProfileStorage.get(storageKey).isPresent()) {
            throw new AwsException("ResourceInUseException",
                    "Fargate profile already exists: " + fargateProfileName, 409);
        }

        String region = resolveClusterRegion(cluster);
        String accountId = regionResolver.getAccountId();
        String id = UUID.randomUUID().toString();
        String arn = AwsArnUtils.Arn.of("eks", region, accountId,
                "fargateprofile/" + clusterName + "/" + fargateProfileName + "/" + id).toString();

        FargateProfile profile = new FargateProfile();
        profile.setFargateProfileName(fargateProfileName);
        profile.setFargateProfileArn(arn);
        profile.setClusterName(clusterName);
        profile.setAccountId(accountId);
        profile.setCreatedAt(Instant.now());
        profile.setPodExecutionRoleArn(request.getPodExecutionRoleArn());
        profile.setSubnets(request.getSubnets() != null ? request.getSubnets() : List.of());
        profile.setSelectors(request.getSelectors() != null ? request.getSelectors() : List.of());
        profile.setStatus(FargateProfileStatus.ACTIVE);
        profile.setHealth(defaultFargateProfileHealth());
        profile.setTags(request.getTags() != null ? new HashMap<>(request.getTags()) : new HashMap<>());

        fargateProfileStorage.put(storageKey, profile);
        deletedFargateArns.delete(deletedFargatePrefix(cluster) + fargateProfileName);
        return profile;
    }

    public FargateProfile describeFargateProfile(String clusterName, String fargateProfileName) {
        describeCluster(clusterName);
        return fargateProfileStorage.get(fargateProfileKey(requestClusterKey(clusterName), fargateProfileName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No fargate profile found for name: " + fargateProfileName, 404));
    }

    public List<String> listFargateProfiles(String clusterName) {
        describeCluster(clusterName);
        String prefix = requestClusterKey(clusterName) + "/";
        return fargateProfileStorage.scan(key -> key.startsWith(prefix)).stream()
                .map(FargateProfile::getFargateProfileName)
                .collect(Collectors.toList());
    }

    private static String deletedFargatePrefix(Cluster cluster) {
        return cluster.getArn() + "/" + Objects.toString(cluster.getCreatedAt()) + "/";
    }

    private synchronized Optional<String> fargateAuthorizationArn(Cluster cluster, String name) {
        return fargateProfileStorage.get(fargateProfileKey(clusterKey(cluster), name))
                .map(FargateProfile::getFargateProfileArn)
                .or(() -> deletedFargateArns.get(deletedFargatePrefix(cluster) + name));
    }

    public synchronized FargateProfile deleteFargateProfile(String clusterName, String fargateProfileName) {
        FargateProfile profile = describeFargateProfile(clusterName, fargateProfileName);
        deletedFargateArns.put(deletedFargatePrefix(describeCluster(clusterName)) + fargateProfileName,
                profile.getFargateProfileArn());
        profile.setStatus(FargateProfileStatus.DELETING);
        fargateProfileStorage.delete(fargateProfileKey(requestClusterKey(clusterName), fargateProfileName));
        return profile;
    }

    @Override
    public String serviceKey() {
        return "eks";
    }

    /** EKS models no {@code responseCode} on either tag write, so both answer 200. */
    @Override
    public int tagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public int untagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public void tagResource(String region, String resourceArn, Map<String, String> tags) {
        ReservedTags.rejectReservedTagsOnUpdate(tags);
        retag(resourceArn, current -> {
            Map<String, String> next = new HashMap<>(current);
            next.putAll(tags);
            return next;
        });
    }

    @Override
    public void untagResource(String region, String resourceArn, List<String> tagKeys) {
        retag(resourceArn, current -> {
            Map<String, String> next = new HashMap<>(current);
            if (tagKeys != null) {
                tagKeys.forEach(next::remove);
            }
            return next;
        });
    }

    @Override
    public Map<String, String> listTags(String region, String resourceArn) {
        return retag(resourceArn, UnaryOperator.identity());
    }

    public void tagResource(String resourceArn, Map<String, String> tags) {
        tagResource(null, resourceArn, tags);
    }

    public void untagResource(String resourceArn, List<String> tagKeys) {
        untagResource(null, resourceArn, tagKeys);
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        return listTags(null, resourceArn);
    }

    /**
     * Applies {@code edit} to the tags of the resource {@code resourceArn} names and returns them.
     * TagResource takes a cluster, node group, Fargate profile, add-on, pod identity association or
     * access entry ARN; each child ARN names its cluster as the segment after the resource type, and the
     * resource found is the one whose ARN is the whole of {@code resourceArn}. One change at a time, each
     * giving the resource a new map, so a lookup that takes no lock reads one whole set.
     */
    private Map<String, String> retag(String resourceArn, UnaryOperator<Map<String, String>> edit) {
        synchronized (tagLock) {
            return retagHoldingLock(resourceArn, edit);
        }
    }

    private Map<String, String> retagHoldingLock(String resourceArn, UnaryOperator<Map<String, String>> edit) {
        String resource = AwsArnUtils.isArnFor(resourceArn, "eks") ? AwsArnUtils.parse(resourceArn).resource() : "";
        String[] parts = resource.split("/", -1);
        boolean child = !"cluster".equals(parts[0]);
        if (parts.length < (child ? 3 : 2) || parts[1].isEmpty() || (child && parts[2].isEmpty())) {
            throw new AwsException("BadRequestException", "Invalid resource ARN: " + resourceArn, 400);
        }
        String clusterName = parts[1];
        String childName = child ? parts[2] : "";
        // The ARN names the Region its cluster is in, and cluster names are unique only within one.
        String clusterKey = clusterKey(AwsArnUtils.parse(resourceArn).region(), clusterName);
        UnaryOperator<Map<String, String>> change = current -> {
            Map<String, String> next = edit.apply(current);
            if (!next.equals(current)) {
                checkTagLimits(next);
            }
            return next;
        };
        TaggableReads reads = new TaggableReads(storage::get, nodeGroupStorage::get, fargateProfileStorage::get);
        Optional<Map<String, String>> tags = switch (parts[0]) {
            case "cluster", "nodegroup", "fargateprofile" ->
                    taggable(parts[0], clusterKey, childName, resourceArn, reads)
                            .map(found -> applyTags(found.tags(), change, found.retag()));
            case "addon" -> addons == null ? Optional.empty() : storage.get(clusterKey)
                    .flatMap(cluster -> addons.retag(cluster, childName, resourceArn, change));
            case "podidentityassociation" -> podIdentityAssociations == null ? Optional.empty()
                    : storage.get(clusterKey)
                            .flatMap(cluster -> podIdentityAssociations.retag(cluster, childName, resourceArn, change));
            case "access-entry" -> accessEntries == null ? Optional.empty() : storage.get(clusterKey)
                    .flatMap(cluster -> accessEntries.retag(cluster, resourceArn, change));
            default -> Optional.empty();
        };
        return tags.orElseThrow(() -> new AwsException("NotFoundException",
                "Resource not found: " + resourceArn, 404));
    }

    /**
     * The tags of the cluster, node group, Fargate profile, add-on, Pod Identity association or access entry whose
     * ARN is {@code arn} in {@code account}, read in place where the tag handlers read them and matched on the whole
     * ARN each records; none when there is no such resource.
     */
    Map<String, String> tagsInAccount(String account, String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] parts = parsed.resource().split("/", -1);
        if (parts.length < 2 || parts[1].isEmpty()) {
            return Map.of();
        }
        String clusterKey = clusterKey(parsed.region(), parts[1]);
        String child = parts.length > 2 ? parts[2] : "";
        TaggableReads reads = new TaggableReads(
                key -> AccountAwareStorageBackend.readInAccount(storage, account, key),
                key -> AccountAwareStorageBackend.readInAccount(nodeGroupStorage, account, key),
                key -> AccountAwareStorageBackend.readInAccount(fargateProfileStorage, account, key));
        Optional<Cluster> cluster = reads.cluster().apply(clusterKey);
        Optional<Map<String, String>> tags = switch (parts[0]) {
            case "cluster", "nodegroup", "fargateprofile" -> taggable(parts[0], clusterKey, child, arn, reads)
                    .map(Taggable::tags);
            case "addon" -> addons == null ? Optional.empty()
                    : cluster.flatMap(found -> addons.tagsInAccount(account, found, child, arn));
            case "podidentityassociation" -> podIdentityAssociations == null ? Optional.empty()
                    : cluster.flatMap(found -> podIdentityAssociations.tagsInAccount(account, found, child, arn));
            case "access-entry" -> accessEntries == null ? Optional.empty()
                    : cluster.flatMap(found -> accessEntries.tagsInAccount(account, found, arn));
            default -> Optional.empty();
        };
        return tags.orElse(Map.of());
    }

    /**
     * The access entry whose ARN is {@code arn} in {@code account}, read in place in the cluster the ARN names and
     * matched on the whole ARN it records, as {@link #tagsInAccount} reads its tags; none when there is no such entry.
     */
    Optional<AccessEntry> accessEntryInAccount(String account, String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] parts = parsed.resource().split("/", -1);
        if (accessEntries == null || parts.length < 2 || !"access-entry".equals(parts[0]) || parts[1].isEmpty()) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(storage, account, clusterKey(parsed.region(), parts[1]))
                .flatMap(cluster -> accessEntries.entryInAccount(account, cluster, arn));
    }

    /** How a cluster, node group or Fargate profile is read by its key: in the request's account, or in a given one. */
    private record TaggableReads(Function<String, Optional<Cluster>> cluster,
                                 Function<String, Optional<Nodegroup>> nodegroup,
                                 Function<String, Optional<FargateProfile>> fargateProfile) {}

    /** A cluster, node group or Fargate profile found for its tags: the tags it holds, and how to store new ones. */
    private record Taggable(Map<String, String> tags, Consumer<Map<String, String>> retag) {}

    /**
     * The cluster, node group or Fargate profile of {@code type} whose ARN is the whole of {@code arn}, read through
     * {@code reads} by its cluster's key and its own name. Tag changes and tag reads both find it here, so they agree
     * on which resource an ARN names.
     */
    private Optional<Taggable> taggable(String type, String clusterKey, String name, String arn, TaggableReads reads) {
        return switch (type) {
            case "cluster" -> reads.cluster().apply(clusterKey).filter(cluster -> arn.equals(cluster.getArn()))
                    .map(cluster -> new Taggable(cluster.getTags(), next -> {
                        cluster.setTags(new HashMap<>(next));
                        storage.put(clusterKey, cluster);
                    }));
            case "nodegroup" -> reads.nodegroup().apply(nodeGroupKey(clusterKey, name))
                    .filter(nodegroup -> arn.equals(nodegroup.getNodegroupArn()))
                    .map(nodegroup -> new Taggable(nodegroup.getTags(), next -> {
                        nodegroup.setTags(new HashMap<>(next));
                        nodeGroupStorage.put(nodeGroupKey(clusterKey, name), nodegroup);
                    }));
            case "fargateprofile" -> reads.fargateProfile().apply(fargateProfileKey(clusterKey, name))
                    .filter(profile -> arn.equals(profile.getFargateProfileArn()))
                    .map(profile -> new Taggable(profile.getTags(), next -> {
                        profile.setTags(new HashMap<>(next));
                        fargateProfileStorage.put(fargateProfileKey(clusterKey, name), profile);
                    }));
            default -> Optional.empty();
        };
    }

    /** The TagMap limits: at most 50 tags, keys of 1 to 128 characters and values of at most 256. */
    private static void checkTagLimits(Map<String, String> tags) {
        if (tags.size() > 50) {
            throw new AwsException("BadRequestException", "Too many tags: maximum is 50", 400);
        }
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            if (tag.getKey() == null || tag.getKey().isEmpty() || tag.getKey().length() > 128) {
                throw new AwsException("BadRequestException", "Invalid tag key: " + tag.getKey(), 400);
            }
            if (tag.getValue() == null || tag.getValue().length() > 256) {
                throw new AwsException("BadRequestException", "Invalid tag value for key: " + tag.getKey(), 400);
            }
        }
    }

    /** The tags {@code change} makes of {@code current}, handed to {@code store} only when they differ. */
    private static Map<String, String> applyTags(Map<String, String> current,
                                                 UnaryOperator<Map<String, String>> change,
                                                 Consumer<Map<String, String>> store) {
        Map<String, String> next = Map.copyOf(change.apply(current != null ? current : Map.of()));
        if (!next.equals(current)) {
            store.accept(next);
        }
        return next;
    }

    /**
     * Validates every requested subnet and returns the VPC they belong to.
     *
     * CreateCluster carries no vpcId — real EKS derives it from the subnets, and
     * #1942 reported resourcesVpcConfig.vpcId coming back blank because the
     * Subnet that requireSubnet already resolves was discarded here.
     *
     * @return the vpcId of the requested subnets, or null when none were given
     */
    private String validateSubnetsAndResolveVpcId(String region, ResourcesVpcConfig vpcConfig) {
        if (vpcConfig == null || vpcConfig.getSubnetIds() == null) {
            return null;
        }
        String vpcId = null;
        for (String subnetId : vpcConfig.getSubnetIds()) {
            String subnetVpcId;
            try {
                subnetVpcId = ec2Service.requireSubnet(region, subnetId).getVpcId();
            } catch (AwsException e) {
                throw new AwsException("InvalidParameterException",
                        "Subnet ID '" + subnetId + "' does not exist", 400);
            }
            if (vpcId != null && !vpcId.equals(subnetVpcId)) {
                throw new AwsException("InvalidParameterException",
                        "Subnet ID '" + subnetId + "' is in VPC '" + subnetVpcId
                                + "', not in VPC '" + vpcId + "' of the other subnets", 400);
            }
            vpcId = subnetVpcId;
        }
        return vpcId;
    }

    /** The public access CIDR checks CreateCluster and UpdateClusterConfig share. */
    private static void requireValidPublicAccessCidrs(List<String> cidrs, String ipFamily) {
        if (cidrs == null) {
            return;
        }
        for (String cidr : cidrs) {
            if (!SecurityGroupPolicy.validCidr(cidr)) {
                throw new AwsException("InvalidParameterException",
                        "The specified parameter resourcesVpcConfig.publicAccessCidrs is not valid: "
                                + cidr, 400);
            }
            if (cidr.contains(":") && !"ipv6".equals(ipFamily)) {
                throw new AwsException("InvalidParameterException",
                        "The specified parameter resourcesVpcConfig.publicAccessCidrs is not valid: "
                                + cidr + ". IPv6 blocks cannot be added to IPv4 clusters.", 400);
            }
        }
    }

    private ResourcesVpcConfig buildVpcConfigResponse(ResourcesVpcConfig request, String resolvedVpcId,
                                                      String ipFamily) {
        ResourcesVpcConfig response = new ResourcesVpcConfig();
        if (request != null) {
            response.setSubnetIds(request.getSubnetIds() != null ? request.getSubnetIds() : List.of());
            response.setSecurityGroupIds(request.getSecurityGroupIds() != null ? request.getSecurityGroupIds() : List.of());
            // A caller-supplied vpcId still wins; otherwise fall back to the one
            // the subnets resolved to, and only then to empty.
            String vpcId = request.getVpcId() != null && !request.getVpcId().isBlank()
                    ? request.getVpcId()
                    : (resolvedVpcId != null ? resolvedVpcId : "");
            response.setVpcId(vpcId);
            response.setEndpointPublicAccess(
                    request.getEndpointPublicAccess() != null ? request.getEndpointPublicAccess() : Boolean.TRUE);
            response.setEndpointPrivateAccess(
                    request.getEndpointPrivateAccess() != null ? request.getEndpointPrivateAccess() : Boolean.FALSE);
            requireValidPublicAccessCidrs(request.getPublicAccessCidrs(), ipFamily);
            response.setPublicAccessCidrs(
                    request.getPublicAccessCidrs() != null ? request.getPublicAccessCidrs()
                            : defaultPublicAccessCidrs(ipFamily));
            response.setControlPlaneEgressMode(requireEgressMode(request.getControlPlaneEgressMode()));
        } else {
            response.setSubnetIds(List.of());
            response.setSecurityGroupIds(List.of());
            response.setVpcId("");
            response.setEndpointPublicAccess(Boolean.TRUE);
            response.setEndpointPrivateAccess(Boolean.FALSE);
            response.setPublicAccessCidrs(defaultPublicAccessCidrs(ipFamily));
        }
        // AWS reports AWS_MANAGED for a cluster that named no mode.
        if (response.getControlPlaneEgressMode() == null) {
            response.setControlPlaneEgressMode("AWS_MANAGED");
        }
        return response;
    }

    public static final String DEFAULT_SERVICE_IPV4_CIDR = "10.100.0.0/16";
    public static final String ALTERNATIVE_SERVICE_IPV4_CIDR = "172.20.0.0/16";
    public static final String DEFAULT_K8S_VERSION = "1.29";
    public static final Pattern K8S_VERSION_PATTERN = Pattern.compile("^1\\.(\\d+)$");
    public static final int MIN_SUPPORTED_K8S_MINOR = 28;
    private static final int MAX_KUBELET_MINOR_SKEW = 3;
    private static final Pattern RELEASE_OF_VERSION = Pattern.compile("^(1\\.\\d+)(?:\\.\\d+-\\d{8}|-eks-\\d+)$");
    /** How long the node of a new version may take to become ready. Its old node is gone by then. */
    Duration versionUpdateReadyTimeout = Duration.ofMinutes(15);

    static void validateServiceIpv4Cidr(String cidr) {
        if (cidr == null || !SecurityGroupPolicy.validCidr(cidr)) {
            throw new AwsException("InvalidParameterException",
                    "The specified parameter kubernetesNetworkConfig.serviceIpv4Cidr is not valid: " + cidr, 400);
        }
        int slash = cidr.indexOf('/');
        int prefix;
        try {
            prefix = Integer.parseInt(cidr.substring(slash + 1));
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterException",
                    "The specified parameter kubernetesNetworkConfig.serviceIpv4Cidr is not valid: " + cidr, 400);
        }
        if (prefix < 12 || prefix > 24) {
            throw new AwsException("InvalidParameterException",
                    "The specified parameter kubernetesNetworkConfig.serviceIpv4Cidr must have a prefix between /12 and /24: " + cidr, 400);
        }
        if (!Ipv4Cidrs.contains("10.0.0.0/8", cidr)
                && !Ipv4Cidrs.contains("172.16.0.0/12", cidr)
                && !Ipv4Cidrs.contains("192.168.0.0/16", cidr)) {
            throw new AwsException("InvalidParameterException",
                    "The specified parameter kubernetesNetworkConfig.serviceIpv4Cidr must fall within RFC 1918 private address ranges: " + cidr, 400);
        }
    }

    String resolveClusterVpcCidr(String region, String vpcId) {
        if (ec2Service != null && vpcId != null && !vpcId.isBlank()) {
            try {
                Vpc vpc = ec2Service.requireVpc(region, vpcId);
                if (vpc.getCidrBlock() != null && !vpc.getCidrBlock().isBlank()) {
                    return vpc.getCidrBlock();
                }
            } catch (Exception e) {
                LOG.debugv("Could not resolve VPC CIDR for vpc {0}: {1}", vpcId, e.getMessage());
            }
        }
        return null;
    }

    private KubernetesNetworkConfig buildNetworkConfig(KubernetesNetworkConfig request, String vpcCidr) {
        KubernetesNetworkConfig config = new KubernetesNetworkConfig();
        String requestedCidr = request != null ? request.getServiceIpv4Cidr() : null;
        String resolvedCidr;
        if (requestedCidr != null && !requestedCidr.isBlank()) {
            validateServiceIpv4Cidr(requestedCidr);
            if (vpcCidr != null && Ipv4Cidrs.overlaps(requestedCidr, vpcCidr)) {
                throw new AwsException("InvalidParameterException",
                        "The specified service IPv4 CIDR " + requestedCidr + " overlaps with the VPC CIDR " + vpcCidr, 400);
            }
            resolvedCidr = requestedCidr;
        } else {
            if (vpcCidr != null && Ipv4Cidrs.overlaps(DEFAULT_SERVICE_IPV4_CIDR, vpcCidr)) {
                if (Ipv4Cidrs.overlaps(ALTERNATIVE_SERVICE_IPV4_CIDR, vpcCidr)) {
                    throw new AwsException("InvalidParameterException",
                            "Default service IPv4 CIDR blocks (10.100.0.0/16 and 172.20.0.0/16) overlap with the VPC CIDR "
                                    + vpcCidr + ". Please specify a non-overlapping serviceIpv4Cidr.", 400);
                }
                resolvedCidr = ALTERNATIVE_SERVICE_IPV4_CIDR;
            } else {
                resolvedCidr = DEFAULT_SERVICE_IPV4_CIDR;
            }
        }
        config.setServiceIpv4Cidr(resolvedCidr);
        config.setIpFamily(resolveIpFamily(request));
        config.setElasticLoadBalancing(request != null ? request.getElasticLoadBalancing() : null);
        return config;
    }

    private static String resolveIpFamily(KubernetesNetworkConfig request) {
        String ipFamily = request != null && request.getIpFamily() != null ? request.getIpFamily() : "ipv4";
        if (!"ipv4".equals(ipFamily) && !"ipv6".equals(ipFamily)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid ipFamily '" + ipFamily + "'. Valid values: ipv4 | ipv6", 400);
        }
        return ipFamily;
    }

    static Logging defaultLogging() {
        return new Logging(List.of(new LogSetup(new ArrayList<>(ALL_LOG_TYPES), false)));
    }

    private Logging buildLogging(Logging requestedLogging) {
        if (requestedLogging == null || requestedLogging.getClusterLogging() == null
                || requestedLogging.getClusterLogging().isEmpty()) {
            return defaultLogging();
        }

        Set<String> enabledTypes = new LinkedHashSet<>();
        Set<String> specifiedTypes = new HashSet<>();

        for (LogSetup setup : requestedLogging.getClusterLogging()) {
            if (setup == null || setup.getTypes() == null) {
                continue;
            }
            for (String type : setup.getTypes()) {
                if (!ALL_LOG_TYPES.contains(type)) {
                    throw new AwsException("InvalidParameterException",
                            "'" + type + "' is not a valid log type", 400);
                }
                specifiedTypes.add(type);
                if (Boolean.TRUE.equals(setup.getEnabled())) {
                    enabledTypes.add(type);
                } else {
                    enabledTypes.remove(type);
                }
            }
        }

        if (specifiedTypes.isEmpty()) {
            return defaultLogging();
        }

        List<String> enabledList = ALL_LOG_TYPES.stream()
                .filter(enabledTypes::contains)
                .collect(Collectors.toList());
        List<String> disabledList = ALL_LOG_TYPES.stream()
                .filter(t -> !enabledTypes.contains(t))
                .collect(Collectors.toList());

        List<LogSetup> entries = new ArrayList<>();
        if (!enabledList.isEmpty()) {
            entries.add(new LogSetup(enabledList, true));
        }
        if (!disabledList.isEmpty()) {
            entries.add(new LogSetup(disabledList, false));
        }

        return new Logging(entries);
    }

    private List<EncryptionConfig> buildEncryptionConfig(List<EncryptionConfig> requestedConfigs) {
        if (requestedConfigs == null || requestedConfigs.isEmpty()) {
            return null;
        }
        if (requestedConfigs.size() > 1) {
            throw new AwsException("InvalidParameterException",
                    "Only one encryption configuration is allowed", 400);
        }
        EncryptionConfig config = requestedConfigs.getFirst();
        // AWS: Resources is optional, "this field no longer affects which resources are encrypted", and
        // "secrets" is the only supported value.
        boolean resourcesOmitted = config != null && (config.getResources() == null || config.getResources().isEmpty());
        if (config == null || !(resourcesOmitted || List.of("secrets").equals(config.getResources()))) {
            throw new AwsException("InvalidParameterException",
                    "Invalid k8s resource and provider for encryption", 400);
        }
        if (config.getProvider() == null || config.getProvider().getKeyArn() == null
                || config.getProvider().getKeyArn().isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "Invalid k8s resource and provider for encryption", 400);
        }
        return List.of(new EncryptionConfig(List.of("secrets"), new Provider(config.getProvider().getKeyArn())));
    }

    private static String nodeGroupKey(String clusterKey, String nodegroupName) {
        return clusterKey + "/" + nodegroupName;
    }

    private static String fargateProfileKey(String clusterKey, String fargateProfileName) {
        return clusterKey + "/" + fargateProfileName;
    }

    private NodegroupScalingConfig defaultScalingConfig() {
        NodegroupScalingConfig scalingConfig = new NodegroupScalingConfig();
        scalingConfig.setMinSize(1);
        scalingConfig.setMaxSize(1);
        scalingConfig.setDesiredSize(1);
        return scalingConfig;
    }

    private Map<String, Integer> defaultUpdateConfig() {
        return Map.of("maxUnavailable", 1);
    }

    private Map<String, Object> defaultNodeGroupResources(String nodegroupName) {
        Map<String, Object> resources = new LinkedHashMap<>();
        Map<String, Object> autoScalingGroup = new LinkedHashMap<>();
        autoScalingGroup.put("name", "eks-" + nodegroupName + "-" + UUID.randomUUID().toString().substring(0, 8));
        resources.put("autoScalingGroups", List.of(autoScalingGroup));
        return resources;
    }

    /** The name of the Auto Scaling group {@code nodeGroup} reports in its resources, or null when it reports none. */
    private static String autoScalingGroupName(Nodegroup nodeGroup) {
        if (nodeGroup.getResources() instanceof Map<?, ?> resources
                && resources.get("autoScalingGroups") instanceof List<?> autoScalingGroups
                && !autoScalingGroups.isEmpty()
                && autoScalingGroups.getFirst() instanceof Map<?, ?> autoScalingGroup
                && autoScalingGroup.get("name") instanceof String name) {
            return name;
        }
        return null;
    }

    /**
     * The tags EKS puts on a managed node group's Auto Scaling group: the cluster and node group it belongs to, and
     * the two the Kubernetes Cluster Autoscaler discovers a cluster's groups by.
     */
    private static Map<String, String> nodeGroupAutoScalingTags(String clusterName, String nodegroupName) {
        return Map.of(
                EksClusterManager.CLUSTER_NAME_TAG, clusterName,
                "eks:nodegroup-name", nodegroupName,
                "k8s.io/cluster-autoscaler/enabled", "true",
                "k8s.io/cluster-autoscaler/" + clusterName, "owned");
    }

    /**
     * Creates the Auto Scaling group {@code nodeGroup} reports, in its account and Region, unless it exists, with
     * the cluster's node in it once the node is registered, and records on the node group that it was created; the
     * caller stores the node group. Floci runs one node per cluster, so every node group's group holds that node.
     * The node is looked up after the group exists: a node registering meanwhile is added by
     * {@link #addNodeToNodeGroupAutoScalingGroups}, which finds the group, since the node group is stored first.
     */
    private void createNodeGroupAutoScalingGroup(String accountId, Cluster cluster, Nodegroup nodeGroup) {
        String groupName = autoScalingGroupName(nodeGroup);
        if (autoScaling == null || groupName == null) {
            return;
        }
        String region = resolveClusterRegion(cluster);
        NodegroupScalingConfig defaults = defaultScalingConfig();
        NodegroupScalingConfig scaling = nodeGroup.getScalingConfig() != null ? nodeGroup.getScalingConfig() : defaults;
        List<String> subnets = nodeGroup.getSubnets() != null ? nodeGroup.getSubnets() : List.of();
        try {
            RequestScopes.runAs(accountId, region, () -> {
                autoScaling.createEksManagedGroup(region, groupName,
                        Objects.requireNonNullElse(scaling.getMinSize(), defaults.getMinSize()),
                        Objects.requireNonNullElse(scaling.getMaxSize(), defaults.getMaxSize()),
                        Objects.requireNonNullElse(scaling.getDesiredSize(), defaults.getDesiredSize()),
                        subnets, nodeGroupAutoScalingTags(cluster.getName(), nodeGroup.getNodegroupName()));
                Instance node = clusterManager != null ? clusterManager.getRegisteredClusterNodeInstance(cluster) : null;
                if (node != null) {
                    autoScaling.addEksManagedInstance(region, groupName, node);
                }
            });
            nodeGroup.setAutoScalingGroupCreated(true);
        } catch (RuntimeException e) {
            // The node group stands without it, as it did before Floci kept these groups, and the next start
            // tries again.
            LOG.warnv("Could not create Auto Scaling group {0} of EKS node group {1} in cluster {2}: {3}",
                    groupName, nodeGroup.getNodegroupName(), cluster.getName(), e.getMessage());
        }
    }

    /**
     * Adds a cluster's node, once it registers, to the Auto Scaling group of each of the cluster's node groups. The
     * node carries its cluster's Region and, in its {@code eks:cluster-name} tag, its name, so only the clusters
     * stored under that Region and name are read. An instance that joins a cluster from EC2 is in no managed node
     * group, and is not added.
     */
    private void addNodeToNodeGroupAutoScalingGroups(Instance node) {
        String clusterName = node.getTags() == null ? null : node.getTags().stream()
                .filter(tag -> EksClusterManager.CLUSTER_NAME_TAG.equals(tag.getKey()))
                .map(Tag::getValue).findFirst().orElse(null);
        if (clusterName == null || node.getRegion() == null) {
            return;
        }
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry
                : clusterEntries(clusterKey(node.getRegion(), clusterName))) {
            Cluster cluster = entry.value();
            Instance registered = clusterManager.getRegisteredClusterNodeInstance(cluster);
            if (registered == null || !registered.getInstanceId().equals(node.getInstanceId())) {
                continue;
            }
            String region = resolveClusterRegion(cluster);
            for (Nodegroup nodeGroup : listNodeGroupsForCluster(clusterKey(cluster), entry.accountId())) {
                String groupName = autoScalingGroupName(nodeGroup);
                if (groupName == null) {
                    continue;
                }
                try {
                    RequestScopes.runAs(entry.accountId(), region,
                            () -> autoScaling.addEksManagedInstance(region, groupName, node));
                } catch (RuntimeException e) {
                    LOG.warnv("Could not add the node of EKS cluster {0} to Auto Scaling group {1} of node group {2}: {3}",
                            cluster.getName(), groupName, nodeGroup.getNodegroupName(), e.getMessage());
                }
            }
        }
    }

    /**
     * Gives each node group stored before Floci kept their Auto Scaling groups the group it reports, once: a node
     * group whose group was created is skipped, so a group deleted through Auto Scaling stays deleted. Runs as this
     * bean is created, from {@link #init()}.
     */
    void restoreNodeGroupAutoScalingGroups() {
        if (autoScaling == null) {
            return;
        }
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : allClusterEntries()) {
            Cluster cluster = entry.value();
            for (Nodegroup nodeGroup : listNodeGroupsForCluster(clusterKey(cluster), entry.accountId())) {
                if (nodeGroup.isAutoScalingGroupCreated()) {
                    continue;
                }
                createNodeGroupAutoScalingGroup(entry.accountId(), cluster, nodeGroup);
                if (nodeGroup.isAutoScalingGroupCreated()) {
                    putNodeGroupForAccount(entry.accountId(),
                            nodeGroupKey(clusterKey(cluster), nodeGroup.getNodegroupName()), nodeGroup);
                }
            }
        }
    }

    private void putNodeGroupForAccount(String accountId, String key, Nodegroup nodeGroup) {
        if (nodeGroupStorage instanceof AccountAwareStorageBackend<Nodegroup> aware) {
            aware.putForAccount(accountId, key, nodeGroup);
            return;
        }
        nodeGroupStorage.put(key, nodeGroup);
    }

    /**
     * Deletes the Auto Scaling group {@code nodeGroup} reports, which takes the cluster's node out of its target
     * groups and Classic Load Balancers, except those another node group's group has attached. A failure is logged,
     * so the node group, and the other node groups of a cluster being deleted, are deleted all the same.
     */
    private void deleteNodeGroupAutoScalingGroup(String accountId, String region, Nodegroup nodeGroup) {
        String groupName = autoScalingGroupName(nodeGroup);
        if (autoScaling == null || groupName == null) {
            return;
        }
        try {
            RequestScopes.runAs(accountId, region, () -> autoScaling.deleteEksManagedGroup(region, groupName));
        } catch (RuntimeException e) {
            LOG.warnv("Could not delete Auto Scaling group {0} of EKS node group {1} in cluster {2}: {3}",
                    groupName, nodeGroup.getNodegroupName(), nodeGroup.getClusterName(), e.getMessage());
        }
    }

    /** Deletes the Auto Scaling groups of {@code cluster}'s node groups, as deleting each node group does. */
    private void deleteNodeGroupAutoScalingGroups(String accountId, Cluster cluster) {
        String region = resolveClusterRegion(cluster);
        for (Nodegroup nodeGroup : listNodeGroupsForCluster(clusterKey(cluster), accountId)) {
            deleteNodeGroupAutoScalingGroup(accountId, region, nodeGroup);
        }
    }

    private Map<String, List<Object>> defaultNodeGroupHealth() {
        Map<String, List<Object>> health = new LinkedHashMap<>();
        health.put("issues", new ArrayList<>());
        return health;
    }

    private Map<String, List<Object>> failedNodeGroupHealth(String nodegroupName, String message) {
        Map<String, List<Object>> health = new LinkedHashMap<>();
        Map<String, Object> issue = new LinkedHashMap<>();
        issue.put("code", "NodeCreationFailure");
        issue.put("message", message);
        issue.put("resourceIds", List.of(nodegroupName));
        health.put("issues", List.of(issue));
        return health;
    }

    static volatile Runnable userDataClaimWaitingHook;

    /** For tests: run where a node group's create has let its cluster's capacity lock go, before it takes it again. */
    static volatile Runnable capacityLockReleasedHook;

    private void applyNodeGroupUserData(Cluster cluster, String nodegroupName, String userData, Nodegroup nodeGroup) {
        String clusterKey = cluster.getArn() != null ? cluster.getArn() : cluster.getName();
        CompletableFuture<UserDataPipeline.ExecutionResult> future = new CompletableFuture<>();
        UserDataClaim claim = new UserDataClaim(userData, future);

        // putIfAbsent claims the slot atomically. If another caller is already executing, we wait
        // for their execution to complete so that failure in the winner propagates to all racing
        // nodegroups rather than letting them proceed ACTIVE on a failed bootstrap.
        UserDataClaim existing = appliedClusterUserData.putIfAbsent(clusterKey, claim);
        if (existing != null) {
            Runnable hook = userDataClaimWaitingHook;
            if (hook != null) {
                hook.run();
            }

            UserDataPipeline.ExecutionResult winnerResult;
            try {
                winnerResult = existing.future().join();
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                winnerResult = UserDataPipeline.ExecutionResult.failed(
                        -1L, 1, 1, "UserData execution failed: " + cause.getMessage());
            }

            if (winnerResult != null && !winnerResult.isSuccess()) {
                failNodeGroupUserData(nodeGroup, nodegroupName, cluster, winnerResult);
                return;
            }

            if (existing.userData().equals(userData)) {
                LOG.infov("Nodegroup {0} specifies identical launch template user data already applied to cluster {1}; skipping",
                        nodegroupName, cluster.getName());
            } else {
                LOG.warnv("Nodegroup {0} specifies launch template user data that differs from previously applied user data for cluster {1}; skipping execution because Floci runs a single shared container per cluster",
                        nodegroupName, cluster.getName());
            }
            return;
        }

        if (clusterManager == null) {
            claim.future().complete(UserDataPipeline.ExecutionResult.skipped("No cluster manager"));
            return;
        }

        UserDataPipeline.ExecutionResult result = null;
        try {
            result = clusterManager.executeUserData(cluster, nodegroupName, userData);
            if (result == null) {
                result = UserDataPipeline.ExecutionResult.skipped("UserData execution returned no result");
            }
            claim.future().complete(result);
        } catch (Throwable t) {
            claim.future().completeExceptionally(t);
            appliedClusterUserData.remove(clusterKey, claim);
            throw t;
        } finally {
            if (result != null && !result.isSuccess()) {
                // Release the claim so a later node group can retry the bootstrap. The conditional
                // remove only drops our own claim, not one a concurrent delete/recreate or a newer
                // caller has since put in its place.
                appliedClusterUserData.remove(clusterKey, claim);
            }
        }

        if (result != null && !result.isSuccess()) {
            failNodeGroupUserData(nodeGroup, nodegroupName, cluster, result);
        }
    }

    private void failNodeGroupUserData(Nodegroup nodeGroup, String nodegroupName, Cluster cluster,
            UserDataPipeline.ExecutionResult result) {
        nodeGroup.setStatus(NodegroupStatus.CREATE_FAILED);
        String failureDetail = result != null && result.getFailureMessage() != null
                ? result.getFailureMessage()
                : "UserData execution failed for EKS cluster " + cluster.getName();
        nodeGroup.setHealth(failedNodeGroupHealth(nodegroupName, failureDetail));
        LOG.warnv("Nodegroup {0} failed to execute launch template user data: {1}",
                nodegroupName, failureDetail);
    }

    private FargateProfile.Health defaultFargateProfileHealth() {
        FargateProfile.Health health = new FargateProfile.Health();
        health.setIssues(List.of());
        return health;
    }

    private void startReadinessPoller() {
        poller.scheduleAtFixedRate(this::pollClusterReadiness, 2, 3, TimeUnit.SECONDS);
        nodeRenewer.scheduleAtFixedRate(this::renewRegisteredNodes, NODE_LEASE_RENEW_SECONDS,
                NODE_LEASE_RENEW_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Renews, every 10 seconds as a kubelet does, the nodes Floci registered in each active cluster, each cluster on
     * a thread of its own, so a cluster whose API server is slow delays no other's heartbeat. A cluster whose last
     * renewal still runs is skipped this time.
     */
    void renewRegisteredNodes() {
        // Caught, as the readiness poller catches: a task that throws is never run again by its scheduler, and every
        // node Floci registered would then go Unknown.
        try {
            for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : allClusterEntries()) {
                Cluster cluster = entry.value();
                if (cluster == null || cluster.getStatus() != ClusterStatus.ACTIVE || cluster.getContainerId() == null
                        || cluster.getArn() == null || !renewingClusters.add(cluster.getArn())) {
                    continue;
                }
                try {
                    nodeRenewals.execute(() -> {
                        try {
                            clusterManager.renewRegisteredNodes(cluster);
                        } catch (RuntimeException e) {
                            LOG.warnv("Could not renew the registered nodes of EKS cluster {0}: {1}",
                                    cluster.getName(), e.getMessage());
                        } finally {
                            renewingClusters.remove(cluster.getArn());
                        }
                    });
                } catch (RejectedExecutionException e) {
                    // Shutting down.
                    renewingClusters.remove(cluster.getArn());
                }
            }
        } catch (Exception e) {
            LOG.error("Error in EKS registered node renewal", e);
        }
    }

    void pollClusterReadiness() {
        try {
            for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : allClusterEntries()) {
                Cluster cluster = entry.value();
                if (changingVersion(cluster)) {
                    continue;
                }
                // The node this poll probes: a version update may replace it before the answer is acted on.
                String probedNode = cluster.getContainerId();
                // A node replaced, or started again after it exited by itself, is set up and finalized again. Only
                // the restart read here is marked done: one during the finalize is verified by the next poll.
                long restart = clusterManager.nodeRestart(cluster);
                boolean replacedNode = (cluster.getStatus() == ClusterStatus.ACTIVE
                        || cluster.getStatus() == ClusterStatus.UPDATING)
                        && (cluster.isFinalizePending() || restart != 0);
                if (cluster.getStatus() == ClusterStatus.CREATING || replacedNode) {
                    if (clusterManager.isReady(cluster)) {
                        clusterManager.finalizeCluster(cluster);
                        Optional<String> target = versionUpdateInProgress(entry.accountId(), cluster);
                        Optional<String> running = target.flatMap(version -> clusterManager.runningVersion(cluster));
                        if (target.isPresent() && running.isEmpty()) {
                            failOverdueVersionUpdate(entry.accountId(), cluster, probedNode);
                            continue;
                        }
                        // A delete that ran while the API server was probed must not get its
                        // cluster written back.
                        synchronized (clustersBeingDeleted) {
                            if (isClusterDeleting(entry.accountId(), cluster)
                                    || changingVersion(cluster)
                                    || !Objects.equals(probedNode, cluster.getContainerId())
                                    // An update that began and put the old node back during the probe.
                                    || (target.isEmpty() && cluster.getStatus() == ClusterStatus.UPDATING)) {
                                continue;
                            }
                            // Before the cluster is ACTIVE, and so before it takes another update.
                            if (target.isPresent()) {
                                endVersionUpdate(entry.accountId(), cluster, target.get(), running.get());
                            }
                            cluster.setFinalizePending(false);
                            cluster.setStatus(ClusterStatus.ACTIVE);
                            putCluster(cluster);
                        }
                        if (restart != 0) {
                            clusterManager.restartedNodeFinalized(cluster, restart);
                        }
                        if (replacedNode) {
                            LOG.infov("Replaced k3s node of EKS cluster {0} is ready", cluster.getName());
                        } else {
                            LOG.infov("EKS cluster {0} is now ACTIVE", cluster.getName());
                        }
                        activateNodeGroupsAwaitingNodes(entry.accountId(), cluster);
                        restoreJoinedInstancesAsync(entry.accountId(), cluster);
                    } else {
                        failOverdueVersionUpdate(entry.accountId(), cluster, probedNode);
                    }
                } else if (cluster.getStatus() == ClusterStatus.ACTIVE && hasPendingJoinedInstances(cluster)) {
                    restoreJoinedInstancesAsync(entry.accountId(), cluster);
                }
            }
        } catch (Exception e) {
            LOG.error("Error in EKS readiness poller", e);
        }
    }

    private boolean changingVersion(Cluster cluster) {
        return cluster.getArn() != null && cluster.getStatus() == ClusterStatus.UPDATING
                && clustersChangingVersion.containsKey(cluster.getArn());
    }

    private Optional<String> versionUpdateInProgress(String accountId, Cluster cluster) {
        if (addons == null) {
            return Optional.empty();
        }
        return RequestScopes.callAs(accountId, clusterRegion(cluster), () -> addons.versionUpdateInProgress(cluster));
    }

    /**
     * Ends the update of a ready cluster by the version its node runs, which also holds when Floci stopped between
     * replacing the node and storing the cluster.
     */
    private void endVersionUpdate(String accountId, Cluster cluster, String target, String running) {
        cluster.setVersion(running);
        cluster.setExplicitVersion(true);
        versionUpdateDeadlines.remove(cluster.getArn());
        finishVersionUpdate(accountId, cluster, target.equals(running) ? null
                : "The control plane could not be started on Kubernetes " + target + "; the cluster keeps version "
                        + running);
    }

    private void finishVersionUpdate(String accountId, Cluster cluster, String failure) {
        if (addons != null) {
            RequestScopes.runAs(accountId, clusterRegion(cluster),
                    () -> addons.finishVersionUpdate(cluster, failure));
        }
    }

    /** Gives up on a cluster whose node, replaced by a version update, is not ready by its deadline. */
    private void failOverdueVersionUpdate(String accountId, Cluster cluster, String probedNode) {
        Instant deadline = cluster.getArn() == null ? null : versionUpdateDeadlines.get(cluster.getArn());
        if (deadline == null || Instant.now().isBefore(deadline)) {
            return;
        }
        synchronized (clustersBeingDeleted) {
            if (isClusterDeleting(accountId, cluster) || changingVersion(cluster)
                    || !Objects.equals(probedNode, cluster.getContainerId())
                    || !versionUpdateDeadlines.remove(cluster.getArn(), deadline)
                    // Deleted before it was ready, and made again under its name.
                    || versionUpdateInProgress(accountId, cluster).isEmpty()) {
                return;
            }
            finishVersionUpdate(accountId, cluster, "The cluster's node was not ready "
                    + versionUpdateReadyTimeout.toMinutes() + " minutes after it was replaced");
            cluster.setStatus(ClusterStatus.FAILED);
            putClusterForAccount(accountId, cluster);
        }
        LOG.errorv("EKS cluster {0} was not ready in time after its version update", cluster.getName());
    }

    private void restoreJoinedInstancesAsync(String accountId, Cluster cluster) {
        if (cluster == null || cluster.getName() == null || isClusterDeleting(accountId, cluster)) {
            return;
        }
        String key = (accountId != null ? accountId : "default") + "/" + clusterKey(cluster);
        if (!restoringClusters.add(key)) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                restoreJoinedInstances(accountId, cluster);
            } finally {
                restoringClusters.remove(key);
            }
        });
    }

    private boolean hasPendingJoinedInstances(Cluster cluster) {
        return cluster != null && cluster.getJoinedInstanceIds() != null
                && cluster.getJoinedInstanceIds().keySet().stream().anyMatch(id -> !clusterManager.isInstanceJoined(cluster, id));
    }

    public Optional<Cluster> findClusterByIssuer(String issuer) {
        if (issuer == null || issuer.isBlank()) {
            return Optional.empty();
        }
        return allClusters().stream()
                .filter(c -> c.getIdentity() != null && c.getIdentity().getOidc() != null
                        && issuer.equals(c.getIdentity().getOidc().getIssuer()))
                .findFirst();
    }

    private List<Cluster> allClusters() {
        if (storage instanceof AccountAwareStorageBackend<Cluster> aware) {
            return aware.scanAllAccounts();
        }
        return storage.scan(k -> true);
    }

    private void putCluster(Cluster cluster) {
        if (cluster.getAccountId() != null && storage instanceof AccountAwareStorageBackend<Cluster> aware) {
            aware.putForAccount(cluster.getAccountId(), clusterKey(cluster), cluster);
        } else {
            storage.put(clusterKey(cluster), cluster);
        }
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Cluster cluster : storage.scan(k -> true)) {
            String arn = cluster.getArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "eks:cluster", "eks",
                    parsed.region(), parsed.accountId(),
                    cluster.getCreatedAt() != null ? cluster.getCreatedAt() : Instant.now(),
                    cluster.getTags() != null ? cluster.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("eks:cluster", "eks", true));
    }
}

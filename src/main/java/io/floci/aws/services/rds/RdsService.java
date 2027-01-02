package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.rds.container.AutoPauseListener;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.export.SnapshotExportSource;
import io.floci.aws.services.rds.model.BlueGreenDeployment;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterAutomatedBackup;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import io.floci.aws.services.rds.model.DbClusterMonitoringSettings;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceAutomatedBackup;
import io.floci.aws.services.rds.model.DbInstanceScalingChanges;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.model.DbParameterGroup;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyAuth;
import io.floci.aws.services.rds.model.DbProxyEndpoint;
import io.floci.aws.services.rds.model.DbProxyTarget;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import io.floci.aws.services.rds.model.DbRoleAssociation;
import io.floci.aws.services.rds.model.DbSnapshot;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.aws.services.rds.model.EventSubscription;
import io.floci.aws.services.rds.model.GlobalCluster;
import io.floci.aws.services.rds.model.GlobalClusterMember;
import io.floci.aws.services.rds.model.LogExportChanges;
import io.floci.aws.services.rds.model.OptionGroup;
import io.floci.aws.services.rds.model.OptionGroupOption;
import io.floci.aws.services.rds.model.PointInTimeRestoreRequest;
import io.floci.aws.services.rds.model.RdsEvent;
import io.floci.aws.services.rds.model.ReadReplicaRequest;
import io.floci.aws.services.rds.proxy.RdsAuthProxy;
import io.floci.aws.services.rds.proxy.RdsProxyBinding;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import java.io.UncheckedIOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.core.common.Strings.blankToNull;

/**
 * Core RDS business logic — DB instances, clusters, and parameter groups.
 * Starts DB containers and auth proxies on creation.
 */
@ApplicationScoped
public class RdsService implements ContainerTeardown, Resettable, ResourceProvider {

    private static final Logger LOG = Logger.getLogger(RdsService.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    // Copies a record for a response that must report a transitional status ("stopping",
    // "starting") while the stored record settles to the final one in the same call. The
    // records already round-trip through Jackson for persistence.
    private static final ObjectMapper RESPONSE_COPIER = JacksonConfig.jsonMapperBuilder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private static final Duration EVENT_RETENTION = Duration.ofDays(14);
    private static final int REPORTED_CLUSTER_ZONES = 3;
    /** Value AWS reports as the OwningService of a secret RDS manages. */
    private static final String MANAGED_SECRET_OWNING_SERVICE = "rds";
    /** The AWS managed key an instance created with StorageEncrypted and no KmsKeyId is encrypted with. */
    private static final String DEFAULT_RDS_KMS_KEY_ALIAS = "alias/aws/rds";
    private static final List<ManagedClusterParameterGroup> MANAGED_CLUSTER_PARAMETER_GROUPS = List.of(
            managedDefault("aurora-mysql5.7"),
            managedDefault("aurora-mysql8.0"),
            managedDefault("aurora-mysql8.4"),
            managedDefault("aurora-postgresql11"),
            managedDefault("aurora-postgresql12"),
            managedDefault("aurora-postgresql13"),
            managedDefault("aurora-postgresql14"),
            managedDefault("aurora-postgresql15"),
            managedDefault("aurora-postgresql16"),
            managedDefault("aurora-postgresql17"),
            managedDefault("aurora-postgresql18"),
            managedDefault("mysql8.0"),
            managedDefault("mysql8.4"),
            managedDefault("postgres13"),
            managedDefault("postgres14"),
            managedDefault("postgres15"),
            managedDefault("postgres16"),
            managedDefault("postgres17"),
            managedDefault("postgres18"),
            // DocumentDB clusters name these as their default (the families the DocDB engine
            // versions map to); DocDbService validates a cluster's parameter group here
            managedDefault("docdb3.6"),
            managedDefault("docdb4.0"),
            managedDefault("docdb5.0"),
            managedDefault("docdb8.0"));

    /**
     * Engines AWS accepts for {@code EngineName} on an option group. Floci can only run
     * postgres, mysql and mariadb, but option groups are pure metadata, so a group for an
     * engine Floci cannot start is still valid to create and describe.
     */
    private static final Set<String> OPTION_GROUP_ENGINES = Set.of(
            "db2-ae", "db2-ce", "db2-se", "mariadb", "mysql",
            "oracle-ee", "oracle-ee-cdb", "oracle-se2", "oracle-se2-cdb", "postgres",
            "sqlserver-ee", "sqlserver-se", "sqlserver-ex", "sqlserver-web");

    /**
     * The {@code default:<engine>-<major version>} groups AWS creates implicitly. Only the
     * engines Floci can actually run are listed, so every instance Floci creates resolves to
     * a default option group that {@code DescribeOptionGroups} also returns.
     */
    private static final List<ManagedOptionGroup> MANAGED_OPTION_GROUPS = List.of(
            managedOptionGroup("mariadb", "10.11"),
            managedOptionGroup("mariadb", "11.2"),
            managedOptionGroup("mariadb", "11.4"),
            managedOptionGroup("mysql", "8.0"),
            managedOptionGroup("mysql", "8.4"),
            managedOptionGroup("postgres", "13"),
            managedOptionGroup("postgres", "14"),
            managedOptionGroup("postgres", "15"),
            managedOptionGroup("postgres", "16"),
            managedOptionGroup("postgres", "17"),
            managedOptionGroup("postgres", "18"));

    /**
     * An engine plus version, the shape of a DB parameter group family AWS provides a default group
     * for: the engines the service publishes. Engines named with a hyphen take the version after
     * one ({@code oracle-ee-19}); the three Db2 editions are also families without a version.
     */
    private static final Pattern DEFAULT_PARAMETER_GROUP_FAMILY = Pattern.compile(
            "(?:(?:aurora-mysql|mysql|mariadb|docdb)\\d+\\.\\d+)"
                    + "|(?:(?:aurora-postgresql|postgres)(?:9\\.\\d+|\\d+))"
                    + "|(?:neptune\\d+(?:\\.\\d+)?)"
                    + "|(?:(?:custom-)?oracle-(?:ee|se2)(?:-cdb)?-\\d+)"
                    + "|(?:(?:custom-sqlserver-(?:dev|ee|se|web)|sqlserver-(?:dev-ee|dev-se|ee|ex|se|web)"
                    + "|db2-(?:ae|ce|se))-\\d+\\.\\d+)"
                    + "|db2-(?:ae|ce|se)");

    /**
     * The families listed as {@code default.<family>} DB parameter groups: every family the engine
     * catalogue uses, the managed cluster families (DocumentDB's are cluster-only), and MySQL 5.7,
     * which instances still name though the catalogue does not run it.
     */
    private static final List<String> LISTED_DEFAULT_PARAMETER_GROUP_FAMILIES = defaultParameterGroupFamilies();

    private final StorageBackend<String, DbInstance> instances;
    private final StorageBackend<String, DbCluster> clusters;
    private final StorageBackend<String, DbParameterGroup> parameterGroups;
    private final StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups;
    private final StorageBackend<String, OptionGroup> optionGroups;
    private final StorageBackend<String, DbSubnetGroup> subnetGroups;
    /** Accounts whose stored subnet groups all have lower-case names, so a lookup miss needs no scan. */
    private final Set<String> subnetGroupsWithoutLegacyNames = ConcurrentHashMap.newKeySet();
    private final StorageBackend<String, DbProxy> proxies;
    private final StorageBackend<String, DbProxyTargetGroup> proxyTargetGroups;
    private final StorageBackend<String, DbSnapshot> snapshots;
    private final StorageBackend<String, DbClusterSnapshot> clusterSnapshots;
    private final StorageBackend<String, GlobalCluster> globalClusters;
    private final StorageBackend<String, String> snapshotData;
    private StorageBackend<String, RdsEvent> events = new InMemoryStorage<>();
    private final StorageBackend<String, EventSubscription> eventSubscriptions;
    private final StorageBackend<String, DbClusterEndpoint> clusterEndpoints;
    private final StorageBackend<String, BlueGreenDeployment> blueGreenDeployments;
    /** The account's ModifyCertificates override per Region, by CA identifier. */
    private final StorageBackend<String, String> certificateOverrides;
    private final StorageBackend<String, DbProxyEndpoint> proxyEndpoints;
    /** Retained and replicated instance backups, by Region and the source's DbiResourceId. */
    private final StorageBackend<String, DbInstanceAutomatedBackup> instanceAutomatedBackups;
    /** Retained cluster backups, by Region and the cluster's DbClusterResourceId. */
    private final StorageBackend<String, DbClusterAutomatedBackup> clusterAutomatedBackups;
    private final RdsContainerManager containerManager;
    private final RdsProxyManager proxyManager;
    // Reserve each identifier until its metadata exists, including internal creates that wait for Docker.
    private final Set<String> provisioningIds = ConcurrentHashMap.newKeySet();
    private final Map<DbInstance, InstanceStartPhase> standaloneStarts = new ConcurrentHashMap<>();
    private final Object instanceCreationLock = new Object();
    private final ExecutorService instanceStarts = Executors.newVirtualThreadPerTaskExecutor();
    private int pendingInstanceStarts;
    private long instanceStartDeadline;
    private CountDownLatch instanceStartDrain;
    private volatile boolean discardLateInstanceStarts;
    private final Ec2Service ec2Service;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;
    private final SecretsManagerService secretsManagerService;
    private final KmsService kmsService;
    private final DockerHostResolver dockerHostResolver;
    private final CurrentContainerNetworkResolver currentContainerNetworkResolver;
    private final ResourceGroupsTaggingService taggingService;
    // Null when a test constructs the service without CloudWatch; auto-pause then reports no metrics.
    private final CloudWatchMetricsService metricsService;
    private final RdsEventPublisher eventPublisher;
    /** Serves instance endpoints in their VPC with endpoints-in-vpc on; null in tests that build none. */
    private final RdsEndpointAddresses endpointAddresses;
    private final Set<Integer> usedPorts = ConcurrentHashMap.newKeySet();
    private final Set<String> reportedMemberRelayFailures = ConcurrentHashMap.newKeySet();
    /**
     * Held while a cluster's endpoint names are worked out and published, so the last change to a cluster's instances
     * or custom endpoints is the one its names show: those changes hold different locks.
     */
    private final Object clusterNameRoutes = new Object();
    private static final Pattern IMAGE_TAG_VERSION_PATTERN = Pattern.compile("^(\\d+(?:\\.\\d+)*)(.*)$");
    private static final Pattern SAFE_IMAGE_TAG_PATTERN = Pattern.compile("[A-Za-z0-9._-]+");
    private static final int SERVERLESS_V2_DEFAULT_AUTO_PAUSE_SECONDS = 300;
    private static final int SERVERLESS_V2_MAX_AUTO_PAUSE_SECONDS = 86_400;
    /** Only Aurora Serverless v2 instances pause; a provisioned one keeps its whole cluster awake. */
    private static final String SERVERLESS_V2_INSTANCE_CLASS = "db.serverless";
    /** A cluster and an instance, as the user guide's page of the metrics OTel enrichment supports names them. */
    private static final String CLUSTER_RESOURCE_TYPE = "AWS::RDS::DBCluster";
    private static final String INSTANCE_RESOURCE_TYPE = "AWS::RDS::DBInstance";
    private static final List<String> AUTO_PAUSE_EVENT_CATEGORIES = List.of("notification", "serverless");
    private static final Pattern DB_PROXY_NAME_PATTERN =
            Pattern.compile("[a-zA-Z](?:-?[a-zA-Z0-9]+)*");
    /**
     * AWS constrains a user-created option group name to 1–255 letters, numbers or hyphens,
     * starting with a letter, without a trailing or doubled hyphen. The implicit
     * {@code default:<engine>-<version>} groups are exempt — they are not user-creatable.
     */
    private static final Pattern OPTION_GROUP_NAME_PATTERN =
            Pattern.compile("[a-zA-Z][a-zA-Z0-9]*(?:-[a-zA-Z0-9]+)*");
    private static final int OPTION_GROUP_NAME_MAX_LENGTH = 255;
    private static final Set<String> DB_PROXY_AUTH_SCHEMES = Set.of("SECRETS");
    private static final Set<String> DB_PROXY_IAM_AUTH_MODES =
            Set.of("DISABLED", "REQUIRED", "ENABLED");
    private static final Set<String> DB_PROXY_CLIENT_PASSWORD_AUTH_TYPES = Set.of(
            "MYSQL_NATIVE_PASSWORD", "MYSQL_CACHING_SHA2_PASSWORD",
            "POSTGRES_SCRAM_SHA_256", "POSTGRES_MD5", "SQL_SERVER_AUTHENTICATION");

    private static final String RDS_RESOURCE_RELAY_PREFIX = "rds-resource:";

    public RdsService(RdsContainerManager containerManager,
                      RdsProxyManager proxyManager,
                      Ec2Service ec2Service,
                      RegionResolver regionResolver,
                      EmulatorConfig config,
                      StorageFactory storageFactory,
                      SecretsManagerService secretsManagerService,
                      DockerHostResolver dockerHostResolver,
                      CurrentContainerNetworkResolver currentContainerNetworkResolver,
                      ResourceGroupsTaggingService taggingService,
                      KmsService kmsService,
                      CloudWatchMetricsService metricsService) {
        this(containerManager, proxyManager, ec2Service, regionResolver, config, storageFactory,
                secretsManagerService, dockerHostResolver, currentContainerNetworkResolver, taggingService,
                kmsService, metricsService, null, null, null);
    }

    @Inject
    public RdsService(RdsContainerManager containerManager,
                      RdsProxyManager proxyManager,
                      Ec2Service ec2Service,
                      RegionResolver regionResolver,
                      EmulatorConfig config,
                      StorageFactory storageFactory,
                      SecretsManagerService secretsManagerService,
                      DockerHostResolver dockerHostResolver,
                      CurrentContainerNetworkResolver currentContainerNetworkResolver,
                      ResourceGroupsTaggingService taggingService,
                      KmsService kmsService,
                      CloudWatchMetricsService metricsService,
                      RdsEventPublisher eventPublisher,
                      RdsEndpointAddresses endpointAddresses,
                      Instance<TagResourceResolver> cdiTagResourceResolvers) {
        this.containerManager = containerManager;
        this.proxyManager = proxyManager;
        this.ec2Service = ec2Service;
        this.regionResolver = regionResolver;
        this.config = config;
        this.secretsManagerService = secretsManagerService;
        this.kmsService = kmsService;
        this.dockerHostResolver = dockerHostResolver;
        this.currentContainerNetworkResolver = currentContainerNetworkResolver;
        this.taggingService = taggingService;
        this.metricsService = metricsService;
        this.eventPublisher = eventPublisher;
        this.endpointAddresses = endpointAddresses;
        this.cdiTagResourceResolvers = cdiTagResourceResolvers;
        this.instances = storageFactory.create("rds", "rds-instances.json",
                new TypeReference<Map<String, DbInstance>>() {});
        this.eventSubscriptions = storageFactory.create("rds", "rds-event-subscriptions.json",
                new TypeReference<Map<String, EventSubscription>>() {});
        this.clusterEndpoints = storageFactory.create("rds", "rds-cluster-endpoints.json",
                new TypeReference<Map<String, DbClusterEndpoint>>() {});
        this.blueGreenDeployments = storageFactory.create("rds", "rds-blue-green-deployments.json",
                new TypeReference<Map<String, BlueGreenDeployment>>() {});
        this.proxyEndpoints = storageFactory.create("rds", "rds-proxy-endpoints.json",
                new TypeReference<Map<String, DbProxyEndpoint>>() {});
        this.clusters = storageFactory.create("rds", "rds-clusters.json",
                new TypeReference<Map<String, DbCluster>>() {});
        this.parameterGroups = storageFactory.create("rds", "rds-parameter-groups.json",
                new TypeReference<Map<String, DbParameterGroup>>() {});
        this.clusterParameterGroups = storageFactory.create("rds", "rds-cluster-parameter-groups.json",
                new TypeReference<Map<String, DbClusterParameterGroup>>() {});
        this.optionGroups = storageFactory.create("rds", "rds-option-groups.json",
                new TypeReference<Map<String, OptionGroup>>() {});
        this.subnetGroups = storageFactory.create("rds", "rds-subnet-groups.json",
                new TypeReference<Map<String, DbSubnetGroup>>() {});
        this.proxies = storageFactory.create("rds", "rds-proxies.json",
                new TypeReference<Map<String, DbProxy>>() {});
        this.proxyTargetGroups = storageFactory.create("rds", "rds-proxy-target-groups.json",
                new TypeReference<Map<String, DbProxyTargetGroup>>() {});
        this.globalClusters = storageFactory.create("rds", "rds-global-clusters.json",
                new TypeReference<Map<String, GlobalCluster>>() {});
        this.snapshots = storageFactory.create("rds", "rds-snapshots.json",
                new TypeReference<Map<String, DbSnapshot>>() {});
        this.clusterSnapshots = storageFactory.create("rds", "rds-cluster-snapshots.json",
                new TypeReference<Map<String, DbClusterSnapshot>>() {});
        this.snapshotData = storageFactory.create("rds", "rds-snapshot-data.json",
                new TypeReference<Map<String, String>>() {});
        this.events = storageFactory.create("rds", "rds-events.json",
                new TypeReference<Map<String, RdsEvent>>() {});
        this.certificateOverrides = storageFactory.create("rds", "rds-certificate-overrides.json",
                new TypeReference<Map<String, String>>() {});
        this.instanceAutomatedBackups = storageFactory.create("rds", "rds-instance-automated-backups.json",
                new TypeReference<Map<String, DbInstanceAutomatedBackup>>() {});
        this.clusterAutomatedBackups = storageFactory.create("rds", "rds-cluster-automated-backups.json",
                new TypeReference<Map<String, DbClusterAutomatedBackup>>() {});
    }

    RdsService(RdsContainerManager containerManager,
               RdsProxyManager proxyManager,
               Ec2Service ec2Service,
               RegionResolver regionResolver,
               EmulatorConfig config,
               StorageBackend<String, DbInstance> instances,
               StorageBackend<String, DbCluster> clusters,
               StorageBackend<String, DbParameterGroup> parameterGroups,
               StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups,
               StorageBackend<String, DbSubnetGroup> subnetGroups) {
        this(containerManager, proxyManager, ec2Service, regionResolver, config,
                instances, clusters, parameterGroups, clusterParameterGroups, subnetGroups,
                null, null, null);
    }

    RdsService(RdsContainerManager containerManager,
               RdsProxyManager proxyManager,
               Ec2Service ec2Service,
               RegionResolver regionResolver,
               EmulatorConfig config,
               StorageBackend<String, DbInstance> instances,
               StorageBackend<String, DbCluster> clusters,
               StorageBackend<String, DbParameterGroup> parameterGroups,
               StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups,
               StorageBackend<String, DbSubnetGroup> subnetGroups,
               SecretsManagerService secretsManagerService,
               DockerHostResolver dockerHostResolver) {
        this(containerManager, proxyManager, ec2Service, regionResolver, config,
                instances, clusters, parameterGroups, clusterParameterGroups, subnetGroups,
                secretsManagerService, dockerHostResolver, null,
                new InMemoryStorage<>(), new InMemoryStorage<>());
    }

    RdsService(RdsContainerManager containerManager,
               RdsProxyManager proxyManager,
               Ec2Service ec2Service,
               RegionResolver regionResolver,
               EmulatorConfig config,
               StorageBackend<String, DbInstance> instances,
               StorageBackend<String, DbCluster> clusters,
               StorageBackend<String, DbParameterGroup> parameterGroups,
               StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups,
               StorageBackend<String, DbSubnetGroup> subnetGroups,
               SecretsManagerService secretsManagerService,
               DockerHostResolver dockerHostResolver,
               CurrentContainerNetworkResolver currentContainerNetworkResolver) {
        this(containerManager, proxyManager, ec2Service, regionResolver, config,
                instances, clusters, parameterGroups, clusterParameterGroups, subnetGroups,
                secretsManagerService, dockerHostResolver, currentContainerNetworkResolver,
                new InMemoryStorage<>(), new InMemoryStorage<>());
    }

    // Test overload that also injects the DB-proxy stores (for restore-across-restart tests).
    RdsService(RdsContainerManager containerManager,
               RdsProxyManager proxyManager,
               Ec2Service ec2Service,
               RegionResolver regionResolver,
               EmulatorConfig config,
               StorageBackend<String, DbInstance> instances,
               StorageBackend<String, DbCluster> clusters,
               StorageBackend<String, DbParameterGroup> parameterGroups,
               StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups,
               StorageBackend<String, DbSubnetGroup> subnetGroups,
               SecretsManagerService secretsManagerService,
               DockerHostResolver dockerHostResolver,
               StorageBackend<String, DbProxy> proxies,
               StorageBackend<String, DbProxyTargetGroup> proxyTargetGroups) {
        this(containerManager, proxyManager, ec2Service, regionResolver, config,
                instances, clusters, parameterGroups, clusterParameterGroups, subnetGroups,
                secretsManagerService, dockerHostResolver, null, proxies, proxyTargetGroups);
    }

    RdsService(RdsContainerManager containerManager,
               RdsProxyManager proxyManager,
               Ec2Service ec2Service,
               RegionResolver regionResolver,
               EmulatorConfig config,
               StorageBackend<String, DbInstance> instances,
               StorageBackend<String, DbCluster> clusters,
               StorageBackend<String, DbParameterGroup> parameterGroups,
               StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups,
               StorageBackend<String, DbSubnetGroup> subnetGroups,
               SecretsManagerService secretsManagerService,
               DockerHostResolver dockerHostResolver,
               CurrentContainerNetworkResolver currentContainerNetworkResolver,
               StorageBackend<String, DbProxy> proxies,
               StorageBackend<String, DbProxyTargetGroup> proxyTargetGroups) {
        this(containerManager, proxyManager, ec2Service, regionResolver, config,
                instances, clusters, parameterGroups, clusterParameterGroups, subnetGroups,
                secretsManagerService, dockerHostResolver, currentContainerNetworkResolver,
                proxies, proxyTargetGroups, new InMemoryStorage<>(), null, null);
    }

    RdsService(RdsContainerManager containerManager,
               RdsProxyManager proxyManager,
               Ec2Service ec2Service,
               RegionResolver regionResolver,
               EmulatorConfig config,
               StorageBackend<String, DbInstance> instances,
               StorageBackend<String, DbCluster> clusters,
               StorageBackend<String, DbParameterGroup> parameterGroups,
               StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups,
               StorageBackend<String, DbSubnetGroup> subnetGroups,
               SecretsManagerService secretsManagerService,
               DockerHostResolver dockerHostResolver,
               CurrentContainerNetworkResolver currentContainerNetworkResolver,
               StorageBackend<String, DbProxy> proxies,
               StorageBackend<String, DbProxyTargetGroup> proxyTargetGroups,
               StorageBackend<String, OptionGroup> optionGroups,
               ResourceGroupsTaggingService taggingService,
               KmsService kmsService) {
        this(containerManager, proxyManager, ec2Service, regionResolver, config, instances, clusters,
                parameterGroups, clusterParameterGroups, subnetGroups, secretsManagerService, dockerHostResolver,
                currentContainerNetworkResolver, proxies, proxyTargetGroups, optionGroups, taggingService,
                kmsService, null, null);
    }

    RdsService(RdsContainerManager containerManager,
               RdsProxyManager proxyManager,
               Ec2Service ec2Service,
               RegionResolver regionResolver,
               EmulatorConfig config,
               StorageBackend<String, DbInstance> instances,
               StorageBackend<String, DbCluster> clusters,
               StorageBackend<String, DbParameterGroup> parameterGroups,
               StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups,
               StorageBackend<String, DbSubnetGroup> subnetGroups,
               SecretsManagerService secretsManagerService,
               DockerHostResolver dockerHostResolver,
               CurrentContainerNetworkResolver currentContainerNetworkResolver,
               StorageBackend<String, DbProxy> proxies,
               StorageBackend<String, DbProxyTargetGroup> proxyTargetGroups,
               StorageBackend<String, OptionGroup> optionGroups,
               ResourceGroupsTaggingService taggingService,
               KmsService kmsService,
               RdsEventPublisher eventPublisher,
               RdsEndpointAddresses endpointAddresses) {
        this.containerManager = containerManager;
        this.proxyManager = proxyManager;
        this.ec2Service = ec2Service;
        this.regionResolver = regionResolver;
        this.config = config;
        this.secretsManagerService = secretsManagerService;
        this.kmsService = kmsService;
        this.dockerHostResolver = dockerHostResolver;
        this.currentContainerNetworkResolver = currentContainerNetworkResolver;
        this.instances = instances;
        this.clusters = clusters;
        this.parameterGroups = parameterGroups;
        this.clusterParameterGroups = clusterParameterGroups;
        this.optionGroups = optionGroups;
        this.subnetGroups = subnetGroups;
        this.proxies = proxies;
        this.proxyTargetGroups = proxyTargetGroups;
        this.taggingService = taggingService;
        this.metricsService = null;
        this.eventPublisher = eventPublisher;
        this.endpointAddresses = endpointAddresses;
        this.cdiTagResourceResolvers = null;
        this.globalClusters = new InMemoryStorage<>();
        this.snapshots = new InMemoryStorage<>();
        this.clusterSnapshots = new InMemoryStorage<>();
        this.snapshotData = new InMemoryStorage<>();
        this.eventSubscriptions = new InMemoryStorage<>();
        this.certificateOverrides = new InMemoryStorage<>();
        this.clusterEndpoints = new InMemoryStorage<>();
        this.blueGreenDeployments = new InMemoryStorage<>();
        this.proxyEndpoints = new InMemoryStorage<>();
        this.instanceAutomatedBackups = new InMemoryStorage<>();
        this.clusterAutomatedBackups = new InMemoryStorage<>();
    }

    @PostConstruct
    void registerForceSslPolicy() {
        proxyManager.forceSslWhen(this::relayForcesSsl);
    }

    public void restorePersistedRuntime() {
        if (endpointAddresses != null) {
            endpointAddresses.recoverRelays();
        }
        Map<Integer, String> persistedPortOwners = reservePersistedProxyPorts();
        restoreClusters(persistedPortOwners);
        restoreInstances(persistedPortOwners);
        restoreProxies(persistedPortOwners);
        backfillManagedSecretOwnership();
        backfillInstanceEngineIdentifiers();
    }

    @Override
    public void beginTeardown() {
        if (!drainInstanceStarts()) {
            LOG.warn("RDS instance startup did not finish before teardown");
        }
    }

    @Override
    public void stopManagedContainers() {
        // The ordered shutdown hooks handle shutdown. beforeReset handles reset.
    }

    public void shutdownInstanceStarts() {
        synchronized (instanceCreationLock) {
            instanceStarts.shutdown();
        }
        if (!drainInstanceStarts()) {
            discardLateInstanceStarts = true;
            instanceStarts.shutdownNow();
        }
    }

    @Override
    public void checkReset() {
        if (!drainInstanceStarts()) {
            throw new AwsException("ServiceUnavailable", "RDS instance startup is still in progress. Retry the reset.", 503);
        }
    }

    private boolean drainInstanceStarts() {
        CountDownLatch drain;
        long remaining;
        synchronized (instanceCreationLock) {
            if (instanceStartDrain == null) {
                instanceStartDrain = new CountDownLatch(pendingInstanceStarts);
                instanceStartDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            }
            drain = instanceStartDrain;
            remaining = instanceStartDeadline - System.nanoTime();
        }
        try {
            return drain.await(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void cancelResetCheck() {
        resumeInstanceStarts();
    }

    @Override
    public void afterReset() {
        resumeInstanceStarts();
    }

    private void resumeInstanceStarts() {
        synchronized (instanceCreationLock) {
            instanceStartDrain = null;
        }
    }

    @Override
    public void beforeReset() {
        proxyManager.stopAllForReset();
        containerManager.stopAllForReset();
    }

    @Override
    public void clear() {
        usedPorts.clear();
        reportedMemberRelayFailures.clear();
        subnetGroupsWithoutLegacyNames.clear();
    }

    // ── DB Instances ──────────────────────────────────────────────────────────

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, null, false, false, null, Map.of());
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier,
                                       boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, null, false, manageMasterUserPassword,
                masterUserSecretKmsKeyId, Map.of());
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier,
                                       boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, null, false, manageMasterUserPassword,
                masterUserSecretKmsKeyId, tags);
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                false, null, Map.of());
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, List.of(), regionResolver.getDefaultRegion());
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags,
                                       List<String> vpcSecurityGroupIds) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, vpcSecurityGroupIds,
                regionResolver.getDefaultRegion());
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags, String region) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, List.of(), region);
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags,
                                       List<String> vpcSecurityGroupIds,
                                       String region) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, vpcSecurityGroupIds,
                null, region, true);
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags,
                                       List<String> vpcSecurityGroupIds,
                                       String optionGroupName,
                                       String region,
                                       boolean autoMinorVersionUpgrade) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, vpcSecurityGroupIds,
                optionGroupName, region, autoMinorVersionUpgrade, DbInstanceSettings.defaults(), null);
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags,
                                       List<String> vpcSecurityGroupIds,
                                       String optionGroupName,
                                       String region,
                                       boolean autoMinorVersionUpgrade,
                                       DbInstanceSettings settings) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, vpcSecurityGroupIds,
                optionGroupName, region, autoMinorVersionUpgrade, settings, null);
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags,
                                       List<String> vpcSecurityGroupIds,
                                       String optionGroupName,
                                       String region,
                                       boolean autoMinorVersionUpgrade,
                                       DbInstanceSettings settings,
                                       Boolean publiclyAccessible) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, vpcSecurityGroupIds,
                optionGroupName, region, autoMinorVersionUpgrade, settings, publiclyAccessible, null, null);
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags,
                                       List<String> vpcSecurityGroupIds,
                                       String optionGroupName,
                                       String region,
                                       boolean autoMinorVersionUpgrade,
                                       DbInstanceSettings settings,
                                       Boolean publiclyAccessible,
                                       Integer requestedPort) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, vpcSecurityGroupIds,
                optionGroupName, region, autoMinorVersionUpgrade, settings, publiclyAccessible,
                requestedPort, null);
    }

    public DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags,
                                       List<String> vpcSecurityGroupIds,
                                       String optionGroupName,
                                       String region,
                                       boolean autoMinorVersionUpgrade,
                                       DbInstanceSettings settings,
                                       Boolean publiclyAccessible,
                                       Integer requestedPort,
                                       Boolean deletionProtection) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, vpcSecurityGroupIds,
                optionGroupName, region, autoMinorVersionUpgrade, settings, publiclyAccessible,
                requestedPort, deletionProtection, false);
    }

    /** Acknowledges the public CreateDBInstance request after validation and publishes a stable creating response. */
    public DbInstance beginCreateDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags,
                                       List<String> vpcSecurityGroupIds,
                                       String optionGroupName,
                                       String region,
                                       boolean autoMinorVersionUpgrade,
                                       DbInstanceSettings settings,
                                       Boolean publiclyAccessible,
                                       Integer requestedPort,
                                       Boolean deletionProtection) {
        return createDbInstance(id, engineParam, engineVersion, masterUsername, masterPassword,
                dbName, dbInstanceClass, allocatedStorage, iamEnabled, paramGroupName,
                dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                manageMasterUserPassword, masterUserSecretKmsKeyId, tags, vpcSecurityGroupIds,
                optionGroupName, region, autoMinorVersionUpgrade,
                withDefaultKmsKey(settings, dbClusterIdentifier), publiclyAccessible,
                requestedPort, deletionProtection, true);
    }

    private DbInstance createDbInstance(String id, String engineParam, String engineVersion,
                                       String masterUsername, String masterPassword,
                                       String dbName, String dbInstanceClass,
                                       int allocatedStorage, boolean iamEnabled,
                                       String paramGroupName, String dbSubnetGroupName,
                                       String dbClusterIdentifier, String availabilityZone,
                                       boolean multiAz, boolean manageMasterUserPassword,
                                       String masterUserSecretKmsKeyId,
                                       Map<String, String> tags,
                                       List<String> vpcSecurityGroupIds,
                                       String optionGroupName,
                                       String region,
                                       boolean autoMinorVersionUpgrade,
                                       DbInstanceSettings settings,
                                       Boolean publiclyAccessible,
                                       Integer requestedPort,
                                       Boolean deletionProtection, boolean acknowledgeCreate) {
        validateInstanceSettings(settings);
        String provisioningKey = "instance:" + currentAccountId() + ":"
                + dbResourceKey(effectiveRegion(region), id);
        if (!provisioningIds.add(provisioningKey)) {
            throw new AwsException("DBInstanceAlreadyExists",
                    "DB instance " + id + " already exists.", 400);
        }
        try {
            return doCreateDbInstance(id, engineParam, engineVersion, masterUsername,
                    masterPassword, dbName, dbInstanceClass, allocatedStorage, iamEnabled,
                    paramGroupName, dbSubnetGroupName, dbClusterIdentifier, availabilityZone,
                    multiAz, manageMasterUserPassword, masterUserSecretKmsKeyId, tags,
                    vpcSecurityGroupIds, optionGroupName, region, autoMinorVersionUpgrade,
                    settings, publiclyAccessible, requestedPort, deletionProtection, acknowledgeCreate);
        } finally {
            provisioningIds.remove(provisioningKey);
        }
    }

    private DbInstance doCreateDbInstance(String id, String engineParam, String engineVersion,
                                          String masterUsername, String masterPassword,
                                          String dbName, String dbInstanceClass,
                                          int allocatedStorage, boolean iamEnabled,
                                          String paramGroupName, String dbSubnetGroupName,
                                          String dbClusterIdentifier, String availabilityZone,
                                          boolean multiAz, boolean manageMasterUserPassword,
                                          String masterUserSecretKmsKeyId,
                                          Map<String, String> tags,
                                          List<String> vpcSecurityGroupIds,
                                          String optionGroupName,
                                          String region,
                                          boolean autoMinorVersionUpgrade,
                                          DbInstanceSettings settings,
                                          Boolean publiclyAccessible, Integer requestedPort,
                                          Boolean deletionProtection, boolean acknowledgeCreate) {
        validatePasswordNotManaged(manageMasterUserPassword, masterPassword);
        validateSecretKeyNeedsManagement(manageMasterUserPassword, masterUserSecretKmsKeyId, false);
        String effectiveRegion = effectiveRegion(region);
        String dbiResourceId = "db-" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 24).toUpperCase();
        String dbInstanceArn = regionResolver.buildArn("rds", effectiveRegion, "db:" + id);
        if (findInstanceForScope(currentAccountId(), effectiveRegion, id) != null
                || scopedKeyExists(instances, currentAccountId(), dbResourceKey(effectiveRegion, id))) {
            throw new AwsException("DBInstanceAlreadyExists",
                    "DB instance " + id + " already exists.", 400);
        }

        if (dbClusterIdentifier != null && !dbClusterIdentifier.isBlank()) {
            if (masterPassword != null) {
                throw new AwsException("InvalidParameterCombination",
                        "The requested DB Instance will be a member of a DB Cluster. "
                                + "Set master user password for the DB Cluster.", 400);
            }
            if (masterUsername != null) {
                throw new AwsException("InvalidParameterCombination",
                        "The requested DB Instance will be a member of a DB Cluster. "
                                + "Set master user name for the DB Cluster.", 400);
            }
        }

        DatabaseEngine engine = resolveEngine(engineParam);
        if (engine == DatabaseEngine.POSTGRES) {
            if (!isBlank(dbClusterIdentifier) && settings.databaseInsightsMode() != null) {
                validateMemberInsights(settings, null, getDbCluster(dbClusterIdentifier, effectiveRegion));
            } else if (isBlank(dbClusterIdentifier) && !isAuroraEngine(engineParam)) {
                validateInstanceInsights(settings, new PerformanceInsightsSettings(false, 7, null));
            }
        }
        if (engine == DatabaseEngine.SQLSERVER && dbName != null && !dbName.isBlank()) {
            throw new AwsException("InvalidParameterCombination",
                    "DBName must be null for SQL Server.", 400);
        }
        if (dbSubnetGroupName != null && !dbSubnetGroupName.isBlank() && !"default".equalsIgnoreCase(dbSubnetGroupName)) {
            getInstanceSubnetGroup(dbSubnetGroupName, effectiveRegion);
        }
        DbCluster memberCluster = isBlank(dbClusterIdentifier)
                ? null : getDbCluster(dbClusterIdentifier, effectiveRegion);
        if (memberCluster != null) {
            if (!isBlank(engineParam) && !engineParam.equalsIgnoreCase(memberCluster.getEngineIdentifier())) {
                throw new AwsException("InvalidParameterCombination",
                        "The engine name requested for your DB instance (" + engineParam
                                + ") doesn't match the engine name of your DB cluster ("
                                + memberCluster.getEngineIdentifier() + ").", 400);
            }
            if (!isBlank(engineVersion) && !isBlank(memberCluster.getEngineVersion())
                    && !engineVersion.equals(memberCluster.getEngineVersion())) {
                throw new AwsException("InvalidParameterCombination",
                        "The engine version that you requested for your DB instance (" + engineVersion
                                + ") does not match the engine version of your DB cluster ("
                                + memberCluster.getEngineVersion() + ").", 400);
            }
            if (!isBlank(memberCluster.getEngineVersion())) {
                engineVersion = memberCluster.getEngineVersion();
            }
        }
        validateInstanceParameterGroup(
                paramGroupName, engineParam, engineVersion, effectiveRegion);
        validateInstanceOptionGroup(optionGroupName, engineParam, engineVersion, effectiveRegion);
        // resolved with the other validations, before a port is taken or a container started
        DbInstanceSettings resolvedSettings = withEffectiveWindows(settings, null)
                .withKmsKeyId(resolveKmsKeyArn(settings.kmsKeyId(), effectiveRegion))
                .withPerformanceInsightsKmsKeyId(resolvePerformanceInsightsKeyArn(settings, null, effectiveRegion));
        if (isBlank(dbClusterIdentifier) && !isAuroraEngine(engineParam)) {
            resolvedSettings = resolvedSettings.withIopsDefaultType();
            resolvedSettings.validateStorageType();
            resolvedSettings.validateStorageMembers(null);
        } else {
            resolvedSettings = resolvedSettings.withStorageType(null);
        }
        DbInstanceSettings.validateMonitoringPairOnCreate(
                settings.monitoringInterval(), settings.monitoringRoleArn());
        resolvedSettings = resolvedSettings.withCaCertificateIdentifier(
                resolveCaCertificate(settings.caCertificateIdentifier(), effectiveRegion));
        boolean mock = config.services().rds().mock();
        if (masterUsername == null || masterUsername.isBlank()) {
            masterUsername = "root";
        } else if (masterUsername.length() > engine.maxMasterUsernameLength()
                || !masterUsername.matches("^[a-zA-Z][a-zA-Z0-9_]*$")) {
            throw new AwsException("InvalidParameterValue",
                    "MasterUsername must begin with a letter and contain only alphanumeric characters or underscores.", 400);
        }
        boolean manageInstancePassword = manageMasterUserPassword
                && (dbClusterIdentifier == null || dbClusterIdentifier.isBlank());
        if (manageInstancePassword && (masterPassword == null || masterPassword.isBlank())) {
            masterPassword = generatedMasterPassword();
        }
        String effectiveSecretKmsKeyId = manageInstancePassword
                ? resolveManagedSecretKmsKeyId(masterUserSecretKmsKeyId, effectiveRegion) : null;
        // Always reserve a unique port (even in mock) so endpoints stay distinct and usedPorts
        // is consistent; mock mode only skips starting the container and auth proxy. An endpoint in its
        // VPC serves its Port at its own address, so its proxy port is any free one: two instances can both
        // ask for the same Port. A cluster's instance goes in its VPC with its cluster.
        boolean endpointInVpc = endpointAddresses != null && endpointAddresses.enabled()
                && (isBlank(dbClusterIdentifier) || clusterInVpc(effectiveRegion, dbClusterIdentifier));
        int proxyPort = endpointInVpc ? reserveProxyPortBehindVpcEndpoint(requestedPort)
                : reserveProxyPort(requestedPort);

        String backendHost = null;
        int backendPort = 0;
        String containerId = null;
        String containerHost = null;
        int containerPort = 0;
        String instanceVolumeId = null;
        String instanceDockerVolumeName = null;
        String instanceStorageResourceId = dbiResourceId;
        String instanceImage = null;
        Map<String, String> instanceEngineParameters = null;
        PlacementResolution placement;
        DbCluster publicationCluster = null;

        String engineIdentifier = engineParam != null && !engineParam.isBlank()
                ? engineParam.toLowerCase() : null;
        if (dbClusterIdentifier != null && !dbClusterIdentifier.isBlank()) {
            // Cluster member — share the cluster's container (none exists in mock mode)
            DbCluster cluster = memberCluster;
            if (engineIdentifier == null && cluster.getEngineIdentifier() != null) {
                engineIdentifier = cluster.getEngineIdentifier().toLowerCase();
            }
            publicationCluster = cluster;
            backendHost = cluster.getContainerHost();
            backendPort = cluster.getContainerPort();
            containerId = cluster.getContainerId();
            containerHost = cluster.getContainerHost();
            containerPort = cluster.getContainerPort();
            if (!mock) {
                // In mock mode the cluster has no volume id, so the fallback would persist a
                // bogus volume name that a later non-mock restore could try to reference.
                instanceDockerVolumeName = cluster.getDockerVolumeName() != null
                        ? cluster.getDockerVolumeName()
                        // No persisted name means a record written before that field, so its
                        // data is under the legacy-prefixed volume.
                        : legacyVolumeName(cluster.getVolumeId(),
                        resolvedClusterStorageResourceId(cluster));
            }
            instanceStorageResourceId = resolvedClusterStorageResourceId(cluster);
            if (!isBlank(availabilityZone)) {
                try {
                    if (!getDbSubnetGroup(cluster.getDbSubnetGroupName(), effectiveRegion)
                            .getSubnetAvailabilityZones().containsValue(availabilityZone)) {
                        throw new AwsException("InvalidVPCNetworkStateFault",
                                "Availability Zone " + availabilityZone + " is not valid for DB subnet group "
                                        + cluster.getDbSubnetGroupName() + ".", 400);
                    }
                } catch (RuntimeException | Error failure) {
                    releaseProxyPort(proxyPort);
                    throw failure;
                }
            }
            placement = PlacementResolution.fromCluster(cluster, availabilityZone);
        } else {
            try {
                placement = resolvePlacement(dbSubnetGroupName, availabilityZone, multiAz, effectiveRegion);
            } catch (RuntimeException | Error failure) {
                releaseProxyPort(proxyPort);
                throw failure;
            }
            if (!mock) {
                // Standalone instance, so it starts its own container. The record itself is metadata:
                // identifier, ARN, endpoint and tags come from configuration, so the instance is
                // created and reaches 'available' even when no Docker daemon is reachable.
                try {
                    instanceImage = imageForEngine(engine, engineVersion);
                    instanceEngineParameters = instanceEngineParameters(
                            currentAccountId(), effectiveRegion, paramGroupName);
                    instanceVolumeId = String.format("%06x", new SecureRandom().nextInt(0xFFFFFF));
                    instanceDockerVolumeName = newVolumeName(
                            instanceVolumeId, instanceStorageResourceId);
                } catch (RuntimeException | Error failure) {
                    releaseProxyPort(proxyPort);
                    throw failure;
                }
            }
        }
        List<String> instanceSecurityGroupIds;
        try {
            RdsSecurityGroups.requireInVpc(ec2Service, effectiveRegion, vpcSecurityGroupIds, placement.vpcId());
            // A cluster member's groups are its cluster's.
            instanceSecurityGroupIds = isBlank(dbClusterIdentifier)
                    ? RdsSecurityGroups.orVpcDefault(ec2Service, effectiveRegion, vpcSecurityGroupIds,
                            placement.vpcId())
                    : vpcSecurityGroupIds;
        } catch (RuntimeException | Error failure) {
            releaseProxyPort(proxyPort);
            throw failure;
        }

        boolean backgroundStart = acknowledgeCreate && isBlank(dbClusterIdentifier) && !mock;
        DbInstance instance;
        // A cluster member reports its cluster's port, as AWS does, unless it asks for its own.
        Integer advertisedPort = requestedPort != null || publicationCluster == null
                ? requestedPort : publicationCluster.getRequestedPort();
        try {
            DbEndpoint endpoint = advertised(mock ? new DbEndpoint("localhost", proxyPort) : proxyEndpoint(proxyPort),
                    advertisedPort);
            instance = new DbInstance(id, engine, engineVersion, masterUsername, masterPassword,
                    dbName, dbInstanceClass, allocatedStorage, DbInstanceStatus.CREATING,
                    endpoint, iamEnabled, paramGroupName, dbClusterIdentifier, Instant.now(), proxyPort);
            instance.setRequestedPort(advertisedPort);
            instance.setOptionGroupName(optionGroupName);
            instance.setDbSubnetGroupName(subnetGroupName(dbSubnetGroupName));
            instance.setContainerId(containerId);
            instance.setContainerHost(containerHost);
            instance.setContainerPort(containerPort);
            instance.setVolumeId(instanceVolumeId);
            instance.setDockerVolumeName(instanceDockerVolumeName);
            instance.setContainerStorageResourceId(instanceStorageResourceId);
            instance.setTags(tags);
            instance.setVpcSecurityGroupIds(instanceSecurityGroupIds);
            instance.setDbSubnetGroupName(placement.dbSubnetGroupName());
            instance.setVpcId(placement.vpcId());
            instance.setAvailabilityZone(placement.availabilityZone());
            instance.setMultiAz(placement.multiAz());
            instance.setSubnetAvailabilityZones(placement.subnetAvailabilityZones());
            instance.setAutoMinorVersionUpgrade(autoMinorVersionUpgrade);
            instance.setEngineIdentifier(engineIdentifier);
            resolvedSettings.applyTo(instance);
            instance.setPubliclyAccessible(publiclyAccessible != null
                    ? publiclyAccessible
                    : defaultPubliclyAccessible(engineParam, dbSubnetGroupName));
            instance.setDeletionProtection(Boolean.TRUE.equals(deletionProtection));
            instance.setDbiResourceId(dbiResourceId);
            instance.setDbInstanceArn(dbInstanceArn);
            if (isBlank(dbClusterIdentifier) && !backgroundStart) {
                placeStandaloneEndpoint(instance, currentAccountId(), effectiveRegion);
            }
        } catch (RuntimeException | Error failure) {
            releaseProxyPort(proxyPort);
            throw failure;
        }
        String accountId = accountIdFromArn(instance.getDbInstanceArn());
        if (backgroundStart) {
            return beginStandaloneInstanceStart(instance, effectiveRegion, instanceImage, instanceEngineParameters,
                    manageInstancePassword, masterUserSecretKmsKeyId, effectiveSecretKmsKeyId);
        }
        if (isBlank(dbClusterIdentifier) && !mock) {
            try {
                startStandaloneInstanceContainer(instance, instanceImage, instanceEngineParameters);
                backendHost = instance.getContainerHost();
                backendPort = instance.getContainerPort();
            } catch (RuntimeException | Error failure) {
                synchronized (instance) {
                    rollbackFailedStandaloneInstanceCreate(failure, instance, accountId,
                            effectiveRegion, false, false, false, mock);
                }
                throw failure;
            }
        }
        // The canonical cluster owns member publication and cluster changes. Standalone
        // publication and slow relay/storage work do not hold the service-wide monitor.
        synchronized (publicationCluster != null ? publicationCluster : instance) {
            DbCluster currentCluster = null;
            if (dbClusterIdentifier != null && !dbClusterIdentifier.isBlank()) {
                currentCluster = findClusterForScope(accountId, effectiveRegion, dbClusterIdentifier);
                if (currentCluster != publicationCluster) {
                    releaseProxyPort(proxyPort);
                    throw new AwsException("InvalidDBClusterStateFault",
                            "DB cluster changed during member creation.", 400);
                }
                if (currentCluster != null) {
                    if (currentCluster.getStatus() != null
                            && currentCluster.getStatus() != DbInstanceStatus.AVAILABLE) {
                        releaseProxyPort(proxyPort);
                        throw new AwsException("InvalidDBClusterStateFault",
                                "DB cluster is not available for member creation.", 400);
                    }
                    if (!mock && currentCluster.resolveWriterIdentifier() == null) {
                        try {
                            applyWriterParameterGroup(currentCluster, paramGroupName, effectiveRegion);
                        } catch (RuntimeException | Error e) {
                            releaseProxyPort(proxyPort);
                            throw e;
                        }
                    }
                    backendHost = currentCluster.getContainerHost();
                    backendPort = currentCluster.getContainerPort();
                    instance.setContainerId(currentCluster.getContainerId());
                    instance.setContainerHost(backendHost);
                    instance.setContainerPort(backendPort);
                    iamEnabled = currentCluster.isIamDatabaseAuthenticationEnabled();
                    instance.setIamDatabaseAuthenticationEnabled(iamEnabled);
                    // Incomplete cluster records retain the member's existing defaults for missing credentials.
                    if (currentCluster.getMasterUsername() != null) {
                        instance.setMasterUsername(currentCluster.getMasterUsername());
                    }
                    if (currentCluster.getMasterPassword() != null) {
                        instance.setMasterPassword(currentCluster.getMasterPassword());
                    }
                }
            }
            List<String> originalMembers = currentCluster == null
                    ? null : new ArrayList<>(currentCluster.getDbClusterMembers());
            String originalWriter = currentCluster == null
                    ? null : currentCluster.getClusterWriterIdentifier();
            boolean instanceWriteStarted = false;
            boolean proxyStartAttempted = false;
            boolean memberMutationStarted = false;
            try {
                if (currentCluster != null) {
                    placeMemberEndpoint(instance, currentCluster, proxyPort);
                }
                if (manageInstancePassword) {
                    attachManagedMasterUserSecret(
                            instance, effectiveRegion, masterUserSecretKmsKeyId, effectiveSecretKmsKeyId);
                }
                instanceWriteStarted = true;
                putInstanceForScope(accountId, effectiveRegion, id, instance);

                if (!mock && hasBackend(backendHost, backendPort)) {
                    proxyStartAttempted = true;
                    startCreatedInstanceProxy(instance, accountId, effectiveRegion);
                }

                if (currentCluster != null) {
                    memberMutationStarted = true;
                    currentCluster.getDbClusterMembers().add(id);
                    if (currentCluster.resolveWriterIdentifier() == null
                            || !currentCluster.getDbClusterMembers().contains(currentCluster.getClusterWriterIdentifier())) {
                        currentCluster.setClusterWriterIdentifier(currentCluster.resolveWriterIdentifier());
                    }
                    putClusterForScope(accountId, effectiveRegion, dbClusterIdentifier, currentCluster);
                    routeClusterNames(currentCluster);
                }

                instance.setStatus(DbInstanceStatus.AVAILABLE);
                putInstanceForScope(accountId, effectiveRegion, id, instance);
            } catch (RuntimeException | Error failure) {
                if (isBlank(dbClusterIdentifier)) {
                    rollbackFailedStandaloneInstanceCreate(failure, instance, accountId,
                            effectiveRegion, instanceWriteStarted, proxyStartAttempted,
                            manageInstancePassword, mock);
                } else if (currentCluster != null) {
                    rollbackFailedClusterMemberCreate(failure, instance, currentCluster,
                            originalMembers, originalWriter, accountId, effectiveRegion,
                            instanceWriteStarted, proxyStartAttempted, memberMutationStarted);
                }
                throw failure;
            }
        }
        LOG.infov("DB instance {0} created, engine={1}, endpoint={2}:{3}", id, engine,
                instance.getEndpoint().address(), String.valueOf(instance.getEndpoint().port()));
        return acknowledgeCreate ? creatingResponse(instance) : instance;
    }

    private static DbInstance creatingResponse(DbInstance instance) {
        DbInstance response = RESPONSE_COPIER.convertValue(instance, DbInstance.class);
        response.setStatus(DbInstanceStatus.CREATING);
        return response;
    }

    private enum InstanceStartPhase { QUEUED, STARTING }

    private void placeStandaloneEndpoint(DbInstance instance, String account, String region) {
        if (endpointAddresses != null && endpointAddresses.assign(instance)) {
            instance.setEndpoint(instanceEndpoint(instance, instance.getProxyPort()));
            endpointAddresses.remember(instance, account, region);
        }
    }

    private DbInstance beginStandaloneInstanceStart(DbInstance instance, String region, String image,
                                                    Map<String, String> parameters, boolean managePassword,
                                                    String kmsKeyId, String effectiveKmsKeyId) {
        String account = accountIdFromArn(instance.getDbInstanceArn());
        String id = instance.getDbInstanceIdentifier();
        synchronized (instanceCreationLock) {
            try {
                if (instanceStartDrain != null || instanceStarts.isShutdown()) {
                    throw new AwsException("ServiceUnavailable", "RDS is not accepting instance starts.", 503);
                }
                placeStandaloneEndpoint(instance, account, region);
            } catch (RuntimeException | Error failure) {
                releaseProxyPort(instance.getProxyPort());
                throw failure;
            }
            boolean writeStarted = false;
            try {
                if (managePassword) {
                    attachManagedMasterUserSecret(instance, region, kmsKeyId, effectiveKmsKeyId);
                }
                DbInstance response = creatingResponse(instance);
                standaloneStarts.put(instance, InstanceStartPhase.QUEUED);
                writeStarted = true;
                putInstanceForScope(account, region, id, instance);
                instanceStarts.execute(() -> {
                    try {
                        RequestScopes.runAs(account, region,
                                () -> finishStandaloneInstanceStart(instance, account, region, image, parameters));
                    } finally {
                        instanceStartFinished(instance);
                    }
                });
                pendingInstanceStarts++;
                return response;
            } catch (RuntimeException | Error failure) {
                standaloneStarts.remove(instance);
                rollbackFailedStandaloneInstanceCreate(failure, instance, account, region,
                        writeStarted, false, managePassword, false);
                throw failure;
            }
        }
    }

    private void instanceStartFinished(DbInstance instance) {
        synchronized (instanceCreationLock) {
            standaloneStarts.remove(instance);
            pendingInstanceStarts--;
            if (instanceStartDrain != null) {
                instanceStartDrain.countDown();
            }
        }
    }

    private void finishStandaloneInstanceStart(DbInstance instance, String account, String region,
                                               String image, Map<String, String> parameters) {
        String id = instance.getDbInstanceIdentifier();
        DbInstance starting;
        synchronized (instance) {
            if (findInstanceForScope(account, region, id) != instance) {
                return;
            }
            if (instance.getStatus() != DbInstanceStatus.CREATING) {
                standaloneStarts.remove(instance);
                finishDeferredInstanceDelete(instance, region);
                return;
            }
            starting = creatingResponse(instance);
            standaloneStarts.put(instance, InstanceStartPhase.STARTING);
        }
        startInstanceRuntime(instance, starting, account, region, image, parameters);
        if (discardLateInstanceStarts) {
            stopServingStoppedInVpc(starting);
            try {
                proxyManager.stopProxy(rdsResourceRelayKey(starting.getDbInstanceArn(), id));
            } finally {
                containerManager.stopByRuntimeId(starting.getDbInstanceArn());
            }
            return;
        }
        synchronized (instance) {
            standaloneStarts.remove(instance);
            if (findInstanceForScope(account, region, id) != instance) {
                return;
            }
            if (instance.getStatus() == DbInstanceStatus.DELETING) {
                instance.setVpcEndpointAddress(starting.getVpcEndpointAddress());
                finishDeferredInstanceDelete(instance, region);
            } else if (instance.getStatus() == DbInstanceStatus.CREATING) {
                publishStandaloneInstanceStart(instance, starting, account, region);
            }
        }
    }

    private void startInstanceRuntime(DbInstance instance, DbInstance starting, String account, String region,
                                      String image, Map<String, String> parameters) {
        try {
            startStandaloneInstanceContainer(starting, image, parameters);
            if (!discardLateInstanceStarts && instance.getStatus() == DbInstanceStatus.CREATING
                    && hasBackend(starting.getContainerHost(), starting.getContainerPort())) {
                startCreatedInstanceProxy(starting, account, region);
            }
            starting.setStatus(DbInstanceStatus.AVAILABLE);
        } catch (RuntimeException failure) {
            stopFailedInstanceStart(starting, failure);
        }
    }

    private void publishStandaloneInstanceStart(DbInstance instance, DbInstance starting, String account, String region) {
        copyStartedRuntime(instance, starting);
        try {
            putInstanceForScope(account, region, instance.getDbInstanceIdentifier(), instance);
        } catch (RuntimeException failure) {
            stopFailedInstanceStart(starting, failure);
            copyStartedRuntime(instance, starting);
            try {
                putInstanceForScope(account, region, instance.getDbInstanceIdentifier(), instance);
            } catch (RuntimeException persistFailure) {
                failure.addSuppressed(persistFailure);
                LOG.errorv(failure, "Could not persist failed DB instance {0}", instance.getDbInstanceArn());
            }
        }
    }

    private static void copyStartedRuntime(DbInstance instance, DbInstance starting) {
        instance.setContainerId(starting.getContainerId());
        instance.setContainerHost(starting.getContainerHost());
        instance.setContainerPort(starting.getContainerPort());
        instance.setBackendNeverStarted(starting.isBackendNeverStarted());
        instance.setVpcEndpointAddress(starting.getVpcEndpointAddress());
        instance.setStatus(starting.getStatus());
    }

    private void stopFailedInstanceStart(DbInstance starting, RuntimeException failure) {
        if (hasBackend(starting.getContainerHost(), starting.getContainerPort())) {
            try {
                proxyManager.stopProxy(rdsResourceRelayKey(
                        starting.getDbInstanceArn(), starting.getDbInstanceIdentifier()));
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
        }
        try {
            containerManager.stopByRuntimeId(starting.getDbInstanceArn());
            starting.setContainerId(null);
            starting.setContainerHost(null);
            starting.setContainerPort(0);
        } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
        starting.setStatus(DbInstanceStatus.FAILED);
        LOG.errorv(failure, "Failed to start DB instance {0}", starting.getDbInstanceArn());
    }

    private void startStandaloneInstanceContainer(DbInstance instance, String image, Map<String, String> parameters) {
        String arn = instance.getDbInstanceArn();
        RdsContainerHandle handle = containerManager.tryStart(arn, instance.getDbInstanceIdentifier(),
                instance.getContainerStorageResourceId(), instance.getDockerVolumeName(), instance.getEngine(), image,
                instance.getMasterUsername(), instance.getMasterPassword(), instance.getDbName(), parameters);
        if (handle != null) {
            instance.setContainerId(handle.getContainerId());
            instance.setContainerHost(handle.getHost());
            instance.setContainerPort(handle.getPort());
        } else if (!containerManager.refusedParameterGroup(arn)) {
            instance.setBackendNeverStarted(containerManager.getActiveHandle(arn) == null);
            LOG.warnv("DB instance {0} has no reachable Docker daemon. Metadata is available.", arn);
        }
    }

    private void startCreatedInstanceProxy(DbInstance instance, String account, String region) {
        String id = instance.getDbInstanceIdentifier();
        InstanceBackendIdentity identity = instanceBackendIdentity(instance);
        DbEndpoint endpoint = instance.getEndpoint();
        proxyManager.startProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id), identity.runtimeId(),
                instance.getEngine(), instance.isIamDatabaseAuthenticationEnabled(), instance.getProxyPort(),
                instance.getContainerHost(), instance.getContainerPort(), endpoint.address(), instance.getMasterUsername(),
                instance.getMasterPassword(), instance.getDbName(),
                (user, pw) -> validateDbPasswordForScope(account, region, id, user, pw),
                proxyBinding(instance.getEngine(), endpoint.address(), endpoint.port(), region, account,
                        identity.dbUserResourceId()));
        serveInVpc(instance);
    }

    private void rollbackFailedStandaloneInstanceCreate(
            Throwable failure, DbInstance instance, String accountId, String region,
            boolean instanceWriteStarted, boolean proxyStartAttempted,
            boolean managedPassword, boolean mock) {
        instance.setBackendCleanupRequired(!mock && instance.getDockerVolumeName() != null);
        instance.setManagedSecretCleanupRequired(managedPassword
                && (instance.getMasterUserSecretArn() != null
                || instance.isManagedSecretCleanupRequired()));
        rollbackFailedInstanceCreate(failure, instance, accountId, region, true, instanceWriteStarted,
                proxyStartAttempted, null, managedPassword, mock);
    }

    private void rollbackFailedClusterMemberCreate(
            Throwable failure, DbInstance instance, DbCluster cluster,
            List<String> originalMembers, String originalWriter, String accountId, String region,
            boolean instanceWriteStarted, boolean proxyStartAttempted, boolean memberMutationStarted) {
        rollbackFailedInstanceCreate(failure, instance, accountId, region,
                instanceWriteStarted, instanceWriteStarted, proxyStartAttempted,
                new ClusterMemberRollback(cluster, originalMembers, originalWriter, memberMutationStarted),
                false, false);
    }

    private record ClusterMemberRollback(DbCluster cluster, List<String> originalMembers,
                                         String originalWriter, boolean memberMutationStarted) {}

    private void rollbackFailedInstanceCreate(
            Throwable failure, DbInstance instance, String accountId, String region,
            boolean tombstoneWriteNeeded, boolean instanceWriteStarted, boolean proxyStartAttempted,
            ClusterMemberRollback clusterRollback, boolean managedPassword, boolean mock) {
        String id = instance.getDbInstanceIdentifier();
        int proxyPort = instance.getProxyPort();
        if (tombstoneWriteNeeded) {
            instance.setStatus(DbInstanceStatus.DELETING);
            instance.setDeletionProtection(false);
            try {
                putInstanceForScope(accountId, region, id, instance);
            } catch (RuntimeException | Error rollbackFailure) {
                addSuppressedUnlessSelf(failure, rollbackFailure);
                if (!proxyStartAttempted
                        && (clusterRollback == null || !clusterRollback.memberMutationStarted())
                        && !(instanceWriteStarted && hasFailedWalRollback(failure))
                        && !hasFailedWalRollback(rollbackFailure)) {
                    try {
                        if (!scopedKeyExists(instances, accountId, dbResourceKey(region, id))) {
                            boolean cleaned = clusterRollback != null ? forgetInVpc(failure, instance)
                                    : cleanupFailedStandaloneResources(
                                            failure, instance, region, managedPassword, mock);
                            if (cleaned) {
                                releaseProxyPort(proxyPort);
                            }
                        }
                    } catch (RuntimeException | Error verificationFailure) {
                        addSuppressedUnlessSelf(failure, verificationFailure);
                    }
                }
                return;
            }
        }

        boolean cleanupComplete = true;
        if (clusterRollback != null && clusterRollback.memberMutationStarted()) {
            try {
                DbCluster cluster = clusterRollback.cluster();
                cluster.getDbClusterMembers().clear();
                cluster.getDbClusterMembers().addAll(clusterRollback.originalMembers());
                cluster.setClusterWriterIdentifier(clusterRollback.originalWriter());
                putClusterForScope(accountId, region, cluster.getDbClusterIdentifier(), cluster);
                routeClusterNames(cluster);
            } catch (RuntimeException | Error rollbackFailure) {
                cleanupComplete = false;
                addSuppressedUnlessSelf(failure, rollbackFailure);
            }
        }

        boolean proxyStopped = !proxyStartAttempted;
        if (proxyStartAttempted) {
            try {
                proxyManager.stopProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id));
                proxyStopped = true;
            } catch (RuntimeException | Error rollbackFailure) {
                addSuppressedUnlessSelf(failure, rollbackFailure);
            }
        }

        if (clusterRollback == null) {
            cleanupComplete = cleanupFailedStandaloneResources(failure, instance, region, managedPassword, mock);
        } else if (!forgetInVpc(failure, instance)) {
            cleanupComplete = false;
        }

        boolean instanceRemoved = !tombstoneWriteNeeded;
        if (tombstoneWriteNeeded && proxyStopped && cleanupComplete) {
            try {
                deleteInstanceForScope(accountId, region, id);
            } catch (RuntimeException | Error rollbackFailure) {
                addSuppressedUnlessSelf(failure, rollbackFailure);
            }
            try {
                instanceRemoved = !scopedKeyExists(instances, accountId, dbResourceKey(region, id));
            } catch (RuntimeException | Error verificationFailure) {
                addSuppressedUnlessSelf(failure, verificationFailure);
            }
        }
        boolean releasePort = proxyStopped && instanceRemoved;
        if (!instanceRemoved) {
            DbEndpoint originalEndpoint = instance.getEndpoint();
            // A relay Docker did not remove still forwards to the proxy port, so the record keeps it reserved.
            boolean portFreed = proxyStopped && !servedInVpc(instance);
            if (portFreed) {
                instance.setProxyPort(0);
                instance.setEndpoint(null);
            }
            try {
                putInstanceForScope(accountId, region, id, instance);
                releasePort = portFreed;
            } catch (RuntimeException | Error rollbackFailure) {
                instance.setProxyPort(proxyPort);
                instance.setEndpoint(originalEndpoint);
                addSuppressedUnlessSelf(failure, rollbackFailure);
            }
        }
        if (releasePort) {
            releaseProxyPort(proxyPort);
        }
    }

    /**
     * {@link #forgetInVpc(DbInstance)} for a failed create: false, with the failure noted on {@code failure}, when
     * the relay still forwards to the instance's proxy port, which the record keeps until a delete removes it.
     */
    private boolean forgetInVpc(Throwable failure, DbInstance instance) {
        try {
            forgetInVpc(instance);
            return true;
        } catch (RuntimeException cleanupFailure) {
            addSuppressedUnlessSelf(failure, cleanupFailure);
            return false;
        }
    }

    private boolean hasFailedWalRollback(Throwable failure) {
        // WalStorage adds suppressed failures only when recovery of an appended record fails.
        return failure instanceof UncheckedIOException ioFailure
                && ioFailure.getCause().getSuppressed().length > 0;
    }

    private boolean cleanupFailedStandaloneResources(
            Throwable failure, DbInstance instance, String region, boolean managedPassword, boolean mock) {
        boolean cleanupComplete = forgetInVpc(failure, instance);
        if (!mock && instance.getDockerVolumeName() != null) {
            try {
                if (instance.getContainerId() != null) {
                    containerManager.stop(buildHandle(instance));
                } else {
                    containerManager.stopForDelete(
                            instance.getDbInstanceArn(), instance.getDockerVolumeName());
                }
                containerManager.removeVolume(instance.getDbInstanceArn(),
                        resolvedInstanceStorageResourceId(instance),
                        resolvedInstanceDockerVolumeName(instance));
                instance.setContainerId(null);
                instance.setBackendCleanupRequired(false);
            } catch (RuntimeException | Error cleanupFailure) {
                cleanupComplete = false;
                addSuppressedUnlessSelf(failure, cleanupFailure);
            }
        }
        if (managedPassword && (instance.getMasterUserSecretArn() != null
                || instance.isManagedSecretCleanupRequired())) {
            try {
                cleanupFailedCreateManagedSecret(instance, region);
            } catch (RuntimeException | Error cleanupFailure) {
                cleanupComplete = false;
                addSuppressedUnlessSelf(failure, cleanupFailure);
            }
        }
        return cleanupComplete;
    }

    public DbSnapshot createDbSnapshot(String snapshotId, String instanceId) {
        return createDbSnapshot(snapshotId, instanceId, Map.of(), regionResolver.getDefaultRegion());
    }

    public DbSnapshot createDbSnapshot(String snapshotId, String instanceId, Map<String, String> tags) {
        return createDbSnapshot(snapshotId, instanceId, tags, regionResolver.getDefaultRegion());
    }

    public synchronized DbSnapshot createDbSnapshot(String snapshotId, String instanceId,
                                                     Map<String, String> tags, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        if (findSnapshotForScope(accountId, effectiveRegion, snapshotId) != null) {
            throw new AwsException("DBSnapshotAlreadyExists", "DBSnapshot " + snapshotId + " already exists.", 400);
        }

        DbInstance instance = getDbInstance(instanceId, effectiveRegion);

        if (instance.getEngine() == DatabaseEngine.SQLSERVER) {
            throw new AwsException("InvalidDBInstanceState", "Operation CreateDBSnapshot is not supported for engine " + instance.getEngine() + ".", 400);
        }

        DbSnapshot snapshot = new DbSnapshot(snapshotId, instanceId, Instant.now(), instance.getEngine(),
                instance.getEngineVersion(), instance.getAllocatedStorage(), "available",
                instance.getMasterUsername(), instance.getMasterPassword(), instance.getAvailabilityZone(), instance.getVpcId(),
                instance.getCreatedAt(), instance.getEndpoint() != null ? instance.getEndpoint().port() : instance.getProxyPort(),
                instance.isIamDatabaseAuthenticationEnabled(), instance.getDbiResourceId(), instance.getDbInstanceClass());
        snapshot.setStorageType(instance.getStorageType());
        // DescribeDBSnapshots' Iops: "the Provisioned IOPS (I/O operations per second) value of the DB instance at
        // the time of the snapshot", as DescribeDBInstances reports it.
        String iops = RdsQueryHandler.iops(instance);
        snapshot.setIops(iops == null ? null : Integer.valueOf(iops));
        snapshot.setDbName(instance.getDbName());
        snapshot.setSnapshotType("manual");
        snapshot.setOptionGroupName(instance.getOptionGroupName());
        snapshot.setStorageEncrypted(instance.isStorageEncrypted());
        snapshot.setKmsKeyId(instance.getKmsKeyId());
        snapshot.setTags(tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>());
        snapshot.setDbSnapshotArn(regionResolver.buildArn("rds", effectiveRegion, "snapshot:" + snapshotId));

        String sqlDump = "";
        if (!config.services().rds().mock()) {
            try {
                sqlDump = instance.getEngine() == DatabaseEngine.POSTGRES
                        ? containerManager.createPostgresSnapshot(instance.getContainerId(), instance.getMasterUsername())
                        : containerManager.createMysqlSnapshot(instance.getEngine(), instance.getContainerId(),
                                instance.getMasterUsername(), instance.getMasterPassword());
            } catch (Exception e) {
                LOG.warnv(e, "Failed to create snapshot {0} of DB instance {1}", snapshotId, instanceId);
                throw new AwsException("InvalidDBInstanceState", "Failed to create snapshot: " + e.getMessage(), 400);
            }
        }
        snapshotData.put(dbResourceKey(effectiveRegion, snapshotId), sqlDump);
        putSnapshotForScope(accountId, effectiveRegion, snapshotId, snapshot);

        return snapshot;
    }

    public DbSnapshot deleteDbSnapshot(String snapshotId) {
        return deleteDbSnapshot(snapshotId, regionResolver.getDefaultRegion());
    }

    public synchronized DbSnapshot deleteDbSnapshot(String snapshotId, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbSnapshot snapshot = Optional.ofNullable(findSnapshotForScope(accountId, effectiveRegion, snapshotId))
                .orElseThrow(() -> new AwsException("DBSnapshotNotFound",
                        "DBSnapshot " + snapshotId + " not found.", 404));
        if (!"available".equalsIgnoreCase(snapshot.getStatus())) {
            throw new AwsException("InvalidDBSnapshotState",
                    "DBSnapshot " + snapshotId + " is not in an available state.", 400);
        }

        DbSnapshot deleted = copySnapshot(snapshot);
        deleted.setStatus("deleted");
        deleteSnapshotForScope(accountId, effectiveRegion, snapshotId);
        deleteSnapshotDataForScope(accountId, effectiveRegion, snapshotId);
        return deleted;
    }

    public DbSnapshot copyDbSnapshot(
            String sourceIdentifier, String targetIdentifier, boolean copyTags,
            Map<String, String> tags, String optionGroupName, String kmsKeyId) {
        return copyDbSnapshot(sourceIdentifier, targetIdentifier, copyTags, tags,
                optionGroupName, kmsKeyId, regionResolver.getDefaultRegion());
    }

    public synchronized DbSnapshot copyDbSnapshot(
            String sourceIdentifier, String targetIdentifier, boolean copyTags,
            Map<String, String> tags, String optionGroupName, String kmsKeyId, String region) {
        String targetRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        SnapshotReference sourceReference = resolveSnapshotReference(sourceIdentifier, targetRegion);
        DbSnapshot source = sourceReference.snapshot();
        boolean crossRegion = !Objects.equals(sourceReference.region(), targetRegion);
        if (!"available".equalsIgnoreCase(source.getStatus())) {
            throw new AwsException("InvalidDBSnapshotState",
                    "DBSnapshot " + source.getDbSnapshotIdentifier() + " is not in an available state.", 400);
        }
        if (crossRegion && source.isStorageEncrypted()
                && (kmsKeyId == null || kmsKeyId.isBlank())) {
            throw new AwsException("InvalidParameterCombination",
                    "KmsKeyId is required when copying an encrypted DBSnapshot across Regions.", 400);
        }
        if (findSnapshotForScope(accountId, targetRegion, targetIdentifier) != null) {
            throw new AwsException("DBSnapshotAlreadyExists",
                    "DBSnapshot " + targetIdentifier + " already exists.", 400);
        }
        String targetKmsKeyId = crossRegion && kmsKeyId != null && !kmsKeyId.isBlank()
                ? resolveKmsKeyArn(kmsKeyId, targetRegion) : kmsKeyId;
        String sourceData = getSnapshotDataForScope(
                sourceReference.accountId(), sourceReference.region(), source.getDbSnapshotIdentifier())
                .orElseThrow(() -> new AwsException("DBSnapshotNotFound",
                        "DBSnapshot data for " + source.getDbSnapshotIdentifier() + " not found.", 404));

        DbSnapshot copy = copySnapshot(source);
        copy.setDbSnapshotIdentifier(targetIdentifier);
        copy.setDbSnapshotArn(regionResolver.buildArn("rds", targetRegion, "snapshot:" + targetIdentifier));
        copy.setSnapshotCreateTime(Instant.now());
        copy.setStatus("available");
        copy.setSnapshotType("manual");
        copy.setSourceDbSnapshotIdentifier(crossRegion ? source.getDbSnapshotArn() : null);
        copy.setOptionGroupName(optionGroupName != null && !optionGroupName.isBlank()
                ? optionGroupName : source.getOptionGroupName());
        copy.setStorageEncrypted(source.isStorageEncrypted()
                || (targetKmsKeyId != null && !targetKmsKeyId.isBlank()));
        copy.setKmsKeyId(targetKmsKeyId != null && !targetKmsKeyId.isBlank()
                ? targetKmsKeyId : source.getKmsKeyId());
        copy.setRestoreAccountIds(new ArrayList<>());
        Map<String, String> copiedTags = new LinkedHashMap<>();
        if (copyTags) {
            copiedTags.putAll(source.getTags());
        }
        if (tags != null) {
            copiedTags.putAll(tags);
        }
        copy.setTags(copiedTags);
        putSnapshotDataForScope(accountId, targetRegion, targetIdentifier, sourceData);
        putSnapshotForScope(accountId, targetRegion, targetIdentifier, copy);
        return copy;
    }

    public DbSnapshot modifyDbSnapshot(
            String snapshotId, String engineVersion, String optionGroupName) {
        return modifyDbSnapshot(snapshotId, engineVersion, optionGroupName,
                regionResolver.getDefaultRegion());
    }

    public synchronized DbSnapshot modifyDbSnapshot(
            String snapshotId, String engineVersion, String optionGroupName, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbSnapshot snapshot = Optional.ofNullable(findSnapshotForScope(accountId, effectiveRegion, snapshotId))
                .orElseThrow(() -> new AwsException("DBSnapshotNotFound",
                        "DBSnapshot " + snapshotId + " not found.", 404));
        if (!"available".equalsIgnoreCase(snapshot.getStatus())) {
            throw new AwsException("InvalidDBSnapshotState",
                    "DBSnapshot " + snapshotId + " is not in an available state.", 400);
        }
        if (engineVersion != null && !engineVersion.isBlank()) {
            snapshot.setEngineVersion(engineVersion);
        }
        if (optionGroupName != null && !optionGroupName.isBlank()) {
            snapshot.setOptionGroupName(optionGroupName);
        }
        putSnapshotForScope(accountId, effectiveRegion, snapshotId, snapshot);
        return snapshot;
    }

    private DbSnapshot copySnapshot(DbSnapshot source) {
        DbSnapshot copy = new DbSnapshot();
        copy.setDbSnapshotIdentifier(source.getDbSnapshotIdentifier());
        copy.setDbSnapshotArn(source.getDbSnapshotArn());
        copy.setSnapshotType(source.getSnapshotType());
        copy.setSourceDbSnapshotIdentifier(source.getSourceDbSnapshotIdentifier());
        copy.setDbInstanceIdentifier(source.getDbInstanceIdentifier());
        copy.setSnapshotCreateTime(source.getSnapshotCreateTime());
        copy.setEngine(source.getEngine());
        copy.setEngineVersion(source.getEngineVersion());
        copy.setAllocatedStorage(source.getAllocatedStorage());
        copy.setStorageType(source.getStorageType());
        copy.setStatus(source.getStatus());
        copy.setMasterUsername(source.getMasterUsername());
        copy.setMasterPassword(source.getMasterPassword());
        copy.setAvailabilityZone(source.getAvailabilityZone());
        copy.setVpcId(source.getVpcId());
        copy.setInstanceCreateTime(source.getInstanceCreateTime());
        copy.setPort(source.getPort());
        copy.setIamDatabaseAuthenticationEnabled(source.isIamDatabaseAuthenticationEnabled());
        copy.setDbiResourceId(source.getDbiResourceId());
        copy.setDbName(source.getDbName());
        copy.setDbInstanceClass(source.getDbInstanceClass());
        copy.setIops(source.getIops());
        copy.setOptionGroupName(source.getOptionGroupName());
        copy.setStorageEncrypted(source.isStorageEncrypted());
        copy.setKmsKeyId(source.getKmsKeyId());
        copy.setTags(new LinkedHashMap<>(source.getTags()));
        copy.setRestoreAccountIds(new ArrayList<>(source.getRestoreAccountIds()));
        return copy;
    }

    private SnapshotReference resolveSnapshotReference(String sourceIdentifier, String targetRegion) {
        String sourceId = sourceIdentifier;
        String sourceRegion = targetRegion;
        String sourceAccount = currentAccountId();
        if (AwsArnUtils.looksLikeArn(sourceIdentifier)) {
            try {
                AwsArnUtils.Arn parsed = AwsArnUtils.parse(sourceIdentifier);
                // Both regions must belong to the ARN's partition; changing its prefix must
                // not make a snapshot from another partition eligible for copying.
                if (!regionResolver.partitionForRegion(targetRegion).equals(parsed.partition())
                        || !regionResolver.inRegionPartition(parsed)
                        || !"rds".equals(parsed.service())
                        || !parsed.resource().startsWith("snapshot:")) {
                    throw new IllegalArgumentException("not an RDS snapshot ARN");
                }
                sourceId = parsed.resource().substring("snapshot:".length());
                sourceRegion = parsed.region();
                sourceAccount = parsed.accountId();
            } catch (IllegalArgumentException e) {
                throw new AwsException("InvalidParameterValue",
                        "SourceDBSnapshotIdentifier must be a snapshot identifier or ARN.", 400);
            }
        }
        if (!Objects.equals(sourceAccount, currentAccountId())) {
            throw new AwsException("DBSnapshotNotFound",
                    "DBSnapshot " + sourceIdentifier + " not found.", 404);
        }
        DbSnapshot source = findSnapshotForScope(sourceAccount, sourceRegion, sourceId);
        if (source == null) {
            throw new AwsException("DBSnapshotNotFound",
                    "DBSnapshot " + sourceIdentifier + " not found.", 404);
        }
        return new SnapshotReference(sourceAccount, sourceRegion, source);
    }

    private Optional<String> getSnapshotDataForScope(String accountId, String region, String snapshotId) {
        String key = dbResourceKey(region, snapshotId);
        if (snapshotData instanceof AccountAwareStorageBackend<String> aware) {
            return aware.getForAccount(accountId, key);
        }
        return snapshotData.get(key);
    }

    private void putSnapshotDataForScope(String accountId, String region, String snapshotId, String data) {
        String key = dbResourceKey(region, snapshotId);
        if (snapshotData instanceof AccountAwareStorageBackend<String> aware) {
            aware.putForAccount(accountId, key, data);
        } else {
            snapshotData.put(key, data);
        }
    }

    private void deleteSnapshotDataForScope(String accountId, String region, String snapshotId) {
        String key = dbResourceKey(region, snapshotId);
        if (snapshotData instanceof AccountAwareStorageBackend<String> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            snapshotData.delete(key);
        }
    }

    private record SnapshotReference(String accountId, String region, DbSnapshot snapshot) {}

    public DbInstance restoreDbInstanceFromDbSnapshot(String instanceId, String snapshotId, String dbInstanceClass, String availabilityZone, boolean multiAz, String dbSubnetGroupName, List<String> vpcSecurityGroupIds, Map<String, String> tags) {
        return restoreDbInstanceFromDbSnapshot(instanceId, snapshotId, dbInstanceClass, availabilityZone,
                multiAz, dbSubnetGroupName, vpcSecurityGroupIds, tags, regionResolver.getDefaultRegion());
    }

    public DbInstance restoreDbInstanceFromDbSnapshot(String instanceId, String snapshotId, String dbInstanceClass,
                                                       String availabilityZone, boolean multiAz, String dbSubnetGroupName,
                                                       List<String> vpcSecurityGroupIds,
                                                       Map<String, String> tags, String region) {
        return restoreDbInstanceFromDbSnapshot(instanceId, snapshotId, dbInstanceClass,
                availabilityZone, multiAz, dbSubnetGroupName, vpcSecurityGroupIds, tags, region, null);
    }

    public DbInstance restoreDbInstanceFromDbSnapshot(String instanceId, String snapshotId, String dbInstanceClass,
                                                       String availabilityZone, boolean multiAz, String dbSubnetGroupName,
                                                       List<String> vpcSecurityGroupIds,
                                                       Map<String, String> tags, String region,
                                                       Integer requestedPort) {
        return restoreDbInstanceFromDbSnapshot(instanceId, snapshotId, dbInstanceClass, availabilityZone,
                multiAz, dbSubnetGroupName, vpcSecurityGroupIds, tags, region, requestedPort, null);
    }

    public DbInstance restoreDbInstanceFromDbSnapshot(String instanceId, String snapshotId, String dbInstanceClass,
                                                       String availabilityZone, boolean multiAz, String dbSubnetGroupName,
                                                       List<String> vpcSecurityGroupIds,
                                                       Map<String, String> tags, String region,
                                                       Integer requestedPort, Boolean iamEnabled) {
        return restoreDbInstanceFromDbSnapshot(instanceId, snapshotId, dbInstanceClass, availabilityZone,
                multiAz, dbSubnetGroupName, vpcSecurityGroupIds, tags, region, requestedPort, iamEnabled, null);
    }

    public DbInstance restoreDbInstanceFromDbSnapshot(String instanceId, String snapshotId, String dbInstanceClass,
                                                       String availabilityZone, boolean multiAz, String dbSubnetGroupName,
                                                       List<String> vpcSecurityGroupIds,
                                                       Map<String, String> tags, String region,
                                                       Integer requestedPort, Boolean iamEnabled, String storageType) {
        return restoreDbInstanceFromDbSnapshot(instanceId, snapshotId, dbInstanceClass, availabilityZone,
                multiAz, dbSubnetGroupName, vpcSecurityGroupIds, tags, region, requestedPort, iamEnabled,
                storageType, null);
    }

    public DbInstance restoreDbInstanceFromDbSnapshot(String instanceId, String snapshotId, String dbInstanceClass,
                                                       String availabilityZone, boolean multiAz, String dbSubnetGroupName,
                                                       List<String> vpcSecurityGroupIds,
                                                       Map<String, String> tags, String region,
                                                       Integer requestedPort, Boolean iamEnabled, String storageType,
                                                       String caCertificateIdentifier) {
        return restoreDbInstanceFromDbSnapshot(instanceId, snapshotId, dbInstanceClass, availabilityZone,
                multiAz, dbSubnetGroupName, vpcSecurityGroupIds, tags, region, requestedPort, iamEnabled,
                storageType, caCertificateIdentifier, null);
    }

    public DbInstance restoreDbInstanceFromDbSnapshot(String instanceId, String snapshotId, String dbInstanceClass,
                                                       String availabilityZone, boolean multiAz,
                                                       String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
                                                       Map<String, String> tags, String region,
                                                       Integer requestedPort, Boolean iamEnabled, String storageType,
                                                       String caCertificateIdentifier, Integer iops) {
        return restoreDbInstanceFromDbSnapshot(instanceId, snapshotId, dbInstanceClass, availabilityZone, multiAz,
                dbSubnetGroupName, vpcSecurityGroupIds, tags, region, requestedPort, iamEnabled, storageType,
                caCertificateIdentifier, iops, null);
    }

    public DbInstance restoreDbInstanceFromDbSnapshot(String instanceId, String snapshotId, String dbInstanceClass,
                                                       String availabilityZone, boolean multiAz,
                                                       String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
                                                       Map<String, String> tags, String region,
                                                       Integer requestedPort, Boolean iamEnabled, String storageType,
                                                       String caCertificateIdentifier, Integer iops, String engine) {
        String effectiveRegion = effectiveRegion(region);
        DbSnapshot snapshot = Optional.ofNullable(findSnapshotForScope(currentAccountId(), effectiveRegion, snapshotId))
                .orElseThrow(() -> new AwsException("DBSnapshotNotFound", "DBSnapshot " + snapshotId + " not found.", 404));

        String sqlDump = snapshotData.get(dbResourceKey(effectiveRegion, snapshotId))
                .orElseThrow(() -> new AwsException("DBSnapshotNotFound", "DBSnapshot data for " + snapshotId + " not found.", 404));
        // Use the parameters from the snapshot: its Provisioned IOPS too, where the request gives none and keeps its
        // storage type ("If this parameter isn't specified, the IOPS value is taken from the backup.").
        SnapshotSource source = dbSnapshotSource(snapshot, sqlDump);
        return restoreFromSnapshot(instanceId, source, dbInstanceClass, availabilityZone, multiAz, dbSubnetGroupName,
                vpcSecurityGroupIds, tags, effectiveRegion, requestedPort, iamEnabled, storageType,
                caCertificateIdentifier, iops, engine);
    }

    /**
     * Restores a DB instance from a Multi-AZ DB cluster snapshot ({@code DBClusterSnapshotIdentifier}: "The identifier
     * for the Multi-AZ DB cluster snapshot to restore from", which "Can't be the identifier of an Aurora DB cluster
     * snapshot"). As AWS's emulator restores one, the instance takes the cluster's engine, the class of its instances
     * where the request names none, its storage and storage type, and no Provisioned IOPS but the request's. Floci
     * also loads the snapshot's data, and the database name and credentials it was taken with.
     */
    public DbInstance restoreDbInstanceFromDbClusterSnapshot(String instanceId, String snapshotId,
                                                              String dbInstanceClass, String availabilityZone,
                                                              boolean multiAz, String dbSubnetGroupName,
                                                              List<String> vpcSecurityGroupIds,
                                                              Map<String, String> tags, String region,
                                                              Integer requestedPort, Boolean iamEnabled,
                                                              String storageType, String caCertificateIdentifier,
                                                              Integer iops, String engine) {
        String effectiveRegion = effectiveRegion(region);
        String resolvedSnapshotId = clusterSnapshotIdentifierFromArnOrName(snapshotId, effectiveRegion);
        DbClusterSnapshot snapshot = requireClusterSnapshot(currentAccountId(), effectiveRegion, resolvedSnapshotId);
        if (isAuroraEngine(snapshot.getEngineIdentifier())) {
            throw new AwsException("InvalidParameterValue", "Invalid value " + snapshotId
                    + " for DBClusterSnapshotIdentifier: it can't be the identifier of an Aurora DB cluster snapshot.",
                    400);
        }
        if (!"available".equals(snapshot.getStatus())) {
            throw new AwsException("InvalidDBSnapshotState", "DB cluster snapshot " + snapshotId + " is in "
                    + snapshot.getStatus() + " state but must be available to be restored from.", 400);
        }
        SnapshotSource source = clusterSnapshotSource(snapshot,
                requireClusterSnapshotData(effectiveRegion, resolvedSnapshotId));
        return restoreFromSnapshot(instanceId, source, dbInstanceClass, availabilityZone, multiAz, dbSubnetGroupName,
                vpcSecurityGroupIds, tags, effectiveRegion, requestedPort, iamEnabled, storageType,
                caCertificateIdentifier, iops, engine);
    }

    /**
     * What a snapshot holds of the instance or cluster it was taken of, as an instance or cluster restored from it
     * takes it: the Provisioned IOPS it gives where the request names none and keeps its storage type, none for a
     * cluster snapshot; {@code family} is the database product its data loads into.
     */
    private record SnapshotSource(DatabaseEngine family, String engine, String engineVersion, String engineMode,
                                  String masterUsername, String masterPassword, String dbName, String instanceClass,
                                  int allocatedStorage, String storageType, Integer iops, boolean encrypted,
                                  String kmsKeyId, Integer port, String sqlDump) {
    }

    private static SnapshotSource dbSnapshotSource(DbSnapshot snapshot, String sqlDump) {
        return new SnapshotSource(snapshot.getEngine(), snapshot.getEngine().name().toLowerCase(Locale.ROOT),
                snapshot.getEngineVersion(), null, snapshot.getMasterUsername(), snapshot.getMasterPassword(),
                snapshot.getDbName(), snapshot.getDbInstanceClass(), snapshot.getAllocatedStorage(),
                snapshot.getStorageType(), snapshot.getIops(), snapshot.isStorageEncrypted(), snapshot.getKmsKeyId(),
                snapshot.getPort(), sqlDump);
    }

    // A cluster snapshot keeps no IOPS of its cluster (DescribeDBClusterSnapshots reports none), only its storage.
    private static SnapshotSource clusterSnapshotSource(DbClusterSnapshot snapshot, String sqlDump) {
        return new SnapshotSource(snapshot.getEngine(), snapshot.getEngineIdentifier(), snapshot.getEngineVersion(),
                snapshot.getEngineMode(), snapshot.getMasterUsername(), snapshot.getMasterPassword(),
                snapshot.getDatabaseName(), snapshot.getDbClusterInstanceClass(), snapshot.getAllocatedStorage(),
                snapshot.getStorageType(), null, snapshot.isStorageEncrypted(), snapshot.getKmsKeyId(),
                snapshot.getPort(), sqlDump);
    }

    /** Creates the instance a snapshot restore names from what its snapshot holds and the request gives. */
    private DbInstance restoreFromSnapshot(String instanceId, SnapshotSource source, String dbInstanceClass,
                                           String availabilityZone, boolean multiAz, String dbSubnetGroupName,
                                           List<String> vpcSecurityGroupIds, Map<String, String> tags,
                                           String region, Integer requestedPort, Boolean iamEnabled,
                                           String storageType, String caCertificateIdentifier, Integer iops,
                                           String engine) {
        String targetClass = !isBlank(dbInstanceClass) ? dbInstanceClass
                : !isBlank(source.instanceClass()) ? source.instanceClass() : "db.t3.micro";
        String restoredType = storageType != null ? storageType : source.storageType();
        Integer restoredIops = iops != null ? iops
                : Objects.equals(restoredType, source.storageType()) ? source.iops() : null;
        DbInstanceSettings restoreSettings = new DbInstanceSettings(
                source.encrypted(), source.kmsKeyId(), null, null, null, null)
                .withStorageType(restoredType)
                .withIops(restoredIops)
                .withCaCertificateIdentifier(caCertificateIdentifier);
        RestoredEngine restored = restoredEngine(engine, source.engine(), source.engineVersion());
        DbInstance instance = createDbInstance(instanceId, restored.engine(), restored.version(),
                source.masterUsername(), source.masterPassword(),
                source.dbName(), targetClass, source.allocatedStorage(), Boolean.TRUE.equals(iamEnabled),
                null, dbSubnetGroupName, null, availabilityZone, multiAz, false, null, tags, vpcSecurityGroupIds,
                null, region, true, restoreSettings, null, portFromSource(requestedPort, source.port()));
        return loadSnapshot(instance, region, source.sqlDump());
    }

    /** Loads a snapshot's data into the instance restored from it; a load that fails deletes the instance. */
    private DbInstance loadSnapshot(DbInstance instance, String region, String sqlDump) {
        if (!config.services().rds().mock()) {
            try {
                if (instance.getEngine() == DatabaseEngine.POSTGRES) {
                    containerManager.restorePostgresSnapshot(instance.getContainerId(), instance.getMasterUsername(), sqlDump);
                } else {
                    containerManager.restoreMysqlSnapshot(instance.getEngine(), instance.getContainerId(),
                            instance.getMasterUsername(), instance.getMasterPassword(), sqlDump);
                }
            } catch (Exception e) {
                try {
                    deleteDbInstance(instance.getDbInstanceIdentifier(), region);
                } catch (Exception cleanupError) {
                    e.addSuppressed(cleanupError);
                }
                AwsException awsEx = new AwsException("InvalidDBSnapshotState", "Failed to restore snapshot: " + e.getMessage(), 400);
                awsEx.initCause(e);
                throw awsEx;
            }
        }
        return instance;
    }

    /**
     * The engine and version a restore runs: its source's where the request names no engine or the source's own
     * ("Default: The same as source"), else the engine it names where that is compatible with its source's ("Must be
     * compatible with the engine of the source. For example, you can restore a MariaDB 10.1 DB instance from a MySQL
     * 5.6 snapshot"). The RDS user guide documents the one such restore: a MySQL snapshot migrated to MariaDB, which
     * must have been "created from an Amazon RDS DB instance running MySQL 5.6 or 5.7", at the version RDS picks
     * ("Amazon RDS selects the DB engine version automatically"), the catalogue default. Any other pair is refused, as
     * AWS's emulator refuses an incompatible one, before anything is created, an Aurora engine among them (the
     * restores "don't apply to Aurora MySQL and Aurora PostgreSQL").
     */
    private RestoredEngine restoredEngine(String requested, String source, String sourceVersion) {
        if (isBlank(requested) || requested.equalsIgnoreCase(source)) {
            return new RestoredEngine(source, sourceVersion);
        }
        resolveEngine(requested);
        String engine = requested.toLowerCase(Locale.ROOT);
        if (!(MARIADB_ENGINE.equals(engine) && MYSQL_ENGINE.equalsIgnoreCase(source) && sourceVersion != null
                && MIGRATES_TO_MARIADB.matcher(sourceVersion).lookingAt())) {
            throw new AwsException("InvalidParameterCombination", "Requested DBSnapshot and Engine are incompatible.",
                    400);
        }
        return new RestoredEngine(engine, RdsEngineCatalog.defaultVersion(engine));
    }

    /** The engine and engine version a restore creates its instance with. */
    private record RestoredEngine(String engine, String version) {
    }

    // ── Point in time restore ─────────────────────────────────────────────────

    // The RDS rule for a PostgreSQL DBName: a letter, then letters, digits or underscores, 63 at most.
    private static final Pattern POSTGRES_DB_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,62}");
    // CreateDBCluster's StorageType: "Default: ... Multi-AZ DB clusters - io1".
    private static final String MULTI_AZ_CLUSTER_STORAGE_TYPE = "io1";
    private static final String MYSQL_ENGINE = "mysql";
    private static final String MARIADB_ENGINE = "mariadb";
    // A MySQL snapshot RDS migrates to MariaDB: "created from an Amazon RDS DB instance running MySQL 5.6 or 5.7".
    private static final Pattern MIGRATES_TO_MARIADB = Pattern.compile("5\\.[67](\\.|$)");

    /**
     * The earliest time a DB instance can be restored to: the later of its creation and the start
     * of its backup retention period. Floci restores from the source's current data (see
     * {@link #restoreDbInstanceToPointInTime}), so the latest restorable time is always now.
     */
    public static Instant earliestRestorableTime(DbInstance instance, Instant now) {
        Instant retentionStart = now.minus(Duration.ofDays(instance.getBackupRetentionPeriod()));
        Instant created = instance.getCreatedAt();
        return created != null && created.isAfter(retentionStart) ? created : retentionStart;
    }

    /**
     * Creates a new DB instance from a source instance as of a time in its restorable window.
     *
     * <p>Floci keeps no transaction log, so it cannot rebuild the source as it was at an earlier
     * time. The requested time is checked against the window as AWS checks it, and the new
     * instance is then seeded from a dump of the source taken now, the mechanism read replicas
     * use. The restored data is therefore the source's latest state for any time in the window.
     */
    public DbInstance restoreDbInstanceToPointInTime(PointInTimeRestoreRequest request, String region) {
        String effectiveRegion = effectiveRegion(region);
        String targetId = request.targetDbInstanceIdentifier();
        if (targetId == null || targetId.isBlank()) {
            throw new AwsException("InvalidParameterValue", "TargetDBInstanceIdentifier is required.", 400);
        }
        Instant now = Instant.now();
        PointInTimeSource pointInTimeSource = resolvePointInTimeSource(request, effectiveRegion, now);
        DbInstance source = pointInTimeSource.instance();
        String sourceId = source.getDbInstanceIdentifier();
        if (source.getDbClusterIdentifier() != null && !source.getDbClusterIdentifier().isBlank()) {
            throw new AwsException("InvalidParameterCombination",
                    "DB instance " + sourceId + " belongs to DB cluster " + source.getDbClusterIdentifier()
                    + ". Use RestoreDBClusterToPointInTime to restore the cluster.", 400);
        }
        if (pointInTimeSource.live() && source.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + sourceId + " is not in available state.", 400);
        }
        if (pointInTimeSource.live() && source.getBackupRetentionPeriod() <= 0) {
            throw new AwsException("PointInTimeRestoreNotEnabled",
                    "Point-in-time restore is not enabled for DB instance " + sourceId
                    + " because its backup retention period is 0.", 400);
        }
        requireRestorableTime(request.restoreTime(), request.useLatestRestorableTime(),
                pointInTimeSource.earliest(), pointInTimeSource.latest(), "RestoreTime");
        if (source.getEngine() != DatabaseEngine.POSTGRES) {
            // CreateDBSnapshot draws the same line: the copy of the source is pg_dumpall based.
            throw new AwsException("InvalidDBInstanceState",
                    "Operation RestoreDBInstanceToPointInTime is not supported for engine "
                    + source.getEngine() + ".", 400);
        }

        String dbName = firstNonBlank(request.dbName(), source.getDbName());
        // The database the source's dump carries: its DBName, or, without one, the database the
        // image names after the master user.
        String sourceDatabase = firstNonBlank(source.getDbName(),
                firstNonBlank(source.getMasterUsername(), "postgres"));
        boolean renameDatabase = !isBlank(request.dbName()) && !request.dbName().equals(sourceDatabase);
        if (renameDatabase && !POSTGRES_DB_NAME.matcher(request.dbName()).matches()) {
            throw new AwsException("InvalidParameterValue",
                    "DBName must begin with a letter and contain only letters, digits and underscores, "
                    + "up to 63 characters.", 400);
        }

        RestoredEngine restored = restoredEngine(request.engine(), source.getEngineIdentifier() != null
                ? source.getEngineIdentifier() : source.getEngine().name().toLowerCase(Locale.ROOT),
                source.getEngineVersion());
        // Encryption follows the source, as it does for a snapshot restore; backups and windows
        // not in the request take the defaults a new instance gets.
        DbInstanceSettings settings = new DbInstanceSettings(
                source.isStorageEncrypted() ? Boolean.TRUE : null,
                source.isStorageEncrypted() ? source.getKmsKeyId() : null,
                request.backupRetentionPeriod(), request.preferredBackupWindow(), null,
                request.copyTagsToSnapshot()).withStorageType(
                        request.storageType() != null ? request.storageType() : source.getStorageType())
                .withCaCertificateIdentifier(request.caCertificateIdentifier());
        DbInstance instance = createDbInstance(targetId, restored.engine(), restored.version(),
                source.getMasterUsername(), source.getMasterPassword(), dbName,
                firstNonBlank(request.dbInstanceClass(), source.getDbInstanceClass()),
                source.getAllocatedStorage(),
                Boolean.TRUE.equals(request.iamDatabaseAuthenticationEnabled()),
                request.dbParameterGroupName(), request.dbSubnetGroupName(), null,
                request.availabilityZone(), Boolean.TRUE.equals(request.multiAz()), false, null,
                request.tags() != null ? request.tags() : Map.of(),
                request.vpcSecurityGroupIds() != null ? request.vpcSecurityGroupIds() : List.of(),
                request.optionGroupName(), effectiveRegion,
                request.autoMinorVersionUpgrade() == null || request.autoMinorVersionUpgrade(),
                // Deletion protection is turned on only once the copy succeeds, so a failed copy can
                // still remove the target it created.
                settings, request.publiclyAccessible(), portFromSource(request.port(), portOf(source)), null);

        if (!config.services().rds().mock()) {
            try {
                // Without both containers there is nothing to copy from or into, and reporting the
                // restore as done would hand back an instance without the source's data.
                if ((pointInTimeSource.live() && source.getContainerId() == null)
                        || instance.getContainerId() == null) {
                    throw new IllegalStateException("the source or target database container is not running");
                }
                if (!pointInTimeSource.live() && pointInTimeSource.savedData() == null) {
                    throw new IllegalStateException("the automated backup holds no saved data");
                }
                String sqlDump = pointInTimeSource.live()
                        ? containerManager.createPostgresSnapshot(source.getContainerId(), source.getMasterUsername())
                        : pointInTimeSource.savedData();
                containerManager.restorePostgresSnapshot(
                        instance.getContainerId(), instance.getMasterUsername(), sqlDump);
                if (renameDatabase) {
                    // The dump brings the source's database under its own name.
                    containerManager.renamePostgresDatabase(instance.getContainerId(),
                            instance.getMasterUsername(), sourceDatabase, dbName);
                }
            } catch (Exception e) {
                try {
                    deleteDbInstance(targetId, effectiveRegion);
                } catch (RuntimeException cleanupError) {
                    e.addSuppressed(cleanupError);
                }
                AwsException failure = new AwsException("InvalidDBInstanceState",
                        "Failed to restore DB instance " + sourceId + " to " + targetId + ": "
                        + e.getMessage(), 400);
                failure.initCause(e);
                throw failure;
            }
        }
        if (Boolean.TRUE.equals(request.deletionProtection())) {
            instance.setDeletionProtection(true);
            putInstanceForScope(currentAccountId(), effectiveRegion, targetId, instance);
        }
        LOG.infov("DB instance {0} restored to point in time as {1}", sourceId, targetId);
        return instance;
    }

    /**
     * What a point in time restore copies: a live instance, or the instance a retained backup
     * kept, with the window it can be restored to and, for a retained backup, its saved data.
     */
    private record PointInTimeSource(DbInstance instance, boolean live, Instant earliest, Instant latest,
                                     String savedData) {}

    /**
     * The source of a point in time restore. A live instance can be named by identifier or by its
     * DbiResourceId; a deleted one by the DbiResourceId or ARN of the automated backup it kept. A
     * replicated backup's ARN names its live source in the source Region.
     */
    private synchronized PointInTimeSource resolvePointInTimeSource(PointInTimeRestoreRequest request,
                                                                    String region, Instant now) {
        String byId = request.sourceDbInstanceIdentifier();
        String byResourceId = request.sourceDbiResourceId();
        String byBackupsArn = request.sourceDbInstanceAutomatedBackupsArn();
        // A member the request carries names a source even when blank: a blank identifier matches no existing instance
        // ("Must match the identifier of an existing DB instance"), so beside a resource ID it is refused rather than
        // left out. IAM reads it as left out, and checks the instance of that resource ID.
        int named = (isEmpty(byId) ? 0 : 1) + (isEmpty(byResourceId) ? 0 : 1) + (isEmpty(byBackupsArn) ? 0 : 1);
        if (named != 1) {
            throw new AwsException("InvalidParameterCombination",
                    "Specify exactly one of SourceDBInstanceIdentifier, SourceDbiResourceId and "
                    + "SourceDBInstanceAutomatedBackupsArn.", 400);
        }
        if (!isEmpty(byId)) {
            return livePointInTimeSource(getDbInstance(byId, region), now);
        }
        DbInstanceAutomatedBackup backup = instanceBackupsIn(region).stream()
                .filter(b -> isEmpty(byResourceId)
                        ? byBackupsArn.equals(b.getDbInstanceAutomatedBackupsArn())
                        : holdsResourceId(b.getInstance(), byResourceId))
                .findFirst()
                .orElse(null);
        if (backup == null && !isEmpty(byResourceId)) {
            // An instance without backups has no automated backup, but is still named by its ID.
            DbInstance live = listDbInstances(null, region).stream()
                    .filter(instance -> holdsResourceId(instance, byResourceId))
                    .findFirst()
                    .orElseThrow(() -> new AwsException("DBInstanceNotFound",
                            "DB instance with resource ID " + byResourceId + " not found.", 404));
            return livePointInTimeSource(live, now);
        }
        if (backup == null) {
            throw instanceBackupNotFound(byBackupsArn);
        }
        return switch (backup.getStatus()) {
            case DbInstanceAutomatedBackup.ACTIVE -> livePointInTimeSource(backup.getInstance(), now);
            // The live source's data, checked against the replica's own window.
            case DbInstanceAutomatedBackup.REPLICATING -> new PointInTimeSource(
                    getDbInstance(backup.getInstance().getDbInstanceIdentifier(), backup.getRegion()), true,
                    backup.getEarliestTime(), backup.getLatestTime(), null);
            default -> new PointInTimeSource(backup.getInstance(), false, backup.getEarliestTime(),
                    backup.getLatestTime(), backup.isDataSaved()
                            ? snapshotData.get(instanceBackupDataKey(region, backup.getInstance().getDbiResourceId()))
                                    .orElse(null)
                            : null);
        };
    }

    private static PointInTimeSource livePointInTimeSource(DbInstance instance, Instant now) {
        return new PointInTimeSource(instance, true, earliestRestorableTime(instance, now), now, null);
    }

    /**
     * Exactly one of a restore time and the latest restorable time must be asked for, and a
     * restore time must lie in the window from {@code earliest} to {@code latest}.
     */
    private static void requireRestorableTime(Instant restoreTime, Boolean useLatest,
                                              Instant earliest, Instant latest, String timeParam) {
        boolean latestRequested = Boolean.TRUE.equals(useLatest);
        if (restoreTime != null && latestRequested) {
            throw new AwsException("InvalidParameterCombination",
                    timeParam + " cannot be specified when UseLatestRestorableTime is true.", 400);
        }
        if (restoreTime == null && !latestRequested) {
            throw new AwsException("InvalidParameterCombination",
                    "Specify either " + timeParam + " or UseLatestRestorableTime.", 400);
        }
        if (restoreTime != null && (restoreTime.isBefore(earliest) || restoreTime.isAfter(latest))) {
            throw new AwsException("InvalidRestoreFault",
                    "The restore time " + restoreTime + " is outside the restorable window from "
                    + earliest + " to " + latest + ".", 400);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    // ── Automated backups ─────────────────────────────────────────────────────

    /** AWS's default retention for replicated automated backups, in days. */
    static final int DEFAULT_REPLICATED_BACKUP_RETENTION_DAYS = 7;
    public record AutomatedBackupPage<T>(List<T> backups, String marker) {}

    /**
     * An instance's automated backups and their replicas in this Region: each live standalone
     * instance with backups on has an {@code active} one, and retained and replicated ones are
     * stored. Aurora instances are left out, since their backups belong to the cluster.
     */
    public synchronized AutomatedBackupPage<DbInstanceAutomatedBackup> describeDbInstanceAutomatedBackups(
            String region, String dbiResourceId, String instanceId, String backupsArn,
            List<String> statuses, List<String> instanceIds, List<String> resourceIds,
            Integer maxRecords, String marker) {
        String effectiveRegion = effectiveRegion(region);
        requireValidMaxRecords(maxRecords);
        List<DbInstanceAutomatedBackup> matching = instanceBackupsIn(effectiveRegion).stream()
                .filter(b -> isBlank(dbiResourceId)
                        || dbiResourceId.equalsIgnoreCase(b.getInstance().getDbiResourceId()))
                .filter(b -> isBlank(instanceId)
                        || instanceId.equalsIgnoreCase(b.getInstance().getDbInstanceIdentifier()))
                .filter(b -> isBlank(backupsArn) || backupsArn.equals(b.getDbInstanceAutomatedBackupsArn()))
                .filter(b -> statuses.isEmpty() || statuses.contains(b.getStatus()))
                .filter(b -> instanceIds.isEmpty()
                        || instanceIds.contains(b.getInstance().getDbInstanceIdentifier())
                        || instanceIds.contains(b.getInstance().getDbInstanceArn()))
                .filter(b -> resourceIds.isEmpty()
                        || resourceIds.contains(b.getInstance().getDbiResourceId())
                        || resourceIds.contains(b.getDbInstanceAutomatedBackupsArn()))
                .sorted(Comparator.comparing((DbInstanceAutomatedBackup b) -> b.getInstance().getDbInstanceIdentifier())
                        .thenComparing(DbInstanceAutomatedBackup::getDbInstanceAutomatedBackupsArn))
                .toList();
        if (matching.isEmpty() && !(isBlank(dbiResourceId) && isBlank(instanceId) && isBlank(backupsArn))) {
            throw instanceBackupNotFound(firstNonBlank(dbiResourceId, firstNonBlank(instanceId, backupsArn)));
        }
        OffsetPage<DbInstanceAutomatedBackup> page = offsetPage(matching, maxRecords, marker);
        return new AutomatedBackupPage<>(page.items(), page.marker());
    }

    /** Deletes a retained or stopped replicated backup, named by its source's DbiResourceId or its ARN. */
    public synchronized DbInstanceAutomatedBackup deleteDbInstanceAutomatedBackup(
            String region, String dbiResourceId, String backupsArn) {
        String effectiveRegion = effectiveRegion(region);
        if (isBlank(dbiResourceId) == isBlank(backupsArn)) {
            throw new AwsException("InvalidParameterCombination",
                    "Specify exactly one of DbiResourceId and DBInstanceAutomatedBackupsArn.", 400);
        }
        DbInstanceAutomatedBackup backup = instanceBackupsIn(effectiveRegion).stream()
                .filter(b -> isBlank(dbiResourceId)
                        ? backupsArn.equals(b.getDbInstanceAutomatedBackupsArn())
                        : dbiResourceId.equalsIgnoreCase(b.getInstance().getDbiResourceId()))
                .findFirst()
                .orElseThrow(() -> instanceBackupNotFound(firstNonBlank(dbiResourceId, backupsArn)));
        if (!DbInstanceAutomatedBackup.RETAINED.equals(backup.getStatus())) {
            throw new AwsException("InvalidDBInstanceAutomatedBackupState",
                    "Automated backup " + backup.getDbInstanceAutomatedBackupsArn() + " is " + backup.getStatus()
                    + ", and only a retained automated backup can be deleted.", 400);
        }
        String dbi = backup.getInstance().getDbiResourceId();
        instanceAutomatedBackups.delete(dbResourceKey(effectiveRegion, dbi));
        snapshotData.delete(instanceBackupDataKey(effectiveRegion, dbi));
        backup.setStatus("deleting");
        return backup;
    }

    /**
     * Starts replicating a source instance's automated backups from its Region to this one. The
     * replica is metadata only: no data crosses Regions, so a restore from it copies the source's
     * current data while the source lives.
     */
    public synchronized DbInstanceAutomatedBackup startDbInstanceAutomatedBackupsReplication(
            String region, String sourceInstanceArn, Integer backupRetentionPeriod, String kmsKeyId) {
        String effectiveRegion = effectiveRegion(region);
        DbInstance source = requireReplicationSource(sourceInstanceArn, effectiveRegion);
        String sourceId = source.getDbInstanceIdentifier();
        if (!isBlank(source.getDbClusterIdentifier())) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + sourceId + " belongs to DB cluster " + source.getDbClusterIdentifier()
                    + ", and automated backup replication is not supported for it.", 400);
        }
        if (source.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + sourceId + " is not in available state.", 400);
        }
        if (source.getBackupRetentionPeriod() <= 0) {
            throw new AwsException("InvalidDBInstanceState",
                    "Automated backups are not enabled for DB instance " + sourceId + ".", 400);
        }
        int retention = backupRetentionPeriod != null ? backupRetentionPeriod : DEFAULT_REPLICATED_BACKUP_RETENTION_DAYS;
        if (retention < 1 || retention > 35) {
            throw new AwsException("InvalidParameterValue",
                    "BackupRetentionPeriod must be between 1 and 35.", 400);
        }
        String key = dbResourceKey(effectiveRegion, source.getDbiResourceId());
        // A replica kept as retained after a stop is replaced, so replication can start again.
        if (instanceAutomatedBackups.get(key)
                .filter(b -> DbInstanceAutomatedBackup.REPLICATING.equals(b.getStatus())).isPresent()) {
            throw new AwsException("InvalidDBInstanceAutomatedBackupState",
                    "DB instance " + sourceId + " is already replicating to " + effectiveRegion + ".", 400);
        }
        Instant now = Instant.now();
        DbInstanceAutomatedBackup replica = new DbInstanceAutomatedBackup();
        replica.setDbInstanceAutomatedBackupsArn(instanceBackupArn(effectiveRegion, source.getDbiResourceId()));
        replica.setStatus(DbInstanceAutomatedBackup.REPLICATING);
        replica.setInstance(source);
        replica.setRegion(regionResolver.regionOf(source.getDbInstanceArn()));
        replica.setEarliestTime(now);
        replica.setLatestTime(now);
        replica.setBackupRetentionPeriod(retention);
        replica.setKmsKeyId(isBlank(kmsKeyId) ? null : kmsKeyId);
        instanceAutomatedBackups.put(key, replica);
        source.getAutomatedBackupReplicationArns().add(replica.getDbInstanceAutomatedBackupsArn());
        putInstanceForScope(currentAccountId(), replica.getRegion(), sourceId, source);
        LOG.infov("Replicating automated backups of DB instance {0} to {1}", sourceId, effectiveRegion);
        return replica;
    }

    /** Stops replicating a source's backups to this Region; the replica is kept as retained. */
    public synchronized DbInstanceAutomatedBackup stopDbInstanceAutomatedBackupsReplication(
            String region, String sourceInstanceArn) {
        String effectiveRegion = effectiveRegion(region);
        DbInstance source = requireReplicationSource(sourceInstanceArn, effectiveRegion);
        String key = dbResourceKey(effectiveRegion, source.getDbiResourceId());
        DbInstanceAutomatedBackup replica = instanceAutomatedBackups.get(key)
                .filter(b -> DbInstanceAutomatedBackup.REPLICATING.equals(b.getStatus()))
                .orElseThrow(() -> new AwsException("InvalidDBInstanceState",
                        "DB instance " + source.getDbInstanceIdentifier()
                        + " is not replicating to the current region.", 400));
        source.getAutomatedBackupReplicationArns().remove(replica.getDbInstanceAutomatedBackupsArn());
        putInstanceForScope(currentAccountId(), replica.getRegion(), source.getDbInstanceIdentifier(), source);
        replica.setStatus(DbInstanceAutomatedBackup.RETAINED);
        replica.setLatestTime(Instant.now());
        instanceAutomatedBackups.put(key, replica);
        LOG.infov("Stopped replicating automated backups of DB instance {0} to {1}",
                source.getDbInstanceIdentifier(), effectiveRegion);
        return replica;
    }

    /** Retained cluster backups in this Region. A live cluster's backups are not listed, as in AWS. */
    public synchronized AutomatedBackupPage<DbClusterAutomatedBackup> describeDbClusterAutomatedBackups(
            String region, String clusterResourceId, String clusterId, List<String> statuses,
            List<String> clusterIds, List<String> resourceIds, Integer maxRecords, String marker) {
        String effectiveRegion = effectiveRegion(region);
        requireValidMaxRecords(maxRecords);
        List<DbClusterAutomatedBackup> matching = clusterBackupsIn(effectiveRegion).stream()
                .filter(b -> isBlank(clusterResourceId)
                        || clusterResourceId.equalsIgnoreCase(b.getCluster().getDbClusterResourceId()))
                .filter(b -> isBlank(clusterId) || clusterId.equalsIgnoreCase(b.getCluster().getDbClusterIdentifier()))
                .filter(b -> statuses.isEmpty() || statuses.contains(b.getStatus()))
                .filter(b -> clusterIds.isEmpty()
                        || clusterIds.contains(b.getCluster().getDbClusterIdentifier())
                        || clusterIds.contains(b.getCluster().getDbClusterArn()))
                .filter(b -> resourceIds.isEmpty()
                        || resourceIds.contains(b.getCluster().getDbClusterResourceId())
                        || resourceIds.contains(b.getDbClusterAutomatedBackupsArn()))
                .sorted(Comparator.comparing((DbClusterAutomatedBackup b) -> b.getCluster().getDbClusterIdentifier())
                        .thenComparing(DbClusterAutomatedBackup::getDbClusterAutomatedBackupsArn))
                .toList();
        if (matching.isEmpty() && !(isBlank(clusterResourceId) && isBlank(clusterId))) {
            throw clusterBackupNotFound(firstNonBlank(clusterResourceId, clusterId));
        }
        OffsetPage<DbClusterAutomatedBackup> page = offsetPage(matching, maxRecords, marker);
        return new AutomatedBackupPage<>(page.items(), page.marker());
    }

    public synchronized DbClusterAutomatedBackup deleteDbClusterAutomatedBackup(String region, String clusterResourceId) {
        String effectiveRegion = effectiveRegion(region);
        if (isBlank(clusterResourceId)) {
            throw new AwsException("InvalidParameterValue", "DbClusterResourceId is required.", 400);
        }
        DbClusterAutomatedBackup backup = clusterBackupsIn(effectiveRegion).stream()
                .filter(b -> clusterResourceId.equalsIgnoreCase(b.getCluster().getDbClusterResourceId()))
                .findFirst()
                .orElse(null);
        if (backup == null) {
            boolean live = listDbClusters(null, effectiveRegion).stream()
                    .anyMatch(c -> clusterResourceId.equalsIgnoreCase(c.getDbClusterResourceId()));
            if (live) {
                throw new AwsException("InvalidDBClusterAutomatedBackupStateFault",
                        "The automated backups of " + clusterResourceId + " belong to a live DB cluster.", 400);
            }
            throw clusterBackupNotFound(clusterResourceId);
        }
        String resourceId = backup.getCluster().getDbClusterResourceId();
        clusterAutomatedBackups.delete(dbResourceKey(effectiveRegion, resourceId));
        snapshotData.delete(clusterBackupDataKey(effectiveRegion, resourceId));
        backup.setStatus("deleting");
        return backup;
    }

    private List<DbInstanceAutomatedBackup> instanceBackupsIn(String region) {
        Instant now = Instant.now();
        List<DbInstanceAutomatedBackup> all = new ArrayList<>();
        for (DbInstance instance : listDbInstances(null, region)) {
            if (isBlank(instance.getDbClusterIdentifier()) && instance.getBackupRetentionPeriod() > 0) {
                all.add(activeInstanceBackupOf(instance, region, now));
            }
        }
        String prefix = region + "::";
        for (DbInstanceAutomatedBackup stored : instanceAutomatedBackups.scan(key -> key.startsWith(prefix))) {
            if (DbInstanceAutomatedBackup.REPLICATING.equals(stored.getStatus())) {
                // A replica follows its live source up to now.
                stored.setLatestTime(now);
            }
            all.add(stored);
        }
        return all;
    }

    private List<DbClusterAutomatedBackup> clusterBackupsIn(String region) {
        String prefix = region + "::";
        return clusterAutomatedBackups.scan(key -> key.startsWith(prefix));
    }

    private DbInstanceAutomatedBackup activeInstanceBackupOf(DbInstance instance, String region, Instant now) {
        DbInstanceAutomatedBackup backup = new DbInstanceAutomatedBackup();
        backup.setDbInstanceAutomatedBackupsArn(instanceBackupArn(region, instance.getDbiResourceId()));
        backup.setStatus(DbInstanceAutomatedBackup.ACTIVE);
        backup.setInstance(instance);
        backup.setRegion(region);
        backup.setEarliestTime(earliestRestorableTime(instance, now));
        backup.setLatestTime(now);
        backup.setBackupRetentionPeriod(instance.getBackupRetentionPeriod());
        backup.setKmsKeyId(instance.getKmsKeyId());
        return backup;
    }

    /**
     * The backup a deleted instance leaves: its restore window ends now, and outside mock mode a
     * PostgreSQL instance's data is copied so a later restore can bring it back. A failed copy
     * fails the delete, which has changed nothing yet.
     */
    private DbInstanceAutomatedBackup retainedInstanceBackupOf(DbInstance instance, String region) {
        Instant now = Instant.now();
        DbInstanceAutomatedBackup backup = activeInstanceBackupOf(instance, region, now);
        backup.setStatus(DbInstanceAutomatedBackup.RETAINED);
        backup.setInstance(instance);
        String dataKey = instanceBackupDataKey(region, instance.getDbiResourceId());
        // A delete retry may no longer have the container that produced the first dump.
        if (instance.getStatus() == DbInstanceStatus.DELETING && snapshotData.get(dataKey).isPresent()) {
            backup.setDataSaved(true);
        } else {
            String containerId = instance.getContainerId();
            if (instance.getDeleteAutomatedBackupsAfterStart() != null
                    && instance.getEngine() == DatabaseEngine.POSTGRES) {
                containerId = recoverDeferredBackupContainer(instance);
            }
            String dump = saveBackupData(instance.getEngine(), containerId, instance.getMasterUsername(),
                    "DB instance " + instance.getDbInstanceIdentifier(), "InvalidDBInstanceState");
            if (dump != null) {
                snapshotData.put(dataKey, dump);
                backup.setDataSaved(true);
            }
        }
        return backup;
    }

    /** A delete accepted during startup owns the volume even if the container ID was never persisted. */
    private String recoverDeferredBackupContainer(DbInstance instance) {
        if (!config.services().rds().mock()) {
            RdsContainerHandle handle = containerManager.getActiveHandle(instance.getDbInstanceArn());
            if (handle == null || !hasBackend(handle.getHost(), handle.getPort())) {
                handle = startInstanceContainer(instance);
            }
            if (handle != null) {
                return handle.getContainerId();
            }
        }
        throw new AwsException("InvalidDBInstanceState", "Cannot retain the automated backup of DB instance "
                + instance.getDbInstanceIdentifier() + " until its PostgreSQL database is running.", 400);
    }

    private DbClusterAutomatedBackup retainedClusterBackupOf(DbCluster cluster, String region) {
        Instant now = Instant.now();
        DbClusterAutomatedBackup backup = new DbClusterAutomatedBackup();
        backup.setDbClusterAutomatedBackupsArn(regionResolver.buildArn("rds", region,
                "cluster-auto-backup:" + cluster.getDbClusterResourceId()));
        backup.setStatus(DbClusterAutomatedBackup.RETAINED);
        backup.setCluster(cluster);
        backup.setRegion(region);
        backup.setEarliestTime(cluster.getCreatedAt() != null ? cluster.getCreatedAt() : now);
        backup.setLatestTime(now);
        backup.setBackupRetentionPeriod(cluster.getBackupRetentionPeriod());
        String dataKey = clusterBackupDataKey(region, cluster.getDbClusterResourceId());
        if (cluster.getStatus() == DbInstanceStatus.DELETING && snapshotData.get(dataKey).isPresent()) {
            backup.setDataSaved(true);
        } else {
            String dump = saveBackupData(cluster.getEngine(), cluster.getContainerId(), cluster.getMasterUsername(),
                    "DB cluster " + cluster.getDbClusterIdentifier(), "InvalidDBClusterStateFault");
            if (dump != null) {
                snapshotData.put(dataKey, dump);
                backup.setDataSaved(true);
            }
        }
        return backup;
    }

    /** A dump of a PostgreSQL database's data, or null in mock mode or for an engine Floci cannot copy. */
    private String saveBackupData(DatabaseEngine engine, String containerId, String masterUsername,
                                  String owner, String errorCode) {
        if (config.services().rds().mock() || engine != DatabaseEngine.POSTGRES || containerId == null) {
            return null;
        }
        try {
            return containerManager.createPostgresSnapshot(containerId, masterUsername);
        } catch (Exception e) {
            LOG.warnv(e, "Failed to save the automated backup of {0}", owner);
            AwsException failure = new AwsException(errorCode,
                    "Failed to save the automated backup of " + owner + ": " + e.getMessage(), 400);
            failure.initCause(e);
            throw failure;
        }
    }

    /** A deleted instance's replicas in other Regions stop following it and are kept as retained. */
    private void retainReplicatedBackups(DbInstance instance) {
        Instant now = Instant.now();
        for (String replicaArn : instance.getAutomatedBackupReplicationArns()) {
            String key = dbResourceKey(regionResolver.regionOf(replicaArn), instance.getDbiResourceId());
            instanceAutomatedBackups.get(key).ifPresent(replica -> {
                replica.setStatus(DbInstanceAutomatedBackup.RETAINED);
                replica.setLatestTime(now);
                instanceAutomatedBackups.put(key, replica);
            });
        }
        instance.getAutomatedBackupReplicationArns().clear();
    }

    /** The live instance a replication request names by ARN, in a Region other than this one. */
    private DbInstance requireReplicationSource(String sourceInstanceArn, String region) {
        if (isBlank(sourceInstanceArn)) {
            throw new AwsException("InvalidParameterValue", "SourceDBInstanceArn is required.", 400);
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(sourceInstanceArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValue",
                    "SourceDBInstanceArn " + sourceInstanceArn + " is not a valid DB instance ARN.", 400);
        }
        if (!arn.resource().startsWith("db:")) {
            throw new AwsException("InvalidParameterValue",
                    "SourceDBInstanceArn " + sourceInstanceArn + " is not a valid DB instance ARN.", 400);
        }
        if (region.equals(arn.region())) {
            throw new AwsException("InvalidParameterValue",
                    "The source DB instance must be in a Region other than " + region + ".", 400);
        }
        String sourceId = arn.resource().substring("db:".length());
        DbInstance source = findInstanceForScope(currentAccountId(), arn.region(), sourceId);
        // The whole ARN must name the instance, so another account's or partition's ARN finds nothing.
        if (source == null || !sourceInstanceArn.equals(source.getDbInstanceArn())) {
            throw new AwsException("DBInstanceNotFound", "DB instance " + sourceInstanceArn + " not found.", 404);
        }
        return source;
    }

    /** {@code db-XXXX} names the instance; its backups are {@code auto-backup:ab-XXXX}, as in AWS. */
    private String instanceBackupArn(String region, String dbiResourceId) {
        String suffix = dbiResourceId.startsWith("db-") ? dbiResourceId.substring("db-".length()) : dbiResourceId;
        return regionResolver.buildArn("rds", region, "auto-backup:ab-" + suffix);
    }

    private String instanceBackupDataKey(String region, String dbiResourceId) {
        return dbResourceKey(region, "auto-backup:" + dbiResourceId);
    }

    private String clusterBackupDataKey(String region, String clusterResourceId) {
        return dbResourceKey(region, "cluster-auto-backup:" + clusterResourceId);
    }

    private static AwsException instanceBackupNotFound(String name) {
        return new AwsException("DBInstanceAutomatedBackupNotFound",
                "Automated backups " + name + " not found.", 404);
    }

    private static AwsException clusterBackupNotFound(String name) {
        return new AwsException("DBClusterAutomatedBackupNotFoundFault",
                "Automated backups " + name + " not found.", 404);
    }

    // ── Read replicas ─────────────────────────────────────────────────────────

    static final String READ_REPLICATION_REPLICATING = "replicating";
    static final String READ_REPLICATION_TERMINATED = "terminated";

    /**
     * Creates a read replica the way AWS does: a new standalone instance that inherits engine,
     * version, credentials and database name from the source and, unless the request overrides
     * them, its instance class, storage and minor version upgrade setting. A same-Region replica
     * also inherits the source's parameter group, option group, subnet group and security
     * groups; a cross-Region replica (source named by ARN) gets the Region's defaults, as the
     * API reference states. Backups start disabled. The two ends are linked the way
     * DescribeDBInstances reports them: by identifier within a Region, by ARN across Regions.
     *
     * <p>The backing database is initialised from a dump of the source taken at creation time,
     * the same mechanism RestoreDBInstanceFromDBSnapshot uses, so it holds the source's data as
     * of that moment. Writes made to the source afterwards do not stream to the replica; that is
     * the follow-up noted in the service docs.
     */
    public DbInstance createDbInstanceReadReplica(ReadReplicaRequest request, String region) {
        String effectiveRegion = effectiveRegion(region);
        String id = request.dbInstanceIdentifier();
        if (id == null || id.isBlank()) {
            throw new AwsException("InvalidParameterValue", "DBInstanceIdentifier is required.", 400);
        }
        String sourceRef = request.sourceDbInstanceIdentifier();
        if (sourceRef == null || sourceRef.isBlank()) {
            throw new AwsException("InvalidParameterCombination",
                    "Either SourceDBInstanceIdentifier or SourceDBClusterIdentifier must be specified.", 400);
        }
        boolean sourceByArn = AwsArnUtils.looksLikeArn(sourceRef);
        if (request.replicaMode() != null && !request.replicaMode().isBlank()) {
            // ReplicaMode selects mounted or open-read-only for Db2 and Oracle replicas; no
            // emulated engine is either, so AWS's parameter check applies to all of them.
            throw new AwsException("InvalidParameterCombination",
                    "ReplicaMode is supported only for Db2 and Oracle DB instances.", 400);
        }
        if (request.dbSubnetGroupName() != null && !request.dbSubnetGroupName().isBlank()
                && !sourceByArn) {
            // The API reference's DBSubnetGroupNotAllowedFault: a subnet group goes with a source
            // named by ARN (another VPC or Region); a plain identifier means the source's VPC.
            throw new AwsException("DBSubnetGroupNotAllowedFault",
                    "The DBSubnetGroup shouldn't be specified while creating read replicas that "
                    + "lie in the same region as the source instance.", 400);
        }

        DbInstance source = resolveReadReplicaSource(sourceRef, effectiveRegion);
        String sourceId = source.getDbInstanceIdentifier();
        String sourceRegion = regionResolver.regionOf(source.getDbInstanceArn());
        boolean sameRegion = sourceRegion.equals(effectiveRegion);
        if (source.getDbClusterIdentifier() != null && !source.getDbClusterIdentifier().isBlank()) {
            throw new AwsException("InvalidParameterValue",
                    "Read replicas of a DB instance that belongs to a DB cluster are not supported. "
                    + "Add a reader instance to DB cluster " + source.getDbClusterIdentifier()
                    + " instead.", 400);
        }
        if (source.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + sourceId + " is not in available state.", 400);
        }
        if (source.getBackupRetentionPeriod() <= 0) {
            throw new AwsException("InvalidDBInstanceState",
                    "Automated backups are not enabled for this database instance. To enable "
                    + "automated backups, use ModifyDBInstance to set the backup retention period "
                    + "to a non-zero value.", 400);
        }
        boolean mysqlFamily = source.getEngine() == DatabaseEngine.MYSQL
                || source.getEngine() == DatabaseEngine.MARIADB;
        if (!READ_REPLICA_ENGINES.contains(source.getEngine().name().toLowerCase(Locale.ROOT))) {
            // The copy is dump based: pg_dumpall for PostgreSQL, mysqldump or mariadb-dump for
            // MySQL and MariaDB. No dump path exists for the other engines.
            throw new AwsException("InvalidDBInstanceState",
                    "Operation CreateDBInstanceReadReplica is not supported for engine "
                    + source.getEngine() + ".", 400);
        }
        if (id.equalsIgnoreCase(sourceId) && sameRegion) {
            throw new AwsException("DBInstanceAlreadyExists",
                    "DB instance " + id + " already exists.", 400);
        }

        String engineParam = source.getEngineIdentifier() != null
                ? source.getEngineIdentifier() : source.getEngine().name().toLowerCase();
        String dbInstanceClass = firstNonBlank(request.dbInstanceClass(), source.getDbInstanceClass());
        int allocatedStorage = request.allocatedStorage() != null
                ? request.allocatedStorage() : source.getAllocatedStorage();
        boolean iamEnabled = Boolean.TRUE.equals(request.iamDatabaseAuthenticationEnabled());
        boolean copyTagsToSnapshot = Boolean.TRUE.equals(request.copyTagsToSnapshot());
        String parameterGroupName = firstNonBlank(
                request.dbParameterGroupName(), sameRegion ? source.getParameterGroupName() : null);
        String optionGroupName = firstNonBlank(
                request.optionGroupName(), sameRegion ? source.getOptionGroupName() : null);
        String dbSubnetGroupName = firstNonBlank(
                request.dbSubnetGroupName(), sameRegion ? source.getDbSubnetGroupName() : null);
        // The source's groups belong to its VPC, so a replica placed in another one gets that VPC's
        // default group instead.
        boolean inSourceVpc = sameRegion && (isBlank(request.dbSubnetGroupName()) || Objects.equals(
                getInstanceSubnetGroup(request.dbSubnetGroupName(), effectiveRegion).getVpcId(), source.getVpcId()));
        List<String> vpcSecurityGroupIds = request.vpcSecurityGroupIds() != null
                ? request.vpcSecurityGroupIds()
                : inSourceVpc ? source.getVpcSecurityGroupIds() : List.of();
        boolean autoMinorVersionUpgrade = request.autoMinorVersionUpgrade() != null
                ? request.autoMinorVersionUpgrade() : source.isAutoMinorVersionUpgrade();
        // Backups stay off on a replica; the source's windows carry over, and encryption follows
        // the source because AWS never lets a replica be less protected than what it copies.
        DbInstanceSettings settings = new DbInstanceSettings(
                source.isStorageEncrypted() ? Boolean.TRUE : null,
                source.isStorageEncrypted() && sameRegion ? source.getKmsKeyId() : null,
                0, source.getPreferredBackupWindow(), source.getPreferredMaintenanceWindow(),
                copyTagsToSnapshot).withStorageType(
                        request.storageType() != null ? request.storageType() : source.getStorageType())
                .withCaCertificateIdentifier(request.caCertificateIdentifier());
        Map<String, String> tags = request.tags() != null ? request.tags() : Map.of();

        DbInstance replica = createDbInstance(id, engineParam, source.getEngineVersion(),
                source.getMasterUsername(), source.getMasterPassword(), source.getDbName(),
                dbInstanceClass, allocatedStorage, iamEnabled, parameterGroupName,
                dbSubnetGroupName, null, request.availabilityZone(),
                Boolean.TRUE.equals(request.multiAz()), false, null, tags, vpcSecurityGroupIds,
                optionGroupName, effectiveRegion, autoMinorVersionUpgrade, settings,
                request.publiclyAccessible(), portFromSource(null, portOf(source)));

        linkReadReplica(source, replica);
        if (!config.services().rds().mock()
                && source.getContainerId() != null && replica.getContainerId() != null) {
            try {
                if (mysqlFamily) {
                    String sqlDump = containerManager.createMysqlSnapshot(source.getEngine(),
                            source.getContainerId(), source.getMasterUsername(), source.getMasterPassword());
                    containerManager.restoreMysqlSnapshot(replica.getEngine(),
                            replica.getContainerId(), replica.getMasterUsername(),
                            replica.getMasterPassword(), sqlDump);
                } else {
                    String sqlDump = containerManager.createPostgresSnapshot(
                            source.getContainerId(), source.getMasterUsername());
                    containerManager.restorePostgresSnapshot(
                            replica.getContainerId(), replica.getMasterUsername(), sqlDump);
                }
            } catch (Exception e) {
                try {
                    deleteDbInstance(id, effectiveRegion);
                } catch (RuntimeException cleanupError) {
                    e.addSuppressed(cleanupError);
                }
                AwsException failure = new AwsException("InvalidDBInstanceState",
                        "Failed to initialise read replica " + id + " from " + sourceId + ": "
                        + e.getMessage(), 400);
                failure.initCause(e);
                throw failure;
            }
        }
        synchronized (this) {
            replica.setStatus(DbInstanceStatus.AVAILABLE);
            putInstanceForScope(accountIdFromArn(replica.getDbInstanceArn()), effectiveRegion,
                    id, replica);
        }
        LOG.infov("Read replica {0} of DB instance {1} created", id, sourceId);
        return replica;
    }

    /**
     * Detaches a replica from its source: both links are dropped and automated backups start
     * with the requested retention (one day when omitted, as on AWS). AWS then reboots the
     * promoted instance before it is available again, so the same reboot runs here: connections
     * drop, the container, endpoint and data stay.
     */
    public synchronized DbInstance promoteReadReplica(String id, Integer backupRetentionPeriod,
                                                      String preferredBackupWindow, String region) {
        String effectiveRegion = effectiveRegion(region);
        DbInstance replica = getDbInstance(id, effectiveRegion);
        requireReadReplica(replica);
        if (replica.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + id + " is not in available state.", 400);
        }
        int retention = backupRetentionPeriod != null ? backupRetentionPeriod : 1;
        if (retention < 0 || retention > 35) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid backup retention period: " + retention
                    + ". Retention period must be between 0 and 35.", 400);
        }
        if (retention == 0 && !replica.getReadReplicaDbInstanceIdentifiers().isEmpty()) {
            // The API reference: "Can't be set to 0 if the DB instance is a source to read replicas."
            throw new AwsException("InvalidParameterCombination",
                    "BackupRetentionPeriod can't be set to 0 because DB instance " + id
                    + " is a source for read replicas.", 400);
        }
        String backupWindow = preferredBackupWindow;
        if (backupWindow != null && !backupWindow.isBlank()) {
            BackupWindows.parseBackupWindow(backupWindow);
            String maintenanceWindow = replica.getPreferredMaintenanceWindow() != null
                    ? replica.getPreferredMaintenanceWindow()
                    : DbInstanceSettings.DEFAULT_MAINTENANCE_WINDOW;
            if (DbInstanceSettings.windowsOverlap(backupWindow, maintenanceWindow)) {
                throw DbInstanceSettings.overlappingWindows();
            }
        }

        unlinkReadReplica(replica);
        replica.setBackupRetentionPeriod(retention);
        if (backupWindow != null && !backupWindow.isBlank()) {
            replica.setPreferredBackupWindow(backupWindow);
        }
        putInstanceForScope(accountIdFromArn(replica.getDbInstanceArn()), effectiveRegion, id, replica);
        DbInstance promoted = doRebootDbInstance(id, effectiveRegion);
        LOG.infov("Read replica {0} promoted to a standalone DB instance", id);
        return promoted;
    }

    /**
     * SwitchoverReadReplica swaps an Oracle Data Guard or SQL Server standby with its primary.
     * The API reference lists only DBInstanceNotFound and InvalidDBInstanceState as its errors,
     * so a replica of any engine emulated here is refused with the latter.
     */
    public synchronized DbInstance switchoverReadReplica(String id, String region) {
        DbInstance replica = getDbInstance(id, effectiveRegion(region));
        requireReadReplica(replica);
        throw new AwsException("InvalidDBInstanceState",
                "SwitchoverReadReplica is supported only for Oracle and SQL Server read replicas; "
                + "DB instance " + id + " runs " + replica.getEngine().name().toLowerCase() + ".", 400);
    }

    /**
     * PromoteReadReplicaDBCluster applies to an Aurora cluster created as a replica of an RDS
     * instance (ReplicationSourceIdentifier). No cluster here is created that way, so an existing
     * cluster is refused the way AWS refuses a cluster that is not a replica.
     */
    public synchronized DbCluster promoteReadReplicaDbCluster(String id, String region) {
        DbCluster cluster = getDbCluster(id, effectiveRegion(region));
        throw new AwsException("InvalidDBClusterStateFault",
                "DB cluster " + cluster.getDbClusterIdentifier() + " is not a read replica cluster.", 400);
    }

    private DbInstance resolveReadReplicaSource(String sourceRef, String requestRegion) {
        String accountId = currentAccountId();
        String region = requestRegion;
        String sourceId = sourceRef;
        if (AwsArnUtils.looksLikeArn(sourceRef)) {
            // A source in another Region is named by ARN; the replica lands in the request Region.
            AwsArnUtils.Arn arn = AwsArnUtils.isArn(sourceRef) ? AwsArnUtils.parse(sourceRef) : null;
            if (arn != null && "rds".equals(arn.service()) && arn.resource().startsWith("db:")
                    && accountId.equals(arn.accountId())) {
                region = arn.region().isBlank() ? requestRegion : arn.region();
                sourceId = arn.resource().substring("db:".length());
            } else {
                throw new AwsException("DBInstanceNotFound",
                        "DB instance " + sourceRef + " not found.", 404);
            }
        }
        String resolvedId = sourceId;
        String resolvedRegion = region;
        return Optional.ofNullable(findInstanceForScope(accountId, resolvedRegion, resolvedId))
                .orElseThrow(() -> new AwsException("DBInstanceNotFound",
                        "DB instance " + resolvedId + " not found.", 404));
    }

    private static void requireReadReplica(DbInstance instance) {
        if (!instance.hasReadReplicaSource()) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + instance.getDbInstanceIdentifier() + " is not a read replica.", 400);
        }
    }

    /** The other end of a replication link as AWS names it: identifier in-Region, ARN across. */
    private String replicationLinkName(DbInstance from, DbInstance to) {
        return regionResolver.regionOf(from.getDbInstanceArn()).equals(regionResolver.regionOf(to.getDbInstanceArn()))
                ? to.getDbInstanceIdentifier() : to.getDbInstanceArn();
    }

    private synchronized void linkReadReplica(DbInstance source, DbInstance replica) {
        replica.setReadReplicaSourceDbInstanceIdentifier(replicationLinkName(replica, source));
        replica.setReadReplicationStatus(READ_REPLICATION_REPLICATING);
        replica.setStatus(DbInstanceStatus.CREATING);
        putInstanceForScope(accountIdFromArn(replica.getDbInstanceArn()),
                regionResolver.regionOf(replica.getDbInstanceArn()), replica.getDbInstanceIdentifier(), replica);
        String replicaName = replicationLinkName(source, replica);
        if (!source.getReadReplicaDbInstanceIdentifiers().contains(replicaName)) {
            source.getReadReplicaDbInstanceIdentifiers().add(replicaName);
        }
        putInstanceForScope(accountIdFromArn(source.getDbInstanceArn()),
                regionResolver.regionOf(source.getDbInstanceArn()), source.getDbInstanceIdentifier(), source);
    }

    /** Drops the replica's link to its source and the source's link back, if the source exists. */
    private void unlinkReadReplica(DbInstance replica) {
        String sourceRef = replica.getReadReplicaSourceDbInstanceIdentifier();
        replica.setReadReplicaSourceDbInstanceIdentifier(null);
        replica.setReadReplicationStatus(null);
        if (sourceRef == null) {
            return;
        }
        String accountId = accountIdFromArn(replica.getDbInstanceArn());
        DbInstance source = findLinkedInstance(accountId, replica, sourceRef);
        if (source != null && source.getReadReplicaDbInstanceIdentifiers()
                .remove(replicationLinkName(source, replica))) {
            putInstanceForScope(accountId, regionResolver.regionOf(source.getDbInstanceArn()),
                    source.getDbInstanceIdentifier(), source);
        }
    }

    /**
     * Resolves the other end of a replication link: an identifier names an instance in the same
     * Region as the linking instance, an ARN names one anywhere in the account.
     */
    private DbInstance findLinkedInstance(String accountId, DbInstance from, String linkName) {
        if (AwsArnUtils.isArn(linkName)) {
            for (DbInstance candidate : instances.scan(k -> true)) {
                if (linkName.equalsIgnoreCase(candidate.getDbInstanceArn())
                        && accountId.equals(accountIdFromArn(candidate.getDbInstanceArn()))) {
                    return findInstanceForScope(accountId, regionResolver.regionOf(candidate.getDbInstanceArn()),
                            candidate.getDbInstanceIdentifier());
                }
            }
            return null;
        }
        return findInstanceForScope(accountId, regionResolver.regionOf(from.getDbInstanceArn()), linkName);
    }

    /**
     * Deleting a replica drops it from its source's list. Deleting a source promotes the
     * same-Region replicas it still has; a cross-Region PostgreSQL replica is not promoted, its
     * replication status becomes terminated and it waits to be promoted or deleted by hand. Both
     * are the documented AWS behaviours.
     */
    private void detachReadReplicaLinksBeforeDelete(DbInstance instance) {
        if (instance.hasReadReplicaSource()) {
            unlinkReadReplica(instance);
        }
        String accountId = accountIdFromArn(instance.getDbInstanceArn());
        for (String replicaName : List.copyOf(instance.getReadReplicaDbInstanceIdentifiers())) {
            DbInstance replica = findLinkedInstance(accountId, instance, replicaName);
            if (replica == null || !replicationLinkName(replica, instance)
                    .equalsIgnoreCase(replica.getReadReplicaSourceDbInstanceIdentifier())) {
                continue;
            }
            if (AwsArnUtils.isArn(replicaName)) {
                replica.setReadReplicationStatus(READ_REPLICATION_TERMINATED);
            } else {
                replica.setReadReplicaSourceDbInstanceIdentifier(null);
                replica.setReadReplicationStatus(null);
            }
            putInstanceForScope(accountId, regionResolver.regionOf(replica.getDbInstanceArn()),
                    replica.getDbInstanceIdentifier(), replica);
        }
        instance.getReadReplicaDbInstanceIdentifiers().clear();
    }

    public Collection<DbSnapshot> describeDbSnapshots(String snapshotId, String instanceId) {
        return describeDbSnapshots(snapshotId, instanceId, regionResolver.getDefaultRegion());
    }

    public Collection<DbSnapshot> describeDbSnapshots(String snapshotId, String instanceId, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        if (snapshotId != null && !snapshotId.isBlank()) {
            DbSnapshot snapshot = Optional.ofNullable(findSnapshotForScope(accountId, effectiveRegion, snapshotId))
                    .orElseThrow(() -> new AwsException("DBSnapshotNotFound", "DBSnapshot " + snapshotId + " not found.", 404));
            if (instanceId != null && !instanceId.isBlank()) {
                if (instanceId.equals(snapshot.getDbInstanceIdentifier())) {
                    return List.of(snapshot);
                } else {
                    return List.of();
                }
            }
            return List.of(snapshot);
        }

        List<DbSnapshot> allSnapshots = snapshots.scan(k -> true).stream()
                .filter(s -> hasRdsResourceIdentity(s.getDbSnapshotArn(), accountId, effectiveRegion,
                        "snapshot", s.getDbSnapshotIdentifier()))
                .toList();
        if (instanceId != null && !instanceId.isBlank()) {
            return allSnapshots.stream()
                    .filter(s -> instanceId.equals(s.getDbInstanceIdentifier()))
                    .toList();
        }
        return allSnapshots;
    }

    public DbSnapshot describeDbSnapshotAttributes(String snapshotId) {
        return describeDbSnapshotAttributes(snapshotId, regionResolver.getDefaultRegion());
    }

    public DbSnapshot describeDbSnapshotAttributes(String snapshotId, String region) {
        return Optional.ofNullable(findSnapshotForScope(currentAccountId(), effectiveRegion(region), snapshotId))
                .orElseThrow(() -> new AwsException("DBSnapshotNotFound",
                        "DBSnapshot " + snapshotId + " not found.", 404));
    }

    public DbSnapshot modifyDbSnapshotAttribute(String snapshotId, String attributeName,
                                                List<String> valuesToAdd, List<String> valuesToRemove) {
        return modifyDbSnapshotAttribute(snapshotId, attributeName, valuesToAdd, valuesToRemove,
                regionResolver.getDefaultRegion());
    }

    public synchronized DbSnapshot modifyDbSnapshotAttribute(String snapshotId, String attributeName,
                                                              List<String> valuesToAdd, List<String> valuesToRemove,
                                                              String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbSnapshot snapshot = Optional.ofNullable(findSnapshotForScope(accountId, effectiveRegion, snapshotId))
                .orElseThrow(() -> new AwsException("DBSnapshotNotFound",
                        "DBSnapshot " + snapshotId + " not found.", 404));
        if (!"restore".equals(attributeName)) {
            throw new AwsException("InvalidParameterValue",
                    "AttributeName must be restore.", 400);
        }
        List<String> updated = new ArrayList<>(snapshot.getRestoreAccountIds());
        if (valuesToAdd != null) {
            valuesToAdd.stream().filter(v -> !updated.contains(v)).forEach(updated::add);
        }
        if (valuesToRemove != null) {
            updated.removeAll(valuesToRemove);
        }
        snapshot.setRestoreAccountIds(updated);
        putSnapshotForScope(accountId, effectiveRegion, snapshotId, snapshot);
        return snapshot;
    }

    // ── DB cluster snapshots ───────────────────────────────────────────────────

    /**
     * Takes a manual snapshot of an available cluster: its description plus a dump of its
     * database, so RestoreDBClusterFromSnapshot can bring the data back into a new cluster.
     */
    public DbClusterSnapshot createDbClusterSnapshot(String snapshotId, String clusterId, Map<String, String> tags) {
        return createDbClusterSnapshot(snapshotId, clusterId, tags, regionResolver.getDefaultRegion());
    }

    public synchronized DbClusterSnapshot createDbClusterSnapshot(String snapshotId, String clusterId,
                                                                  Map<String, String> tags, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        if (snapshotId == null || snapshotId.isBlank()) {
            throw new AwsException("InvalidParameterValue", "DBClusterSnapshotIdentifier is required.", 400);
        }
        if (findClusterSnapshotForScope(accountId, effectiveRegion, snapshotId) != null) {
            throw new AwsException("DBClusterSnapshotAlreadyExistsFault",
                    "DB cluster snapshot " + snapshotId + " already exists.", 400);
        }
        DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
        if (cluster.getStatus() != null && cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + clusterId + " is not available.", 400);
        }
        // A cluster recorded as never started (mock mode, or a fresh non-mock cluster created while no
        // Docker daemon was reachable) has no data to dump, so any engine gets a metadata snapshot with an
        // empty dump. Any other cluster with no container right now (daemon unreachable at this moment,
        // e.g. after a restart, or a record saved before the flag existed) may have real data on its
        // volume that this dump can't read; refuse rather than silently snapshot it empty. With a
        // container only the Postgres dump exists, and it fails rather than snapshot a database empty;
        // an empty snapshot of a real MySQL database would lose its data.
        boolean mock = config.services().rds().mock();
        boolean live = !mock && cluster.getContainerId() != null;
        if (!mock && !live && !cluster.isBackendNeverStarted()) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + clusterId + " has no reachable database container right now, so its data "
                            + "cannot be included in a snapshot.", 400);
        }
        if (live && cluster.getEngine() != DatabaseEngine.POSTGRES) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "Operation CreateDBClusterSnapshot is not supported for engine " + cluster.getEngine() + ".", 400);
        }

        DbClusterSnapshot snapshot = clusterSnapshotOf(cluster, snapshotId, effectiveRegion);
        snapshot.setTags(tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>());

        String sqlDump = "";
        if (live) {
            try {
                sqlDump = containerManager.createPostgresSnapshot(cluster.getContainerId(), cluster.getMasterUsername());
            } catch (Exception e) {
                LOG.warnv(e, "Failed to create snapshot {0} of DB cluster {1}", snapshotId, clusterId);
                throw new AwsException("InvalidDBClusterStateFault", "Failed to create snapshot: " + e.getMessage(), 400);
            }
        }
        snapshotData.put(clusterSnapshotDataKey(effectiveRegion, snapshotId), sqlDump);
        putClusterSnapshotForScope(accountId, effectiveRegion, snapshotId, snapshot);
        LOG.infov("Created DB cluster snapshot {0} of cluster {1}", snapshotId, clusterId);
        return snapshot;
    }

    public Collection<DbClusterSnapshot> describeDbClusterSnapshots(String snapshotId, String clusterId, String snapshotType) {
        return describeDbClusterSnapshots(snapshotId, clusterId, snapshotType, regionResolver.getDefaultRegion());
    }

    public Collection<DbClusterSnapshot> describeDbClusterSnapshots(String snapshotId, String clusterId,
                                                                    String snapshotType, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        List<DbClusterSnapshot> matching;
        if (snapshotId != null && !snapshotId.isBlank()) {
            matching = List.of(requireClusterSnapshot(accountId, effectiveRegion, snapshotId));
        } else {
            matching = clusterSnapshots.scan(k -> true).stream()
                    .filter(s -> hasRdsResourceIdentity(s.getDbClusterSnapshotArn(), accountId, effectiveRegion,
                            "cluster-snapshot", s.getDbClusterSnapshotIdentifier()))
                    .toList();
        }
        return matching.stream()
                .filter(s -> clusterId == null || clusterId.isBlank() || clusterId.equals(s.getDbClusterIdentifier()))
                .filter(s -> snapshotType == null || snapshotType.isBlank() || snapshotType.equals(s.getSnapshotType()))
                .toList();
    }

    /** Deletes an available cluster snapshot and its data, answering with the snapshot at status "deleted". */
    public DbClusterSnapshot deleteDbClusterSnapshot(String snapshotId) {
        return deleteDbClusterSnapshot(snapshotId, regionResolver.getDefaultRegion());
    }

    public synchronized DbClusterSnapshot deleteDbClusterSnapshot(String snapshotId, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbClusterSnapshot snapshot = requireClusterSnapshot(accountId, effectiveRegion, snapshotId);
        requireClusterSnapshotAvailable(snapshot, "delete");
        snapshotData.delete(clusterSnapshotDataKey(effectiveRegion, snapshotId));
        deleteClusterSnapshotForScope(accountId, effectiveRegion, snapshotId);
        snapshot.setStatus("deleted");
        LOG.infov("Deleted DB cluster snapshot {0}", snapshotId);
        return snapshot;
    }

    /** Copies an available cluster snapshot to a new manual one, recording the source ARN. */
    public DbClusterSnapshot copyDbClusterSnapshot(String sourceSnapshotId, String targetSnapshotId,
                                                   boolean copyTags, Map<String, String> tags) {
        return copyDbClusterSnapshot(sourceSnapshotId, targetSnapshotId, copyTags, tags, regionResolver.getDefaultRegion());
    }

    public synchronized DbClusterSnapshot copyDbClusterSnapshot(String sourceSnapshotId, String targetSnapshotId,
                                                                boolean copyTags, Map<String, String> tags, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        String sourceId = clusterSnapshotIdentifierFromArnOrName(sourceSnapshotId, effectiveRegion);
        DbClusterSnapshot source = requireClusterSnapshot(accountId, effectiveRegion, sourceId);
        requireClusterSnapshotAvailable(source, "copy");
        if (targetSnapshotId == null || targetSnapshotId.isBlank()) {
            throw new AwsException("InvalidParameterValue", "TargetDBClusterSnapshotIdentifier is required.", 400);
        }
        if (findClusterSnapshotForScope(accountId, effectiveRegion, targetSnapshotId) != null) {
            throw new AwsException("DBClusterSnapshotAlreadyExistsFault",
                    "DB cluster snapshot " + targetSnapshotId + " already exists.", 400);
        }
        DbClusterSnapshot copy = copyOfClusterSnapshot(source, targetSnapshotId, effectiveRegion);
        copy.setSourceDbClusterSnapshotArn(source.getDbClusterSnapshotArn());
        Map<String, String> copiedTags = new LinkedHashMap<>();
        if (copyTags) {
            copiedTags.putAll(source.getTags());
        }
        if (tags != null) {
            copiedTags.putAll(tags);
        }
        copy.setTags(copiedTags);
        String sqlDump = requireClusterSnapshotData(effectiveRegion, sourceId);
        snapshotData.put(clusterSnapshotDataKey(effectiveRegion, targetSnapshotId), sqlDump);
        putClusterSnapshotForScope(accountId, effectiveRegion, targetSnapshotId, copy);
        LOG.infov("Copied DB cluster snapshot {0} to {1}", sourceId, targetSnapshotId);
        return copy;
    }

    public DbClusterSnapshot describeDbClusterSnapshotAttributes(String snapshotId, String region) {
        return requireClusterSnapshot(currentAccountId(), effectiveRegion(region), snapshotId);
    }

    /** The "restore" attribute, as ModifyDBSnapshotAttribute keeps it for instance snapshots. */
    public synchronized DbClusterSnapshot modifyDbClusterSnapshotAttribute(String snapshotId, String attributeName,
                                                                           List<String> valuesToAdd,
                                                                           List<String> valuesToRemove, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbClusterSnapshot snapshot = requireClusterSnapshot(accountId, effectiveRegion, snapshotId);
        if (!"restore".equals(attributeName)) {
            throw new AwsException("InvalidParameterValue", "AttributeName must be restore.", 400);
        }
        requireClusterSnapshotAvailable(snapshot, "share");
        List<String> updated = new ArrayList<>(snapshot.getRestoreAccountIds());
        if (valuesToAdd != null) {
            valuesToAdd.stream().filter(v -> !updated.contains(v)).forEach(updated::add);
        }
        if (valuesToRemove != null) {
            updated.removeAll(valuesToRemove);
        }
        snapshot.setRestoreAccountIds(updated);
        putClusterSnapshotForScope(accountId, effectiveRegion, snapshotId, snapshot);
        return snapshot;
    }

    /**
     * Creates a new cluster from a DB cluster snapshot or a DB snapshot ("The identifier for the DB snapshot or DB
     * cluster snapshot to restore from. You can use either the name or the Amazon Resource Name (ARN) to specify a DB
     * cluster snapshot. However, you can use only the ARN to specify a DB snapshot."): the snapshot's credentials and
     * database, the request's overrides where AWS allows them, and then the snapshot's data restored into the new
     * cluster's database. The engine is one of the snapshot's database product ("Must be compatible with the engine of
     * the source"), and a restore to another engine of it runs that engine's default version ("If you don't specify an
     * engine version, the default version for the database engine in the Amazon Web Services Region is used"), as
     * AWS's emulator restores one; one to the snapshot's own engine keeps the snapshot's version.
     */
    public DbCluster restoreDbClusterFromSnapshot(String clusterId, String snapshotId, String engine,
                                                  String engineVersion, Integer port, String databaseName,
                                                  String dbSubnetGroupName, String parameterGroupName,
                                                  List<String> availabilityZones, Boolean iamEnabled, String engineMode,
                                                  boolean deletionProtection, Map<String, String> tags,
                                                  String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        AwsArnUtils.Arn dbSnapshotArn = dbSnapshotArn(snapshotId);
        boolean fromDbSnapshot = dbSnapshotArn != null;
        SnapshotSource source = fromDbSnapshot
                ? restorableDbSnapshot(dbSnapshotArn, effectiveRegion, accountId)
                : restorableClusterSnapshot(snapshotId, effectiveRegion, accountId);
        if (engine == null || engine.isBlank()) {
            throw new AwsException("InvalidParameterValue", "Engine is required.", 400);
        }
        if (resolveEngine(engine) != source.family()) {
            throw new AwsException("InvalidParameterCombination", "Invalid value " + engine
                    + " for Engine: it isn't compatible with engine " + source.engine() + " of snapshot " + snapshotId
                    + ".", 400);
        }
        List<String> zones = requireRegionAvailabilityZones(effectiveRegion, availabilityZones);
        Collection<String> groupZones = zones.isEmpty() ? List.of()
                : resolvePlacement(dbSubnetGroupName, null, false, effectiveRegion).subnetAvailabilityZones().values();
        String writerZone = zones.stream().filter(groupZones::contains).findFirst().orElse(null);

        String restoredMode = engineMode != null && !engineMode.isBlank() ? engineMode : source.engineMode();
        String restoredVersion = engine.equalsIgnoreCase(source.engine())
                ? (!isBlank(engineVersion) ? engineVersion : source.engineVersion())
                : versionRestoredAs(engine, engineVersion, source, snapshotId);
        // Where its instances serve the port in its VPC, the API reference's default: "The same port as the original
        // DB cluster". A cluster on the proxy endpoint keeps a free proxy port, as the original may still hold its own.
        Integer restoredPort = namesResolveToInstances(engine, restoredMode)
                ? portFromSource(port, source.port()) : port;
        DbCluster cluster = createDbClusterWithPort(clusterId, engine, restoredVersion,
                source.masterUsername(), source.masterPassword(),
                databaseName != null && !databaseName.isBlank() ? databaseName : source.dbName(),
                Boolean.TRUE.equals(iamEnabled),
                parameterGroupName, dbSubnetGroupName, writerZone, false,
                effectiveRegion, null, null, null, false, null, restoredMode, source.encrypted(),
                restoredPort, deletionProtection);
        boolean hasTags = tags != null && !tags.isEmpty();
        if (hasTags) {
            cluster.getTags().putAll(tags);
        }
        if (!zones.isEmpty()) {
            cluster.setAvailabilityZones(zones);
        }
        // KmsKeyId: "If the DB snapshot or DB cluster snapshot in SnapshotIdentifier is encrypted, then the restored DB
        // cluster is encrypted using the KMS key that was used to encrypt the DB snapshot or DB cluster snapshot."
        boolean snapshotKey = source.encrypted() && source.kmsKeyId() != null;
        if (snapshotKey) {
            cluster.setKmsKeyId(source.kmsKeyId());
        }
        // A DB snapshot's class is the class of one instance, and its storage type one of an instance's, so a cluster
        // restored from it takes neither, only its storage and Provisioned IOPS, as AWS's emulator restores one.
        boolean multiAzStorage = fromDbSnapshot || source.instanceClass() != null || source.storageType() != null;
        if (multiAzStorage) {
            takeMultiAzClusterInstances(cluster, fromDbSnapshot ? null : source.instanceClass(),
                    source.allocatedStorage(), fromDbSnapshot ? null : source.storageType(), source.iops());
        }
        if (hasTags || !zones.isEmpty() || snapshotKey || multiAzStorage) {
            putClusterForScope(accountId, effectiveRegion, clusterId, cluster);
        }
        // An empty dump is a snapshot of a cluster that had no container: there is nothing to restore.
        if (!config.services().rds().mock() && !source.sqlDump().isEmpty()) {
            try {
                if (cluster.getEngine() == DatabaseEngine.POSTGRES) {
                    containerManager.restorePostgresSnapshot(cluster.getContainerId(), cluster.getMasterUsername(),
                            source.sqlDump());
                } else {
                    containerManager.restoreMysqlSnapshot(cluster.getEngine(), cluster.getContainerId(),
                            cluster.getMasterUsername(), cluster.getMasterPassword(), source.sqlDump());
                }
            } catch (Exception e) {
                discardCreatedCluster(effectiveRegion, clusterId, deletionProtection, e);
                AwsException awsEx = new AwsException(
                        fromDbSnapshot ? "InvalidDBSnapshotState" : "InvalidDBClusterSnapshotStateFault",
                        "Failed to restore snapshot: " + e.getMessage(), 400);
                awsEx.initCause(e);
                throw awsEx;
            }
        }
        return cluster;
    }

    /** The DB snapshot ARN a restore's {@code SnapshotIdentifier} is, the one form "you can use" for a DB snapshot. */
    private static AwsArnUtils.Arn dbSnapshotArn(String snapshotId) {
        if (!AwsArnUtils.looksLikeArn(snapshotId)) {
            return null;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(snapshotId);
            return "rds".equals(arn.service()) && arn.resource().startsWith("snapshot:") ? arn : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /**
     * The version a cluster restored as another engine of its snapshot's product runs: the version the request names,
     * else that engine's default ("If you don't specify an engine version, the default version for the database
     * engine in the Amazon Web Services Region is used"), each of the snapshot's major version. The Aurora user guide
     * migrates an RDS for PostgreSQL snapshot to an Aurora PostgreSQL version of its own major ("the RDS for
     * PostgreSQL snapshot must use the same or a lower minor version as the Aurora PostgreSQL"), and an RDS for MySQL
     * one from "a MySQL version that's compatible with Aurora MySQL". The catalogue keeps one representative version
     * of a major, so where its default is of another major, the engine's version of the snapshot's major is the one
     * it runs, and a snapshot of a major the engine has none of is refused.
     */
    private static String versionRestoredAs(String engine, String requested, SnapshotSource source,
                                            String snapshotId) {
        String sourceMajor = majorVersionOf(source.engine(), source.engineVersion());
        if (!isBlank(requested)) {
            if (sourceMajor != null && !sourceMajor.equals(majorVersionOf(engine, requested))) {
                throw incompatibleVersion(engine, requested, source, snapshotId);
            }
            return requested;
        }
        String defaultVersion = RdsEngineCatalog.defaultVersion(engine);
        if (sourceMajor == null || sourceMajor.equals(majorVersionOf(engine, defaultVersion))) {
            return defaultVersion;
        }
        return RdsEngineCatalog.VERSIONS.stream()
                .filter(v -> v.engine().equalsIgnoreCase(engine) && v.majorVersion().equals(sourceMajor))
                .map(RdsEngineCatalog.EngineVersion::version)
                .max(RdsEngineCatalog::compareVersions)
                .orElseThrow(() -> incompatibleVersion(engine, null, source, snapshotId));
    }

    /** The major version the catalogue gives {@code version} of {@code engine}, or null where it knows none. */
    private static String majorVersionOf(String engine, String version) {
        if (isBlank(version)) {
            return null;
        }
        return RdsEngineCatalog.VERSIONS.stream()
                .filter(v -> v.engine().equalsIgnoreCase(engine))
                .filter(v -> RdsEngineCatalog.versionMatches(v.version(), version)
                        || RdsEngineCatalog.versionMatches(version, v.majorVersion()))
                .map(RdsEngineCatalog.EngineVersion::majorVersion)
                .findFirst()
                .orElse(null);
    }

    private static AwsException incompatibleVersion(String engine, String requested, SnapshotSource source,
                                                    String snapshotId) {
        return new AwsException("InvalidParameterCombination", "Snapshot " + snapshotId + " of "
                + source.engine() + " " + source.engineVersion() + " can't be restored as " + engine
                + (requested != null ? " " + requested : "") + ": no version of its major version.", 400);
    }

    private SnapshotSource restorableClusterSnapshot(String snapshotId, String region, String accountId) {
        // SnapshotIdentifier takes the snapshot's name or its ARN (API reference).
        String resolvedSnapshotId = clusterSnapshotIdentifierFromArnOrName(snapshotId, region);
        DbClusterSnapshot snapshot = requireClusterSnapshot(accountId, region, resolvedSnapshotId);
        requireClusterSnapshotAvailable(snapshot, "restore from");
        return clusterSnapshotSource(snapshot, requireClusterSnapshotData(region, resolvedSnapshotId));
    }

    private SnapshotSource restorableDbSnapshot(AwsArnUtils.Arn arn, String region, String accountId) {
        DbSnapshot snapshot = scopedDbSnapshot(arn, region, accountId);
        if (!"available".equalsIgnoreCase(snapshot.getStatus())) {
            throw new AwsException("InvalidDBSnapshotState", "DB snapshot " + arn + " is in "
                    + snapshot.getStatus() + " state but must be available to be restored from.", 400);
        }
        return dbSnapshotSource(snapshot,
                requireDbSnapshotData(accountId, region, snapshot.getDbSnapshotIdentifier()));
    }

    /** The DB snapshot an RDS DB snapshot ARN names in this account and Region; another's names none here. */
    private DbSnapshot scopedDbSnapshot(AwsArnUtils.Arn arn, String region, String accountId) {
        String snapshotId = arn.resource().substring("snapshot:".length());
        DbSnapshot snapshot = regionResolver.partitionForRegion(region).equals(arn.partition())
                && region.equals(arn.region()) && accountId.equals(arn.accountId())
                ? findSnapshotForScope(accountId, region, snapshotId) : null;
        if (snapshot == null) {
            throw new AwsException("DBSnapshotNotFound", "DBSnapshot " + snapshotId + " not found.", 404);
        }
        return snapshot;
    }

    private String requireDbSnapshotData(String accountId, String region, String snapshotId) {
        return getSnapshotDataForScope(accountId, region, snapshotId)
                .orElseThrow(() -> new AwsException("DBSnapshotNotFound",
                        "DBSnapshot data for " + snapshotId + " not found.", 404));
    }

    /**
     * Creates a new DB cluster from a source cluster as of a time in its restorable window, from
     * the cluster's creation to now. Floci does not model a cluster's backup retention period, so
     * the window opens at creation. As for an instance, the data is the source's state when the
     * request arrives (see {@link #restoreDbInstanceToPointInTime}). Like a cluster snapshot
     * restore, this creates the cluster only; instances are added with CreateDBInstance.
     */
    public DbCluster restoreDbClusterToPointInTime(String clusterId, String sourceClusterRef,
                                                   String sourceClusterResourceId, String restoreType,
                                                   Instant restoreToTime, Boolean useLatestRestorableTime,
                                                   Integer port, String dbSubnetGroupName, String parameterGroupName,
                                                   Boolean iamEnabled, String engineMode, boolean deletionProtection,
                                                   Map<String, String> tags, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        if (isBlank(clusterId)) {
            throw new AwsException("InvalidParameterValue", "DBClusterIdentifier is required.", 400);
        }
        if (isBlank(sourceClusterRef) == isBlank(sourceClusterResourceId)) {
            throw new AwsException("InvalidParameterCombination",
                    "Specify exactly one of SourceDBClusterIdentifier and SourceDbClusterResourceId.", 400);
        }
        if (restoreType != null && !"full-copy".equals(restoreType) && !"copy-on-write".equals(restoreType)) {
            throw new AwsException("InvalidParameterValue",
                    "RestoreType must be full-copy or copy-on-write.", 400);
        }
        // SourceDBClusterIdentifier takes the cluster's identifier or its ARN (API reference). A
        // resource ID names a live cluster, or a deleted one through the backup it kept.
        DbClusterAutomatedBackup retained = null;
        DbCluster source;
        String savedData = null;
        if (!isBlank(sourceClusterRef)) {
            source = getDbCluster(clusterIdentifierFromArnOrName(sourceClusterRef, effectiveRegion), effectiveRegion);
        } else {
            synchronized (this) {
                source = listDbClusters(null, effectiveRegion).stream()
                        .filter(c -> sourceClusterResourceId.equals(c.getDbClusterResourceId()))
                        .findFirst()
                        .orElse(null);
                if (source == null) {
                    retained = clusterBackupsIn(effectiveRegion).stream()
                            .filter(b -> sourceClusterResourceId.equals(b.getCluster().getDbClusterResourceId()))
                            .findFirst()
                            .orElseThrow(() -> new AwsException("DBClusterNotFoundFault",
                                    "DB cluster with resource ID " + sourceClusterResourceId + " not found.", 404));
                    source = retained.getCluster();
                    savedData = retained.isDataSaved()
                            ? snapshotData.get(clusterBackupDataKey(effectiveRegion, sourceClusterResourceId)).orElse(null)
                            : null;
                }
            }
        }
        String sourceId = source.getDbClusterIdentifier();
        if (retained == null && source.getStatus() != null && source.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + sourceId + " is not in available state.", 400);
        }
        Instant now = Instant.now();
        Instant earliest = retained != null ? retained.getEarliestTime()
                : source.getCreatedAt() != null ? source.getCreatedAt() : now;
        Instant latest = retained != null ? retained.getLatestTime() : now;
        requireRestorableTime(restoreToTime, useLatestRestorableTime, earliest, latest, "RestoreToTime");
        if (source.getEngine() != DatabaseEngine.POSTGRES) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "Operation RestoreDBClusterToPointInTime is not supported for engine "
                    + source.getEngine() + ".", 400);
        }

        String engineParam = source.getEngineIdentifier() != null
                ? source.getEngineIdentifier() : source.getEngine().name().toLowerCase(Locale.ROOT);
        DbCluster cluster = createDbClusterWithPort(clusterId, engineParam, source.getEngineVersion(),
                source.getMasterUsername(), source.getMasterPassword(), source.getDatabaseName(),
                Boolean.TRUE.equals(iamEnabled),
                parameterGroupName, dbSubnetGroupName, null, false, effectiveRegion,
                null, null, null, false, null,
                !isBlank(engineMode) ? engineMode : source.getEngineMode(),
                source.isStorageEncrypted(), port, deletionProtection);
        takeMultiAzClusterInstances(cluster, source.getDbClusterInstanceClass(), source.getAllocatedStorage(),
                source.getStorageType(), source.getIops());
        if (tags != null && !tags.isEmpty()) {
            cluster.getTags().putAll(tags);
        }
        putClusterForScope(accountId, effectiveRegion, clusterId, cluster);
        if (!config.services().rds().mock()) {
            try {
                if ((retained == null && source.getContainerId() == null) || cluster.getContainerId() == null) {
                    throw new IllegalStateException("the source or target database container is not running");
                }
                if (retained != null && savedData == null) {
                    throw new IllegalStateException("the automated backup holds no saved data");
                }
                String sqlDump = retained == null
                        ? containerManager.createPostgresSnapshot(source.getContainerId(), source.getMasterUsername())
                        : savedData;
                containerManager.restorePostgresSnapshot(
                        cluster.getContainerId(), cluster.getMasterUsername(), sqlDump);
            } catch (Exception e) {
                discardCreatedCluster(effectiveRegion, clusterId, deletionProtection, e);
                AwsException failure = new AwsException("InvalidDBClusterStateFault",
                        "Failed to restore DB cluster " + sourceId + " to " + clusterId + ": "
                        + e.getMessage(), 400);
                failure.initCause(e);
                throw failure;
            }
        }
        LOG.infov("DB cluster {0} restored to point in time as {1}", sourceId, clusterId);
        return cluster;
    }

    public List<String> requireClusterAvailabilityZones(String region, String dbSubnetGroupName,
                                                         String writerZone, List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        PlacementResolution placement = resolvePlacement(dbSubnetGroupName, null, false, effectiveRegion(region));
        Collection<String> groupZones = placement.subnetAvailabilityZones().values();
        List<String> zones = requested.stream().distinct().toList();
        List<String> outside = zones.stream().filter(zone -> !groupZones.contains(zone)).toList();
        if (!outside.isEmpty()) {
            throw new AwsException("InvalidVPCNetworkStateFault", "Availability zone '" + outside
                    + "' is unavailable in this region, please choose another zone set.", 400);
        }
        if (!isBlank(writerZone) && !zones.contains(writerZone)) {
            throw new AwsException("InvalidParameterCombination",
                    "AvailabilityZone " + writerZone + " is not one of the cluster's AvailabilityZones.", 400);
        }
        return zones;
    }

    public static String clusterWriterZone(String availabilityZone, boolean multiAz, List<String> zones) {
        if (!isBlank(availabilityZone) || multiAz || zones == null || zones.isEmpty()) {
            return availabilityZone;
        }
        return zones.getFirst();
    }

    /**
     * Sets what a request gives a Multi-AZ DB cluster's instances, keeping what it leaves out: their class ("The
     * compute and memory capacity of each DB instance in the Multi-AZ DB cluster"), their storage ("The amount of
     * storage in gibibytes (GiB) to allocate to each DB instance in the Multi-AZ DB cluster"), its type and IOPS, as
     * CreateDBCluster, ModifyDBCluster and the cluster restores take them. A type neither given nor held is the
     * documented default ("Default: ... Multi-AZ DB clusters - io1"). The class, storage and IOPS are "Valid for
     * Cluster Type: Multi-AZ DB clusters only", so an Aurora cluster keeps none of them.
     */
    public synchronized DbCluster setMultiAzClusterInstances(String region, String id, String instanceClass,
                                                             Integer allocatedStorage, String storageType,
                                                             Integer iops) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(id, effectiveRegion);
        if (!isAuroraEngine(cluster.getEngineIdentifier())) {
            if (!isBlank(instanceClass)) {
                cluster.setDbClusterInstanceClass(instanceClass);
            }
            if (allocatedStorage != null) {
                cluster.setAllocatedStorage(allocatedStorage);
            }
            if (!isBlank(storageType)) {
                cluster.setStorageType(storageType);
            }
            if (iops != null) {
                cluster.setIops(iops);
            }
            if (cluster.getStorageType() == null) {
                cluster.setStorageType(MULTI_AZ_CLUSTER_STORAGE_TYPE);
            }
            putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
        }
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    /** Copies what a source holds of a Multi-AZ DB cluster's instances to the cluster restored from it. */
    private static void takeMultiAzClusterInstances(DbCluster restored, String instanceClass,
                                                    Integer allocatedStorage, String storageType, Integer iops) {
        if (isAuroraEngine(restored.getEngineIdentifier())) {
            return;
        }
        restored.setDbClusterInstanceClass(instanceClass);
        restored.setAllocatedStorage(allocatedStorage);
        restored.setStorageType(storageType);
        restored.setIops(iops);
    }

    public synchronized DbCluster setClusterAvailabilityZones(String region, String id, List<String> zones) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(id, effectiveRegion);
        if (zones != null && !zones.isEmpty()) {
            cluster.setAvailabilityZones(zones);
            putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
        }
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    /**
     * The stored zones topped up to three from the region, as Aurora reports them even when the added
     * zones are outside the subnet group. The stored list stays as requested, for CloudFormation to compare.
     */
    public List<String> clusterAvailabilityZones(DbCluster cluster) {
        String region = cluster.getDbClusterArn() != null
                ? regionResolver.regionOf(cluster.getDbClusterArn()) : regionResolver.getDefaultRegion();
        List<String> zones = new ArrayList<>(cluster.getAvailabilityZones().isEmpty()
                ? defaultClusterAvailabilityZones(cluster.getSubnetAvailabilityZones(), region)
                : cluster.getAvailabilityZones());
        for (String zone : Ec2Service.modelledAvailabilityZones(region)) {
            if (zones.size() >= REPORTED_CLUSTER_ZONES) {
                break;
            }
            if (!zones.contains(zone)) {
                zones.add(zone);
            }
        }
        return List.copyOf(zones);
    }

    /** Sorted by name because a subnet group's own zone order follows its subnet ids and is not stable. */
    private static List<String> defaultClusterAvailabilityZones(Map<String, String> subnetZones, String region) {
        List<String> zones = subnetZones == null ? List.of() : subnetZones.values().stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        return zones.isEmpty() ? Ec2Service.modelledAvailabilityZones(region) : zones;
    }

    /**
     * The standby zone of a Multi-AZ instance. No create or modify parameter carries it: RDS joins
     * the instance to a second zone of its DB subnet group, so the pairing follows the primary zone.
     * It takes the group's zone order from {@link #defaultClusterAvailabilityZones} so an instance
     * and a cluster cannot disagree about which zone comes first.
     */
    public String standbyAvailabilityZone(DbInstance instance) {
        // A cluster member takes its zone from the cluster, which reports the pairing on its own, and a
        // blank identifier means standalone everywhere else, so it has to mean standalone here too.
        if (!instance.isMultiAz() || isClusterMember(instance)) {
            return null;
        }
        String region = instance.getDbInstanceArn() != null
                ? regionResolver.regionOf(instance.getDbInstanceArn()) : regionResolver.getDefaultRegion();
        String primary = instance.getAvailabilityZone() != null
                ? instance.getAvailabilityZone()
                : AvailabilityZones.defaultForArn(instance.getDbInstanceArn(), config);
        return defaultClusterAvailabilityZones(instance.getSubnetAvailabilityZones(), region).stream()
                .filter(zone -> !zone.equals(primary))
                .findFirst()
                .orElse(null);
    }

    private static boolean isClusterMember(DbInstance instance) {
        String clusterIdentifier = instance.getDbClusterIdentifier();
        return clusterIdentifier != null && !clusterIdentifier.isBlank();
    }

    /**
     * A restore, unlike a create, may name zones outside its DB subnet group, as Aurora accepts them, and
     * refuses a zone the region does not have with Aurora's capacity fault rather than the create's error.
     */
    private static List<String> requireRegionAvailabilityZones(String region, List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        List<String> zones = requested.stream().distinct().toList();
        if (!zones.stream().allMatch(zone -> Ec2Service.isModelledAvailabilityZone(region, zone))) {
            throw new AwsException("InsufficientStorageClusterCapacity",
                    "Could not find any valid AZ combination for cluster", 400);
        }
        return zones;
    }

    public void discardCreatedCluster(String region, String clusterId, boolean deletionProtection, Exception cause) {
        if (deletionProtection) {
            try {
                setDeletionProtection(region, clusterId, false);
            } catch (Exception unprotectError) {
                cause.addSuppressed(unprotectError);
            }
        }
        try {
            deleteDbCluster(clusterId, region);
        } catch (Exception deleteError) {
            cause.addSuppressed(deleteError);
        }
    }

    private DbClusterSnapshot clusterSnapshotOf(DbCluster cluster, String snapshotId, String region) {
        DbClusterSnapshot snapshot = new DbClusterSnapshot();
        snapshot.setDbClusterSnapshotIdentifier(snapshotId);
        snapshot.setDbClusterSnapshotArn(regionResolver.buildArn("rds", region, "cluster-snapshot:" + snapshotId));
        snapshot.setDbClusterIdentifier(cluster.getDbClusterIdentifier());
        snapshot.setSnapshotCreateTime(Instant.now());
        snapshot.setClusterCreateTime(cluster.getCreatedAt());
        snapshot.setEngine(cluster.getEngine());
        snapshot.setEngineIdentifier(cluster.getEngineIdentifier() != null
                ? cluster.getEngineIdentifier() : cluster.getEngine().name().toLowerCase(Locale.ROOT));
        snapshot.setEngineVersion(cluster.getEngineVersion());
        snapshot.setEngineMode(cluster.getEngineMode());
        // Aurora reports 1 GiB for a cluster snapshot: storage is not provisioned per cluster. A Multi-AZ DB cluster's
        // is its instances' storage.
        snapshot.setAllocatedStorage(cluster.getAllocatedStorage() != null ? cluster.getAllocatedStorage() : 1);
        snapshot.setStorageType(cluster.getStorageType());
        snapshot.setDbClusterInstanceClass(cluster.getDbClusterInstanceClass());
        snapshot.setStatus("available");
        snapshot.setPercentProgress(100);
        snapshot.setPort(cluster.getEndpoint() != null ? cluster.getEndpoint().port() : cluster.getProxyPort());
        snapshot.setVpcId(cluster.getVpcId());
        snapshot.setAvailabilityZones(new ArrayList<>(clusterAvailabilityZones(cluster)));
        snapshot.setMasterUsername(cluster.getMasterUsername());
        snapshot.setMasterPassword(cluster.getMasterPassword());
        snapshot.setDatabaseName(cluster.getDatabaseName());
        snapshot.setLicenseModel("postgresql-license");
        snapshot.setStorageEncrypted(cluster.isStorageEncrypted());
        snapshot.setIamDatabaseAuthenticationEnabled(cluster.isIamDatabaseAuthenticationEnabled());
        snapshot.setDbClusterResourceId(cluster.getDbClusterResourceId());
        return snapshot;
    }

    private DbClusterSnapshot copyOfClusterSnapshot(DbClusterSnapshot source, String targetId, String region) {
        DbClusterSnapshot copy = new DbClusterSnapshot();
        copy.setDbClusterSnapshotIdentifier(targetId);
        copy.setDbClusterSnapshotArn(regionResolver.buildArn("rds", region, "cluster-snapshot:" + targetId));
        copy.setDbClusterIdentifier(source.getDbClusterIdentifier());
        copy.setSnapshotCreateTime(Instant.now());
        copy.setClusterCreateTime(source.getClusterCreateTime());
        copy.setEngine(source.getEngine());
        copy.setEngineIdentifier(source.getEngineIdentifier());
        copy.setEngineVersion(source.getEngineVersion());
        copy.setEngineMode(source.getEngineMode());
        copy.setAllocatedStorage(source.getAllocatedStorage());
        copy.setStatus("available");
        copy.setPercentProgress(100);
        copy.setPort(source.getPort());
        copy.setVpcId(source.getVpcId());
        copy.setAvailabilityZones(new ArrayList<>(source.getAvailabilityZones()));
        copy.setMasterUsername(source.getMasterUsername());
        copy.setMasterPassword(source.getMasterPassword());
        copy.setDatabaseName(source.getDatabaseName());
        copy.setLicenseModel(source.getLicenseModel());
        copy.setStorageEncrypted(source.isStorageEncrypted());
        copy.setKmsKeyId(source.getKmsKeyId());
        copy.setIamDatabaseAuthenticationEnabled(source.isIamDatabaseAuthenticationEnabled());
        copy.setDbClusterResourceId(source.getDbClusterResourceId());
        copy.setStorageType(source.getStorageType());
        copy.setDbClusterInstanceClass(source.getDbClusterInstanceClass());
        return copy;
    }

    private String requireClusterSnapshotData(String region, String snapshotId) {
        return snapshotData.get(clusterSnapshotDataKey(region, snapshotId))
                .orElseThrow(() -> new AwsException("DBClusterSnapshotNotFoundFault",
                        "DB cluster snapshot data for " + snapshotId + " not found.", 404));
    }

    private DbClusterSnapshot requireClusterSnapshot(String accountId, String region, String snapshotId) {
        if (snapshotId == null || snapshotId.isBlank()) {
            throw new AwsException("InvalidParameterValue", "DBClusterSnapshotIdentifier is required.", 400);
        }
        return Optional.ofNullable(findClusterSnapshotForScope(accountId, region, snapshotId))
                .orElseThrow(() -> new AwsException("DBClusterSnapshotNotFoundFault",
                        "DBClusterSnapshot not found: " + snapshotId, 404));
    }

    private static void requireClusterSnapshotAvailable(DbClusterSnapshot snapshot, String operation) {
        if (!"available".equals(snapshot.getStatus())) {
            throw new AwsException("InvalidDBClusterSnapshotStateFault",
                    "Cannot " + operation + " DB cluster snapshot " + snapshot.getDbClusterSnapshotIdentifier()
                            + " while its status is " + snapshot.getStatus() + ".", 400);
        }
    }

    /** A cluster named by identifier or by ARN; an ARN for another account or Region names no cluster here. */
    private String clusterIdentifierFromArnOrName(String source, String region) {
        if (!AwsArnUtils.looksLikeArn(source)) {
            return source;
        }
        return clusterIdFromArn(source, region,
                () -> new AwsException("InvalidParameterValue", "Invalid DB cluster identifier: " + source, 400),
                () -> new AwsException("DBClusterNotFoundFault", "DB cluster " + source + " not found.", 404));
    }

    /**
     * The cluster identifier an RDS cluster ARN names. An ARN that does not parse or is not an RDS
     * cluster ARN raises {@code malformed}; one for another account or Region names no cluster here
     * and raises {@code elsewhere}. Each caller supplies the errors its API documents.
     */
    private String clusterIdFromArn(String source, String region, Supplier<AwsException> malformed,
                                    Supplier<AwsException> elsewhere) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(source);
        } catch (IllegalArgumentException e) {
            throw malformed.get();
        }
        String resource = arn.resource();
        if (!"rds".equals(arn.service()) || !resource.startsWith("cluster:")) {
            throw malformed.get();
        }
        if (!region.equals(arn.region()) || !currentAccountId().equals(arn.accountId())) {
            throw elsewhere.get();
        }
        return resource.substring("cluster:".length());
    }

    private String clusterSnapshotIdentifierFromArnOrName(String source, String region) {
        if (source == null || source.isBlank()) {
            throw new AwsException("InvalidParameterValue", "A DB cluster snapshot identifier is required.", 400);
        }
        if (!AwsArnUtils.looksLikeArn(source)) {
            return source;
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(source);
        } catch (IllegalArgumentException malformed) {
            throw new AwsException("InvalidParameterValue", "Invalid snapshot identifier: " + source, 400);
        }
        String resource = arn.resource();
        if (!"rds".equals(arn.service()) || !resource.startsWith("cluster-snapshot:")) {
            throw new AwsException("InvalidParameterValue", "Invalid snapshot identifier: " + source, 400);
        }
        if (!region.equals(arn.region())) {
            throw new AwsException("InvalidParameterValue",
                    "Cross-region snapshot copy is not supported: " + source, 400);
        }
        // Another account's snapshot is not this account's of the same name.
        if (!currentAccountId().equals(arn.accountId())) {
            throw new AwsException("DBClusterSnapshotNotFoundFault", "DBClusterSnapshot " + source + " not found.",
                    404);
        }
        return resource.substring("cluster-snapshot:".length());
    }

    /**
     * The DB snapshot or DB cluster snapshot {@code sourceArn} names, as an export task reads it.
     * Floci keeps PostgreSQL data in its snapshots, so a snapshot of any other engine cannot be
     * exported, and an ARN naming a live cluster rather than a snapshot is refused.
     */
    public SnapshotExportSource snapshotExportSource(String sourceArn, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(sourceArn);
        } catch (IllegalArgumentException malformed) {
            throw new AwsException("InvalidParameterValue", "Invalid SourceArn: " + sourceArn, 400);
        }
        String resource = arn.resource();
        boolean clusterSnapshot = resource.startsWith("cluster-snapshot:");
        if (!"rds".equals(arn.service()) || !(clusterSnapshot || resource.startsWith("snapshot:"))) {
            throw new AwsException("InvalidParameterValue",
                    "SourceArn must name a DB snapshot or a DB cluster snapshot: " + sourceArn, 400);
        }
        boolean ours = AwsRegions.partitionFor(effectiveRegion).equals(arn.partition())
                && effectiveRegion.equals(arn.region()) && accountId.equals(arn.accountId());
        String snapshotId = resource.substring(resource.indexOf(':') + 1);
        if (clusterSnapshot) {
            if (!ours) {
                throw new AwsException("DBClusterSnapshotNotFoundFault",
                        "DBClusterSnapshot not found: " + snapshotId, 404);
            }
            DbClusterSnapshot snapshot = requireClusterSnapshot(accountId, effectiveRegion, snapshotId);
            requireExportable(snapshot.getStatus(), snapshot.getEngine(), sourceArn);
            String sqlDump = requireClusterSnapshotData(effectiveRegion, snapshotId);
            return new SnapshotExportSource(snapshot.getDbClusterSnapshotArn(),
                    imageForEngine(snapshot.getEngine(), snapshot.getEngineVersion()),
                    snapshot.getMasterUsername(), snapshot.getMasterPassword(),
                    snapshot.getSnapshotCreateTime(), sqlDump);
        }
        DbSnapshot snapshot = scopedDbSnapshot(arn, effectiveRegion, accountId);
        requireExportable(snapshot.getStatus(), snapshot.getEngine(), sourceArn);
        String sqlDump = requireDbSnapshotData(accountId, effectiveRegion, snapshotId);
        return new SnapshotExportSource(snapshot.getDbSnapshotArn(),
                imageForEngine(snapshot.getEngine(), snapshot.getEngineVersion()),
                snapshot.getMasterUsername(), snapshot.getMasterPassword(),
                snapshot.getSnapshotCreateTime(), sqlDump);
    }

    private static void requireExportable(String status, DatabaseEngine engine, String sourceArn) {
        if (!"available".equals(status)) {
            throw new AwsException("InvalidExportSourceState",
                    "The snapshot " + sourceArn + " is not available for export.", 400);
        }
        if (engine != DatabaseEngine.POSTGRES) {
            throw new AwsException("InvalidExportSourceState",
                    "Floci exports PostgreSQL snapshots only: " + sourceArn, 400);
        }
    }

    /** Cluster snapshot dumps share the snapshot data store with instance snapshots under their own prefix. */
    private String clusterSnapshotDataKey(String region, String snapshotId) {
        return dbResourceKey(region, "cluster-snapshot:" + snapshotId);
    }

    private synchronized DbClusterSnapshot findClusterSnapshotForScope(String accountId, String region, String snapshotId) {
        String key = dbResourceKey(region, snapshotId);
        Predicate<DbClusterSnapshot> owner = snapshot -> hasRdsResourceIdentity(
                snapshot.getDbClusterSnapshotArn(), accountId, region, "cluster-snapshot", snapshotId);
        if (clusterSnapshots instanceof AccountAwareStorageBackend<DbClusterSnapshot> aware) {
            return aware.getForAccount(accountId, key).filter(owner).orElse(null);
        }
        return clusterSnapshots.get(key).filter(owner).orElse(null);
    }

    private void putClusterSnapshotForScope(String accountId, String region, String snapshotId, DbClusterSnapshot snapshot) {
        String key = dbResourceKey(region, snapshotId);
        if (clusterSnapshots instanceof AccountAwareStorageBackend<DbClusterSnapshot> aware) {
            aware.putForAccount(accountId, key, snapshot);
        } else {
            clusterSnapshots.put(key, snapshot);
        }
    }

    private void deleteClusterSnapshotForScope(String accountId, String region, String snapshotId) {
        String key = dbResourceKey(region, snapshotId);
        if (clusterSnapshots instanceof AccountAwareStorageBackend<DbClusterSnapshot> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            clusterSnapshots.delete(key);
        }
    }

    /** Stored tags are read by exact ARN, without resource creation or legacy-record migration. */
    public Map<String, String> storedTags(String resourceArn) {
        if (!AwsArnUtils.isArnFor(resourceArn, "rds")) {
            return Map.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        if (!regionResolver.inRegionPartition(arn)
                || arn.resource().indexOf(':') < 0) {
            return Map.of();
        }
        TagHandle handle = resolveTagHandle(resourceArn, arn.region(), true);
        return handle == null ? Map.of() : new LinkedHashMap<>(handle.tags());
    }

    /**
     * The identifiers of the DB instances in the stored cluster {@code clusterArn} names, as its
     * {@code DBClusterMembers} give them, read by exact ARN without creating or migrating a record; none for another
     * resource or a cluster not stored. The members are read under the cluster's monitor, which a member's creation
     * holds while it adds itself.
     */
    public List<String> storedClusterMembers(String clusterArn) {
        if (!AwsArnUtils.isArnFor(clusterArn, "rds", "cluster")) {
            return List.of();
        }
        Optional<DbCluster> stored = storedCluster(clusterArn);
        if (stored.isEmpty()) {
            return List.of();
        }
        DbCluster cluster = stored.get();
        synchronized (cluster) {
            return List.copyOf(cluster.getDbClusterMembers());
        }
    }

    /** The DB cluster {@code clusterArn} names, read by exact ARN without creating or migrating a record. */
    public Optional<DbCluster> storedCluster(String clusterArn) {
        return readTagResource(clusters, clusterArn, AwsArnUtils.parse(clusterArn).resourceId(),
                DbCluster::getDbClusterArn);
    }

    /** The DB instance {@code instanceArn} names, read by exact ARN without creating or migrating a record. */
    public Optional<DbInstance> storedInstance(String instanceArn) {
        return readTagResource(instances, instanceArn, AwsArnUtils.parse(instanceArn).resourceId(),
                DbInstance::getDbInstanceArn);
    }

    /** The DB cluster snapshot {@code snapshotArn} names, read by exact ARN without creating or migrating a record. */
    public Optional<DbClusterSnapshot> storedClusterSnapshot(String snapshotArn) {
        return readTagResource(clusterSnapshots, snapshotArn, AwsArnUtils.parse(snapshotArn).resourceId(),
                DbClusterSnapshot::getDbClusterSnapshotArn);
    }

    /**
     * The blue/green deployment {@code deploymentArn} names, read by exact ARN without creating or migrating a record.
     */
    public Optional<BlueGreenDeployment> storedBlueGreenDeployment(String deploymentArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(deploymentArn);
        return readTagResource(blueGreenDeployments, deploymentArn, arn.resourceId(),
                BlueGreenDeployment::getBlueGreenDeploymentArn, blueGreenDeploymentKey(arn.region(), arn.resourceId()));
    }

    /** The DB snapshot {@code snapshotArn} names, read by exact ARN without creating or migrating a record. */
    public Optional<DbSnapshot> storedSnapshot(String snapshotArn) {
        return readTagResource(snapshots, snapshotArn, AwsArnUtils.parse(snapshotArn).resourceId(),
                DbSnapshot::getDbSnapshotArn);
    }

    /**
     * The automated backup {@code backupsArn} names, in the caller's account and the ARN's Region, as
     * DescribeDBInstanceAutomatedBackups lists it: a live instance's own, or one retained or replicated. Read as
     * stored, without creating, migrating or changing a record. Empty for none, and for an ARN of another account.
     */
    public synchronized Optional<DbInstanceAutomatedBackup> storedInstanceAutomatedBackup(String backupsArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(backupsArn);
        if (!currentAccountId().equals(arn.accountId())) {
            return Optional.empty();
        }
        List<DbInstanceAutomatedBackup> named = instanceBackupsIn(effectiveRegion(arn.region())).stream()
                .filter(backup -> backupsArn.equals(backup.getDbInstanceAutomatedBackupsArn()))
                .toList();
        if (named.size() > 1) {
            throw new IllegalStateException("More than one automated backup holds the ARN " + backupsArn);
        }
        return named.stream().findAny();
    }

    /**
     * The DB instance the automated backup {@code backupsArn} names was kept of, in the caller's account, as a
     * point-in-time restore from it reads it ({@link #resolvePointInTimeSource}): a live instance's own backup, or one
     * retained, as the backup holds it, or one replicated from another Region, whose live source the restore reads.
     * Read as stored, without creating, migrating or changing a record. Empty for none, and for a replicated backup
     * whose source is not held.
     */
    public Optional<DbInstance> storedBackupInstance(String backupsArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(backupsArn);
        if (!currentAccountId().equals(arn.accountId())) {
            return Optional.empty();
        }
        Optional<DbInstance> live = storedInRegion(instances, arn.accountId(), arn.region()).stream()
                .filter(instance -> isBlank(instance.getDbClusterIdentifier())
                        && instance.getBackupRetentionPeriod() > 0 && instance.getDbiResourceId() != null
                        && backupsArn.equals(instanceBackupArn(arn.region(), instance.getDbiResourceId())))
                .findFirst();
        if (live.isPresent()) {
            return live;
        }
        return storedInRegion(instanceAutomatedBackups, arn.accountId(), arn.region()).stream()
                .filter(backup -> backupsArn.equals(backup.getDbInstanceAutomatedBackupsArn())
                        && backup.getInstance() != null)
                .findFirst()
                .flatMap(backup -> DbInstanceAutomatedBackup.REPLICATING.equals(backup.getStatus())
                        ? storedInstance(backup.getInstance().getDbInstanceArn())
                        : Optional.of(backup.getInstance()));
    }

    /**
     * The ARN of the caller's DB instance whose DbiResourceId is {@code resourceId}, as a point-in-time restore reads
     * the source it names so ({@link #resolvePointInTimeSource}): a live instance of the Region, or the instance an
     * automated backup kept there holds, retained after its deletion or replicated from another Region. Read as
     * stored, without creating, migrating or changing a record. Empty where nothing holds it, or where more than one
     * does.
     */
    public Optional<String> storedInstanceArnByResourceId(String resourceId, String region) {
        List<ResourceIdHolder> held = resourceIdHolders(resourceId, region);
        return held.size() == 1 ? Optional.ofNullable(held.getFirst().instanceArn()) : Optional.empty();
    }

    /**
     * The ARN of the record holding what the caller's DB instance of {@code resourceId} recorded, of the one
     * {@link #storedInstanceArnByResourceId} finds: the live instance's own, or that of the automated backup kept of it
     * in the Region ({@link #storedBackupInstance}), retained after its deletion, whose instance ARN a live instance of
     * the same name may hold now, or replicated from its live source. Empty where that finds none.
     */
    public Optional<String> storedRecordArnByResourceId(String resourceId, String region) {
        List<ResourceIdHolder> held = resourceIdHolders(resourceId, region);
        return held.size() == 1 ? Optional.ofNullable(held.getFirst().recordArn()) : Optional.empty();
    }

    /**
     * What holds the caller's DB instance of {@code resourceId} in the Region: the live instance, its record its own
     * ARN, and each automated backup kept there of it, its record the backup's ARN.
     */
    private List<ResourceIdHolder> resourceIdHolders(String resourceId, String region) {
        if (isBlank(resourceId)) {
            return List.of();
        }
        String account = currentAccountId();
        String effectiveRegion = effectiveRegion(region);
        return Stream.concat(storedInRegion(instances, account, effectiveRegion).stream()
                                .filter(instance -> holdsResourceId(instance, resourceId))
                                .map(instance -> new ResourceIdHolder(instance.getDbInstanceArn(),
                                        instance.getDbInstanceArn())),
                        storedInRegion(instanceAutomatedBackups, account, effectiveRegion).stream()
                                .filter(backup -> holdsResourceId(backup.getInstance(), resourceId))
                                .map(backup -> new ResourceIdHolder(backup.getInstance().getDbInstanceArn(),
                                        backup.getDbInstanceAutomatedBackupsArn())))
                .toList();
    }

    /** A DB instance's ARN, and the ARN of the record holding what it recorded. */
    private record ResourceIdHolder(String instanceArn, String recordArn) {
    }

    /**
     * Whether {@code instance} holds {@code resourceId} as its DbiResourceId, compared as a point-in-time restore
     * compares the resource ID naming its source, whatever its case, both where the restore reads its source
     * ({@link #resolvePointInTimeSource}) and where IAM finds it ({@link #resourceIdHolders}).
     */
    private static boolean holdsResourceId(DbInstance instance, String resourceId) {
        return instance != null && resourceId.equalsIgnoreCase(instance.getDbiResourceId());
    }

    /** Finds generated identities by the names supplied in the generated request-resource table. */
    public Optional<String> findStoredArn(String type, List<String> names, String region) {
        if (names.isEmpty() || names.stream().anyMatch(name -> name == null || name.isBlank())) {
            return Optional.empty();
        }
        String account = currentAccountId();
        String effectiveRegion = effectiveRegion(region);
        Optional<String> found = switch (type) {
            case "proxy" -> names.size() == 1
                    ? readScopedResource(proxies, account, effectiveRegion, names.getFirst()).map(DbProxy::getDbProxyArn)
                    : Optional.empty();
            case "proxy-endpoint" -> names.size() == 1
                    ? readScopedResource(proxyEndpoints, account, effectiveRegion, names.getFirst())
                            .map(DbProxyEndpoint::getDbProxyEndpointArn) : Optional.empty();
            // The target group RDS holds of the proxy, the one it makes with it, or that one where the request
            // names it too.
            case "target-group" -> names.size() == 1 || names.size() == 2
                    ? readScopedResource(proxyTargetGroups, account, effectiveRegion, names.getFirst())
                            .filter(group -> names.size() == 1 || names.get(1).equals(group.getTargetGroupName()))
                            .map(DbProxyTargetGroup::getTargetGroupArn) : Optional.empty();
            // The automated backup of the DB instance or the DB cluster whose resource ID the request gives, compared
            // whatever its case, as their deletes and describes compare it.
            case "auto-backup" -> names.size() == 1
                    ? instanceBackupArnByResourceId(names.getFirst(), effectiveRegion) : Optional.empty();
            case "cluster-auto-backup" -> names.size() == 1
                    ? clusterBackupArnByResourceId(names.getFirst(), effectiveRegion) : Optional.empty();
            default -> Optional.empty();
        };
        return found.filter(value -> AwsArnUtils.isArnFor(value, "rds"))
                .filter(value -> {
                    AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
                    return account.equals(arn.accountId()) && effectiveRegion.equals(arn.region())
                            && regionResolver.partitionForRegion(effectiveRegion).equals(arn.partition());
                });
    }

    /** The ARN of the one automated backup the Region lists of the DB instance of {@code resourceId}. */
    private synchronized Optional<String> instanceBackupArnByResourceId(String resourceId, String region) {
        return onlyArn(instanceBackupsIn(region).stream()
                .filter(backup -> holdsResourceId(backup.getInstance(), resourceId))
                .map(DbInstanceAutomatedBackup::getDbInstanceAutomatedBackupsArn).toList());
    }

    /** The ARN of the one retained automated backup the Region holds of the DB cluster of {@code resourceId}. */
    private synchronized Optional<String> clusterBackupArnByResourceId(String resourceId, String region) {
        return onlyArn(clusterBackupsIn(region).stream()
                .filter(backup -> resourceId.equalsIgnoreCase(backup.getCluster().getDbClusterResourceId()))
                .map(DbClusterAutomatedBackup::getDbClusterAutomatedBackupsArn).toList());
    }

    /** The one ARN of {@code arns}; none for none, or for more than one. */
    private static Optional<String> onlyArn(List<String> arns) {
        return arns.size() == 1 ? Optional.ofNullable(arns.getFirst()) : Optional.empty();
    }

    private <T> Optional<T> readScopedResource(StorageBackend<String, T> store, String account,
                                              String region, String name) {
        return readResourceKeys(store, account, List.of(dbResourceKey(region, name), name));
    }

    private <T> Optional<T> readResourceKeys(StorageBackend<String, T> store, String account, List<String> keys) {
        for (String key : keys) {
            Optional<T> found = store instanceof AccountAwareStorageBackend<T> aware
                    ? aware.getForAccount(account, key).or(() -> aware.getLegacyForAccount(account, key))
                    : store.get(key);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    private <T> Optional<T> readTagResource(StorageBackend<String, T> store, String resourceArn,
                                           String name, Function<T, String> identity) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        return readScopedResource(store, arn.accountId(), arn.region(), name)
                .filter(value -> resourceArn.equals(identity.apply(value)));
    }

    private <T> Optional<T> readTagResource(StorageBackend<String, T> store, String resourceArn,
                                           String name, Function<T, String> identity, String key) {
        return readResourceKeys(store, AwsArnUtils.parse(resourceArn).accountId(), List.of(key, name))
                .filter(value -> resourceArn.equals(identity.apply(value)));
    }

    private <T> Optional<T> readTagResourceByArn(StorageBackend<String, T> store, String resourceArn,
                                                Function<T, String> name, Function<T, String> identity) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        return storedInRegion(store, arn.accountId(), arn.region()).stream()
                .filter(value -> resourceArn.equals(identity.apply(value)))
                .map(value -> readTagResource(store, resourceArn, name.apply(value), identity))
                .flatMap(Optional::stream).findFirst();
    }

    /**
     * What {@code store} holds of {@code account} in {@code region}, its legacy keys included, read as stored without
     * migrating a key.
     */
    private <T> List<T> storedInRegion(StorageBackend<String, T> store, String account, String region) {
        Predicate<String> inRegion = key -> key.startsWith(region + "::") || !key.contains("::");
        if (store instanceof AccountAwareStorageBackend<T> aware) {
            String prefix = account + "/";
            return aware.scanRaw(key -> key.startsWith(prefix) && inRegion.test(key.substring(prefix.length()))
                    || account.equals(defaultAccountId()) && !key.contains("/") && inRegion.test(key));
        }
        return store.scan(inRegion);
    }

    public Map<String, String> listTagsForResource(String resourceName) {
        return listTagsForResource(resourceName, resourceRegionOrDefault(resourceName));
    }

    public Map<String, String> listTagsForResource(String resourceName, String region) {
        return Map.copyOf(resolveTagHandle(resourceName, region).tags());
    }

    public void addTagsToResource(String resourceName, Map<String, String> tags) {
        addTagsToResource(resourceName, tags, resourceRegionOrDefault(resourceName));
    }

    public synchronized void addTagsToResource(
            String resourceName, Map<String, String> tags, String region) {
        TagHandle handle = resolveTagHandle(resourceName, region);
        Map<String, String> updated = new LinkedHashMap<>(handle.tags());
        updated.putAll(tags);
        handle.save().accept(updated);
    }

    public void removeTagsFromResource(String resourceName, Collection<String> tagKeys) {
        removeTagsFromResource(resourceName, tagKeys, resourceRegionOrDefault(resourceName));
    }

    public synchronized void removeTagsFromResource(
            String resourceName, Collection<String> tagKeys, String region) {
        TagHandle handle = resolveTagHandle(resourceName, region);
        Map<String, String> updated = new LinkedHashMap<>(handle.tags());
        tagKeys.forEach(updated::remove);
        handle.save().accept(updated);
    }

    /** A resolved tag target: its current tags plus a sink that persists an updated map. */
    private record TagHandle(Map<String, String> tags, Consumer<Map<String, String>> save) {}

    /**
     * Resolves tags for an RDS resource type owned outside this service. {@code tags} returns null
     * only for a missing resource on a stored-only read; otherwise it throws the resource type's
     * not-found fault.
     */
    public interface TagResourceResolver {
        String resourceType();

        Map<String, String> readTags(String resourceArn, boolean storedOnly);

        void saveTags(String resourceArn, Map<String, String> tags);
    }

    private final Instance<TagResourceResolver> cdiTagResourceResolvers;

    private TagResourceResolver findTagResourceResolver(String type) {
        if (cdiTagResourceResolvers != null) {
            for (TagResourceResolver resolver : cdiTagResourceResolvers) {
                if (type.equals(resolver.resourceType())) {
                    return resolver;
                }
            }
        }
        return null;
    }

    /**
     * Resolves a tagging ResourceName to its backing resource.
     *
     * RDS tags can be attached to many resource types (DB instances, clusters, subnet groups, ...),
     * each identified by an ARN of the form {@code arn:aws:rds:<region>:<account>:<type>:<id>}.
     * A bare resource name (no ARN) is treated as a DB instance identifier for backwards compatibility.
     */
    private TagHandle resolveTagHandle(String resourceName, String region) {
        return resolveTagHandle(resourceName, region, false);
    }

    private TagHandle resolveTagHandle(String resourceName, String region, boolean storedOnly) {
        if (resourceName == null || resourceName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "ResourceName is required.", 400);
        }

        String effectiveRegion = storedOnly ? region : effectiveRegion(region);
        String type = "db";
        String id = resourceName;
        String arnAccountId = null;
        if (AwsArnUtils.looksLikeArn(resourceName)) {
            AwsArnUtils.Arn arn;
            try {
                arn = AwsArnUtils.parse(resourceName);
                arnAccountId = arn.accountId();
            } catch (IllegalArgumentException malformed) {
                throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
            }
            if (!"rds".equals(arn.service())) {
                throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
            }
            if (!regionResolver.partitionForRegion(effectiveRegion).equals(arn.partition())) {
                throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
            }
            // A global cluster is not in a region, so its ARN names none: arn:aws:rds::<account>:global-cluster:<id>.
            boolean globalCluster = arn.region().isEmpty() && AwsArnUtils.isArnFor(resourceName, "rds", "global-cluster");
            if (!globalCluster && !effectiveRegion.equals(arn.region())) {
                throw new AwsException("InvalidParameterValue",
                        "ResourceName is not in region " + effectiveRegion + ": " + resourceName, 400);
            }
            if (!storedOnly && !Objects.equals(regionResolver.getAccountId(), arn.accountId())) {
                throw new AwsException("InvalidParameterValue",
                        "ResourceName is not in the current account: " + resourceName, 400);
            }
            String resource = arn.resource();
            int sep = resource.indexOf(':');
            if (sep < 0) {
                // Real AWS requires the resource part of an RDS ARN to be <type>:<id>.
                throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
            }
            type = resource.substring(0, sep);
            id = resource.substring(sep + 1);
        }
        // A bare (non-ARN) resource name is treated as a DB instance identifier for backwards compatibility.

        String resourceId = id;
        String targetArn = AwsArnUtils.isArn(resourceName) ? resourceName
                : regionResolver.buildArn("rds", effectiveRegion, type + ":" + resourceId);
        TagResourceResolver externalResolver = findTagResourceResolver(type);
        if (externalResolver != null) {
            Map<String, String> tags = externalResolver.readTags(targetArn, storedOnly);
            if (tags == null) {
                return null;
            }
            return new TagHandle(tags, updated -> externalResolver.saveTags(targetArn, updated));
        }
        return switch (type) {
            case "db" -> {
                DbInstance instance = readTagResource(instances, targetArn, resourceId, DbInstance::getDbInstanceArn)
                        .orElseGet(() -> storedOnly ? null : getDbInstance(resourceId, effectiveRegion));
                if (instance == null) {
                    yield null;
                }
                yield new TagHandle(instance.getTags(), updated -> {
                    instance.setTags(updated);
                    putInstanceForScope(currentAccountId(), effectiveRegion,
                            resourceId, instance);
                });
            }
            case "cluster" -> {
                DbCluster cluster = readTagResource(clusters, targetArn, resourceId, DbCluster::getDbClusterArn)
                        .orElseGet(() -> storedOnly ? null : getDbCluster(resourceId, effectiveRegion));
                if (cluster == null) {
                    yield null;
                }
                yield new TagHandle(cluster.getTags(), updated -> {
                    cluster.setTags(updated);
                    putClusterForScope(currentAccountId(), effectiveRegion,
                            resourceId, cluster);
                });
            }
            case "subgrp" -> {
                DbSubnetGroup group = readTagResource(subnetGroups, targetArn, resourceId, DbSubnetGroup::getDbSubnetGroupArn)
                        .orElseGet(() -> storedOnly ? null : subnetGroupNamedByArn(resourceId, effectiveRegion));
                if (group == null) {
                    yield null;
                }
                // A group an older build stored under a mixed-case name is renamed here, and written
                // back under its stored name so no second record outlives its deletion.
                // The group is looked up in the account its ARN names, not the caller's.
                String groupAccountId = arnAccountId != null ? arnAccountId : currentAccountId();
                // A stored-only read never migrates: it must leave the records as it found them.
                DbSubnetGroup stored = storedOnly ? null : findSubnetGroupForScope(
                        groupAccountId, effectiveRegion, group.getDbSubnetGroupName());
                DbSubnetGroup tagged = stored != null ? stored : group;
                yield new TagHandle(tagged.getTags(), updated -> {
                    tagged.setTags(updated);
                    putSubnetGroupForScope(
                            groupAccountId, effectiveRegion, tagged.getDbSubnetGroupName(), tagged);
                });
            }
            case "global-cluster" -> {
                // the account of the ARN, and the whole ARN: the stored one has no Region, and an ARN that spells one,
                // or another account, does not name this global cluster
                GlobalCluster global = findGlobalCluster(AwsArnUtils.parse(targetArn).accountId(), resourceId);
                if (global != null && !targetArn.equals(global.getGlobalClusterArn())) {
                    global = null;
                }
                GlobalCluster found = global;
                if (found == null) {
                    if (storedOnly) {
                        yield null;
                    }
                    throw new AwsException("GlobalClusterNotFoundFault",
                            "Global cluster '" + resourceId + "' not found", 404);
                }
                yield new TagHandle(found.getTags(), updated -> {
                    found.setTags(updated);
                    putGlobalCluster(AwsArnUtils.parse(targetArn).accountId(), found);
                });
            }
            case "cluster-snapshot" -> {
                DbClusterSnapshot snapshot = readTagResource(clusterSnapshots, targetArn, resourceId,
                        DbClusterSnapshot::getDbClusterSnapshotArn)
                        .orElseGet(() -> storedOnly ? null
                                : requireClusterSnapshot(currentAccountId(), effectiveRegion, resourceId));
                if (snapshot == null) {
                    yield null;
                }
                yield new TagHandle(snapshot.getTags(), updated -> {
                    snapshot.setTags(updated);
                    putClusterSnapshotForScope(currentAccountId(), effectiveRegion, resourceId, snapshot);
                });
            }
            case "snapshot" -> {
                DbSnapshot snapshot = readTagResource(snapshots, targetArn, resourceId, DbSnapshot::getDbSnapshotArn)
                        .orElseGet(() -> storedOnly ? null : Optional.ofNullable(
                        findSnapshotForScope(currentAccountId(), effectiveRegion, resourceId))
                        .orElseThrow(() -> new AwsException("DBSnapshotNotFound",
                                "DBSnapshot " + resourceId + " not found.", 404)));
                if (snapshot == null) {
                    yield null;
                }
                yield new TagHandle(snapshot.getTags(), updated -> {
                    snapshot.setTags(updated);
                    putSnapshotForScope(currentAccountId(), effectiveRegion, resourceId, snapshot);
                });
            }
            case "cluster-endpoint" -> {
                DbClusterEndpoint endpoint = readTagResource(clusterEndpoints, targetArn, resourceId,
                        DbClusterEndpoint::getDbClusterEndpointArn, clusterEndpointKey(effectiveRegion, resourceId))
                        .orElseGet(() -> storedOnly ? null : requireClusterEndpoint(effectiveRegion, resourceId));
                if (endpoint == null) {
                    yield null;
                }
                yield new TagHandle(endpoint.getTags(), updated -> {
                    endpoint.setTags(updated);
                    clusterEndpoints.put(clusterEndpointKey(effectiveRegion,
                            endpoint.getDbClusterEndpointIdentifier()), endpoint);
                });
            }
            case "es" -> {
                EventSubscription subscription = readTagResource(eventSubscriptions, targetArn, resourceId,
                        EventSubscription::getEventSubscriptionArn, eventSubscriptionKey(effectiveRegion, resourceId))
                        .orElseGet(() -> storedOnly ? null : eventSubscriptions
                        .get(eventSubscriptionKey(effectiveRegion, resourceId))
                        .orElseThrow(() -> new AwsException("SubscriptionNotFound",
                                "Subscription " + resourceId + " not found.", 404)));
                if (subscription == null) {
                    yield null;
                }
                yield new TagHandle(subscription.getTags(), updated -> {
                    subscription.setTags(updated);
                    eventSubscriptions.put(eventSubscriptionKey(effectiveRegion, resourceId), subscription);
                });
            }
            case "deployment" -> {
                BlueGreenDeployment deployment = readTagResource(blueGreenDeployments, targetArn, resourceId,
                        BlueGreenDeployment::getBlueGreenDeploymentArn, blueGreenDeploymentKey(effectiveRegion, resourceId))
                        .orElseGet(() -> storedOnly ? null : requireBlueGreenDeployment(effectiveRegion, resourceId));
                if (deployment == null) {
                    yield null;
                }
                yield new TagHandle(deployment.getTags(), updated -> {
                    deployment.setTags(updated);
                    blueGreenDeployments.put(blueGreenDeploymentKey(effectiveRegion, resourceId), deployment);
                });
            }
            case "db-proxy-endpoint" -> {
                DbProxyEndpoint endpoint = readTagResourceByArn(proxyEndpoints, targetArn,
                        DbProxyEndpoint::getDbProxyEndpointName, DbProxyEndpoint::getDbProxyEndpointArn).orElse(null);
                if (endpoint == null) {
                    if (storedOnly) {
                        yield null;
                    }
                    throw proxyEndpointNotFound(resourceId);
                }
                yield new TagHandle(endpoint.getTags(), updated -> {
                    endpoint.setTags(updated);
                    proxyEndpoints.put(proxyEndpointKey(effectiveRegion, endpoint.getDbProxyEndpointName()), endpoint);
                });
            }
            case "db-proxy" -> {
                DbProxy proxy = readTagResourceByArn(proxies, targetArn,
                        DbProxy::getDbProxyName, DbProxy::getDbProxyArn).orElse(null);
                if (proxy == null) {
                    if (storedOnly) {
                        yield null;
                    }
                    throw new AwsException("DBProxyNotFoundFault", "DB proxy " + resourceId + " not found.", 404);
                }
                DbProxy resolvedProxy = proxy;
                yield new TagHandle(proxy.getTags(), updated -> {
                    DbProxy updatedProxy = copyDbProxy(resolvedProxy);
                    updatedProxy.setTags(updated);
                    proxies.put(dbProxyKey(effectiveRegion, resolvedProxy.getDbProxyName()), updatedProxy);
                });
            }
            case "pg" -> {
                DbParameterGroup group = readTagResource(parameterGroups, targetArn, resourceId,
                        DbParameterGroup::getDbParameterGroupArn)
                        .orElseGet(() -> storedOnly ? null : getStoredDbParameterGroup(resourceId, effectiveRegion));
                if (group == null) {
                    yield null;
                }
                yield new TagHandle(group.getTags(), updated -> {
                    group.setTags(updated);
                    putParameterGroupForRegion(resourceId, effectiveRegion, group);
                });
            }
            case "cluster-pg" -> {
                DbClusterParameterGroup group = readTagResource(clusterParameterGroups, targetArn, resourceId,
                        DbClusterParameterGroup::getDbClusterParameterGroupArn)
                        .orElseGet(() -> storedOnly ? null : getDbClusterParameterGroup(resourceId, effectiveRegion));
                if (group == null) {
                    yield null;
                }
                yield new TagHandle(group.getTags(), updated -> {
                    group.setTags(updated);
                    putClusterParameterGroupForRegion(resourceId, effectiveRegion, group);
                });
            }
            case "og" -> {
                if (!storedOnly && managedOptionGroup(resourceId) != null) {
                    throw new AwsException("InvalidOptionGroupStateFault",
                            "The default option group " + resourceId + " cannot be tagged.", 400);
                }
                OptionGroup group = readTagResource(optionGroups, targetArn, resourceId, OptionGroup::getOptionGroupArn)
                        .orElseGet(() -> storedOnly ? null : getOptionGroup(resourceId, effectiveRegion));
                if (group == null) {
                    yield null;
                }
                yield new TagHandle(group.getTags(), updated -> {
                    group.setTags(updated);
                    putOptionGroupForRegion(resourceId, effectiveRegion, group);
                });
            }
            case "target-group" -> {
                DbProxyTargetGroup targetGroup = readTagResourceByArn(proxyTargetGroups, targetArn,
                        DbProxyTargetGroup::getDbProxyName, DbProxyTargetGroup::getTargetGroupArn).orElse(null);
                if (targetGroup == null) {
                    if (storedOnly) {
                        yield null;
                    }
                    throw new AwsException("DBProxyTargetGroupNotFoundFault", "DB proxy target group " + resourceId + " not found.", 404);
                }
                DbProxyTargetGroup resolvedTargetGroup = targetGroup;
                yield new TagHandle(targetGroup.getTags(), updated -> {
                    DbProxyTargetGroup updatedTargetGroup = copyProxyTargetGroup(resolvedTargetGroup);
                    updatedTargetGroup.setTags(updated);
                    putTargetGroupForAccount(currentAccountId(),
                            dbProxyKey(effectiveRegion, resolvedTargetGroup.getDbProxyName()),
                            updatedTargetGroup);
                });
            }
            // Valid RDS resource types Floci does not model yet (snapshot, ri, es, secgrp, ...):
            // taggable on real AWS, so the message states the Floci limitation rather than AWS
            // semantics.
            default -> {
                if (storedOnly) {
                    yield null;
                }
                throw new AwsException("InvalidParameterValue",
                        "Tagging for resource type '" + type + "' is not yet implemented by Floci: " + resourceName, 400);
            }
        };
    }

    private String resourceRegionOrDefault(String resourceName) {
        return AwsArnUtils.isArn(resourceName)
                ? regionResolver.regionOf(resourceName) : regionResolver.getDefaultRegion();
    }

    /**
     * Marks the master user secrets of persisted instances as owned by RDS. An instance stored
     * before floci tracked ownership refers to a secret that would otherwise read as an ordinary
     * one, and so would refuse the Lambda-free rotation these secrets are rotated with. RDS state
     * is what makes the secret managed, so the instance is what this reads — never the name.
     *
     * <p>Runs from {@link #restorePersistedRuntime()} rather than from its own {@code StartupEvent}
     * observer: the lifecycle calls that after {@code storageFactory.loadAll()}, whereas two
     * observers of the same event have no ordering between them, and a reload would discard these
     * writes before they were flushed.
     */
    void backfillManagedSecretOwnership() {
        if (secretsManagerService == null) {
            return;
        }
        // Reading persisted state must not be able to stop the emulator from starting.
        try {
            for (DbInstance instance : allInstances()) {
                String secretArn = instance.getMasterUserSecretArn();
                if (secretArn == null) {
                    continue;
                }
                try {
                    // The secret's ARN names its own account and region, neither of which a
                    // startup backfill has a request context to infer.
                    secretsManagerService.markOwnedByService(secretArn, MANAGED_SECRET_OWNING_SERVICE);
                    backfillManagedSecretKey(instance, regionResolver.regionOf(instance.getDbInstanceArn()));
                } catch (RuntimeException e) {
                    LOG.debugv(e, "Could not mark master user secret {0} as service-managed", secretArn);
                }
            }
            for (DbCluster cluster : allClusters()) {
                String secretArn = cluster.getMasterUserSecretArn();
                if (secretArn == null) {
                    continue;
                }
                try {
                    secretsManagerService.markOwnedByService(secretArn, MANAGED_SECRET_OWNING_SERVICE);
                    backfillManagedSecretKey(cluster, regionResolver.regionOf(cluster.getDbClusterArn()));
                } catch (RuntimeException e) {
                    LOG.debugv(e, "Could not mark master user secret {0} as service-managed", secretArn);
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Skipped the master user secret ownership backfill");
        }
    }

    /**
     * Gives an instance persisted before {@code engineIdentifier} existed the engine name AWS would
     * report, and only when that name is known for certain: a cluster member takes its cluster's
     * stored name (an Aurora member is aurora-postgresql, which the enum alone cannot say); a
     * standalone instance takes the enum's, since a standalone RDS instance is never Aurora. A
     * member whose cluster predates the field too is left unset rather than written down as the
     * enum — a persisted guess would outlive the code that could later tell.
     */
    void backfillInstanceEngineIdentifiers() {
        try {
            for (DbInstance instance : allInstances()) {
                if (instance.getEngineIdentifier() != null && !instance.getEngineIdentifier().isBlank()) {
                    continue;
                }
                String accountId = accountIdFromArn(instance.getDbInstanceArn());
                String region = regionResolver.regionOf(instance.getDbInstanceArn());
                String engineIdentifier;
                String clusterId = instance.getDbClusterIdentifier();
                if (clusterId != null && !clusterId.isBlank()) {
                    DbCluster cluster = findClusterForScope(accountId, region, clusterId);
                    if (cluster == null || cluster.getEngineIdentifier() == null
                            || cluster.getEngineIdentifier().isBlank()) {
                        LOG.debugv("Instance {0} keeps no engine name: its cluster {1} has none stored",
                                instance.getDbInstanceIdentifier(), clusterId);
                        continue;
                    }
                    engineIdentifier = cluster.getEngineIdentifier().toLowerCase();
                } else if (instance.getEngine() != null) {
                    engineIdentifier = instance.getEngine().name().toLowerCase();
                } else {
                    continue;
                }
                instance.setEngineIdentifier(engineIdentifier);
                putInstanceForScope(accountId, region, instance.getDbInstanceIdentifier(), instance);
            }
        } catch (RuntimeException e) {
            // Reading persisted state must not be able to stop the emulator from starting.
            LOG.warnv(e, "Skipped the instance engine name backfill");
        }
    }

    private void backfillManagedSecretKey(DbInstance instance, String region) {
        if (instance.getMasterUserSecretArn() != null && instance.getMasterUserSecretKmsKeyId() == null) {
            String keyId = recoverManagedSecretKey(instance.getMasterUserSecretArn(), region);
            if (keyId != null) {
                instance.setMasterUserSecretKmsKeyId(keyId);
                putInstanceForScope(accountIdFromArn(instance.getDbInstanceArn()), region,
                        instance.getDbInstanceIdentifier(), instance);
            }
        }
    }

    private void backfillManagedSecretKey(DbCluster cluster, String region) {
        if (cluster.getMasterUserSecretArn() != null && cluster.getMasterUserSecretKmsKeyId() == null) {
            String keyId = recoverManagedSecretKey(cluster.getMasterUserSecretArn(), region);
            if (keyId != null) {
                cluster.setMasterUserSecretKmsKeyId(keyId);
                putClusterForScope(accountIdFromArn(cluster.getDbClusterArn()), region,
                        cluster.getDbClusterIdentifier(), cluster);
            }
        }
    }

    private String recoverManagedSecretKey(String secretArn, String region) {
        if (secretsManagerService == null || kmsService == null) {
            return null;
        }
        try {
            Secret secret = secretsManagerService.describeSecret(secretArn, region);
            String keyId = secret.getKmsKeyId();
            return keyId != null ? keyId : RequestScopes.callAs(accountIdFromArn(secretArn), region,
                    () -> kmsService.describeKey("alias/aws/secretsmanager", region).getArn());
        } catch (RuntimeException e) {
            // Old metadata remains readable if its secret or key is temporarily unavailable.
            LOG.debugv(e, "Could not recover the managed key for secret {0}", secretArn);
            return null;
        }
    }

    private String resolveManagedSecretKmsKeyId(String kmsKeyId, String region) {
        if (secretsManagerService == null) {
            throw new AwsException("InvalidParameterCombination",
                    "ManageMasterUserPassword requires Secrets Manager support.", 400);
        }
        return kmsKeyId != null ? kmsKeyId
                : kmsService.describeKey("alias/aws/secretsmanager", region).getArn();
    }

    private void attachManagedMasterUserSecret(DbInstance instance, String region, String kmsKeyId,
                                               String effectiveKmsKeyId) {
        if (secretsManagerService == null) {
            throw new AwsException("InvalidParameterCombination",
                    "ManageMasterUserPassword requires Secrets Manager support.", 400);
        }
        String secretName = "rds!" + instance.getDbiResourceId();
        // RDS owns the secret it manages: it rotates the master password itself, so the secret
        // carries no rotation Lambda. AWS marks that with OwningService and these two tags.
        List<Secret.Tag> tags = List.of(
                new Secret.Tag("aws:rds:primaryDBInstanceArn", instance.getDbInstanceArn()),
                new Secret.Tag("aws:secretsmanager:owningService", MANAGED_SECRET_OWNING_SERVICE));
        instance.setManagedSecretCleanupRequired(true);
        Secret secret = secretsManagerService.createSecret(
                secretName,
                managedMasterSecretString(instance),
                null,
                "Managed RDS master user secret for " + instance.getDbInstanceIdentifier(),
                kmsKeyId,
                tags,
                MANAGED_SECRET_OWNING_SERVICE,
                region);
        instance.setMasterUserSecretArn(secret.getArn());
        instance.setMasterUserSecretStatus("active");
        instance.setMasterUserSecretKmsKeyId(effectiveKmsKeyId);
        instance.setManagedSecretCleanupRequired(false);
    }

    private String managedMasterSecretString(DbInstance instance) {
        try {
            return JSON.writeValueAsString(Map.of(
                    "username", instance.getMasterUsername(),
                    "password", instance.getMasterPassword(),
                    "engine", instance.getEngineIdentifier() != null && !instance.getEngineIdentifier().isBlank()
                            ? instance.getEngineIdentifier().toLowerCase()
                            : instance.getEngine().name().toLowerCase(),
                    "host", instance.getEndpoint().address(),
                    "port", connectablePort(instance),
                    "dbname", instance.getDbName() == null ? "" : instance.getDbName(),
                    "dbInstanceIdentifier", instance.getDbInstanceIdentifier()));
        } catch (JacksonException e) {
            throw new IllegalStateException("Unable to serialize RDS master user secret", e);
        }
    }

    private void attachManagedMasterUserSecret(DbCluster cluster, String region, String kmsKeyId,
                                               String effectiveKmsKeyId) {
        if (secretsManagerService == null) {
            throw new AwsException("InvalidParameterCombination",
                    "ManageMasterUserPassword requires Secrets Manager support.", 400);
        }
        String secretName = "rds!" + cluster.getDbClusterResourceId();
        // RDS owns the secret it manages: it rotates the master password itself, so the secret
        // carries no rotation Lambda. AWS marks that with OwningService and these two tags.
        List<Secret.Tag> tags = List.of(
                new Secret.Tag("aws:rds:primaryDBClusterArn", cluster.getDbClusterArn()),
                new Secret.Tag("aws:secretsmanager:owningService", MANAGED_SECRET_OWNING_SERVICE));
        Secret secret = secretsManagerService.createSecret(
                secretName,
                managedMasterSecretString(cluster),
                null,
                "Managed RDS master user secret for " + cluster.getDbClusterIdentifier(),
                kmsKeyId,
                tags,
                MANAGED_SECRET_OWNING_SERVICE,
                region);
        cluster.setMasterUserSecretArn(secret.getArn());
        cluster.setMasterUserSecretStatus("active");
        cluster.setMasterUserSecretKmsKeyId(effectiveKmsKeyId);
    }

    /**
     * Deletes the Secrets Manager secret RDS manages for a cluster's master user and clears the
     * reference. A missing or already-deleted secret is tolerated: the cluster is being torn down or
     * switched back to a caller-supplied password either way.
     */
    private void detachManagedMasterUserSecret(DbCluster cluster, String region) {
        String secretArn = cluster.getMasterUserSecretArn();
        if (secretArn == null || secretsManagerService == null) {
            return;
        }
        detachManagedMasterUserSecret(secretArn, region);
        cluster.setMasterUserSecretArn(null);
        cluster.setMasterUserSecretStatus(null);
        cluster.setMasterUserSecretKmsKeyId(null);
    }

    private void detachManagedMasterUserSecret(String secretArn, String region) {
        if (secretArn == null || secretsManagerService == null) {
            return;
        }
        try {
            secretsManagerService.deleteSecret(secretArn, null, true, region);
        } catch (RuntimeException e) {
            LOG.debugv(e, "Managed master user secret {0} could not be deleted", secretArn);
        }
    }

    private String matchingManagedSecretArn(String secretName, Secret.Tag ownerTag, String region) {
        try {
            Secret secret = secretsManagerService.describeSecret(secretName, region);
            if (secret != null && secretName.equals(secret.getName())
                    && MANAGED_SECRET_OWNING_SERVICE.equals(secret.getOwningService())
                    && secret.getTags() != null && secret.getTags().contains(ownerTag)) {
                return secret.getArn();
            }
        } catch (AwsException failure) {
            if (!"ResourceNotFoundException".equals(failure.getErrorCode())) {
                throw failure;
            }
        }
        return null;
    }

    private void cleanupFailedCreateManagedSecret(String secretArn, String region) {
        if (secretArn == null || secretsManagerService == null) {
            return;
        }
        try {
            secretsManagerService.deleteSecret(secretArn, null, true, region);
        } catch (AwsException failure) {
            if (!"ResourceNotFoundException".equals(failure.getErrorCode())) {
                throw failure;
            }
        }
    }

    private void cleanupFailedCreateManagedSecret(DbInstance instance, String region) {
        if (secretsManagerService == null) {
            throw new IllegalStateException("Secrets Manager is required to retry RDS managed secret cleanup");
        }
        if (instance.isManagedSecretCleanupRequired() && instance.getMasterUserSecretArn() == null) {
            instance.setMasterUserSecretArn(matchingManagedSecretArn(
                    "rds!" + instance.getDbiResourceId(),
                    new Secret.Tag("aws:rds:primaryDBInstanceArn", instance.getDbInstanceArn()), region));
        }
        if (instance.getMasterUserSecretArn() != null) {
            instance.setManagedSecretCleanupRequired(true);
            cleanupFailedCreateManagedSecret(instance.getMasterUserSecretArn(), region);
            instance.setMasterUserSecretArn(null);
        }
        instance.setManagedSecretCleanupRequired(false);
    }

    private void cleanupFailedCreateManagedSecret(DbCluster cluster, String region) {
        if (secretsManagerService == null) {
            throw new IllegalStateException("Secrets Manager is required to retry RDS managed secret cleanup");
        }
        if (cluster.isManagedSecretCleanupRequired() && cluster.getMasterUserSecretArn() == null) {
            cluster.setMasterUserSecretArn(matchingManagedSecretArn(
                    "rds!" + cluster.getDbClusterResourceId(),
                    new Secret.Tag("aws:rds:primaryDBClusterArn", cluster.getDbClusterArn()), region));
        }
        if (cluster.getMasterUserSecretArn() != null) {
            cluster.setManagedSecretCleanupRequired(true);
            cleanupFailedCreateManagedSecret(cluster.getMasterUserSecretArn(), region);
            cluster.setMasterUserSecretArn(null);
        }
        cluster.setManagedSecretCleanupRequired(false);
    }

    /**
     * Applies a new KMS key to a cluster's existing managed master user secret. AWS re-encrypts the
     * secret in place on {@code ModifyDBCluster}; silently keeping the old key would make the call
     * report a success it did not perform.
     */
    private void rekeyManagedMasterUserSecret(DbCluster cluster, String kmsKeyId, String region) {
        if (secretsManagerService == null) {
            return;
        }
        secretsManagerService.updateSecret(cluster.getMasterUserSecretArn(), null, kmsKeyId, region);
        cluster.setMasterUserSecretKmsKeyId(kmsKeyId);
    }

    private String managedMasterSecretString(DbCluster cluster) {
        return managedMasterSecretString(cluster, cluster.getMasterPassword());
    }

    private String managedMasterSecretString(DbCluster cluster, String password) {
        try {
            return JSON.writeValueAsString(Map.of(
                    "username", cluster.getMasterUsername(),
                    "password", password,
                    "engine", cluster.getEngineIdentifier() != null && !cluster.getEngineIdentifier().isBlank()
                            ? cluster.getEngineIdentifier().toLowerCase()
                            : cluster.getEngine().name().toLowerCase(),
                    "host", cluster.getEndpoint().address(),
                    "port", connectablePort(cluster),
                    "dbname", cluster.getDatabaseName() == null ? "" : cluster.getDatabaseName(),
                    "dbClusterIdentifier", cluster.getDbClusterIdentifier()));
        } catch (JacksonException e) {
            throw new IllegalStateException("Unable to serialize RDS master user secret", e);
        }
    }

    private static String generatedMasterPassword() {
        return "floci-" + UUID.randomUUID().toString().replace("-", "");
    }

    public DbInstance getDbInstance(String id) {
        return getDbInstance(id, regionResolver.getDefaultRegion());
    }

    public DbInstance getDbInstance(String id, String region) {
        String effectiveRegion = effectiveRegion(region);
        return Optional.ofNullable(findInstanceForScope(
                currentAccountId(), effectiveRegion, id))
                .orElseThrow(() ->
                new AwsException("DBInstanceNotFound",
                        "DB instance " + id + " not found.", 404));
    }

    public Collection<DbInstance> listDbInstances(String filterId) {
        return listDbInstances(filterId, regionResolver.getDefaultRegion());
    }

    public Collection<DbInstance> listDbInstances(String filterId, String region) {
        String accountId = currentAccountId();
        String effectiveRegion = effectiveRegion(region);
        Map<String, DbInstance> unique = new LinkedHashMap<>();
        for (DbInstance instance : instances.scan(k -> true)) {
            boolean matchesFilter = filterId == null || filterId.isBlank()
                    || (AwsArnUtils.isArn(filterId)
                    ? filterId.equalsIgnoreCase(instance.getDbInstanceArn())
                    : instance.getDbInstanceIdentifier().equalsIgnoreCase(filterId));
            if (matchesFilter
                    && hasRdsResourceIdentity(
                    instance.getDbInstanceArn(), accountId, effectiveRegion, "db",
                    instance.getDbInstanceIdentifier())) {
                DbInstance canonical = findInstanceForScope(
                        accountId, effectiveRegion, instance.getDbInstanceIdentifier());
                if (canonical != null) {
                    unique.put(canonical.getDbInstanceArn(), canonical);
                }
            }
        }
        return unique.values();
    }

    /**
     * Reconciles the control-plane status with the Docker runtime before a describe response.
     * AWS does not keep reporting an instance as available after its database process is gone.
     */
    public synchronized DbInstance refreshDbInstanceRuntimeHealth(DbInstance instance) {
        if (instance == null
                || config.services().rds().mock()
                || instance.getStatus() != DbInstanceStatus.AVAILABLE
                || instance.getContainerId() == null
                || instance.getContainerId().isBlank()) {
            return instance;
        }
        ContainerLiveness liveness = containerManager.probeContainer(instance.getContainerId());
        if (liveness != ContainerLiveness.NOT_RUNNING) {
            return instance;
        }

        instance.setStatus(DbInstanceStatus.FAILED);
        recordRuntimeFailureEvent(instance);
        String accountId = accountIdFromArn(instance.getDbInstanceArn());
        String region = regionResolver.regionOf(instance.getDbInstanceArn());
        putInstanceForScope(accountId, region, instance.getDbInstanceIdentifier(), instance);
        try {
            proxyManager.stopProxy(rdsResourceRelayKey(
                    instance.getDbInstanceArn(), instance.getDbInstanceIdentifier()));
        } catch (RuntimeException e) {
            // Health reconciliation must still return the failed control-plane state even when
            // closing the local relay encounters a stale or already-closed listener.
            LOG.warnv(e, "Failed to stop RDS proxy for unhealthy instance {0}",
                    instance.getDbInstanceIdentifier());
        }
        LOG.warnv("RDS instance {0} backing container is no longer running; marking it failed",
                instance.getDbInstanceIdentifier());
        return instance;
    }

    private void recordRuntimeFailureEvent(DbInstance instance) {
        String eventId = "runtime-failure:" + instance.getDbInstanceArn();
        if (events.get(eventId).isPresent()) {
            return;
        }
        events.put(eventId, new RdsEvent(
                eventId, instance.getDbInstanceIdentifier(), "db-instance",
                "DB instance backing database process is unavailable.",
                List.of("availability"), Instant.now(), instance.getDbInstanceArn()));
    }

    /**
     * The events of {@code region}: an event belongs to the region its source ARN names. An event
     * recorded without a source ARN stays visible everywhere, as before. One whose source ARN does not
     * parse or names no region belongs to the default region ({@link RegionResolver#regionOf}), not to
     * every region that asks.
     */
    public List<RdsEvent> describeEvents(String region, String sourceIdentifier, String sourceType,
                                         Instant startTime, Instant endTime, Integer durationMinutes) {
        Instant now = Instant.now();
        pruneExpiredEvents(now);
        Instant effectiveEnd = endTime != null ? endTime : now;
        Instant effectiveStart = startTime != null ? startTime
                : effectiveEnd.minusSeconds((durationMinutes != null ? durationMinutes : 60) * 60L);
        return events.scan(_ -> true).stream()
                .filter(event -> region == null || event.sourceArn() == null
                        || region.equals(regionResolver.regionOf(event.sourceArn())))
                .filter(event -> sourceIdentifier == null || sourceIdentifier.equals(event.sourceIdentifier()))
                .filter(event -> sourceType == null || sourceType.equals(event.sourceType()))
                .filter(event -> !event.date().isBefore(effectiveStart) && !event.date().isAfter(effectiveEnd))
                .sorted(Comparator.comparing(RdsEvent::date))
                .toList();
    }

    private void pruneExpiredEvents(Instant now) {
        Instant cutoff = now.minus(EVENT_RETENTION);
        for (String eventId : new ArrayList<>(events.keys())) {
            RdsEvent event = events.get(eventId).orElse(null);
            if (event != null && event.date() != null && event.date().isBefore(cutoff)) {
                events.delete(eventId);
            }
        }
    }

    public Collection<DbInstance> listDbInstancesByDbiResourceIds(Collection<String> resourceIds) {
        return listDbInstancesByDbiResourceIds(resourceIds, regionResolver.getDefaultRegion());
    }

    public Collection<DbInstance> listDbInstancesByDbiResourceIds(
            Collection<String> resourceIds, String region) {
        if (resourceIds == null || resourceIds.isEmpty()) {
            return listDbInstances(null, region);
        }
        return listDbInstances(null, region).stream()
                .filter(instance -> resourceIds.contains(instance.getDbiResourceId()))
                .toList();
    }

    public DbInstance modifyDbInstance(String id, String newPassword, Boolean iamEnabled,
                                       String dbSubnetGroupName) {
        return modifyDbInstance(id, newPassword, iamEnabled, dbSubnetGroupName, null);
    }

    public DbInstance modifyDbInstance(String id, String newPassword, Boolean iamEnabled,
                                       String dbSubnetGroupName, List<String> vpcSecurityGroupIds) {
        return modifyDbInstance(id, newPassword, iamEnabled, dbSubnetGroupName,
                vpcSecurityGroupIds, regionResolver.getDefaultRegion());
    }

    public DbInstance modifyDbInstance(
            String id, String newPassword, Boolean iamEnabled,
            String dbSubnetGroupName, List<String> vpcSecurityGroupIds, String region) {
        return modifyDbInstance(id, newPassword, iamEnabled, dbSubnetGroupName,
                vpcSecurityGroupIds, null, region, null);
    }

    public DbInstance modifyDbInstance(
            String id, String newPassword, Boolean iamEnabled,
            String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
            String optionGroupName, String region) {
        return modifyDbInstance(id, newPassword, iamEnabled, dbSubnetGroupName,
                vpcSecurityGroupIds, optionGroupName, region, null);
    }

    public DbInstance modifyDbInstance(
            String id, String newPassword, Boolean iamEnabled,
            String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
            String optionGroupName, String region, Boolean autoMinorVersionUpgrade) {
        return modifyDbInstance(id, newPassword, iamEnabled, dbSubnetGroupName,
                vpcSecurityGroupIds, optionGroupName, region, autoMinorVersionUpgrade,
                DbInstanceSettings.unchanged(), null);
    }

    public DbInstance modifyDbInstance(
            String id, String newPassword, Boolean iamEnabled,
            String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
            String optionGroupName, String region, Boolean autoMinorVersionUpgrade,
            DbInstanceSettings settings) {
        return modifyDbInstance(id, newPassword, iamEnabled, dbSubnetGroupName,
                vpcSecurityGroupIds, optionGroupName, region, autoMinorVersionUpgrade,
                settings, null);
    }

    public DbInstance modifyDbInstance(
            String id, String newPassword, Boolean iamEnabled,
            String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
            String optionGroupName, String region, Boolean autoMinorVersionUpgrade,
            DbInstanceSettings settings, Boolean publiclyAccessible) {
        return modifyDbInstance(id, newPassword, iamEnabled, dbSubnetGroupName,
                vpcSecurityGroupIds, optionGroupName, region, autoMinorVersionUpgrade,
                settings, publiclyAccessible, DbInstanceScalingChanges.unchanged());
    }

    // synchronized like the tag and delete paths: an unguarded read-modify-write here could
    // write an instance back after deleteDbInstance removed it
    public DbInstance modifyDbInstance(
            String id, String newPassword, Boolean iamEnabled,
            String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
            String optionGroupName, String region, Boolean autoMinorVersionUpgrade,
            DbInstanceSettings settings, Boolean publiclyAccessible,
            DbInstanceScalingChanges scaling) {
        return modifyDbInstance(id, newPassword, iamEnabled, dbSubnetGroupName,
                vpcSecurityGroupIds, optionGroupName, region, autoMinorVersionUpgrade,
                settings, publiclyAccessible, scaling, null);
    }

    public DbInstance modifyDbInstance(
            String id, String newPassword, Boolean iamEnabled,
            String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
            String optionGroupName, String region, Boolean autoMinorVersionUpgrade,
            DbInstanceSettings settings, Boolean publiclyAccessible,
            DbInstanceScalingChanges scaling, Boolean deletionProtection) {
        return modifyDbInstance(id, newPassword, iamEnabled, dbSubnetGroupName,
                vpcSecurityGroupIds, optionGroupName, region, autoMinorVersionUpgrade,
                settings, publiclyAccessible, scaling, deletionProtection, null);
    }

    /**
     * Like AWS, a new {@code dbParameterGroupName} is recorded at once and the engine runs with
     * it from its next start, such as a reboot.
     */
    public DbInstance modifyDbInstance(
            String id, String newPassword, Boolean iamEnabled,
            String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
            String optionGroupName, String region, Boolean autoMinorVersionUpgrade,
            DbInstanceSettings settings, Boolean publiclyAccessible,
            DbInstanceScalingChanges scaling, Boolean deletionProtection,
            String dbParameterGroupName) {
        return withInstancePublication(id, region, () -> doModifyDbInstance(
                id, newPassword, iamEnabled, dbSubnetGroupName, vpcSecurityGroupIds,
                optionGroupName, region, autoMinorVersionUpgrade,
                settings, publiclyAccessible, scaling, deletionProtection, dbParameterGroupName));
    }

    private synchronized DbInstance doModifyDbInstance(
            String id, String newPassword, Boolean iamEnabled,
            String dbSubnetGroupName, List<String> vpcSecurityGroupIds,
            String optionGroupName, String region, Boolean autoMinorVersionUpgrade,
            DbInstanceSettings settings, Boolean publiclyAccessible,
            DbInstanceScalingChanges scaling, Boolean deletionProtection,
            String dbParameterGroupName) {
        validateInstanceSettings(settings);
        String effectiveRegion = effectiveRegion(region);
        DbInstance instance = getDbInstance(id, effectiveRegion);
        DbInstanceStatus status = instance.getStatus();
        if (status == DbInstanceStatus.CREATING) {
            throw new AwsException("InvalidDBInstanceState", "Database instance is not in available state.", 400);
        }
        if (status == DbInstanceStatus.DELETING || isStoppedOrInTransit(status)) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + id + " is in state " + status.name().toLowerCase(Locale.ROOT)
                            + " and cannot be modified.", 400);
        }
        // Resolved before the first setter runs, since the checks it carries read the instance's
        // current size and engine version: a refusal here must leave the whole request unapplied.
        DbInstanceScalingChanges resolvedScaling = scaling.resolveFor(instance);
        if (instance.getEngine() == DatabaseEngine.POSTGRES) {
            if (isClusterMember(instance) && settings.databaseInsightsMode() != null) {
                validateMemberInsights(settings, instance, getDbCluster(instance.getDbClusterIdentifier(), effectiveRegion));
            } else if (!isClusterMember(instance) && !isAuroraEngine(engineName(instance))) {
                validateInstanceInsights(settings, PerformanceInsightsSettings.forInstance(instance));
            }
        }
        String previousEngineVersion = instance.getEngineVersion();
        boolean restartForUpgrade = requiresMinorEngineRestart(instance, resolvedScaling.engineVersion());
        DbInstanceSettings effective = withEffectiveWindows(settings, instance)
                .withPerformanceInsightsKmsKeyId(resolvePerformanceInsightsKeyArn(settings, instance, effectiveRegion));
        if (isBlank(instance.getDbClusterIdentifier()) && !isAuroraEngine(engineName(instance))) {
            effective.validateStorageType();
            effective.validateStorageMembers(instance.getStorageType());
        } else {
            effective = effective.withStorageType(null);
        }
        validateAutoscalingMinimum(instance, effective.maxAllocatedStorage());
        if (!isBlank(settings.caCertificateIdentifier())) {
            effective = effective.withCaCertificateIdentifier(
                    resolveCaCertificate(settings.caCertificateIdentifier(), effectiveRegion));
        }
        boolean changesParameterGroup = dbParameterGroupName != null && !dbParameterGroupName.isBlank();
        if (changesParameterGroup) {
            // a request that moves the engine to a new version names a group of that version's family
            validateInstanceParameterGroup(dbParameterGroupName, engineName(instance),
                    isBlank(resolvedScaling.engineVersion()) ? instance.getEngineVersion()
                            : resolvedScaling.engineVersion(), effectiveRegion);
        }
        // A new subnet group can move the instance to another VPC, so the groups are checked against that VPC.
        DbSubnetGroup newSubnetGroup = isBlank(dbSubnetGroupName)
                ? null : getDbSubnetGroup(dbSubnetGroupName, effectiveRegion);
        if (newSubnetGroup != null && !isClusterMember(instance)) {
            Collection<String> zones = newSubnetGroup.getSubnetAvailabilityZones().values();
            if (!zones.contains(instance.getAvailabilityZone())
                    || (instance.isMultiAz() && zones.stream().filter(Objects::nonNull).distinct().count() < 2)) {
                throw new AwsException("InvalidVPCNetworkStateFault",
                        "DB subnet group " + dbSubnetGroupName
                                + " must cover the primary Availability Zone and, for Multi-AZ, a secondary zone.", 400);
            }
        }
        String vpcIdAfter = newSubnetGroup != null ? newSubnetGroup.getVpcId() : instance.getVpcId();
        RdsSecurityGroups.requireInVpc(ec2Service, effectiveRegion, vpcSecurityGroupIds, vpcIdAfter);
        // The old VPC's groups cannot follow the instance to another one, so it gets the groups the request
        // names or that VPC's default group. Null keeps the groups it has.
        List<String> securityGroupIdsAfter = !Objects.equals(vpcIdAfter, instance.getVpcId())
                ? RdsSecurityGroups.orVpcDefault(ec2Service, effectiveRegion, vpcSecurityGroupIds, vpcIdAfter)
                : vpcSecurityGroupIds == null || vpcSecurityGroupIds.isEmpty() ? null : vpcSecurityGroupIds;
        instance.setStatus(DbInstanceStatus.AVAILABLE);
        if (changesParameterGroup) {
            instance.setParameterGroupName(dbParameterGroupName);
        } else if (!isBlank(resolvedScaling.engineVersion())
                && isDefaultParameterGroupName(instance.getParameterGroupName())) {
            // an instance on a default group follows it to the default of the version the request names
            instance.setParameterGroupName(null);
        }
        if (optionGroupName != null && !optionGroupName.isBlank()) {
            validateInstanceOptionGroup(optionGroupName,
                    instance.getEngine() == null ? null : instance.getEngine().name().toLowerCase(),
                    instance.getEngineVersion(), effectiveRegion);
            instance.setOptionGroupName(optionGroupName);
        }
        boolean passwordRotated = false;
        boolean clusterMember = instance.getDbClusterIdentifier() != null
                && !instance.getDbClusterIdentifier().isBlank();
        // Aurora member master credentials are owned and changed by the cluster.
        if (!clusterMember && newPassword != null && !newPassword.isBlank()) {
            String oldPassword = instance.getMasterPassword();
            boolean backendRunning = !config.services().rds().mock()
                    && instance.getDbClusterIdentifier() == null && instance.getContainerId() != null;
            passwordRotated = backendRunning && !newPassword.equals(oldPassword);
            // Propagate the rotation into the running backend DB before overwriting the stored
            // password — this is the last moment the old credential (which the backend still
            // holds) is known. Without it every later connection fails: the proxy dials the
            // backend with the rotated password against a database still holding the original.
            if (passwordRotated) {
                containerManager.rotateMasterPassword(
                        instance.getDockerVolumeName(), instance.getContainerId(),
                        instance.getEngine(), instance.getMasterUsername(), oldPassword, newPassword);
            }
            instance.setMasterPassword(newPassword);
        }
        boolean iamChanged = iamEnabled != null
                && iamEnabled != instance.isIamDatabaseAuthenticationEnabled();
        if (iamEnabled != null) {
            instance.setIamDatabaseAuthenticationEnabled(iamEnabled);
        }
        if (newSubnetGroup != null) {
            instance.setDbSubnetGroupName(newSubnetGroup.getDbSubnetGroupName());
            instance.setVpcId(newSubnetGroup.getVpcId());
            instance.setSubnetAvailabilityZones(newSubnetGroup.getSubnetAvailabilityZones());
        }
        if (securityGroupIdsAfter != null) {
            instance.setVpcSecurityGroupIds(securityGroupIdsAfter);
        }
        if (autoMinorVersionUpgrade != null) {
            instance.setAutoMinorVersionUpgrade(autoMinorVersionUpgrade);
        }
        effective.applyTo(instance);
        if (restartForUpgrade) {
            instance.setStatus(DbInstanceStatus.MODIFYING);
        }
        resolvedScaling.applyTo(instance);
        if (publiclyAccessible != null) {
            instance.setPubliclyAccessible(publiclyAccessible);
        }
        if (deletionProtection != null) {
            instance.setDeletionProtection(deletionProtection);
        }
        putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);

        // The running auth proxy holds a password snapshot from start time, so swap it in place
        // (a stop/start here races the listener rebind while relay connections are still open,
        // and would drop live connections rotation shouldn't touch).
        if (passwordRotated) {
            proxyManager.updateMasterPassword(
                    rdsResourceRelayKey(instance.getDbInstanceArn(), id), instance.getMasterPassword());
        }
        if (iamChanged) {
            proxyManager.updateIamEnabled(
                    rdsResourceRelayKey(instance.getDbInstanceArn(), id), iamEnabled);
        }

        if (newSubnetGroup != null && !clusterMember && endpointAddresses != null
                && RdsEndpointAddresses.inVpc(instance)) {
            moveEndpointInVpc(instance, effectiveRegion);
        }

        if (restartForUpgrade) {
            restartForMinorEngineUpgrade(instance, previousEngineVersion, effectiveRegion);
        }

        LOG.infov("DB instance {0} modified", id);
        return instance;
    }

    /**
     * Moves an instance's endpoint to a subnet of the DB subnet group it moved to, as the instance moves with its
     * group: a running instance is served there now ({@link #serveInVpc}), and one that is not running when it next
     * starts. A relay the move leaves that Docker does not confirm removed stays with the instance
     * ({@link DbInstance#getStaleVpcEndpointIds}), so the proxy port it forwards to is kept until it is gone.
     */
    private void moveEndpointInVpc(DbInstance instance, String region) {
        String accountId = accountIdFromArn(instance.getDbInstanceArn());
        if (hasBackend(instance.getContainerHost(), instance.getContainerPort())) {
            serveInVpc(instance);
        } else {
            String oldRelayId = instance.getVpcEndpointId();
            instance.setVpcEndpointId(RdsEndpointAddresses.newRelayId());
            instance.setVpcEndpointSubnetId(RdsEndpointAddresses.subnetFor(instance));
            instance.setVpcEndpointAddress(null);
            endpointAddresses.remember(instance, accountId, region);
            stopRelayMovedOff(instance, oldRelayId);
        }
        putInstanceForScope(accountId, region, instance.getDbInstanceIdentifier(), instance);
    }

    /**
     * Serves a running instance's endpoint in a subnet of its DB subnet group in place of the one it is served in,
     * which belongs to the group it moved off, under a new relay id: the old relay goes once the new one serves. When
     * the new subnet cannot serve it, the instance keeps the old relay, endpoint and subnet, and the next serve tries
     * again. A new relay whose start Docker left unclear stays with the instance, as the old one does when Docker
     * does not confirm it removed.
     */
    private void moveServedEndpoint(DbInstance instance, String accountId, String region, int proxyPort) {
        String oldRelayId = instance.getVpcEndpointId();
        String oldSubnetId = instance.getVpcEndpointSubnetId();
        String oldAddress = instance.getVpcEndpointAddress();
        String newRelayId = RdsEndpointAddresses.newRelayId();
        instance.setVpcEndpointId(newRelayId);
        instance.setVpcEndpointSubnetId(RdsEndpointAddresses.subnetFor(instance));
        instance.setVpcEndpointAddress(null);
        try {
            endpointAddresses.serve(instance, accountId, region, proxyPort);
        } catch (RuntimeException e) {
            instance.setVpcEndpointId(oldRelayId);
            instance.setVpcEndpointSubnetId(oldSubnetId);
            instance.setVpcEndpointAddress(oldAddress);
            if (endpointAddresses.tracks(newRelayId)) {
                instance.getStaleVpcEndpointIds().add(newRelayId);
            }
            endpointAddresses.remember(instance, accountId, region);
            LOG.warnv(e, "DB instance {0} keeps its endpoint in subnet {1}: the new subnet cannot serve it yet",
                    instance.getDbInstanceIdentifier(), oldSubnetId);
            return;
        }
        stopRelayMovedOff(instance, oldRelayId);
    }

    private void stopRelayMovedOff(DbInstance instance, String relayId) {
        try {
            endpointAddresses.stopRelay(relayId);
        } catch (RuntimeException e) {
            instance.getStaleVpcEndpointIds().add(relayId);
            LOG.warnv(e, "DB instance {0} keeps relay {1} until it can be removed",
                    instance.getDbInstanceIdentifier(), relayId);
        }
    }

    /**
     * Whether the instance's endpoint is still in a subnet of the DB subnet group it moved off: a move that could not
     * be served when it was made, which the next serve makes.
     */
    private static boolean endpointMovePending(DbInstance instance) {
        Map<String, String> subnets = instance.getSubnetAvailabilityZones();
        return !subnets.isEmpty() && !subnets.containsKey(instance.getVpcEndpointSubnetId());
    }

    private boolean requiresMinorEngineRestart(DbInstance instance, String requestedVersion) {
        if (config.services().rds().mock()
                || isBlank(requestedVersion) || requestedVersion.equals(instance.getEngineVersion())) {
            return false;
        }
        String currentVersion = instance.getEngineVersion();
        boolean imageChanges = !imageForEngine(instance.getEngine(), currentVersion)
                .equals(imageForEngine(instance.getEngine(), requestedVersion));
        if (instance.isBackendNeverStarted() && imageChanges) {
            return false;
        }
        boolean numericVersions = currentVersion != null
                && currentVersion.matches("[0-9]{1,9}(\\.[0-9]{1,9})*")
                && requestedVersion.matches("[0-9]{1,9}(\\.[0-9]{1,9})*");
        if (!isBlank(instance.getDbClusterIdentifier()) || isAuroraEngine(engineName(instance))
                || !numericVersions
                || !engineVersionFamily(instance.getEngine(), currentVersion)
                        .equals(engineVersionFamily(instance.getEngine(), requestedVersion))
                || RdsEngineCatalog.compareVersions(requestedVersion, currentVersion) <= 0
                || !imageChanges) {
            throw new AwsException("InvalidParameterCombination",
                    "Only minor engine upgrades with version-specific images are supported for "
                            + "standalone container-backed DB instances.", 400);
        }
        return true;
    }

    private static String engineVersionFamily(DatabaseEngine engine, String version) {
        String[] parts = version.split("\\.");
        if (parts.length == 1 || engine == DatabaseEngine.POSTGRES && parts[0].length() > 1) {
            return parts[0];
        }
        return parts[0] + "." + parts[1];
    }

    private void restartForMinorEngineUpgrade(DbInstance instance, String previousVersion, String region) {
        String id = instance.getDbInstanceIdentifier();
        String previousContainerId = instance.getContainerId();
        try {
            proxyManager.stopProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id));
            if (previousContainerId != null) {
                containerManager.stop(buildHandle(instance));
            }
            instance.setContainerId(null);
            instance.setContainerHost(null);
            instance.setContainerPort(0);
            startStandaloneInstanceBackend(instance, id, region);
            if (!hasBackend(instance.getContainerHost(), instance.getContainerPort())) {
                throw new AwsException("InvalidDBInstanceState",
                        "The database backend could not be started for the engine version upgrade.", 400);
            }
            instance.setStatus(DbInstanceStatus.AVAILABLE);
            putInstanceForScope(currentAccountId(), region, id, instance);
        } catch (RuntimeException | Error failure) {
            if (!hasBackend(instance.getContainerHost(), instance.getContainerPort())
                    || Objects.equals(previousContainerId, instance.getContainerId())) {
                instance.setEngineVersion(previousVersion);
            }
            instance.setStatus(DbInstanceStatus.FAILED);
            try {
                putInstanceForScope(currentAccountId(), region, id, instance);
            } catch (RuntimeException persistFailure) {
                failure.addSuppressed(persistFailure);
            }
            throw failure;
        }
    }

    /**
     * Gives a DB instance exactly the VPC security groups {@code groupIds}, as CloudFormation sets
     * them on an update and puts them back on a rollback. ModifyDBInstance keeps the groups when the
     * request names none; here an empty list leaves the instance with none, as one created without.
     */
    public synchronized DbInstance setDbInstanceVpcSecurityGroups(String region, String instanceId,
                                                                  List<String> groupIds) {
        String effectiveRegion = effectiveRegion(region);
        DbInstance instance = getDbInstance(instanceId, effectiveRegion);
        requireAvailableInstance(instance, instanceId);
        RdsSecurityGroups.requireInVpc(ec2Service, effectiveRegion, groupIds, instance.getVpcId());
        instance.setVpcSecurityGroupIds(groupIds);
        putInstanceForScope(currentAccountId(), effectiveRegion, instanceId, instance);
        LOG.infov("DB instance {0} security groups set to {1}", instanceId, groupIds);
        return RESPONSE_COPIER.convertValue(instance, DbInstance.class);
    }

    /**
     * The groups describe reports for an instance that keeps none: an Aurora member reports its
     * cluster's groups, and otherwise, or for one stored before RDS gave one, the default security
     * group of its VPC. No group when its VPC is unknown or gone.
     */
    public List<String> defaultVpcSecurityGroupIds(DbInstance instance) {
        if (!isBlank(instance.getDbClusterIdentifier())) {
            DbCluster cluster = findClusterForScope(accountIdFromArn(instance.getDbInstanceArn()),
                    regionResolver.regionOf(instance.getDbInstanceArn()), instance.getDbClusterIdentifier());
            if (cluster != null && !cluster.getVpcSecurityGroupIds().isEmpty()) {
                return List.copyOf(cluster.getVpcSecurityGroupIds());
            }
        }
        try {
            return RdsSecurityGroups.vpcDefault(ec2Service, regionResolver.regionOf(instance.getDbInstanceArn()),
                    instance.getVpcId());
        } catch (AwsException e) {
            LOG.debugv("No default security group to report for DB instance {0} in {1}: {2}",
                    instance.getDbInstanceIdentifier(), instance.getVpcId(), e.getMessage());
            return List.of();
        }
    }

    /**
     * The groups AWS's CloudFormation handler gives a standalone DB instance whose template stops
     * declaring {@code VPCSecurityGroups}: the default security group of the VPC it is in once
     * {@code dbSubnetGroupName}, when given, is its subnet group, or none when EC2 has no default group
     * for it.
     */
    public List<String> defaultVpcSecurityGroupIds(String region, String instanceId, String dbSubnetGroupName) {
        String effectiveRegion = effectiveRegion(region);
        return RdsSecurityGroups.vpcDefault(ec2Service, effectiveRegion,
                vpcIdAfter(instanceId, dbSubnetGroupName, effectiveRegion));
    }

    /**
     * Refuses {@code groupIds} as {@code ModifyDBInstance} would for instance {@code instanceId} given
     * {@code dbSubnetGroupName}, for CloudFormation, which changes the subnet group and the groups in
     * separate steps and so checks the groups before the first one.
     */
    public void requireVpcSecurityGroupsFit(String region, String instanceId, String dbSubnetGroupName,
                                            List<String> groupIds) {
        String effectiveRegion = effectiveRegion(region);
        RdsSecurityGroups.requireInVpc(ec2Service, effectiveRegion, groupIds,
                vpcIdAfter(instanceId, dbSubnetGroupName, effectiveRegion));
    }

    /** The VPC instance {@code instanceId} is in once {@code dbSubnetGroupName}, when given, is its subnet group. */
    private String vpcIdAfter(String instanceId, String dbSubnetGroupName, String effectiveRegion) {
        return isBlank(dbSubnetGroupName)
                ? getDbInstance(instanceId, effectiveRegion).getVpcId()
                : getDbSubnetGroup(dbSubnetGroupName, effectiveRegion).getVpcId();
    }

    /** As {@link #defaultVpcSecurityGroupIds(String, String, String)} for a DB cluster. */
    public List<String> defaultClusterVpcSecurityGroupIds(String region, String clusterId) {
        String effectiveRegion = effectiveRegion(region);
        return RdsSecurityGroups.vpcDefault(ec2Service, effectiveRegion,
                getDbCluster(clusterId, effectiveRegion).getVpcId());
    }

    private static void validateInstanceSettings(DbInstanceSettings settings) {
        settings.validate();
    }

    private static void validateAutoscalingMinimum(DbInstance instance, Integer maximum) {
        String clusterId = instance.getDbClusterIdentifier();
        String engine = engineName(instance);
        int allocated = instance.getAllocatedStorage();
        if (maximum == null || allocated <= 0 || maximum == allocated
                || clusterId != null && !clusterId.isBlank()
                || isAuroraEngine(engine)
                || engine != null && engine.toLowerCase(Locale.ROOT).startsWith("custom-")) {
            return;
        }
        if ((long) maximum * 10 < (long) allocated * 11) {
            throw new AwsException("InvalidParameterCombination",
                    "Invalid max storage size for " + (engine == null ? null : engine.toLowerCase(Locale.ROOT)), 400);
        }
    }

    /**
     * AWS's conditional default for {@code PubliclyAccessible} when {@code CreateDBInstance}
     * omits it: with no subnet group given, Aurora engines default to not-publicly-accessible and
     * every other engine defaults to publicly accessible; with a subnet group given, the default
     * is publicly accessible only when that group is literally named {@code default}, whatever
     * the engine.
     */
    private static boolean defaultPubliclyAccessible(String engineParam, String dbSubnetGroupName) {
        if (dbSubnetGroupName != null && !dbSubnetGroupName.isBlank()) {
            return "default".equalsIgnoreCase(dbSubnetGroupName);
        }
        return !isAuroraEngine(engineParam);
    }

    /**
     * The windows that will be in effect after the request, checked against each other the way a
     * live account checks them. On create ({@code current} null) a window given alone is paired
     * with the default, or with a window starting where the given one ends when the default would
     * overlap it — AWS picks a random window clear of the given one. On modify the counterpart is
     * the instance's.
     */
    private static DbInstanceSettings withEffectiveWindows(DbInstanceSettings settings, DbInstance current) {
        String[] windows = BackupWindows.effectiveWindows(current == null, settings.preferredBackupWindow(),
                settings.preferredMaintenanceWindow(),
                current == null ? null : current.getPreferredBackupWindow(),
                current == null ? null : current.getPreferredMaintenanceWindow());
        return settings.withWindows(windows[0], windows[1]);
    }

    /**
     * A live account takes the key as an ARN, a key id, an alias ARN or an alias name and reports
     * the key ARN on the instance; a key it cannot use is one fault whatever the reason.
     */
    private String resolveKmsKeyArn(String kmsKeyId, String region) {
        if (kmsKeyId == null || kmsKeyId.isBlank()) {
            return null;
        }
        if (kmsService == null) {
            throw new IllegalStateException("RdsService was built without a KmsService; "
                    + "a KmsKeyId cannot be resolved");
        }
        KmsKey key;
        try {
            key = kmsService.describeKey(kmsKeyId, region);
        } catch (AwsException e) {
            throw kmsKeyNotAccessible(kmsKeyId);
        }
        if (!key.isEnabled() || KmsService.isPendingDeletion(key)) {
            throw kmsKeyNotAccessible(kmsKeyId);
        }
        return key.getArn();
    }

    /**
     * The settings of a {@code CreateDBInstance} request. A standalone instance created with
     * {@code StorageEncrypted} and no {@code KmsKeyId} is encrypted with the account's default RDS key,
     * which a live account reports as the instance's {@code KmsKeyId}; the alias is resolved to the key
     * ARN with any other key. An instance in a DB cluster takes no default. Only the API request gets it:
     * a read replica follows its source and a CloudFormation instance keeps ignoring {@code KmsKeyId}.
     */
    private DbInstanceSettings withDefaultKmsKey(DbInstanceSettings settings, String dbClusterIdentifier) {
        if (!isBlank(settings.kmsKeyId()) || !Boolean.TRUE.equals(settings.storageEncrypted())
                || !isBlank(dbClusterIdentifier) || kmsService == null) {
            return settings;
        }
        return settings.withKmsKeyId(DEFAULT_RDS_KMS_KEY_ALIAS);
    }

    private static void validateMemberInsights(DbInstanceSettings request, DbInstance current, DbCluster cluster) {
        PerformanceInsightsSettings existing = effectiveMemberInsights(current, cluster);
        if (!request.databaseInsightsMode().equals(existing.mode())) {
            throw new AwsException("InvalidParameterCombination",
                    "Set DatabaseInsightsMode on the DB cluster for a member instance.", 400);
        }
        validateInstanceInsights(request, existing);
    }

    private static void validateInstanceInsights(DbInstanceSettings request, PerformanceInsightsSettings existing) {
        String mode = request.databaseInsightsMode() != null ? request.databaseInsightsMode() : existing.mode();
        boolean enabled = Objects.requireNonNullElse(request.performanceInsightsEnabled(), existing.enabled());
        int retention = Objects.requireNonNullElse(request.performanceInsightsRetentionPeriod(), existing.retentionDays());
        DbClusterMonitoringSettings.validateEffectiveMode(mode, enabled, retention);
    }

    /**
     * A live account reports the Performance Insights key as a key ARN: the key asked for, which is refused
     * like any other key it cannot use, or, once Performance Insights is turned on without one, the account's
     * default RDS key. An instance that already has a key keeps it when a request names none.
     */
    private String resolvePerformanceInsightsKeyArn(DbInstanceSettings settings, DbInstance current, String region) {
        if (!isBlank(settings.performanceInsightsKmsKeyId())) {
            return resolveKmsKeyArn(settings.performanceInsightsKmsKeyId(), region);
        }
        boolean turnedOn = Boolean.TRUE.equals(settings.performanceInsightsEnabled());
        boolean hasKey = current != null && !isBlank(current.getPerformanceInsightsKmsKeyId());
        if (!turnedOn || hasKey || kmsService == null) {
            return null;
        }
        return resolveKmsKeyArn(DEFAULT_RDS_KMS_KEY_ALIAS, region);
    }

    private static AwsException kmsKeyNotAccessible(String kmsKeyId) {
        return new AwsException("KMSKeyNotAccessibleFault", "The specified KMS key [" + kmsKeyId
                + "] does not exist, is not enabled or you do not have permissions to access it.", 400);
    }

    /**
     * The orderable classes the engine catalogue lists, narrowed by engine, version and class. The
     * version matches exactly or as a prefix ending at a dot, so {@code 8.0} still finds the MySQL
     * 8.0 rows now that the catalogue names {@code 8.0.36}.
     */
    public List<Map<String, String>> describeOrderableDbInstanceOptions(String engine,
                                                                        String engineVersion,
                                                                        String dbInstanceClass) {
        List<Map<String, String>> options = new ArrayList<>();
        for (RdsEngineCatalog.EngineVersion version : RdsEngineCatalog.VERSIONS) {
            for (String instanceClass : version.instanceClasses()) {
                options.add(Map.of("engine", version.engine(), "engineVersion", version.version(),
                        "dbInstanceClass", instanceClass));
            }
        }
        return options.stream()
                .filter(option -> engine == null || engine.isBlank() || engine.equalsIgnoreCase(option.get("engine")))
                .filter(option -> engineVersion == null || engineVersion.isBlank()
                        || RdsEngineCatalog.versionMatches(option.get("engineVersion"), engineVersion))
                .filter(option -> dbInstanceClass == null || dbInstanceClass.isBlank()
                        || dbInstanceClass.equalsIgnoreCase(option.get("dbInstanceClass")))
                .toList();
    }

    // ── Catalogue reads ───────────────────────────────────────────────────────

    // The largest allocation, in GiB, the RDS user guide gives for general purpose storage.
    private static final int MAX_STORAGE_GIB = 65_536;
    private static final int MAX_SQLSERVER_STORAGE_GIB = 16_384;

    public record EngineVersionPage(List<RdsEngineCatalog.EngineVersion> versions, String marker) {}

    /**
     * The catalogue's engine versions, narrowed by engine, version (exact, or a major version such
     * as {@code 16}), family and the documented filters. Every version is available, so
     * {@code IncludeAll} changes nothing. With {@code DefaultOnly}, each engine (or engine and major
     * version, when the request names a version) contributes its default: the flagged one, or the
     * latest of that major version.
     */
    public EngineVersionPage describeDbEngineVersions(String engine, String engineVersion, String family,
                                                      boolean defaultOnly, Map<String, List<String>> filters,
                                                      Integer maxRecords, String marker) {
        requireValidMaxRecords(maxRecords);
        List<RdsEngineCatalog.EngineVersion> matching = RdsEngineCatalog.VERSIONS.stream()
                .filter(v -> isBlank(engine) || v.engine().equalsIgnoreCase(engine))
                .filter(v -> isBlank(engineVersion) || RdsEngineCatalog.versionMatches(v.version(), engineVersion))
                .filter(v -> isBlank(family) || v.family().equalsIgnoreCase(family))
                .filter(v -> matchesFilter(filters, "engine", v.engine()))
                .filter(v -> matchesFilter(filters, "db-parameter-group-family", v.family()))
                .filter(v -> filterValues(filters, "engine-version").isEmpty()
                        || filterValues(filters, "engine-version").stream()
                                .anyMatch(w -> RdsEngineCatalog.versionMatches(v.version(), w)))
                .filter(v -> filterValues(filters, "engine-mode").isEmpty()
                        || v.engineModes().stream().anyMatch(m -> matchesFilter(filters, "engine-mode", m)))
                .filter(v -> matchesFilter(filters, "status", "available"))
                .toList();
        if (defaultOnly) {
            boolean byMajor = !isBlank(engineVersion);
            Map<String, RdsEngineCatalog.EngineVersion> defaults = new LinkedHashMap<>();
            for (RdsEngineCatalog.EngineVersion v : matching) {
                String group = byMajor ? v.engine() + "/" + v.majorVersion() : v.engine();
                RdsEngineCatalog.EngineVersion current = defaults.get(group);
                if (current == null || (!current.isDefault() && (v.isDefault()
                        || RdsEngineCatalog.compareVersions(v.version(), current.version()) > 0))) {
                    defaults.put(group, v);
                }
            }
            matching = List.copyOf(defaults.values());
        }
        OffsetPage<RdsEngineCatalog.EngineVersion> page = offsetPage(matching, maxRecords, marker);
        return new EngineVersionPage(page.items(), page.marker());
    }

    private static List<String> filterValues(Map<String, List<String>> filters, String name) {
        List<String> values = filters != null ? filters.get(name) : null;
        return values != null ? values : List.of();
    }

    /**
     * Checks a family for DescribeEngineDefaultParameters and DescribeEngineDefaultClusterParameters.
     * Floci's default parameter groups hold no parameters (DescribeDBParameters lists only values set
     * on a group), so a known family's defaults are an empty list.
     */
    public List<Map<String, String>> describeEngineDefaultParameters(String family) {
        if (isBlank(family)) {
            throw new AwsException("InvalidParameterValue", "DBParameterGroupFamily is required.", 400);
        }
        if (!RdsEngineCatalog.knowsFamily(family)) {
            throw new AwsException("InvalidParameterValue",
                    "DBParameterGroupFamily " + family + " is not supported.", 400);
        }
        return List.of();
    }

    /** What ModifyDBInstance can change about an instance's storage: its type and the sizes it can take. */
    public record StorageModification(String storageType, List<SizeRange> sizes) {}

    public record SizeRange(int from, int to) {}

    /**
     * The storage an instance can move to: its storage type and the sizes ModifyDBInstance stores as
     * asked. Storage only grows. For PostgreSQL, MySQL and MariaDB an increase under 10% is rounded
     * up to 10%, so the sizes are the current one (no change) and from 10% more up to the engine's
     * maximum; SQL Server takes any larger size. An Aurora instance has no storage of its own to
     * modify, so it has none.
     */
    public List<StorageModification> describeValidDbInstanceModifications(String id, String region) {
        String effectiveRegion = effectiveRegion(region);
        if (isBlank(id)) {
            throw new AwsException("InvalidParameterValue", "DBInstanceIdentifier is required.", 400);
        }
        DbInstance instance = getDbInstance(id, effectiveRegion);
        if (instance.getStatus() != null && instance.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + id + " is not in available state.", 400);
        }
        if (!isBlank(instance.getDbClusterIdentifier()) || isAuroraEngine(engineName(instance))) {
            return List.of();
        }
        int maximum = instance.getEngine() == DatabaseEngine.SQLSERVER ? MAX_SQLSERVER_STORAGE_GIB : MAX_STORAGE_GIB;
        int current = Math.min(instance.getAllocatedStorage(), maximum);
        int smallestIncrease = instance.getEngine() == DatabaseEngine.SQLSERVER
                ? current + 1 : Math.ceilDiv(current * 11, 10);
        List<SizeRange> sizes = smallestIncrease <= maximum
                ? List.of(new SizeRange(current, current), new SizeRange(smallestIncrease, maximum))
                : List.of(new SizeRange(current, current));
        return List.of(new StorageModification("gp2", sizes), new StorageModification("gp3", sizes),
                new StorageModification("io1", sizes), new StorageModification("io2", sizes));
    }

    // ── Stop, start and reboot ────────────────────────────────────────────────

    /** Aurora members are stopped and started through their cluster; the model lists InvalidDBClusterStateFault for both calls. */
    private static void refuseClusterMember(DbInstance instance, String id, String clusterOperation) {
        if (instance.getDbClusterIdentifier() != null && !instance.getDbClusterIdentifier().isBlank()) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB instance " + id + " is a member of DB cluster " + instance.getDbClusterIdentifier()
                            + "; use " + clusterOperation + " on the cluster.", 400);
        }
    }

    private static boolean isStoppedOrInTransit(DbInstanceStatus status) {
        return status == DbInstanceStatus.STOPPING || status == DbInstanceStatus.STOPPED
                || status == DbInstanceStatus.STARTING;
    }

    /**
     * Stops an available standalone instance: an optional snapshot first, then the proxy and
     * the container go away while the record, its endpoint and its storage volume stay, so
     * StartDBInstance brings the same database back. The response reports "stopping" and the
     * stored instance settles to "stopped", the two statuses the user guide describes.
     */
    public DbInstance stopDbInstance(String id, String snapshotId) {
        return stopDbInstance(id, snapshotId, regionResolver.getDefaultRegion());
    }

    public DbInstance stopDbInstance(String id, String snapshotId, String region) {
        try {
            synchronized (this) {
                return doStopDbInstance(id, snapshotId, region);
            }
        } finally {
            publishLifecycleEvents();
        }
    }

    private DbInstance doStopDbInstance(String id, String snapshotId, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbInstance instance = getDbInstance(id, effectiveRegion);
        refuseClusterMember(instance, id, "StopDBCluster");
        if (instance.getReadReplicaSourceDbInstanceIdentifier() != null
                || !instance.getReadReplicaDbInstanceIdentifiers().isEmpty()) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + id + " has a read replica or is a read replica and cannot be stopped.", 400);
        }
        if (instance.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + id + " is not in available state.", 400);
        }
        if (snapshotId != null && !snapshotId.isBlank()) {
            createDbSnapshot(snapshotId, id, null, effectiveRegion);
        }

        instance.setStatus(DbInstanceStatus.STOPPING);
        putInstanceForScope(accountId, effectiveRegion, id, instance);
        DbInstance response = RESPONSE_COPIER.convertValue(instance, DbInstance.class);

        if (!config.services().rds().mock()) {
            proxyManager.stopProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id));
            stopServingStoppedInVpc(instance);
            if (instance.getContainerId() != null) {
                try {
                    containerManager.stop(buildHandle(instance));
                } catch (RuntimeException | Error e) {
                    instance.setStatus(DbInstanceStatus.FAILED);
                    putInstanceForScope(accountId, effectiveRegion, id, instance);
                    throw e;
                }
            }
            // The volume stays; only the container is gone until StartDBInstance.
            instance.setContainerId(null);
            instance.setContainerHost(null);
            instance.setContainerPort(0);
        }
        instance.setStatus(DbInstanceStatus.STOPPED);
        putInstanceForScope(accountId, effectiveRegion, id, instance);
        queueLifecycleEvent(instance.getDbInstanceArn(), id, false, false);
        LOG.infov("DB instance {0} stopped", id);
        return response;
    }

    /** Starts a stopped instance on the volume it kept; the response reports "starting". */
    public DbInstance startDbInstance(String id) {
        return startDbInstance(id, regionResolver.getDefaultRegion());
    }

    public DbInstance startDbInstance(String id, String region) {
        try {
            return withInstancePublication(id, region, () -> doStartDbInstance(id, region));
        } finally {
            publishLifecycleEvents();
        }
    }

    private DbInstance doStartDbInstance(String id, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbInstance instance = getDbInstance(id, effectiveRegion);
        // A stopped cluster's members are stopped with it and only StartDBCluster brings them
        // back: started alone, a member would get a standalone container on its own volume
        // while the cluster stayed stopped.
        refuseClusterMember(instance, id, "StartDBCluster");
        if (instance.getStatus() != DbInstanceStatus.STOPPED) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + id + " is not in stopped state.", 400);
        }
        if (isDsqlReservedPort(instance.getProxyPort())) {
            int port = allocateProxyPort();
            instance.setProxyPort(port);
            instance.setEndpoint(instanceEndpoint(instance, port));
        }
        refreshManagedMasterUserSecret(instance, effectiveRegion);
        instance.setStatus(DbInstanceStatus.STARTING);
        putInstanceForScope(accountId, effectiveRegion, id, instance);
        DbInstance response = RESPONSE_COPIER.convertValue(instance, DbInstance.class);

        if (!config.services().rds().mock()) {
            startStandaloneInstanceBackend(instance, id, effectiveRegion);
        }
        instance.setStatus(DbInstanceStatus.AVAILABLE);
        putInstanceForScope(accountId, effectiveRegion, id, instance);
        queueLifecycleEvent(instance.getDbInstanceArn(), id, false, true);
        LOG.infov("DB instance {0} started", id);
        return response;
    }

    /**
     * Brings a standalone instance's container up on its existing volume and its proxy with
     * it, the way a reboot does after stopping them.
     */
    private void startStandaloneInstanceBackend(DbInstance instance, String id, String effectiveRegion) {
        if (instance.getEndpoint() == null) {
            try {
                doEnsureInstanceBackend(id, effectiveRegion);
            } catch (RuntimeException | Error e) {
                instance.setStatus(DbInstanceStatus.FAILED);
                putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);
                throw e;
            }
            return;
        }
        String storageResourceId = resolvedInstanceStorageResourceId(instance);
        String dockerVolumeName = resolvedInstanceDockerVolumeName(instance);
        RdsContainerHandle handle;
        try {
            handle = startInstanceContainer(instance);
        } catch (RuntimeException | Error e) {
            instance.setStatus(DbInstanceStatus.FAILED);
            putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);
            throw e;
        }
        instance.setContainerStorageResourceId(storageResourceId);
        instance.setDockerVolumeName(dockerVolumeName);
        instance.setContainerId(handle != null ? handle.getContainerId() : null);
        instance.setContainerHost(handle != null ? handle.getHost() : null);
        instance.setContainerPort(handle != null ? handle.getPort() : 0);
        if (hasBackend(instance.getContainerHost(), instance.getContainerPort())) {
            String effectiveMasterUser = instance.getMasterUsername() != null
                    ? instance.getMasterUsername() : "root";
            final String accountId = accountIdFromArn(instance.getDbInstanceArn());
            final String instanceRegion = regionResolver.regionOf(instance.getDbInstanceArn());
            proxyManager.startProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id),
                    instanceBackendIdentity(instance).runtimeId(),
                    instance.getEngine(),
                    instance.isIamDatabaseAuthenticationEnabled(),
                    instance.getProxyPort(), instance.getContainerHost(), instance.getContainerPort(),
                    instance.getEndpoint().address(),
                    effectiveMasterUser, instance.getMasterPassword(), instance.getDbName(),
                    (user, pw) -> validateDbPasswordForScope(accountId, instanceRegion, id, user, pw),
                    proxyBinding(instance.getEngine(), instance.getEndpoint().address(), instance.getEndpoint().port(),
                            instanceRegion, accountId, instance.getDbiResourceId()));
            try {
                serveInVpc(instance);
            } catch (RuntimeException e) {
                // Started without its endpoint, the instance would report an address nothing serves. It goes back to
                // stopped, as it was, so a later StartDBInstance tries again.
                proxyManager.stopProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id));
                if (handle != null) {
                    stopStartedBackend(handle, e);
                }
                instance.setContainerId(null);
                instance.setContainerHost(null);
                instance.setContainerPort(0);
                instance.setStatus(DbInstanceStatus.STOPPED);
                putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);
                throw e;
            }
        }
    }

    /**
     * Stops an available cluster and its members: the cluster's proxy and container go away,
     * every member's proxy with them, and all of them report "stopped" until StartDBCluster.
     */
    public DbCluster stopDbCluster(String id, String region) {
        try {
            return withClusterPublication(id, region, () -> doStopDbCluster(id, region));
        } finally {
            publishLifecycleEvents();
        }
    }

    private DbCluster doStopDbCluster(String id, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbCluster cluster = getDbCluster(id, effectiveRegion);
        if (cluster.getStatus() != null && cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + id + " is not in available state.", 400);
        }
        cluster.setStatus(DbInstanceStatus.STOPPING);
        putClusterForScope(accountId, effectiveRegion, id, cluster);
        DbCluster response = RESPONSE_COPIER.convertValue(cluster, DbCluster.class);

        boolean mock = config.services().rds().mock();
        for (String memberId : cluster.getDbClusterMembers()) {
            DbInstance member = findInstanceForScope(accountId, effectiveRegion, memberId);
            if (member == null) {
                continue;
            }
            if (!mock) {
                proxyManager.stopProxy(rdsResourceRelayKey(member.getDbInstanceArn(), memberId));
                stopServingStoppedInVpc(member);
            }
            member.setStatus(DbInstanceStatus.STOPPED);
            member.setContainerHost(null);
            member.setContainerPort(0);
            putInstanceForScope(accountId, effectiveRegion, memberId, member);
        }
        if (!mock) {
            proxyManager.stopProxy(rdsResourceRelayKey(cluster.getDbClusterArn(), id));
            if (cluster.getContainerId() != null) {
                try {
                    containerManager.stop(buildClusterHandle(cluster));
                } catch (RuntimeException | Error e) {
                    cluster.setStatus(DbInstanceStatus.FAILED);
                    putClusterForScope(accountId, effectiveRegion, id, cluster);
                    throw e;
                }
            }
            cluster.setContainerId(null);
            cluster.setContainerHost(null);
            cluster.setContainerPort(0);
        }
        cluster.setStatus(DbInstanceStatus.STOPPED);
        putClusterForScope(accountId, effectiveRegion, id, cluster);
        queueClusterLifecycleEvents(cluster, effectiveRegion, false);
        LOG.infov("DB cluster {0} stopped", id);
        return response;
    }

    /** Starts a stopped cluster and its members on the cluster's kept volume. */
    public DbCluster startDbCluster(String id, String region) {
        try {
            return withClusterPublication(id, region, () -> doStartDbCluster(id, region));
        } finally {
            publishLifecycleEvents();
        }
    }

    private DbCluster doStartDbCluster(String id, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbCluster cluster = getDbCluster(id, effectiveRegion);
        if (cluster.getStatus() != DbInstanceStatus.STOPPED) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + id + " is not in stopped state.", 400);
        }
        if (isDsqlReservedPort(cluster.getProxyPort())) {
            int port = allocateProxyPort();
            cluster.setProxyPort(port);
            setClusterEndpoints(cluster, port);
        }
        refreshManagedMasterUserSecret(cluster, effectiveRegion);
        cluster.setStatus(DbInstanceStatus.STARTING);
        putClusterForScope(accountId, effectiveRegion, id, cluster);
        DbCluster response = RESPONSE_COPIER.convertValue(cluster, DbCluster.class);

        if (!config.services().rds().mock()) {
            startClusterBackend(cluster, id, effectiveRegion);
        }
        cluster.setStatus(DbInstanceStatus.AVAILABLE);
        putClusterForScope(accountId, effectiveRegion, id, cluster);
        restoreClusterMemberBackends(cluster, effectiveRegion, true);
        queueClusterLifecycleEvents(cluster, effectiveRegion, true);
        LOG.infov("DB cluster {0} started", id);
        return response;
    }

    private void queueClusterLifecycleEvents(DbCluster cluster, String region, boolean started) {
        String accountId = accountIdFromArn(cluster.getDbClusterArn());
        DbInstanceStatus completed = started ? DbInstanceStatus.AVAILABLE : DbInstanceStatus.STOPPED;
        for (String memberId : cluster.getDbClusterMembers()) {
            DbInstance member = findInstanceForScope(accountId, region, memberId);
            if (member != null && member.getStatus() == completed) {
                queueLifecycleEvent(member.getDbInstanceArn(), memberId, false, started);
            }
        }
        queueLifecycleEvent(cluster.getDbClusterArn(), cluster.getDbClusterIdentifier(), true, started);
    }

    private void queueLifecycleEvent(String arn, String id, boolean cluster, boolean started) {
        if (eventPublisher != null) {
            eventPublisher.queue(arn, id, cluster, started);
        }
    }

    private void publishLifecycleEvents() {
        if (eventPublisher != null) {
            eventPublisher.publishQueued();
        }
    }

    /** Reboots a cluster: its container and proxies go down and come back on the same volume. */
    public DbCluster rebootDbCluster(String id, String region) {
        return withClusterPublication(id, region, () -> doRebootDbCluster(id, region));
    }

    private DbCluster doRebootDbCluster(String id, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        DbCluster cluster = getDbCluster(id, effectiveRegion);
        if (cluster.getStatus() != null && cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + id + " is not in available state.", 400);
        }
        cluster.setStatus(DbInstanceStatus.REBOOTING);
        putClusterForScope(accountId, effectiveRegion, id, cluster);
        DbCluster response = RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
        stopDbClusterRuntime(cluster, id, effectiveRegion, accountId);
        if (!config.services().rds().mock()) {
            startClusterBackend(cluster, id, effectiveRegion);
        }
        cluster.setStatus(DbInstanceStatus.AVAILABLE);
        putClusterForScope(accountId, effectiveRegion, id, cluster);
        restoreClusterMemberBackends(cluster, effectiveRegion, true);
        LOG.infov("DB cluster {0} rebooted", id);
        return response;
    }

    private void stopDbClusterRuntime(DbCluster cluster, String id, String effectiveRegion, String accountId) {
        if (config.services().rds().mock()) {
            return;
        }
        for (String memberId : cluster.getDbClusterMembers()) {
            DbInstance member = findInstanceForScope(accountId, effectiveRegion, memberId);
            if (member != null) {
                proxyManager.stopProxy(rdsResourceRelayKey(member.getDbInstanceArn(), memberId));
            }
        }
        proxyManager.stopProxy(rdsResourceRelayKey(cluster.getDbClusterArn(), id));
        if (cluster.getContainerId() != null) {
            try {
                containerManager.stop(buildClusterHandle(cluster));
            } catch (RuntimeException | Error e) {
                cluster.setStatus(DbInstanceStatus.FAILED);
                putClusterForScope(accountId, effectiveRegion, id, cluster);
                throw e;
            }
        }
        cluster.setContainerId(null);
        cluster.setContainerHost(null);
        cluster.setContainerPort(0);
    }

    /**
     * The first member of a cluster becomes its writer, whose DB parameter group is layered over
     * the cluster's group. A running engine is restarted with it when that changes the options
     * the engine runs with; one not started yet picks it up when it starts.
     */
    private void applyWriterParameterGroup(
            DbCluster cluster, String writerParameterGroupName, String effectiveRegion) {
        if (cluster.getContainerId() == null || cluster.getEndpoint() == null) {
            return;
        }
        Map<String, String> withWriter = clusterEngineParameters(cluster, writerParameterGroupName);
        if (RdsContainerManager.engineParameterOptions(cluster.getEngine(), withWriter).equals(
                RdsContainerManager.engineParameterOptions(
                        cluster.getEngine(), clusterEngineParameters(cluster, null)))) {
            return;
        }
        String id = cluster.getDbClusterIdentifier();
        String accountId = accountIdFromArn(cluster.getDbClusterArn());
        stopDbClusterRuntime(cluster, id, effectiveRegion, accountId);
        startClusterBackend(cluster, id, effectiveRegion, withWriter);
        putClusterForScope(accountId, effectiveRegion, id, cluster);
    }

    /** Brings a cluster's container up on its existing volume and its proxy with it. */
    private void startClusterBackend(DbCluster cluster, String id, String effectiveRegion) {
        startClusterBackend(cluster, id, effectiveRegion, clusterEngineParameters(cluster));
    }

    private void startClusterBackend(DbCluster cluster, String id, String effectiveRegion,
                                     Map<String, String> engineParameters) {
        if (cluster.getEndpoint() == null) {
            try {
                ensureClusterBackend(id, effectiveRegion, false);
            } catch (RuntimeException | Error e) {
                cluster.setStatus(DbInstanceStatus.FAILED);
                putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
                throw e;
            }
            return;
        }
        String image = imageForEngine(cluster.getEngine(), cluster.getEngineVersion());
        String storageResourceId = resolvedClusterStorageResourceId(cluster);
        String dockerVolumeName = resolvedClusterDockerVolumeName(cluster);
        RdsContainerHandle handle;
        try {
            handle = containerManager.tryStart(
                    cluster.getDbClusterArn(), id, storageResourceId, dockerVolumeName,
                    cluster.getEngine(), image, cluster.getMasterUsername(), cluster.getMasterPassword(),
                    cluster.getDatabaseName(), engineParameters);
        } catch (RuntimeException | Error e) {
            cluster.setStatus(DbInstanceStatus.FAILED);
            putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
            throw e;
        }
        cluster.setContainerStorageResourceId(storageResourceId);
        cluster.setDockerVolumeName(dockerVolumeName);
        cluster.setContainerId(handle != null ? handle.getContainerId() : null);
        cluster.setContainerHost(handle != null ? handle.getHost() : null);
        cluster.setContainerPort(handle != null ? handle.getPort() : 0);
        if (handle != null) {
            cluster.setBackendNeverStarted(false);
            final String accountId = accountIdFromArn(cluster.getDbClusterArn());
            final String clusterRegion = regionResolver.regionOf(cluster.getDbClusterArn());
            proxyManager.startProxy(rdsResourceRelayKey(cluster.getDbClusterArn(), id),
                    cluster.getDbClusterArn(),
                    cluster.getEngine(), cluster.isIamDatabaseAuthenticationEnabled(), cluster.getProxyPort(),
                    handle.getHost(), handle.getPort(), cluster.getEndpoint().address(),
                    cluster.getMasterUsername() != null ? cluster.getMasterUsername() : "root",
                    cluster.getMasterPassword(), cluster.getDatabaseName(),
                    (user, pw) -> validateDbClusterPasswordForScope(accountId, clusterRegion, id, user, pw),
                    proxyBinding(cluster.getEngine(), cluster.getEndpoint().address(), cluster.getEndpoint().port(),
                            clusterRegion, accountId, cluster.getDbClusterResourceId()));
            applyAutoPause(cluster);
        }
    }

    public DbInstance rebootDbInstance(String id) {
        return rebootDbInstance(id, regionResolver.getDefaultRegion());
    }

    public DbInstance rebootDbInstance(String id, String region) {
        return withInstancePublication(id, region, () -> doRebootDbInstance(id, region));
    }

    private DbInstance doRebootDbInstance(String id, String region) {
        String effectiveRegion = effectiveRegion(region);
        DbInstance instance = getDbInstance(id, effectiveRegion);

        if (instance.getStatus() == DbInstanceStatus.CREATING) {
            throw new AwsException("InvalidDBInstanceState",
                    "Can only reboot db instances with state in: available, storage-optimization, "
                            + "storage-initialization, incompatible-credentials, incompatible-parameters.  "
                            + "Instance " + id + " has state: creating.", 400);
        }
        if (instance.getStatus() == DbInstanceStatus.DELETING) {
            throw new AwsException("InvalidDBInstanceState", "DB instance " + id + " is not in available state.", 400);
        }
        instance.setStatus(DbInstanceStatus.REBOOTING);
        putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);

        boolean mock = config.services().rds().mock();
        DbCluster writtenCluster = mock ? null : availableClusterWrittenBy(instance, id, effectiveRegion);
        if (writtenCluster != null) {
            return rebootClusterWriter(instance, id, writtenCluster, effectiveRegion);
        }
        boolean startAttempted = false;
        if (!mock) {
            // Stop proxy during reboot
            proxyManager.stopProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id));

            // Restart container if it's a standalone instance
            if (instance.getDbClusterIdentifier() == null && instance.getContainerId() != null) {
                startAttempted = true;
                try {
                    containerManager.stop(buildHandle(instance));
                } catch (RuntimeException | Error e) {
                    instance.setStatus(DbInstanceStatus.FAILED);
                    try {
                        putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);
                    } catch (RuntimeException persistFailure) {
                        e.addSuppressed(persistFailure);
                    }
                    throw e;
                }
                String storageResourceId = resolvedInstanceStorageResourceId(instance);
                String dockerVolumeName = resolvedInstanceDockerVolumeName(instance);
                RdsContainerHandle handle = startInstanceContainer(instance);
                instance.setContainerStorageResourceId(storageResourceId);
                instance.setDockerVolumeName(dockerVolumeName);
                instance.setContainerId(handle != null ? handle.getContainerId() : null);
                instance.setContainerHost(handle != null ? handle.getHost() : null);
                instance.setContainerPort(handle != null ? handle.getPort() : 0);
            }
        }

        instance.setStatus(DbInstanceStatus.AVAILABLE);
        putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);

        if (!mock) {
            if (hasBackend(instance.getContainerHost(), instance.getContainerPort())) {
                String effectiveMasterUser = instance.getMasterUsername() != null
                        ? instance.getMasterUsername() : "root";
                final String accountId = accountIdFromArn(instance.getDbInstanceArn());
                final String instanceRegion = regionResolver.regionOf(instance.getDbInstanceArn());
                InstanceBackendIdentity backendIdentity = instanceBackendIdentity(instance);
                proxyManager.startProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id),
                        backendIdentity.runtimeId(),
                        instance.getEngine(),
                        instance.isIamDatabaseAuthenticationEnabled(),
                        instance.getProxyPort(), instance.getContainerHost(), instance.getContainerPort(),
                        instance.getEndpoint().address(),
                        effectiveMasterUser, instance.getMasterPassword(), instance.getDbName(),
                        (user, pw) -> validateDbPasswordForScope(
                                accountId, instanceRegion, id, user, pw),
                        proxyBinding(instance.getEngine(), instance.getEndpoint().address(),
                                instance.getEndpoint().port(), instanceRegion, accountId,
                                backendIdentity.dbUserResourceId()));
            } else if (!startAttempted) {
                // No backing container: created or last rebooted while no daemon was reachable,
                // or its server did not start with its parameter group.
                instance = doEnsureInstanceBackend(id, effectiveRegion);
            }
        }

        LOG.infov("DB instance {0} rebooted", id);
        return instance;
    }

    /** The available cluster whose writer {@code instance} is, or null. */
    private DbCluster availableClusterWrittenBy(DbInstance instance, String id, String effectiveRegion) {
        String clusterId = instance.getDbClusterIdentifier();
        if (clusterId == null || clusterId.isBlank()) {
            return null;
        }
        DbCluster cluster = findClusterForScope(
                accountIdFromArn(instance.getDbInstanceArn()), effectiveRegion, clusterId);
        if (cluster == null || !id.equals(cluster.resolveWriterIdentifier())
                || (cluster.getStatus() != null && cluster.getStatus() != DbInstanceStatus.AVAILABLE)) {
            return null;
        }
        return cluster;
    }

    /**
     * Rebooting an Aurora cluster's writer restarts the database the cluster's members share, which
     * is how a changed DB cluster parameter group, or the writer's DB parameter group, reaches it.
     */
    private DbInstance rebootClusterWriter(
            DbInstance writer, String id, DbCluster cluster, String effectiveRegion) {
        String clusterId = cluster.getDbClusterIdentifier();
        String accountId = accountIdFromArn(cluster.getDbClusterArn());
        try {
            stopDbClusterRuntime(cluster, clusterId, effectiveRegion, accountId);
            startClusterBackend(cluster, clusterId, effectiveRegion);
        } catch (RuntimeException | Error e) {
            writer.setStatus(DbInstanceStatus.FAILED);
            try {
                putInstanceForScope(accountId, effectiveRegion, id, writer);
            } catch (RuntimeException persistFailure) {
                e.addSuppressed(persistFailure);
            }
            throw e;
        }
        putClusterForScope(accountId, effectiveRegion, clusterId, cluster);
        restoreClusterMemberBackends(cluster, effectiveRegion, true);
        LOG.infov("DB instance {0} rebooted with the database of DB cluster {1}", id, clusterId);
        return getDbInstance(id, effectiveRegion);
    }

    /**
     * Whether the database an instance runs on did not start with its parameter group's values,
     * which AWS reports as incompatible-parameters until a reboot starts it. A cluster member
     * shares its cluster's database.
     */
    public boolean databaseRefusedParameterGroup(DbInstance instance) {
        return !config.services().rds().mock()
                && containerManager.refusedParameterGroup(instanceBackendRuntimeId(instance));
    }

    /** Returns the runtime that owns an instance's backing container. Cluster members share their cluster runtime. */
    public String instanceBackendRuntimeId(DbInstance instance) {
        return instanceBackendIdentity(instance).runtimeId();
    }

    private InstanceBackendIdentity instanceBackendIdentity(DbInstance instance) {
        String clusterId = instance.getDbClusterIdentifier();
        if (clusterId != null && !clusterId.isBlank()) {
            DbCluster cluster = findClusterForScope(accountIdFromArn(instance.getDbInstanceArn()),
                    regionResolver.regionOf(instance.getDbInstanceArn()), clusterId);
            if (cluster != null) {
                return new InstanceBackendIdentity(
                        cluster.getDbClusterArn(), cluster.getDbClusterResourceId());
            }
        }
        return new InstanceBackendIdentity(
                instance.getDbInstanceArn(), instance.getDbiResourceId());
    }

    private record InstanceBackendIdentity(String runtimeId, String dbUserResourceId) {}

    /**
     * The binding the proxy validates IAM auth tokens against. As on RDS a token is good for the
     * endpoint it was generated for (hostname, port and region); MySQL and MariaDB proxies always
     * require that, PostgreSQL proxies unless {@code services.rds.iam-token-endpoint-binding} is
     * turned off for clients that generate tokens for a name the endpoint does not publish.
     */
    private RdsProxyBinding proxyBinding(DatabaseEngine engine, String advertisedHost, int publishedPort,
                                         String region, String accountId, String resourceId) {
        boolean tokensBoundToEndpoint = engine != DatabaseEngine.POSTGRES
                || config.services().rds().iamTokenEndpointBinding();
        if (endpointAddresses == null || !endpointAddresses.enabled()) {
            return new RdsProxyBinding(advertisedHost, publishedPort, region, accountId, resourceId,
                    tokensBoundToEndpoint);
        }
        // A cluster's endpoint names resolve to its instances in its VPC, so the cluster's proxy and each of its
        // instances' (whose resource id is the cluster's) take a token generated for any of them; a DB proxy takes one
        // generated for any of the endpoints added to it.
        return new RdsProxyBinding(advertisedHost, publishedPort, region, accountId, resourceId,
                tokensBoundToEndpoint, host -> endpointAddresses.reaches(resourceId, host));
    }

    private static boolean hasBackend(String host, int port) {
        return host != null && !host.isBlank() && port > 0;
    }

    /**
     * Whether a delete has anything for Docker to clean up. A record with a container, or with a
     * cleanup identity retained from an earlier failure, always has. One with neither was created
     * or restored while no daemon was reachable, and only a reachable daemon could remove whatever
     * might still exist for it.
     */
    private boolean backendCleanupPossible(String containerId, String runtimeArn) {
        return containerId != null
                || containerManager.getActiveHandle(runtimeArn) != null
                || containerManager.isDockerReachable();
    }

    /**
     * Starts the backing database container and auth proxy for a DB instance recorded without
     * one, because no Docker daemon was reachable when it was created, rebooted or restored.
     * Every operation that needs the live database calls this first, so the backend comes up as
     * soon as a daemon appears. Instances that already have a backend, and mock-mode instances,
     * are returned untouched. The record is only updated once both halves are up, so a proxy
     * failure leaves it retrying next time instead of pointing at a container nothing listens on.
     *
     * @return the instance, with its container fields populated when a backend became available
     */
    public DbInstance ensureInstanceBackend(String id, String region) {
        return withInstancePublication(id, region, () -> doEnsureInstanceBackend(id, region));
    }

    private synchronized DbInstance doEnsureInstanceBackend(String id, String region) {
        String effectiveRegion = effectiveRegion(region);
        DbInstance instance = getDbInstance(id, effectiveRegion);
        if (standaloneStarts.get(instance) == InstanceStartPhase.STARTING
                || instance.getStatus() == DbInstanceStatus.DELETING
                || config.services().rds().mock()) {
            return instance;
        }
        if (hasBackend(instance.getContainerHost(), instance.getContainerPort())) {
            return instance;
        }

        String clusterId = instance.getDbClusterIdentifier();
        RdsContainerHandle started = null;
        String backendContainerId;
        String backendHost;
        int backendPort;
        if (clusterId != null && !clusterId.isBlank()) {
            DbCluster cluster = ensureClusterBackend(clusterId, effectiveRegion, false);
            if (!hasBackend(cluster.getContainerHost(), cluster.getContainerPort())) {
                return instance;
            }
            backendContainerId = cluster.getContainerId();
            backendHost = cluster.getContainerHost();
            backendPort = cluster.getContainerPort();
        } else {
            started = startInstanceContainer(instance);
            if (started == null) {
                return instance;
            }
            backendContainerId = started.getContainerId();
            backendHost = started.getHost();
            backendPort = started.getPort();
        }

        String effectiveMasterUser = instance.getMasterUsername() != null
                ? instance.getMasterUsername() : "root";
        final String accountId = accountIdFromArn(instance.getDbInstanceArn());
        final String instanceRegion = regionResolver.regionOf(instance.getDbInstanceArn());
        InstanceBackendIdentity backendIdentity = instanceBackendIdentity(instance);
        int relayPort = instance.getProxyPort();
        DbEndpoint relayEndpoint = instance.getEndpoint();
        boolean allocatedRelayPort = false;
        boolean proxyStarted = false;
        try {
            if (relayEndpoint == null) {
                relayPort = allocateProxyPort();
                allocatedRelayPort = true;
                relayEndpoint = instanceEndpoint(instance, relayPort);
            }
            proxyManager.startProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id),
                    backendIdentity.runtimeId(),
                    instance.getEngine(), instance.isIamDatabaseAuthenticationEnabled(),
                    relayPort, backendHost, backendPort, relayEndpoint.address(),
                    effectiveMasterUser, instance.getMasterPassword(), instance.getDbName(),
                    (user, pw) -> validateDbPasswordForScope(
                            accountId, instanceRegion, id, user, pw),
                    proxyBinding(instance.getEngine(), relayEndpoint.address(),
                            relayEndpoint.port(), instanceRegion, accountId,
                            backendIdentity.dbUserResourceId()));
            proxyStarted = true;
            serveInVpc(instance, relayPort);
        } catch (RuntimeException e) {
            if (proxyStarted) {
                proxyManager.stopProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id));
            }
            if (allocatedRelayPort) {
                releaseProxyPort(relayPort);
            }
            stopStartedBackend(started, e);
            throw e;
        }
        if (started != null) {
            instance.setContainerStorageResourceId(resolvedInstanceStorageResourceId(instance));
            instance.setDockerVolumeName(resolvedInstanceDockerVolumeName(instance));
        }
        instance.setContainerId(backendContainerId);
        instance.setContainerHost(backendHost);
        instance.setContainerPort(backendPort);
        instance.setProxyPort(relayPort);
        instance.setEndpoint(relayEndpoint);
        if (instance.getStatus() == DbInstanceStatus.FAILED || instance.getStatus() == DbInstanceStatus.CREATING) {
            instance.setStatus(DbInstanceStatus.AVAILABLE);
        }
        putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);
        reportedMemberRelayFailures.remove(instance.getDbInstanceArn());
        LOG.infov("Backing database container for DB instance {0} started on retry", id);
        return instance;
    }

    /** Records a possible database initialization before startup, even if its proxy later fails. */
    private RdsContainerHandle startInstanceContainer(DbInstance instance) {
        boolean neverStarted = instance.isBackendNeverStarted();
        String accountId = accountIdFromArn(instance.getDbInstanceArn());
        String region = regionResolver.regionOf(instance.getDbInstanceArn());
        String id = instance.getDbInstanceIdentifier();
        if (neverStarted) {
            instance.setBackendNeverStarted(false);
            putInstanceForScope(accountId, region, id, instance);
        }
        RdsContainerHandle started = containerManager.tryStart(
                instance.getDbInstanceArn(), id, resolvedInstanceStorageResourceId(instance),
                resolvedInstanceDockerVolumeName(instance), instance.getEngine(),
                imageForEngine(instance.getEngine(), instance.getEngineVersion()),
                instance.getMasterUsername(), instance.getMasterPassword(), instance.getDbName(),
                instanceEngineParameters(instance));
        if (neverStarted && started == null
                && !containerManager.refusedParameterGroup(instance.getDbInstanceArn())
                && containerManager.getActiveHandle(instance.getDbInstanceArn()) == null) {
            instance.setBackendNeverStarted(true);
            putInstanceForScope(accountId, region, id, instance);
        }
        return started;
    }

    /**
     * The {@link #ensureInstanceBackend} counterpart for DB clusters.
     *
     * @return the cluster, with its container fields populated when a backend became available
     */
    public DbCluster ensureClusterBackend(String id, String region) {
        return withClusterPublication(id, region, () -> doEnsureClusterBackend(id, region));
    }

    private DbCluster doEnsureClusterBackend(String id, String region) {
        return ensureClusterBackend(id, region, true);
    }

    /** Checks whether active members need the synchronized backend-recovery path. */
    public boolean hasMissingClusterMemberBackends(DbCluster cluster, String region) {
        String accountId = currentAccountId();
        String effectiveRegion = effectiveRegion(region);
        for (String memberId : new ArrayList<>(cluster.getDbClusterMembers())) {
            DbInstance member = findInstanceForScope(accountId, effectiveRegion, memberId);
            if (member != null && member.getStatus() != DbInstanceStatus.STOPPED
                    && member.getStatus() != DbInstanceStatus.DELETING
                    && !hasBackend(member.getContainerHost(), member.getContainerPort())) {
                return true;
            }
        }
        return false;
    }

    private DbCluster ensureClusterBackend(String id, String region, boolean restoreMembers) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(id, effectiveRegion);
        if (config.services().rds().mock()) {
            return cluster;
        }
        if (hasBackend(cluster.getContainerHost(), cluster.getContainerPort())) {
            if (restoreMembers) {
                restoreClusterMemberBackends(cluster, effectiveRegion, false);
            }
            return cluster;
        }

        String image = imageForEngine(cluster.getEngine(), cluster.getEngineVersion());
        String storageResourceId = resolvedClusterStorageResourceId(cluster);
        String dockerVolumeName = resolvedClusterDockerVolumeName(cluster);
        RdsContainerHandle started = containerManager.tryStart(
                cluster.getDbClusterArn(), id, storageResourceId, dockerVolumeName,
                cluster.getEngine(), image, cluster.getMasterUsername(),
                cluster.getMasterPassword(), cluster.getDatabaseName(),
                clusterEngineParameters(cluster));
        if (started == null) {
            return cluster;
        }

        String effectiveMasterUser = cluster.getMasterUsername() != null
                ? cluster.getMasterUsername() : "root";
        final String accountId = accountIdFromArn(cluster.getDbClusterArn());
        final String clusterRegion = regionResolver.regionOf(cluster.getDbClusterArn());
        int relayPort = cluster.getProxyPort();
        DbEndpoint relayEndpoint = cluster.getEndpoint();
        boolean allocatedRelayPort = false;
        try {
            if (relayEndpoint == null) {
                relayPort = allocateProxyPort();
                allocatedRelayPort = true;
                relayEndpoint = clusterEndpoint(cluster, relayPort);
            }
            proxyManager.startProxy(rdsResourceRelayKey(cluster.getDbClusterArn(), id),
                    cluster.getDbClusterArn(),
                    cluster.getEngine(), cluster.isIamDatabaseAuthenticationEnabled(),
                    relayPort, started.getHost(), started.getPort(), relayEndpoint.address(),
                    effectiveMasterUser, cluster.getMasterPassword(), cluster.getDatabaseName(),
                    (user, pw) -> validateDbClusterPasswordForScope(
                            accountId, clusterRegion, id, user, pw),
                    proxyBinding(cluster.getEngine(), relayEndpoint.address(),
                            relayEndpoint.port(), clusterRegion, accountId, cluster.getDbClusterResourceId()));
        } catch (RuntimeException e) {
            if (allocatedRelayPort) {
                releaseProxyPort(relayPort);
            }
            stopStartedBackend(started, e);
            throw e;
        }
        cluster.setContainerStorageResourceId(storageResourceId);
        cluster.setDockerVolumeName(dockerVolumeName);
        cluster.setContainerId(started.getContainerId());
        cluster.setContainerHost(started.getHost());
        cluster.setContainerPort(started.getPort());
        cluster.setBackendNeverStarted(false);
        cluster.setProxyPort(relayPort);
        cluster.setEndpoint(relayEndpoint);
        if (cluster.getReaderEndpoint() == null) {
            cluster.setReaderEndpoint(clusterReaderEndpoint(cluster, relayPort));
        }
        if (cluster.getStatus() == DbInstanceStatus.FAILED) {
            cluster.setStatus(DbInstanceStatus.AVAILABLE);
        }
        putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
        applyAutoPause(cluster);
        LOG.infov("Backing database container for DB cluster {0} started on retry", id);
        if (restoreMembers) {
            restoreClusterMemberBackends(cluster, effectiveRegion, false);
        }
        return cluster;
    }

    private void restoreClusterMemberBackends(DbCluster cluster, String region, boolean restart) {
        String accountId = currentAccountId();
        RuntimeException restartFailure = null;
        for (String memberId : cluster.getDbClusterMembers()) {
            DbInstance member = findInstanceForScope(accountId, region, memberId);
            if (member == null || member.getStatus() == DbInstanceStatus.DELETING
                    || (!restart && member.getStatus() == DbInstanceStatus.STOPPED)) {
                continue;
            }
            try {
                if (!config.services().rds().mock()
                        && hasBackend(cluster.getContainerHost(), cluster.getContainerPort())) {
                    if (restart) {
                        member.setContainerHost(null);
                        member.setContainerPort(0);
                    }
                    // Member retry must not recurse into the cluster's other members.
                    doEnsureInstanceBackend(memberId, region);
                } else if (restart) {
                    member.setContainerId(cluster.getContainerId());
                    member.setContainerHost(cluster.getContainerHost());
                    member.setContainerPort(cluster.getContainerPort());
                }
                // A restart without a backend has not restored the relay; retry success clears the warning.
                if (restart) {
                    member.setStatus(DbInstanceStatus.AVAILABLE);
                    putInstanceForScope(accountId, region, memberId, member);
                }
            } catch (RuntimeException e) {
                member.setStatus(DbInstanceStatus.FAILED);
                try {
                    putInstanceForScope(accountId, region, memberId, member);
                } catch (RuntimeException persistFailure) {
                    e.addSuppressed(persistFailure);
                }
                Logger.Level level = reportedMemberRelayFailures.add(member.getDbInstanceArn())
                        ? Logger.Level.WARN : Logger.Level.DEBUG;
                LOG.logv(level, e, "Failed to restore RDS cluster member {0}; its relay can be retried", memberId);
                if (restart) {
                    if (restartFailure == null) {
                        restartFailure = e;
                    } else {
                        restartFailure.addSuppressed(e);
                    }
                }
            }
        }
        // A Data API request only needs the cluster backend, which is already ready. Start
        // and reboot operations still report a member failure, after trying every member.
        if (restartFailure != null) {
            throw restartFailure;
        }
    }

    private void stopStartedBackend(RdsContainerHandle started, RuntimeException proxyFailure) {
        if (started == null) {
            return;
        }
        try {
            containerManager.stop(started);
        } catch (RuntimeException | Error stopFailure) {
            proxyFailure.addSuppressed(stopFailure);
            LOG.warnv(stopFailure, "Failed to stop container {0} after its auth proxy did not start",
                    started.getContainerId());
        }
    }

    /**
     * Whether Floci can reach a Docker daemon at all. The RDS data plane is a real database
     * connection, which cannot be emulated without one, so callers use this to raise a modelled
     * error naming the missing daemon instead of a generic runtime failure.
     */
    public boolean isBackendRuntimeAvailable() {
        return config.services().rds().mock() || containerManager.isDockerReachable();
    }

    private <T> T withClusterPublication(String id, String region, Supplier<T> operation) {
        String accountId = currentAccountId();
        String scopeRegion = effectiveRegion(region);
        while (true) {
            DbCluster cluster = getDbCluster(id, scopeRegion);
            synchronized (cluster) {
                synchronized (this) {
                    if (findClusterForScope(accountId, scopeRegion, id) != cluster) {
                        continue;
                    }
                    return operation.get();
                }
            }
        }
    }

    private <T> T withInstancePublication(String id, String region, Supplier<T> operation) {
        String accountId = currentAccountId();
        String scopeRegion = effectiveRegion(region);
        while (true) {
            DbInstance instance = getDbInstance(id, scopeRegion);
            String clusterId = instance.getDbClusterIdentifier();
            DbCluster cluster = clusterId == null || clusterId.isBlank() ? null
                    : findClusterForScope(accountId, scopeRegion, clusterId);
            synchronized (cluster != null ? cluster : instance) {
                synchronized (this) {
                    if (findInstanceForScope(accountId, scopeRegion, id) != instance
                            || (clusterId != null && !clusterId.isBlank()
                            && findClusterForScope(accountId, scopeRegion, clusterId) != cluster)) {
                        continue;
                    }
                }
                return operation.get();
            }
        }
    }

    public void deleteDbInstance(String id) {
        deleteDbInstance(id, regionResolver.getDefaultRegion());
    }

    public void deleteDbInstance(String id, String region) {
        deleteDbInstance(id, region, true);
    }

    /**
     * Deletes a DB instance. With {@code deleteAutomatedBackups} false, a standalone instance
     * that keeps backups leaves a {@code retained} automated backup behind, which a point in time
     * restore can still use; the default removes the backups with the instance, as in AWS.
     */
    public void deleteDbInstance(String id, String region, boolean deleteAutomatedBackups) {
        withInstancePublication(id, region, () -> {
            doDeleteDbInstance(id, region, deleteAutomatedBackups);
            return null;
        });
    }

    private synchronized void doDeleteDbInstance(String id, String region, boolean deleteAutomatedBackups) {
        String effectiveRegion = effectiveRegion(region);
        DbInstance instance = Optional.ofNullable(
                        findInstanceForScope(currentAccountId(), effectiveRegion, id))
                .orElseThrow(() ->
                new AwsException("DBInstanceNotFound", "DB instance " + id + " not found.", 404));

        if (instance.isDeletionProtection()) {
            throw new AwsException("InvalidParameterCombination",
                    "Cannot delete protected DB Instance, please disable deletion protection and try again.", 400);
        }

        if (isRegisteredProxyTarget(
                "RDS_INSTANCE", id, regionResolver.regionOf(instance.getDbInstanceArn()))) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + id + " is registered with a DB proxy target group.", 400);
        }
        if (provisioningIds.contains(blueGreenSourceKey(instance.getDbInstanceArn()))) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + id + " is the source of a blue/green deployment being created.", 400);
        }

        if (standaloneStarts.containsKey(instance)) {
            // Keep the record, port and runtime identity until the worker can tear down everything it started.
            if (instance.getDeleteAutomatedBackupsAfterStart() == null) {
                instance.setDeleteAutomatedBackupsAfterStart(deleteAutomatedBackups);
            }
            instance.setBackendCleanupRequired(true);
            instance.setStatus(DbInstanceStatus.DELETING);
            putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);
            return;
        }
        if (instance.getDeleteAutomatedBackupsAfterStart() != null) {
            deleteAutomatedBackups = instance.getDeleteAutomatedBackupsAfterStart();
        }
        String clusterId = instance.getDbClusterIdentifier();
        // Taken before the instance changes, so a failed copy of its data leaves it as it was.
        DbInstanceAutomatedBackup retained = !deleteAutomatedBackups && isBlank(clusterId)
                && instance.getBackupRetentionPeriod() > 0
                ? retainedInstanceBackupOf(instance, effectiveRegion) : null;
        instance.setStatus(DbInstanceStatus.DELETING);
        putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);
        detachReadReplicaLinksBeforeDelete(instance);

        boolean mock = config.services().rds().mock();
        if (!mock || instance.isBackendCleanupRequired()) {
            proxyManager.stopProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id));
        }
        // A relay Docker does not confirm removed fails the delete, which keeps the record, its proxy port and the
        // relay's address until a retry removes it.
        forgetInVpc(instance);

        if (clusterId == null || clusterId.isBlank()) {
            // Standalone, so stop its container and clean up its Docker volume. Current mock mode
            // skips an ordinary backend, but a persisted cleanup flag still owns a prior backend.
            // Without either, deletion stays pure metadata.
            if (instance.isBackendCleanupRequired() || (!mock && backendCleanupPossible(
                    instance.getContainerId(), instance.getDbInstanceArn()))) {
                if (instance.isBackendCleanupRequired()) {
                    containerManager.stopForDelete(
                            instance.getDbInstanceArn(), resolvedInstanceDockerVolumeName(instance));
                } else if (instance.getContainerId() != null) {
                    containerManager.stop(buildHandle(instance));
                } else {
                    containerManager.stopByRuntimeId(instance.getDbInstanceArn());
                }
                containerManager.removeVolume(
                        instance.getDbInstanceArn(),
                        resolvedInstanceStorageResourceId(instance),
                        resolvedInstanceDockerVolumeName(instance));
                if (instance.isBackendCleanupRequired()) {
                    instance.setBackendCleanupRequired(false);
                    putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);
                }
            }
            if (instance.isManagedSecretCleanupRequired()) {
                cleanupFailedCreateManagedSecret(instance, effectiveRegion);
            } else {
                detachManagedMasterUserSecret(instance.getMasterUserSecretArn(), effectiveRegion);
            }
        } else {
            // Cluster member — remove from cluster's member list
            DbCluster cluster = findClusterForScope(
                    currentAccountId(), effectiveRegion, clusterId);
            if (cluster != null) {
                cluster.getDbClusterMembers().remove(id);
                // Losing the writer promotes a remaining member, as Aurora fails over on its own.
                cluster.setClusterWriterIdentifier(cluster.resolveWriterIdentifier());
                putClusterForScope(currentAccountId(), effectiveRegion, clusterId, cluster);
                dropFromClusterEndpoints(effectiveRegion, clusterId, id);
                routeClusterNames(cluster);
            }
        }

        try {
            deleteInstanceForScope(currentAccountId(), effectiveRegion, id);
        } catch (RuntimeException | Error failure) {
            try {
                putInstanceForScope(currentAccountId(), effectiveRegion, id, instance);
            } catch (RuntimeException | Error restoreFailure) {
                addSuppressedUnlessSelf(failure, restoreFailure);
            }
            throw failure;
        }
        releaseProxyPort(instance.getProxyPort());
        reportedMemberRelayFailures.remove(instance.getDbInstanceArn());
        retainReplicatedBackups(instance);
        if (retained != null) {
            instanceAutomatedBackups.put(dbResourceKey(effectiveRegion, instance.getDbiResourceId()), retained);
        }
        LOG.infov("DB instance {0} deleted", id);
    }

    // ── DB Clusters ───────────────────────────────────────────────────────────

    public DbCluster createDbCluster(String id, String engineParam, String engineVersion,
                                     String masterUsername, String masterPassword,
                                     String databaseName, boolean iamEnabled,
                                     String paramGroupName) {
        return createDbCluster(id, engineParam, engineVersion, masterUsername, masterPassword,
                databaseName, iamEnabled, paramGroupName, null, null, false);
    }

    public DbCluster createDbCluster(String id, String engineParam, String engineVersion,
                                     String masterUsername, String masterPassword,
                                     String databaseName, boolean iamEnabled,
                                     String paramGroupName, String dbSubnetGroupName,
                                     String availabilityZone, boolean multiAz) {
        return createDbCluster(id, engineParam, engineVersion, masterUsername, masterPassword,
                databaseName, iamEnabled, paramGroupName, dbSubnetGroupName,
                availabilityZone, multiAz, regionResolver.getDefaultRegion());
    }

    public DbCluster createDbCluster(String id, String engineParam, String engineVersion,
                                     String masterUsername, String masterPassword,
                                     String databaseName, boolean iamEnabled,
                                     String paramGroupName, String dbSubnetGroupName,
                                     String availabilityZone, boolean multiAz, String region) {
        return createDbCluster(id, engineParam, engineVersion, masterUsername, masterPassword,
                databaseName, iamEnabled, paramGroupName, dbSubnetGroupName, availabilityZone,
                multiAz, region, null, null);
    }

    public DbCluster createDbCluster(String id, String engineParam, String engineVersion,
                                     String masterUsername, String masterPassword,
                                     String databaseName, boolean iamEnabled,
                                     String paramGroupName, String dbSubnetGroupName,
                                     String availabilityZone, boolean multiAz, String region,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity) {
        return createDbCluster(id, engineParam, engineVersion, masterUsername, masterPassword,
                databaseName, iamEnabled, paramGroupName, dbSubnetGroupName, availabilityZone,
                multiAz, region, serverlessV2MinCapacity, serverlessV2MaxCapacity, null);
    }

    public DbCluster createDbCluster(String id, String engineParam, String engineVersion,
                                     String masterUsername, String masterPassword,
                                     String databaseName, boolean iamEnabled,
                                     String paramGroupName, String dbSubnetGroupName,
                                     String availabilityZone, boolean multiAz, String region,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause) {
        return createDbCluster(id, engineParam, engineVersion, masterUsername, masterPassword,
                databaseName, iamEnabled, paramGroupName, dbSubnetGroupName, availabilityZone,
                multiAz, region, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                serverlessV2SecondsUntilAutoPause, false, null);
    }

    public DbCluster createDbCluster(String id, String engineParam, String engineVersion,
                                     String masterUsername, String masterPassword,
                                     String databaseName, boolean iamEnabled,
                                     String paramGroupName, String dbSubnetGroupName,
                                     String availabilityZone, boolean multiAz, String region,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause,
                                     boolean manageMasterUserPassword, String masterUserSecretKmsKeyId) {
        return createDbCluster(id, engineParam, engineVersion, masterUsername, masterPassword,
                databaseName, iamEnabled, paramGroupName, dbSubnetGroupName, availabilityZone,
                multiAz, region, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                serverlessV2SecondsUntilAutoPause, manageMasterUserPassword, masterUserSecretKmsKeyId,
                null, false);
    }

    public DbCluster createDbCluster(String id, String engineParam, String engineVersion,
                                     String masterUsername, String masterPassword,
                                     String databaseName, boolean iamEnabled,
                                     String paramGroupName, String dbSubnetGroupName,
                                     String availabilityZone, boolean multiAz, String region,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause,
                                     boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                     String engineMode, boolean storageEncrypted) {
        return createDbCluster(id, engineParam, engineVersion, masterUsername, masterPassword,
                databaseName, iamEnabled, paramGroupName, dbSubnetGroupName, availabilityZone,
                multiAz, region, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                serverlessV2SecondsUntilAutoPause, manageMasterUserPassword, masterUserSecretKmsKeyId,
                engineMode, storageEncrypted, null);
    }

    public DbCluster createDbCluster(String id, String engineParam, String engineVersion,
                                     String masterUsername, String masterPassword,
                                     String databaseName, boolean iamEnabled,
                                     String paramGroupName, String dbSubnetGroupName,
                                     String availabilityZone, boolean multiAz, String region,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause,
                                     boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                     String engineMode, boolean storageEncrypted, Integer requestedPort) {
        return createDbCluster(id, engineParam, engineVersion, masterUsername, masterPassword,
                databaseName, iamEnabled, paramGroupName, dbSubnetGroupName, availabilityZone,
                multiAz, region, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                serverlessV2SecondsUntilAutoPause, manageMasterUserPassword, masterUserSecretKmsKeyId,
                engineMode, storageEncrypted, requestedPort, false);
    }

    public DbCluster createDbCluster(String id, String engineParam, String engineVersion,
                                     String masterUsername, String masterPassword,
                                     String databaseName, boolean iamEnabled,
                                     String paramGroupName, String dbSubnetGroupName,
                                     String availabilityZone, boolean multiAz, String region,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause,
                                     boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                     String engineMode, boolean storageEncrypted, Integer requestedPort,
                                     boolean deletionProtection) {
        return createDbClusterWithPort(id, engineParam, engineVersion, masterUsername, masterPassword,
                databaseName, iamEnabled, paramGroupName, dbSubnetGroupName, availabilityZone,
                multiAz, region, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                serverlessV2SecondsUntilAutoPause, manageMasterUserPassword, masterUserSecretKmsKeyId,
                engineMode, storageEncrypted, requestedPort, deletionProtection);
    }

    private DbCluster createDbClusterWithPort(String id, String engineParam, String engineVersion,
                                              String masterUsername, String masterPassword,
                                              String databaseName, boolean iamEnabled,
                                              String paramGroupName, String dbSubnetGroupName,
                                              String availabilityZone, boolean multiAz, String region,
                                              Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                              Integer serverlessV2SecondsUntilAutoPause,
                                              boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                              String engineMode, boolean storageEncrypted, Integer requestedPort,
                                              boolean deletionProtection) {
        String provisioningKey = "cluster:" + currentAccountId() + ":"
                + dbResourceKey(effectiveRegion(region), id);
        if (!provisioningIds.add(provisioningKey)) {
            throw new AwsException("DBClusterAlreadyExistsFault",
                    "DB cluster " + id + " already exists.", 400);
        }
        try {
            return doCreateDbCluster(id, engineParam, engineVersion, masterUsername, masterPassword,
                    databaseName, iamEnabled, paramGroupName, dbSubnetGroupName, availabilityZone,
                    multiAz, region, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                    serverlessV2SecondsUntilAutoPause, manageMasterUserPassword, masterUserSecretKmsKeyId,
                    engineMode, storageEncrypted, requestedPort, deletionProtection);
        } finally {
            provisioningIds.remove(provisioningKey);
        }
    }

    private DbCluster doCreateDbCluster(String id, String engineParam, String engineVersion,
                                        String masterUsername, String masterPassword,
                                        String databaseName, boolean iamEnabled,
                                        String paramGroupName, String dbSubnetGroupName,
                                        String availabilityZone, boolean multiAz, String region,
                                        Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                        Integer serverlessV2SecondsUntilAutoPause,
                                        boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                        String engineMode, boolean storageEncrypted, Integer requestedPort,
                                        boolean deletionProtection) {
        validatePasswordNotManaged(manageMasterUserPassword, masterPassword);
        validateSecretKeyNeedsManagement(manageMasterUserPassword, masterUserSecretKmsKeyId, false);
        String effectiveRegion = effectiveRegion(region);
        String clusterResourceId = "cluster-" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 24).toUpperCase();
        String clusterArn = regionResolver.buildArn("rds", effectiveRegion, "cluster:" + id);
        if (findClusterForScope(currentAccountId(), effectiveRegion, id) != null
                || scopedKeyExists(clusters, currentAccountId(), dbResourceKey(effectiveRegion, id))) {
            throw new AwsException("DBClusterAlreadyExistsFault",
                    "DB cluster " + id + " already exists.", 400);
        }
        DatabaseEngine engine = resolveEngine(engineParam);
        validateServerlessV2Engine(
                engineParam, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                serverlessV2SecondsUntilAutoPause);
        Integer effectiveAutoPauseSeconds = validateServerlessV2ScalingConfiguration(
                serverlessV2MinCapacity, serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause);
        validateClusterParameterGroup(
                paramGroupName, engineParam, engineVersion, effectiveRegion);
        PlacementResolution placement = resolvePlacement(dbSubnetGroupName, availabilityZone, multiAz, effectiveRegion);

        boolean mock = config.services().rds().mock();
        String effectiveSecretKmsKeyId = manageMasterUserPassword
                ? resolveManagedSecretKmsKeyId(masterUserSecretKmsKeyId, effectiveRegion) : null;
        // Always reserve a unique port (even in mock) so endpoints stay distinct and usedPorts
        // is consistent; mock mode only skips starting the container and auth proxy. With endpoints in
        // their VPC, a cluster's instances serve its Port at their own addresses, so its proxy port is
        // any free one, as an instance's is.
        boolean endpointsInVpc = endpointAddresses != null && endpointAddresses.enabled()
                && namesResolveToInstances(effectiveEngineName(engineParam), engineMode);
        int proxyPort = endpointsInVpc ? reserveProxyPortBehindVpcEndpoint(requestedPort)
                : reserveProxyPort(requestedPort);
        if (manageMasterUserPassword && (masterPassword == null || masterPassword.isBlank())) {
            masterPassword = generatedMasterPassword();
        }
        DbEndpoint endpoint = advertised(mock ? new DbEndpoint("localhost", proxyPort) : proxyEndpoint(proxyPort),
                requestedPort);
        DbCluster cluster = new DbCluster(id, engine, engineVersion, masterUsername, masterPassword,
                databaseName, DbInstanceStatus.AVAILABLE, endpoint, endpoint,
                iamEnabled, new ArrayList<>(), paramGroupName, Instant.now(), proxyPort);
        cluster.setBackendNeverStarted(true);
        cluster.setRequestedPort(requestedPort);
        cluster.setEngineIdentifier(effectiveEngineName(engineParam).toLowerCase(Locale.ROOT));
        cluster.setEngineMode(engineMode != null && !engineMode.isBlank() ? engineMode : "provisioned");
        cluster.setStorageEncrypted(storageEncrypted);
        cluster.setDeletionProtection(deletionProtection);
        cluster.setContainerStorageResourceId(clusterResourceId);
        if (!mock) {
            String clusterVolumeId;
            String clusterDockerVolumeName;
            RdsContainerHandle handle;
            try {
                String image = imageForEngine(engine, engineVersion);
                clusterVolumeId = String.format("%06x", new SecureRandom().nextInt(0xFFFFFF));
                clusterDockerVolumeName = newVolumeName(
                        clusterVolumeId, clusterResourceId);
                handle = containerManager.tryStart(
                        clusterArn, id, clusterResourceId, clusterDockerVolumeName,
                        engine, image,
                        masterUsername, masterPassword, databaseName,
                        clusterEngineParameters(currentAccountId(), effectiveRegion, paramGroupName));
            } catch (RuntimeException | Error e) {
                releaseProxyPort(proxyPort);
                throw e;
            }
            if (handle != null) {
                cluster.setContainerId(handle.getContainerId());
                cluster.setContainerHost(handle.getHost());
                cluster.setContainerPort(handle.getPort());
                cluster.setBackendNeverStarted(false);
            } else if (!containerManager.refusedParameterGroup(clusterArn)) {
                LOG.warnv("DB cluster {0} created without a backing database container: no Docker "
                        + "daemon is reachable. Metadata operations work; connections to the "
                        + "database do not until a daemon appears.", id);
            }
            cluster.setVolumeId(clusterVolumeId);
            cluster.setDockerVolumeName(clusterDockerVolumeName);
        }
        cluster.setDbSubnetGroupName(placement.dbSubnetGroupName());
        cluster.setVpcId(placement.vpcId());
        // none named yet: AWS puts the cluster in its VPC's default group; EC2 without one leaves none
        cluster.setVpcSecurityGroupIds(RdsSecurityGroups.vpcDefault(ec2Service, effectiveRegion, placement.vpcId()));
        cluster.setAvailabilityZone(placement.availabilityZone());
        cluster.setAvailabilityZones(defaultClusterAvailabilityZones(
                placement.subnetAvailabilityZones(), effectiveRegion));
        cluster.setMultiAz(placement.multiAz());
        cluster.setSubnetAvailabilityZones(placement.subnetAvailabilityZones());

        cluster.setDbClusterResourceId(clusterResourceId);
        cluster.setDbClusterArn(clusterArn);
        if (clusterInVpc(cluster)) {
            setClusterEndpoints(cluster, proxyPort);
        }

        if (manageMasterUserPassword) {
            attachManagedMasterUserSecret(cluster, effectiveRegion, masterUserSecretKmsKeyId, effectiveSecretKmsKeyId);
        }

        String clusterAccountId = currentAccountId();
        boolean clusterWriteStarted = false;
        boolean proxyStartupCleanupFailed = false;
        try {
            if (!mock && hasBackend(cluster.getContainerHost(), cluster.getContainerPort())) {
                String effectiveMasterUser = masterUsername != null ? masterUsername : "root";
                final String accountId = accountIdFromArn(cluster.getDbClusterArn());
                final String clusterRegion = regionResolver.regionOf(cluster.getDbClusterArn());
                try {
                    proxyManager.startProxy(rdsResourceRelayKey(cluster.getDbClusterArn(), id),
                            cluster.getDbClusterArn(),
                            engine, iamEnabled, proxyPort,
                            cluster.getContainerHost(), cluster.getContainerPort(),
                            cluster.getEndpoint().address(),
                            effectiveMasterUser, masterPassword, databaseName,
                            (user, pw) -> validateDbClusterPasswordForScope(
                                    accountId, clusterRegion, id, user, pw),
                            proxyBinding(engine, cluster.getEndpoint().address(), cluster.getEndpoint().port(),
                                    clusterRegion, accountId, cluster.getDbClusterResourceId()));
                } catch (RuntimeException startupFailure) {
                    // A failed stop before proxy registration leaves no listener for stopProxy to find.
                    proxyStartupCleanupFailed = startupFailure.getSuppressed().length > 0;
                    throw startupFailure;
                }
            }

            cluster.setServerlessV2MinCapacity(serverlessV2MinCapacity);
            cluster.setServerlessV2MaxCapacity(serverlessV2MaxCapacity);
            cluster.setServerlessV2SecondsUntilAutoPause(effectiveAutoPauseSeconds);
            clusterWriteStarted = true;
            putClusterForScope(clusterAccountId, effectiveRegion, id, cluster);
        } catch (RuntimeException e) {
            boolean clusterRemoved = !clusterWriteStarted;
            if (clusterWriteStarted) {
                attemptRollback(e, () -> deleteClusterForScope(clusterAccountId, effectiveRegion, id));
                try {
                    clusterRemoved = !scopedKeyExists(
                            clusters, clusterAccountId, dbResourceKey(effectiveRegion, id));
                } catch (RuntimeException verificationFailure) {
                    addSuppressedUnlessSelf(e, verificationFailure);
                }
            }
            if (clusterRemoved) {
                boolean proxyStopped = mock;
                if (!mock) {
                    try {
                        proxyManager.stopProxy(rdsResourceRelayKey(cluster.getDbClusterArn(), id));
                        proxyStopped = true;
                    } catch (RuntimeException cleanupFailure) {
                        addSuppressedUnlessSelf(e, cleanupFailure);
                    }
                    if (cluster.getContainerId() != null) {
                        attemptRollback(e, () -> containerManager.stop(buildClusterHandle(cluster)));
                    }
                }
                if (manageMasterUserPassword) {
                    attemptRollback(e, () -> detachManagedMasterUserSecret(cluster, effectiveRegion));
                }
                if (proxyStopped && !proxyStartupCleanupFailed) {
                    releaseProxyPort(proxyPort);
                }
            }
            throw e;
        }
        applyAutoPause(cluster);
        routeClusterNames(cluster);
        LOG.infov("DB cluster {0} created (mock={1}), engine={2}, endpoint={3}:{4}", id, String.valueOf(mock),
                engine, cluster.getEndpoint().address(), String.valueOf(cluster.getEndpoint().port()));
        return cluster;
    }

    /**
     * Validates an Aurora Serverless v2 scaling configuration against the AWS ACU constraints:
     * capacities are specified in half-step (0.5) increments; MinCapacity ranges 0–256 (0 requires an
     * auto-pause-capable engine version, otherwise the smallest value is 0.5) and MaxCapacity is
     * greater than or equal to 1.0 and at most 256, with MaxCapacity at least MinCapacity. A null capacity is left
     * unset.
     */
    void validateServerlessV2Capacity(Double minCapacity, Double maxCapacity) {
        validateServerlessV2ScalingConfiguration(minCapacity, maxCapacity, null);
    }

    Integer validateServerlessV2ScalingConfiguration(
            Double minCapacity, Double maxCapacity, Integer secondsUntilAutoPause) {
        if (minCapacity == null && maxCapacity == null && secondsUntilAutoPause == null) {
            return null;
        }
        // A complete effective configuration requires both bounds. Modify requests merge omitted
        // members with the stored configuration before reaching this validation.
        if (minCapacity == null || maxCapacity == null) {
            throw new AwsException("InvalidParameterCombination",
                    "ServerlessV2ScalingConfiguration requires both MinCapacity and MaxCapacity.", 400);
        }
        validateAcu("MinCapacity", minCapacity, 0.0);
        validateAcu("MaxCapacity", maxCapacity, 1.0);
        if (maxCapacity < minCapacity) {
            throw new AwsException("InvalidParameterCombination",
                    "MaxCapacity must be greater than or equal to MinCapacity.", 400);
        }
        if (secondsUntilAutoPause != null
                && (secondsUntilAutoPause < SERVERLESS_V2_DEFAULT_AUTO_PAUSE_SECONDS
                || secondsUntilAutoPause > SERVERLESS_V2_MAX_AUTO_PAUSE_SECONDS)) {
            throw new AwsException("InvalidParameterValue",
                    "SecondsUntilAutoPause must be between 300 and 86400 seconds.", 400);
        }
        if (minCapacity > 0.0) {
            return null;
        }
        return secondsUntilAutoPause != null
                ? secondsUntilAutoPause
                : SERVERLESS_V2_DEFAULT_AUTO_PAUSE_SECONDS;
    }

    private static void validateAcu(String field, double value, double smallest) {
        if (!Double.isFinite(value) || value < smallest || value > 256.0) {
            throw new AwsException("InvalidParameterValue",
                    field + " must be between " + smallest + " and 256.0 ACUs.", 400);
        }
        // ACUs are only valid in half-step increments (0.5, 1, 1.5, ...).
        if (Math.abs(value * 2.0 - Math.rint(value * 2.0)) > 1e-9) {
            throw new AwsException("InvalidParameterValue",
                    field + " must be specified in half-step (0.5) increments.", 400);
        }
    }

    private void validateServerlessV2Engine(
            String engineIdentifier, Double minCapacity, Double maxCapacity,
            Integer secondsUntilAutoPause) {
        boolean hasScalingConfiguration = minCapacity != null
                || maxCapacity != null
                || secondsUntilAutoPause != null;
        if (hasScalingConfiguration && !isAuroraEngine(engineIdentifier)) {
            throw new AwsException("InvalidParameterCombination",
                    invalidParameterCombinationMessage(),
                    400);
        }
    }

    static boolean isAuroraEngine(String engineIdentifier) {
        return engineIdentifier != null
                && ("aurora-mysql".equalsIgnoreCase(engineIdentifier)
                || "aurora-postgresql".equalsIgnoreCase(engineIdentifier));
    }

    // ── Aurora Serverless v2 auto-pause ───────────────────────────────────────

    /**
     * Hands a cluster's auto-pause interval to its container: SecondsUntilAutoPause for an Aurora
     * cluster whose MinCapacity is 0, otherwise none, which keeps the container running.
     */
    private void applyAutoPause(DbCluster cluster) {
        if (config.services().rds().mock() || cluster.getDbClusterArn() == null) {
            return;
        }
        Integer secondsUntilAutoPause = isAuroraEngine(cluster.getEngineIdentifier())
                ? cluster.getServerlessV2SecondsUntilAutoPause()
                : null;
        containerManager.configureAutoPause(cluster.getDbClusterArn(), secondsUntilAutoPause,
                new ClusterAutoPause(accountIdFromArn(cluster.getDbClusterArn()),
                        regionResolver.regionOf(cluster.getDbClusterArn()), cluster.getDbClusterIdentifier()));
    }

    /**
     * Aurora's conditions for pausing an idle cluster besides its zero MinCapacity: the cluster
     * and its instances are available, every instance is Aurora Serverless v2 (a provisioned one
     * keeps the writer awake), and the cluster is neither in a global database nor the target of
     * an RDS Proxy, which holds connections open to it.
     */
    private boolean clusterMayAutoPause(String accountId, String region, String clusterId) {
        DbCluster cluster = findClusterForScope(accountId, region, clusterId);
        if (cluster == null
                || (cluster.getStatus() != null && cluster.getStatus() != DbInstanceStatus.AVAILABLE)
                || cluster.getServerlessV2SecondsUntilAutoPause() == null
                || cluster.getGlobalClusterIdentifier() != null) {
            return false;
        }
        List<String> memberIds = List.copyOf(cluster.getDbClusterMembers());
        if (memberIds.isEmpty()) {
            return false;
        }
        for (String memberId : memberIds) {
            DbInstance member = findInstanceForScope(accountId, region, memberId);
            if (member == null
                    || (member.getStatus() != null && member.getStatus() != DbInstanceStatus.AVAILABLE)
                    || !SERVERLESS_V2_INSTANCE_CLASS.equalsIgnoreCase(member.getDbInstanceClass())) {
                return false;
            }
        }
        return !isDbProxyTargetOfAccount(accountId, region, clusterId, memberIds);
    }

    /** {@link #isRegisteredProxyTarget} for an explicit account, since auto-pause runs outside a request. */
    private boolean isDbProxyTargetOfAccount(String accountId, String region, String clusterId,
                                             List<String> memberIds) {
        List<DbProxyTargetGroup> targetGroups =
                proxyTargetGroups instanceof AccountAwareStorageBackend<DbProxyTargetGroup> aware
                        ? aware.scanForAccount(accountId, key -> true)
                        : proxyTargetGroups.scan(key -> true);
        return targetGroups.stream()
                .filter(targetGroup -> targetGroupBelongsTo(targetGroup, accountId, region))
                .flatMap(targetGroup -> targetGroup.getTargets().stream())
                .anyMatch(target -> ("TRACKED_CLUSTER".equals(target.getType())
                        && clusterId.equals(target.getRdsResourceId()))
                        || ("RDS_INSTANCE".equals(target.getType())
                        && memberIds.contains(target.getRdsResourceId())));
    }

    private List<DbInstance> serverlessMembers(String accountId, String region, String clusterId) {
        DbCluster cluster = findClusterForScope(accountId, region, clusterId);
        if (cluster == null) {
            return List.of();
        }
        List<DbInstance> members = new ArrayList<>();
        for (String memberId : List.copyOf(cluster.getDbClusterMembers())) {
            DbInstance member = findInstanceForScope(accountId, region, memberId);
            if (member != null && SERVERLESS_V2_INSTANCE_CLASS.equalsIgnoreCase(member.getDbInstanceClass())) {
                members.add(member);
            }
        }
        return members;
    }

    /**
     * Records an auto-pause step as the RDS-EVENT-0370 to 0374 event of each Serverless v2 instance,
     * under the cluster's own account, since auto-pause runs outside a request.
     */
    private void recordAutoPauseEvents(String accountId, List<DbInstance> members,
                                       AutoPauseListener.Event event, Instant at) {
        String message = switch (event) {
            case PAUSE_INITIATED -> "Initiated pause for the DB instance.";
            case PAUSE_CANCELED -> "Pause was canceled for the DB instance.";
            case PAUSED -> "Successfully paused the DB instance.";
            case RESUME_INITIATED -> "Initiated resume for the DB instance.";
            case RESUMED -> "Successfully resumed the DB instance.";
            // Aurora emits no event while an instance stays paused; that only shows in metrics.
            case STILL_PAUSED -> null;
        };
        if (message == null) {
            return;
        }
        for (DbInstance member : members) {
            String eventId = "auto-pause:" + member.getDbInstanceArn() + ":" + event + ":" + at;
            putEventForAccount(accountId, eventId, new RdsEvent(eventId, member.getDbInstanceIdentifier(),
                    "db-instance", message, AUTO_PAUSE_EVENT_CATEGORIES, at, member.getDbInstanceArn()));
        }
    }

    private void putEventForAccount(String accountId, String eventId, RdsEvent event) {
        if (events instanceof AccountAwareStorageBackend<RdsEvent> aware) {
            aware.putForAccount(accountId, eventId, event);
        } else {
            events.put(eventId, event);
        }
    }

    /**
     * Publishes what a paused Aurora Serverless v2 instance still sends CloudWatch: a zero
     * ServerlessDatabaseCapacity, ACUUtilization and CPUUtilization, for the cluster and for each
     * instance.
     */
    private void publishPausedCapacity(String accountId, String region, String clusterId,
                                       List<DbInstance> members, Instant at) {
        if (metricsService == null) {
            return;
        }
        DbCluster cluster = findClusterForScope(accountId, region, clusterId);
        publishZeroCapacity(accountId, region, new Dimension("DBClusterIdentifier", clusterId), at,
                cluster == null ? null : new VendedResource(CLUSTER_RESOURCE_TYPE, cluster.getDbClusterArn(),
                        cluster.getTags()));
        for (DbInstance member : members) {
            publishZeroCapacity(accountId, region,
                    new Dimension("DBInstanceIdentifier", member.getDbInstanceIdentifier()), at,
                    new VendedResource(INSTANCE_RESOURCE_TYPE, member.getDbInstanceArn(), member.getTags()));
        }
    }

    private void publishZeroCapacity(String accountId, String region, Dimension dimension, Instant at,
                                     VendedResource resource) {
        for (String metricName : List.of("ServerlessDatabaseCapacity", "ACUUtilization", "CPUUtilization")) {
            MetricDatum datum = MetricDatum.of(metricName,
                    "ServerlessDatabaseCapacity".equals(metricName) ? "Count" : "Percent", 0.0, List.of(dimension),
                    at.getEpochSecond());
            metricsService.publishMetricForAccount(accountId, "AWS/RDS", datum, region,
                    "rds-auto-pause:" + dimension.name() + "=" + dimension.value() + ":" + metricName + ":" + at,
                    resource);
        }
    }

    /** The auto-pause of one cluster's container: Aurora's pause rules, its events and its metrics. */
    private final class ClusterAutoPause implements AutoPauseListener {

        private final String accountId;
        private final String region;
        private final String clusterId;

        private ClusterAutoPause(String accountId, String region, String clusterId) {
            this.accountId = accountId;
            this.region = region;
            this.clusterId = clusterId;
        }

        @Override
        public boolean mayPause() {
            return clusterMayAutoPause(accountId, region, clusterId);
        }

        @Override
        public void onAutoPause(Event event, Instant at) {
            List<DbInstance> members = serverlessMembers(accountId, region, clusterId);
            recordAutoPauseEvents(accountId, members, event, at);
            if (event == Event.PAUSED || event == Event.STILL_PAUSED) {
                publishPausedCapacity(accountId, region, clusterId, members, at);
            }
        }
    }

    /**
     * Whether RDS holds a cluster or instance under this identifier.
     *
     * <p>The RDS-family services share one identifier space — a live account refuses to create an
     * Aurora cluster named like an existing DocumentDB one with {@code DBClusterAlreadyExistsFault}
     * — so a create naming an identifier RDS already holds belongs to RDS, whichever engine it
     * names.
     */
    public boolean hasClusterOrInstance(String clusterId, String instanceId, String region) {
        // The request's region, and only it: RDS scopes these names by region — the same name in
        // two regions is two resources, which the SDK compatibility suite pins — and two records
        // in different regions carry different ARNs, so there is nothing for a tag call to
        // confuse. What must not exist is one identifier in both services in one region.
        String effectiveRegion = effectiveRegion(region);
        boolean cluster = clusterId != null && !clusterId.isBlank()
                && findClusterForScope(currentAccountId(), effectiveRegion, clusterId) != null;
        boolean instance = instanceId != null && !instanceId.isBlank()
                && findInstanceForScope(currentAccountId(), effectiveRegion, instanceId) != null;
        return cluster || instance;
    }

    /** Whether RDS holds a cluster snapshot of this identifier in the request's region. */
    public boolean hasClusterSnapshot(String snapshotId, String region) {
        return snapshotId != null && !snapshotId.isBlank()
                && findClusterSnapshotForScope(currentAccountId(), effectiveRegion(region), snapshotId) != null;
    }

    public DbCluster getDbCluster(String id) {
        return getDbCluster(id, regionResolver.getDefaultRegion());
    }

    public DbCluster getDbCluster(String id, String region) {
        String effectiveRegion = effectiveRegion(region);
        return Optional.ofNullable(findClusterForScope(
                currentAccountId(), effectiveRegion, id))
                .orElseThrow(() ->
                new AwsException("DBClusterNotFoundFault",
                        "DB cluster " + id + " not found.", 404));
    }

    public Collection<DbCluster> listDbClusters(String filterId) {
        return listDbClusters(filterId, regionResolver.getDefaultRegion());
    }

    public Collection<DbCluster> listDbClusters(String filterId, String region) {
        String accountId = currentAccountId();
        String effectiveRegion = effectiveRegion(region);
        Map<String, DbCluster> unique = new LinkedHashMap<>();
        for (DbCluster cluster : clusters.scan(k -> true)) {
            boolean matchesFilter = filterId == null || filterId.isBlank()
                    || (AwsArnUtils.isArn(filterId)
                    ? filterId.equalsIgnoreCase(cluster.getDbClusterArn())
                    : cluster.getDbClusterIdentifier().equalsIgnoreCase(filterId));
            if (matchesFilter
                    && hasRdsResourceIdentity(
                    cluster.getDbClusterArn(), accountId, effectiveRegion, "cluster",
                    cluster.getDbClusterIdentifier())) {
                DbCluster canonical = findClusterForScope(
                        accountId, effectiveRegion, cluster.getDbClusterIdentifier());
                if (canonical != null) {
                    unique.put(canonical.getDbClusterArn(), canonical);
                }
            }
        }
        return unique.values();
    }

    public DbCluster modifyDbCluster(String id, String newPassword, Boolean iamEnabled) {
        return modifyDbCluster(id, newPassword, iamEnabled, null, null, null,
                regionResolver.getDefaultRegion());
    }

    public DbCluster modifyDbCluster(String id, String newPassword, Boolean iamEnabled,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause) {
        return modifyDbCluster(id, newPassword, iamEnabled, serverlessV2MinCapacity,
                serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause,
                regionResolver.getDefaultRegion());
    }

    public DbCluster modifyDbCluster(String id, String newPassword, Boolean iamEnabled,
                                     String region) {
        return modifyDbCluster(id, newPassword, iamEnabled, null, null, null, region);
    }

    public DbCluster modifyDbCluster(String id, String newPassword, Boolean iamEnabled,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause, String region) {
        return modifyDbCluster(id, newPassword, iamEnabled, serverlessV2MinCapacity,
                serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause, null, null, region);
    }

    public DbCluster modifyDbCluster(String id, String newPassword, Boolean iamEnabled,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause,
                                     Boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                     String region) {
        return modifyDbCluster(id, newPassword, iamEnabled, serverlessV2MinCapacity,
                serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause,
                manageMasterUserPassword, masterUserSecretKmsKeyId, null, region);
    }

    /**
     * Like AWS, a new {@code dbClusterParameterGroupName} is recorded at once and the engine runs
     * with it from its next start, such as a reboot.
     */
    public DbCluster modifyDbCluster(String id, String newPassword, Boolean iamEnabled,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause,
                                     Boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                     String dbClusterParameterGroupName, String region) {
        return modifyDbCluster(id, newPassword, iamEnabled, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                serverlessV2SecondsUntilAutoPause, manageMasterUserPassword, masterUserSecretKmsKeyId,
                dbClusterParameterGroupName, false, false, region);
    }

    public DbCluster modifyDbCluster(String id, String newPassword, Boolean iamEnabled,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause,
                                     Boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                     String dbClusterParameterGroupName, boolean rotateMasterUserPassword,
                                     boolean applyImmediately, String region) {
        String effectiveRegion = effectiveRegion(region);
        validatePasswordNotManaged(manageMasterUserPassword, newPassword);
        while (true) {
            DbCluster cluster = getDbCluster(id, effectiveRegion);
            // Wait for same-cluster publication before entering the global mutation monitor.
            synchronized (cluster) {
                synchronized (this) {
                    if (findClusterForScope(currentAccountId(), effectiveRegion, id) != cluster) {
                        continue;
                    }
                    return doModifyDbCluster(id, newPassword, iamEnabled, serverlessV2MinCapacity,
                            serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause,
                            manageMasterUserPassword, masterUserSecretKmsKeyId,
                            dbClusterParameterGroupName, rotateMasterUserPassword, applyImmediately, region);
                }
            }
        }
    }

    private static final int MIN_MASTER_PASSWORD_LENGTH = 8;

    static void validatePasswordNotManaged(Boolean manageMasterUserPassword, String masterPassword) {
        if (Boolean.TRUE.equals(manageMasterUserPassword) && masterPassword != null) {
            throw new AwsException("InvalidParameterValue",
                    "MasterUserPassword and ManageMasterUserPassword are mutually exclusive. "
                            + "Specify only one of these parameters.", 400);
        }
    }

    /**
     * Refuses a managed-secret key without {@code ManageMasterUserPassword=true}. A modify of a
     * resource that already manages its password ({@code currentlyManaged}) may carry a key
     * without repeating it; a create passes false. Callers run it after the record lookup.
     */
    static void validateSecretKeyNeedsManagement(Boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                                 boolean currentlyManaged) {
        if (!Boolean.TRUE.equals(manageMasterUserPassword) && !currentlyManaged
                && masterUserSecretKmsKeyId != null) {
            throw new AwsException("InvalidParameterCombination",
                    "You can't specify MasterUserSecretKmsKeyId without also specifying "
                            + "ManageMasterUserPassword as true.", 400);
        }
    }

    /**
     * Refuses turning management of the master password off without a password to use instead. Only a
     * resource that currently manages its password is refused. Runs after the secret-key rule.
     */
    static void validatePasswordNeededToUnmanage(Boolean manageMasterUserPassword, String masterPassword,
                                                 boolean currentlyManaged) {
        if (Boolean.FALSE.equals(manageMasterUserPassword) && currentlyManaged
                && masterPassword == null) {
            throw new AwsException("InvalidParameterCombination",
                    "You must specify MasterUserPassword when you stop managing the master user password "
                            + "with Amazon Web Services Secrets Manager.", 400);
        }
        if (Boolean.FALSE.equals(manageMasterUserPassword) && currentlyManaged
                && masterPassword.length() < MIN_MASTER_PASSWORD_LENGTH) {
            throw new AwsException("InvalidParameterValue",
                    "The parameter MasterUserPassword is not a valid password because it is shorter "
                            + "than " + MIN_MASTER_PASSWORD_LENGTH + " characters.", 400);
        }
        // also covers a blank password, which the modify paths would treat as none
        if (Boolean.FALSE.equals(manageMasterUserPassword) && currentlyManaged
                && masterPassword.chars().anyMatch(c -> c < '!' || c > '~' || c == '/' || c == '@' || c == '"')) {
            throw new AwsException("InvalidParameterValue",
                    "The parameter MasterUserPassword is not a valid password. Only printable ASCII "
                            + "characters besides '/', '@', '\"', ' ' may be used.", 400);
        }
    }

    private DbCluster doModifyDbCluster(String id, String newPassword, Boolean iamEnabled,
                                     Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                     Integer serverlessV2SecondsUntilAutoPause,
                                     Boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                     String dbClusterParameterGroupName, boolean rotateMasterUserPassword,
                                     boolean applyImmediately, String region) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(id, effectiveRegion);
        validateSecretKeyNeedsManagement(manageMasterUserPassword, masterUserSecretKmsKeyId,
                cluster.getMasterUserSecretArn() != null);
        validatePasswordNeededToUnmanage(manageMasterUserPassword, newPassword,
                cluster.getMasterUserSecretArn() != null);
        if (rotateMasterUserPassword) {
            if (!applyImmediately || newPassword != null || Boolean.FALSE.equals(manageMasterUserPassword)) {
                throw new AwsException("InvalidParameterCombination",
                        "RotateMasterUserPassword requires ApplyImmediately and cannot set or disable the password.", 400);
            }
            if (cluster.getMasterUserSecretArn() == null || secretsManagerService == null) {
                throw new AwsException("InvalidParameterCombination",
                        "RotateMasterUserPassword requires an existing RDS-managed master user secret.", 400);
            }
            if (cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
                throw new AwsException("InvalidDBClusterStateFault",
                        "The DB cluster must be available to rotate its master user password.", 400);
            }
            newPassword = generatedMasterPassword();
        }
        boolean changesParameterGroup = dbClusterParameterGroupName != null
                && !dbClusterParameterGroupName.isBlank();
        if (changesParameterGroup) {
            validateClusterParameterGroup(dbClusterParameterGroupName, engineName(cluster),
                    cluster.getEngineVersion(), effectiveRegion);
        }
        boolean modifiesServerlessV2Scaling = serverlessV2MinCapacity != null
                || serverlessV2MaxCapacity != null
                || serverlessV2SecondsUntilAutoPause != null;
        if (modifiesServerlessV2Scaling) {
            validateServerlessV2Engine(
                    cluster.getEngineIdentifier(), serverlessV2MinCapacity,
                    serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause);
        }
        Double effectiveMinCapacity = serverlessV2MinCapacity;
        Double effectiveMaxCapacity = serverlessV2MaxCapacity;
        Integer effectiveAutoPauseSeconds = null;
        if (modifiesServerlessV2Scaling) {
            effectiveMinCapacity = serverlessV2MinCapacity != null
                    ? serverlessV2MinCapacity
                    : cluster.getServerlessV2MinCapacity();
            effectiveMaxCapacity = serverlessV2MaxCapacity != null
                    ? serverlessV2MaxCapacity
                    : cluster.getServerlessV2MaxCapacity();
            Integer requestedOrExistingAutoPause = serverlessV2SecondsUntilAutoPause != null
                    ? serverlessV2SecondsUntilAutoPause
                    : cluster.getServerlessV2SecondsUntilAutoPause();
            effectiveAutoPauseSeconds = validateServerlessV2ScalingConfiguration(
                    effectiveMinCapacity, effectiveMaxCapacity, requestedOrExistingAutoPause);
        }
        String effectiveSecretKmsKeyId = Boolean.TRUE.equals(manageMasterUserPassword)
                && cluster.getMasterUserSecretArn() == null
                ? resolveManagedSecretKmsKeyId(masterUserSecretKmsKeyId, effectiveRegion) : null;
        boolean hasNewPassword = newPassword != null && !newPassword.isBlank();
        String oldPassword = cluster.getMasterPassword();
        boolean rotateBackend = hasNewPassword && !config.services().rds().mock()
                && cluster.getContainerId() != null && !newPassword.equals(oldPassword);
        String acceptedPassword = newPassword;
        Runnable changeCredentials = () -> {
            // Keep the old credential and secret until the running backend accepts the change.
            if (rotateBackend) {
                containerManager.rotateMasterPassword(
                        cluster.getDockerVolumeName(), cluster.getContainerId(),
                        cluster.getEngine(), cluster.getMasterUsername(), oldPassword, acceptedPassword);
            }
        };
        boolean releasesManagedSecret = Boolean.FALSE.equals(manageMasterUserPassword)
                && cluster.getMasterUserSecretArn() != null;
        boolean credentialsChanged = true;
        if (rotateMasterUserPassword) {
            String rotatedValue = managedMasterSecretString(cluster, acceptedPassword);
            secretsManagerService.rotateManagedSecretAfter(cluster.getMasterUserSecretArn(),
                    MANAGED_SECRET_OWNING_SERVICE, effectiveRegion, () -> {
                        changeCredentials.run();
                        return rotatedValue;
                    }, () -> {
                        if (rotateBackend) {
                            containerManager.rotateMasterPassword(cluster.getDockerVolumeName(), cluster.getContainerId(),
                                    cluster.getEngine(), cluster.getMasterUsername(), acceptedPassword, oldPassword);
                        }
                    });
        } else if (releasesManagedSecret) {
            if (secretsManagerService == null) {
                throw new AwsException("InvalidParameterCombination",
                        "ManageMasterUserPassword requires Secrets Manager support.", 400);
            }
            credentialsChanged = secretsManagerService.deleteManagedSecretAfter(
                    cluster.getMasterUserSecretArn(), effectiveRegion, changeCredentials);
        } else {
            changeCredentials.run();
        }
        boolean passwordAccepted = credentialsChanged && hasNewPassword;
        boolean passwordChanged = passwordAccepted && !newPassword.equals(oldPassword);
        if (passwordAccepted) {
            cluster.setMasterPassword(newPassword);
        }
        if (iamEnabled != null) {
            cluster.setIamDatabaseAuthenticationEnabled(iamEnabled);
        }
        if (Boolean.TRUE.equals(manageMasterUserPassword) && cluster.getMasterUserSecretArn() == null) {
            if (cluster.getMasterPassword() == null || cluster.getMasterPassword().isBlank()) {
                cluster.setMasterPassword(generatedMasterPassword());
            }
            attachManagedMasterUserSecret(cluster, effectiveRegion, masterUserSecretKmsKeyId, effectiveSecretKmsKeyId);
        } else if (releasesManagedSecret) {
            if (credentialsChanged) {
                cluster.setMasterUserSecretArn(null);
                cluster.setMasterUserSecretStatus(null);
                cluster.setMasterUserSecretKmsKeyId(null);
            }
        } else if (cluster.getMasterUserSecretArn() != null
                && masterUserSecretKmsKeyId != null
                && !masterUserSecretKmsKeyId.equals(cluster.getMasterUserSecretKmsKeyId())) {
            rekeyManagedMasterUserSecret(cluster, masterUserSecretKmsKeyId, effectiveRegion);
        }
        if (changesParameterGroup) {
            cluster.setParameterGroupName(dbClusterParameterGroupName);
        }
        if (modifiesServerlessV2Scaling) {
            cluster.setServerlessV2MinCapacity(effectiveMinCapacity);
            cluster.setServerlessV2MaxCapacity(effectiveMaxCapacity);
            cluster.setServerlessV2SecondsUntilAutoPause(effectiveAutoPauseSeconds);
        }
        putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
        if (modifiesServerlessV2Scaling) {
            applyAutoPause(cluster);
        }

        // Accepted credentials belong to every endpoint even before a backend is provisioned.
        // Running backends have already accepted the rotation before metadata is published.
        if (passwordChanged) {
            proxyManager.updateMasterPassword(
                    rdsResourceRelayKey(cluster.getDbClusterArn(), id), acceptedPassword);
            updateClusterMembers(cluster, effectiveRegion,
                    member -> member.setMasterPassword(acceptedPassword),
                    relayKey -> proxyManager.updateMasterPassword(relayKey, acceptedPassword));
        }

        if (iamEnabled != null) {
            proxyManager.updateIamEnabled(rdsResourceRelayKey(cluster.getDbClusterArn(), id), iamEnabled);
            updateClusterMembers(cluster, effectiveRegion,
                    member -> member.setIamDatabaseAuthenticationEnabled(iamEnabled),
                    relayKey -> proxyManager.updateIamEnabled(relayKey, iamEnabled));
        }

        LOG.infov("DB cluster {0} modified", id);
        return cluster;
    }

    private void updateClusterMembers(DbCluster cluster, String region,
                                      Consumer<DbInstance> change, Consumer<String> updateProxy) {
        String accountId = currentAccountId();
        for (DbInstance member : listDbInstances(null, region)) {
            if (Objects.equals(cluster.getDbClusterIdentifier(), member.getDbClusterIdentifier())) {
                change.accept(member);
                putInstanceForScope(accountId, region, member.getDbInstanceIdentifier(), member);
                updateProxy.accept(rdsResourceRelayKey(member.getDbInstanceArn(), member.getDbInstanceIdentifier()));
            }
        }
    }

    public void deleteDbCluster(String id) {
        deleteDbCluster(id, regionResolver.getDefaultRegion());
    }

    public void deleteDbCluster(String id, String region) {
        deleteDbCluster(id, region, true);
    }

    /**
     * Deletes a DB cluster. With {@code deleteAutomatedBackups} false the cluster leaves a
     * {@code retained} automated backup behind, which RestoreDBClusterToPointInTime can still use.
     */
    public void deleteDbCluster(String id, String region, boolean deleteAutomatedBackups) {
        String effectiveRegion = effectiveRegion(region);
        while (true) {
            DbCluster cluster = getDbCluster(id, effectiveRegion);
            synchronized (cluster) {
                synchronized (this) {
                    if (findClusterForScope(currentAccountId(), effectiveRegion, id) != cluster) {
                        continue;
                    }
                    doDeleteDbCluster(id, region, deleteAutomatedBackups);
                    return;
                }
            }
        }
    }

    private void doDeleteDbCluster(String id, String region, boolean deleteAutomatedBackups) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = Optional.ofNullable(
                        findClusterForScope(currentAccountId(), effectiveRegion, id))
                .orElseThrow(() ->
                new AwsException("DBClusterNotFoundFault",
                        "DB cluster " + id + " not found.", 404));

        if (cluster.isDeletionProtection()) {
            throw new AwsException("InvalidParameterCombination",
                    "Cannot delete protected Cluster, please disable deletion protection and try again.", 400);
        }
        if (!cluster.getDbClusterMembers().isEmpty()) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + id + " still has DB instances.", 400);
        }
        if (isRegisteredProxyTarget(
                "TRACKED_CLUSTER", id, regionResolver.regionOf(cluster.getDbClusterArn()))) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + id + " is registered with a DB proxy target group.", 400);
        }
        // Taken before the cluster changes, so a failed copy of its data leaves it as it was.
        DbClusterAutomatedBackup retained = deleteAutomatedBackups ? null
                : retainedClusterBackupOf(cluster, effectiveRegion);
        detachFromGlobalClusterBeforeDelete(cluster);

        if (cluster.isManagedSecretCleanupRequired()) {
            cleanupFailedCreateManagedSecret(cluster, effectiveRegion);
        } else {
            detachManagedMasterUserSecret(cluster, effectiveRegion);
        }

        cluster.setStatus(DbInstanceStatus.DELETING);
        putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);

        if (!config.services().rds().mock() || cluster.isBackendCleanupRequired()) {
            proxyManager.stopProxy(rdsResourceRelayKey(cluster.getDbClusterArn(), id));
            if (cluster.isBackendCleanupRequired()
                    || backendCleanupPossible(cluster.getContainerId(), cluster.getDbClusterArn())) {
                if (cluster.isBackendCleanupRequired()) {
                    containerManager.stopForDelete(
                            cluster.getDbClusterArn(), resolvedClusterDockerVolumeName(cluster));
                } else if (cluster.getContainerId() != null) {
                    containerManager.stop(buildClusterHandle(cluster));
                } else {
                    containerManager.stopByRuntimeId(cluster.getDbClusterArn());
                }
                containerManager.removeVolume(
                        cluster.getDbClusterArn(),
                        resolvedClusterStorageResourceId(cluster),
                        resolvedClusterDockerVolumeName(cluster));
                if (cluster.isBackendCleanupRequired()) {
                    cluster.setBackendCleanupRequired(false);
                    putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
                }
            }
        }

        try {
            deleteClusterForScope(currentAccountId(), effectiveRegion, id);
        } catch (RuntimeException | Error failure) {
            try {
                putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
            } catch (RuntimeException | Error restoreFailure) {
                addSuppressedUnlessSelf(failure, restoreFailure);
            }
            throw failure;
        }
        releaseProxyPort(cluster.getProxyPort());
        // Custom endpoints belong to their cluster and go with it, and so do its names.
        clusterEndpointsOf(effectiveRegion, id).forEach(endpoint -> clusterEndpoints.delete(
                clusterEndpointKey(effectiveRegion, endpoint.getDbClusterEndpointIdentifier())));
        if (endpointAddresses != null && cluster.getDbClusterResourceId() != null) {
            synchronized (clusterNameRoutes) {
                endpointAddresses.forgetCluster(cluster.getDbClusterResourceId());
            }
        }
        if (retained != null) {
            clusterAutomatedBackups.put(dbResourceKey(effectiveRegion, cluster.getDbClusterResourceId()), retained);
        }
        LOG.infov("DB cluster {0} deleted", id);
    }

    // ── Global clusters (Aurora global databases) ─────────────────────────────

    /** Engines CreateDBInstanceReadReplica copies; DescribeDBEngineVersions reports the same set. */
    static final Set<String> READ_REPLICA_ENGINES = Set.of("postgres", "mysql", "mariadb");

    static final Set<String> GLOBAL_CLUSTER_ENGINES = Set.of("aurora-mysql", "aurora-postgresql");

    /**
     * Creates an Aurora global database, empty or with an existing cluster (named by ARN or, in
     * the request Region, by identifier) as its primary. With a source, engine, version, database
     * name and encryption come from that cluster and may not be given, as the API reference
     * states.
     */
    public synchronized GlobalCluster createGlobalCluster(String id, String sourceDbClusterIdentifier,
                                                          String engine, String engineVersion,
                                                          String databaseName, Boolean storageEncrypted,
                                                          Boolean deletionProtection,
                                                          Map<String, String> tags, String region) {
        if (id == null || id.isBlank()) {
            throw new AwsException("InvalidParameterValue", "GlobalClusterIdentifier is required.", 400);
        }
        String accountId = currentAccountId();
        if (findGlobalCluster(accountId, id) != null) {
            throw new AwsException("GlobalClusterAlreadyExistsFault",
                    "Global cluster " + id + " already exists.", 400);
        }
        GlobalCluster global = new GlobalCluster();
        global.setGlobalClusterIdentifier(id.toLowerCase(Locale.ROOT));
        global.setGlobalClusterResourceId("cluster-" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 24).toUpperCase());
        global.setGlobalClusterArn(globalClusterArn(regionResolver.getPartition(), accountId, global.getGlobalClusterIdentifier()));
        global.setStatus("available");
        global.setDeletionProtection(Boolean.TRUE.equals(deletionProtection));
        global.setTags(tags);
        global.setCreatedAt(Instant.now());

        if (sourceDbClusterIdentifier != null && !sourceDbClusterIdentifier.isBlank()) {
            if (hasText(engine) || hasText(engineVersion) || hasText(databaseName)
                    || storageEncrypted != null) {
                throw new AwsException("InvalidParameterCombination",
                        "Engine, EngineVersion, DatabaseName and StorageEncrypted can't be specified "
                        + "when SourceDBClusterIdentifier is specified; the global cluster uses the "
                        + "values of the source DB cluster.", 400);
            }
            DbCluster source = resolveClusterReference(sourceDbClusterIdentifier, region);
            requireGlobalClusterEngine(source.getEngineIdentifier(), source.getDbClusterIdentifier());
            if (source.getGlobalClusterIdentifier() != null) {
                throw new AwsException("InvalidDBClusterStateFault",
                        "DB cluster " + source.getDbClusterIdentifier() + " is already a member of "
                        + "global cluster " + source.getGlobalClusterIdentifier() + ".", 400);
            }
            global.setEngine(source.getEngineIdentifier());
            global.setEngineVersion(source.getEngineVersion());
            global.setDatabaseName(source.getDatabaseName());
            global.setStorageEncrypted(source.isStorageEncrypted());
            global.getMembers().add(new GlobalClusterMember(source.getDbClusterArn(), true));
            source.setGlobalClusterIdentifier(global.getGlobalClusterIdentifier());
            putClusterForScope(accountId, regionResolver.regionOf(source.getDbClusterArn()),
                    source.getDbClusterIdentifier(), source);
        } else {
            if (!hasText(engine)) {
                throw new AwsException("InvalidParameterCombination",
                        "Engine must be specified when SourceDBClusterIdentifier is not.", 400);
            }
            requireGlobalClusterEngine(engine, null);
            global.setEngine(engine.toLowerCase(Locale.ROOT));
            global.setEngineVersion(hasText(engineVersion)
                    ? engineVersion : RdsEngineCatalog.defaultVersion(global.getEngine()));
            global.setDatabaseName(hasText(databaseName) ? databaseName : null);
            global.setStorageEncrypted(Boolean.TRUE.equals(storageEncrypted));
        }
        putGlobalCluster(accountId, global);
        LOG.infov("Global cluster {0} created, engine={1}", global.getGlobalClusterIdentifier(), global.getEngine());
        return global;
    }

    /**
     * CreateDBCluster with GlobalClusterIdentifier: the first cluster becomes the primary, every
     * later one a secondary in a Region that has neither the primary nor another secondary. A
     * secondary takes credentials, database name, version and encryption from the primary and
     * may not be given its own, and its database is initialised from a dump of the primary the
     * way a read replica is.
     */
    public DbCluster createDbClusterInGlobalCluster(String globalClusterIdentifier, String id,
                                                    String engineParam, String engineVersion,
                                                    String masterUsername, String masterPassword,
                                                    String databaseName, boolean iamEnabled,
                                                    String paramGroupName, String dbSubnetGroupName,
                                                    String availabilityZone, boolean multiAz, String region,
                                                    Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                                    Integer serverlessV2SecondsUntilAutoPause,
                                                    boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                                    String engineMode, boolean storageEncrypted) {
        return createDbClusterInGlobalCluster(globalClusterIdentifier, id, engineParam, engineVersion,
                masterUsername, masterPassword, databaseName, iamEnabled, paramGroupName,
                dbSubnetGroupName, availabilityZone, multiAz, region, serverlessV2MinCapacity,
                serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause, manageMasterUserPassword,
                masterUserSecretKmsKeyId, engineMode, storageEncrypted, null, false);
    }

    public DbCluster createDbClusterInGlobalCluster(String globalClusterIdentifier, String id,
                                                    String engineParam, String engineVersion,
                                                    String masterUsername, String masterPassword,
                                                    String databaseName, boolean iamEnabled,
                                                    String paramGroupName, String dbSubnetGroupName,
                                                    String availabilityZone, boolean multiAz, String region,
                                                    Double serverlessV2MinCapacity, Double serverlessV2MaxCapacity,
                                                    Integer serverlessV2SecondsUntilAutoPause,
                                                    boolean manageMasterUserPassword, String masterUserSecretKmsKeyId,
                                                    String engineMode, boolean storageEncrypted, Integer requestedPort,
                                                    boolean deletionProtection) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        GlobalCluster global = requireGlobalCluster(accountId, globalClusterIdentifier);
        String engineName = hasText(engineParam) ? engineParam.toLowerCase(Locale.ROOT) : global.getEngine();
        if (!engineName.equals(global.getEngine())) {
            throw new AwsException("InvalidParameterCombination",
                    "Engine " + engineName + " does not match engine " + global.getEngine()
                    + " of global cluster " + global.getGlobalClusterIdentifier() + ".", 400);
        }
        DbCluster primary = global.findPrimary()
                .map(member -> findClusterByArn(accountId, member.getDbClusterArn()))
                .orElse(null);
        DbCluster cluster;
        if (primary == null) {
            cluster = createDbCluster(id, engineName, hasText(engineVersion) ? engineVersion : global.getEngineVersion(),
                    masterUsername, masterPassword,
                    hasText(databaseName) ? databaseName : global.getDatabaseName(), iamEnabled,
                    paramGroupName, dbSubnetGroupName, availabilityZone, multiAz, effectiveRegion,
                    serverlessV2MinCapacity, serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause,
                    manageMasterUserPassword, masterUserSecretKmsKeyId, engineMode,
                    storageEncrypted || global.isStorageEncrypted(), requestedPort, deletionProtection);
        } else {
            if (hasText(masterUsername) || hasText(masterPassword) || manageMasterUserPassword) {
                throw new AwsException("InvalidParameterCombination",
                        "Cannot specify user name for cross region replication cluster", 400);
            }
            if (hasText(databaseName)) {
                throw new AwsException("InvalidParameterCombination",
                        "Cannot specify database name for cross region replication cluster", 400);
            }
            String primaryRegion = regionResolver.regionOf(primary.getDbClusterArn());
            if (primaryRegion.equals(effectiveRegion)) {
                throw new AwsException("InvalidParameterCombination",
                        "A secondary cluster must be in a different Region than the primary cluster "
                        + primary.getDbClusterIdentifier() + " (" + primaryRegion + ").", 400);
            }
            for (GlobalClusterMember member : global.getMembers()) {
                if (regionResolver.regionOf(member.getDbClusterArn()).equals(effectiveRegion)) {
                    throw new AwsException("InvalidParameterCombination",
                            "Global cluster " + global.getGlobalClusterIdentifier()
                            + " already has a cluster in " + effectiveRegion + ".", 400);
                }
            }
            if (primary.getEngine() != DatabaseEngine.POSTGRES) {
                // The point-in-time copy of the primary is pg_dumpall based, the line
                // CreateDBSnapshot and CreateDBInstanceReadReplica draw as well.
                throw new AwsException("InvalidDBClusterStateFault",
                        "Adding a secondary cluster is not supported for engine "
                        + primary.getEngineIdentifier() + ".", 400);
            }
            cluster = createDbCluster(id, engineName, primary.getEngineVersion(),
                    primary.getMasterUsername(), primary.getMasterPassword(),
                    primary.getDatabaseName(), iamEnabled, paramGroupName, dbSubnetGroupName,
                    availabilityZone, multiAz, effectiveRegion, serverlessV2MinCapacity,
                    serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause, false, null,
                    engineMode, primary.isStorageEncrypted(), requestedPort, deletionProtection);
        }
        try {
            attachToGlobalCluster(accountId, global.getGlobalClusterIdentifier(), cluster, primary == null);
            if (primary != null && !config.services().rds().mock()
                    && primary.getContainerId() != null && cluster.getContainerId() != null) {
                String sqlDump = containerManager.createPostgresSnapshot(
                        primary.getContainerId(), primary.getMasterUsername());
                containerManager.restorePostgresSnapshot(
                        cluster.getContainerId(), cluster.getMasterUsername(), sqlDump);
            }
        } catch (Exception e) {
            try {
                if (deletionProtection) {
                    setDeletionProtection(effectiveRegion, id, false);
                }
                deleteDbCluster(id, effectiveRegion);
            } catch (RuntimeException cleanupError) {
                e.addSuppressed(cleanupError);
            }
            if (e instanceof AwsException aws) {
                throw aws;
            }
            AwsException failure = new AwsException("InvalidDBClusterStateFault",
                    "Failed to initialise secondary cluster " + id + " from the primary: " + e.getMessage(), 400);
            failure.initCause(e);
            throw failure;
        }
        return getDbCluster(id, effectiveRegion);
    }

    public synchronized GlobalCluster describeGlobalCluster(String id) {
        return requireGlobalCluster(currentAccountId(), id);
    }

    public synchronized List<GlobalCluster> listGlobalClusters() {
        String accountId = currentAccountId();
        List<GlobalCluster> result = new ArrayList<>();
        if (globalClusters instanceof AccountAwareStorageBackend<GlobalCluster> aware) {
            result.addAll(aware.scanForAccount(accountId, k -> true));
        } else {
            for (GlobalCluster candidate : globalClusters.scan(k -> true)) {
                if (accountId.equals(accountIdFromArn(candidate.getGlobalClusterArn()))) {
                    result.add(candidate);
                }
            }
        }
        result.sort(Comparator.comparing(GlobalCluster::getGlobalClusterIdentifier));
        return result;
    }

    /**
     * Renames the global cluster, toggles deletion protection or upgrades the engine version,
     * which member clusters follow. A rename is reflected on every member.
     */
    public synchronized GlobalCluster modifyGlobalCluster(String id, String newGlobalClusterIdentifier,
                                                          Boolean deletionProtection, String engineVersion,
                                                          Boolean allowMajorVersionUpgrade) {
        String accountId = currentAccountId();
        GlobalCluster global = requireGlobalCluster(accountId, id);
        if (hasText(engineVersion) && !engineVersion.equals(global.getEngineVersion())
                && !sameMajorVersion(global.getEngineVersion(), engineVersion)
                && !Boolean.TRUE.equals(allowMajorVersionUpgrade)) {
            throw new AwsException("InvalidParameterCombination",
                    "The AllowMajorVersionUpgrade flag must be present when upgrading to a new major version.", 400);
        }
        if (hasText(newGlobalClusterIdentifier)
                && !newGlobalClusterIdentifier.equalsIgnoreCase(global.getGlobalClusterIdentifier())) {
            String newId = newGlobalClusterIdentifier.toLowerCase(Locale.ROOT);
            if (findGlobalCluster(accountId, newId) != null) {
                throw new AwsException("GlobalClusterAlreadyExistsFault",
                        "Global cluster " + newId + " already exists.", 400);
            }
            deleteGlobalClusterRecord(accountId, global.getGlobalClusterIdentifier());
            global.setGlobalClusterIdentifier(newId);
            global.setGlobalClusterArn(globalClusterArn(regionResolver.getPartition(), accountId, newId));
            for (GlobalClusterMember member : global.getMembers()) {
                DbCluster cluster = findClusterByArn(accountId, member.getDbClusterArn());
                if (cluster != null) {
                    cluster.setGlobalClusterIdentifier(newId);
                    putClusterForScope(accountId, regionResolver.regionOf(cluster.getDbClusterArn()),
                            cluster.getDbClusterIdentifier(), cluster);
                }
            }
        }
        if (deletionProtection != null) {
            global.setDeletionProtection(deletionProtection);
        }
        if (hasText(engineVersion)) {
            global.setEngineVersion(engineVersion);
            for (GlobalClusterMember member : global.getMembers()) {
                DbCluster cluster = findClusterByArn(accountId, member.getDbClusterArn());
                if (cluster != null) {
                    cluster.setEngineVersion(engineVersion);
                    putClusterForScope(accountId, regionResolver.regionOf(cluster.getDbClusterArn()),
                            cluster.getDbClusterIdentifier(), cluster);
                }
            }
        }
        putGlobalCluster(accountId, global);
        return global;
    }

    /** Deletes an empty global cluster; one with members or deletion protection is refused. */
    public synchronized GlobalCluster deleteGlobalCluster(String id) {
        String accountId = currentAccountId();
        GlobalCluster global = requireGlobalCluster(accountId, id);
        if (global.isDeletionProtection()) {
            throw new AwsException("InvalidGlobalClusterStateFault",
                    "Cannot delete protected Global Cluster, please disable deletion protection and try again.", 400);
        }
        if (!global.getMembers().isEmpty()) {
            throw new AwsException("InvalidGlobalClusterStateFault",
                    "Global cluster " + global.getGlobalClusterIdentifier() + " still has "
                    + global.getMembers().size() + " DB cluster(s) attached. Remove them first.", 400);
        }
        deleteGlobalClusterRecord(accountId, global.getGlobalClusterIdentifier());
        global.setStatus("deleting");
        LOG.infov("Global cluster {0} deleted", global.getGlobalClusterIdentifier());
        return global;
    }

    /**
     * Detaches a member: it becomes a standalone cluster with read-write capability. The primary
     * can only be removed once every secondary has been.
     */
    public synchronized GlobalCluster removeFromGlobalCluster(String id, String dbClusterIdentifier, String region) {
        String accountId = currentAccountId();
        GlobalCluster global = requireGlobalCluster(accountId, id);
        DbCluster cluster = resolveClusterReference(dbClusterIdentifier, region);
        GlobalClusterMember member = global.findMember(cluster.getDbClusterArn())
                .orElseThrow(() -> new AwsException("DBClusterNotFoundFault",
                        "DB cluster " + cluster.getDbClusterIdentifier() + " is not a member of global cluster "
                        + global.getGlobalClusterIdentifier() + ".", 404));
        if (member.isWriter() && global.getMembers().size() > 1) {
            throw new AwsException("InvalidGlobalClusterStateFault",
                    "DB cluster " + cluster.getDbClusterIdentifier() + " is the primary cluster of global "
                    + "cluster " + global.getGlobalClusterIdentifier()
                    + "; remove all secondary clusters before removing the primary.", 400);
        }
        global.getMembers().remove(member);
        putGlobalCluster(accountId, global);
        cluster.setGlobalClusterIdentifier(null);
        putClusterForScope(accountId, regionResolver.regionOf(cluster.getDbClusterArn()),
                cluster.getDbClusterIdentifier(), cluster);
        return global;
    }

    /**
     * Promotes the named secondary to primary and demotes the current primary to a secondary, the
     * topology AWS keeps for a switchover and restores after a managed failover once the old
     * primary Region is healthy again, which here it always is.
     */
    public synchronized GlobalCluster failoverGlobalCluster(String id, String targetDbClusterIdentifier,
                                                            Boolean allowDataLoss, Boolean switchover,
                                                            String region) {
        if (Boolean.TRUE.equals(allowDataLoss) && switchover != null) {
            throw new AwsException("InvalidParameterCombination",
                    "AllowDataLoss and Switchover can't be specified together.", 400);
        }
        return promoteGlobalClusterMember(id, targetDbClusterIdentifier, region);
    }

    public synchronized GlobalCluster switchoverGlobalCluster(String id, String targetDbClusterIdentifier,
                                                              String region) {
        return promoteGlobalClusterMember(id, targetDbClusterIdentifier, region);
    }

    private GlobalCluster promoteGlobalClusterMember(String id, String targetDbClusterIdentifier, String region) {
        String accountId = currentAccountId();
        GlobalCluster global = requireGlobalCluster(accountId, id);
        if (targetDbClusterIdentifier == null || targetDbClusterIdentifier.isBlank()) {
            throw new AwsException("InvalidParameterValue", "TargetDbClusterIdentifier is required.", 400);
        }
        DbCluster target = resolveClusterReference(targetDbClusterIdentifier, region);
        GlobalClusterMember targetMember = global.findMember(target.getDbClusterArn())
                .orElseThrow(() -> new AwsException("DBClusterNotFoundFault",
                        "DB cluster " + target.getDbClusterIdentifier() + " is not a member of global cluster "
                        + global.getGlobalClusterIdentifier() + ".", 404));
        if (global.getMembers().size() < 2) {
            throw new AwsException("InvalidGlobalClusterStateFault",
                    "Global cluster " + global.getGlobalClusterIdentifier()
                    + " has no secondary cluster to promote.", 400);
        }
        if (targetMember.isWriter()) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + target.getDbClusterIdentifier() + " is already the primary cluster of "
                    + "global cluster " + global.getGlobalClusterIdentifier() + ".", 400);
        }
        for (GlobalClusterMember member : global.getMembers()) {
            member.setWriter(member == targetMember);
        }
        putGlobalCluster(accountId, global);
        LOG.infov("Global cluster {0}: {1} is now the primary cluster",
                global.getGlobalClusterIdentifier(), target.getDbClusterIdentifier());
        return global;
    }

    /**
     * Forces a failover inside a DB cluster: the named member, or the first reader when none is
     * named, becomes the writer. A cluster without a reader has nothing to fail over to.
     */
    public DbCluster failoverDbCluster(String id, String targetDbInstanceIdentifier, String region) {
        return withClusterPublication(id, region, () -> doFailoverDbCluster(id, targetDbInstanceIdentifier, region));
    }

    private DbCluster doFailoverDbCluster(String id, String targetDbInstanceIdentifier, String region) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(id, effectiveRegion);
        String writer = cluster.resolveWriterIdentifier();
        List<String> readers = cluster.getDbClusterMembers().stream()
                .filter(member -> !member.equalsIgnoreCase(writer))
                .toList();
        if (readers.isEmpty()) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + id + " has no reader instance to fail over to.", 400);
        }
        String target = readers.get(0);
        if (hasText(targetDbInstanceIdentifier)) {
            target = cluster.getDbClusterMembers().stream()
                    .filter(member -> member.equalsIgnoreCase(targetDbInstanceIdentifier))
                    .findFirst()
                    .orElseThrow(() -> new AwsException("InvalidDBInstanceState",
                            "DB instance " + targetDbInstanceIdentifier + " is not a member of DB cluster "
                            + id + ".", 400));
            if (target.equalsIgnoreCase(writer)) {
                throw new AwsException("InvalidDBInstanceState",
                        "DB instance " + target + " is already the writer of DB cluster " + id + ".", 400);
            }
        }
        cluster.setClusterWriterIdentifier(target);
        putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
        // The cluster endpoint now resolves to the new writer, as Aurora moves it on failover.
        routeClusterNames(cluster);
        LOG.infov("DB cluster {0}: {1} is now the writer", id, target);
        return cluster;
    }

    /**
     * The membership checks run again here, under the lock, because the cluster's container was
     * started outside it: two concurrent joins that both passed the early checks would otherwise
     * both attach, leaving two primaries or two secondaries in one Region. A join that lost the
     * race fails, and the caller deletes the cluster it created.
     */
    private void attachToGlobalCluster(String accountId, String globalClusterIdentifier,
                                       DbCluster cluster, boolean asPrimary) {
        synchronized (this) {
            GlobalCluster global = requireGlobalCluster(accountId, globalClusterIdentifier);
            String region = regionResolver.regionOf(cluster.getDbClusterArn());
            if (asPrimary && global.findPrimary().isPresent()) {
                throw new AwsException("InvalidParameterCombination",
                        "Global cluster " + global.getGlobalClusterIdentifier()
                        + " already has a primary cluster.", 400);
            }
            if (!asPrimary && global.findPrimary().isEmpty()) {
                throw new AwsException("InvalidGlobalClusterStateFault",
                        "Global cluster " + global.getGlobalClusterIdentifier()
                        + " has no primary cluster to replicate from.", 400);
            }
            for (GlobalClusterMember member : global.getMembers()) {
                if (regionResolver.regionOf(member.getDbClusterArn()).equals(region)) {
                    throw new AwsException("InvalidParameterCombination",
                            "Global cluster " + global.getGlobalClusterIdentifier()
                            + " already has a cluster in " + region + ".", 400);
                }
            }
            global.getMembers().add(new GlobalClusterMember(cluster.getDbClusterArn(), asPrimary));
            putGlobalCluster(accountId, global);
            cluster.setGlobalClusterIdentifier(global.getGlobalClusterIdentifier());
            putClusterForScope(accountId, regionResolver.regionOf(cluster.getDbClusterArn()),
                    cluster.getDbClusterIdentifier(), cluster);
        }
    }

    /**
     * A member cluster leaves its global cluster when deleted, except the primary while
     * secondaries remain, which AWS refuses.
     */
    private void detachFromGlobalClusterBeforeDelete(DbCluster cluster) {
        if (cluster.getGlobalClusterIdentifier() == null) {
            return;
        }
        String accountId = currentAccountId();
        GlobalCluster global = findGlobalCluster(accountId, cluster.getGlobalClusterIdentifier());
        if (global == null) {
            cluster.setGlobalClusterIdentifier(null);
            return;
        }
        GlobalClusterMember member = global.findMember(cluster.getDbClusterArn()).orElse(null);
        if (member == null) {
            cluster.setGlobalClusterIdentifier(null);
            return;
        }
        if (member.isWriter() && global.getMembers().size() > 1) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + cluster.getDbClusterIdentifier() + " is the primary cluster of global "
                    + "cluster " + global.getGlobalClusterIdentifier()
                    + "; remove all secondary clusters before deleting it.", 400);
        }
        global.getMembers().remove(member);
        putGlobalCluster(accountId, global);
        cluster.setGlobalClusterIdentifier(null);
    }

    private GlobalCluster requireGlobalCluster(String accountId, String id) {
        if (id == null || id.isBlank()) {
            throw new AwsException("InvalidParameterValue", "GlobalClusterIdentifier is required.", 400);
        }
        GlobalCluster global = findGlobalCluster(accountId, id);
        if (global == null) {
            throw new AwsException("GlobalClusterNotFoundFault",
                    "Global cluster '" + id + "' not found", 404);
        }
        return global;
    }

    private GlobalCluster findGlobalCluster(String accountId, String id) {
        String key = globalClusterKey(id);
        if (globalClusters instanceof AccountAwareStorageBackend<GlobalCluster> aware) {
            return aware.getForAccount(accountId, key).orElse(null);
        }
        return globalClusters.get(key)
                .filter(global -> accountId.equals(accountIdFromArn(global.getGlobalClusterArn())))
                .orElse(null);
    }

    private void putGlobalCluster(String accountId, GlobalCluster global) {
        String key = globalClusterKey(global.getGlobalClusterIdentifier());
        if (globalClusters instanceof AccountAwareStorageBackend<GlobalCluster> aware) {
            aware.putForAccount(accountId, key, global);
        } else {
            globalClusters.put(key, global);
        }
    }

    private void deleteGlobalClusterRecord(String accountId, String id) {
        String key = globalClusterKey(id);
        if (globalClusters instanceof AccountAwareStorageBackend<GlobalCluster> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            globalClusters.delete(key);
        }
    }

    private static String globalClusterKey(String id) {
        return "global:" + id.toLowerCase(Locale.ROOT);
    }

    private static String globalClusterArn(String partition, String accountId, String id) {
        return AwsArnUtils.Arn.global(partition, "rds", accountId, "global-cluster:" + id).toString();
    }

    private static void requireGlobalClusterEngine(String engine, String clusterId) {
        String name = engine == null ? "" : engine.toLowerCase(Locale.ROOT);
        if (!GLOBAL_CLUSTER_ENGINES.contains(name)) {
            throw new AwsException("InvalidParameterValue",
                    (clusterId != null ? "DB cluster " + clusterId + " runs engine " + name + "; only "
                            : "Engine " + name + " is not valid for a global cluster; only ")
                    + "aurora-mysql and aurora-postgresql are supported.", 400);
        }
    }


    private static boolean sameMajorVersion(String current, String requested) {
        if (current == null || requested == null) {
            return true;
        }
        return current.split("\\.")[0].equals(requested.split("\\.")[0]);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** A DB cluster named by ARN (any Region of the account) or by identifier in the request Region. */
    private DbCluster resolveClusterReference(String reference, String region) {
        String accountId = currentAccountId();
        if (reference == null || reference.isBlank()) {
            throw new AwsException("InvalidParameterValue", "DBClusterIdentifier is required.", 400);
        }
        if (AwsArnUtils.isArn(reference)) {
            DbCluster cluster = findClusterByArn(accountId, reference);
            if (cluster == null) {
                throw new AwsException("DBClusterNotFoundFault", "DB cluster " + reference + " not found.", 404);
            }
            return cluster;
        }
        return getDbCluster(reference, effectiveRegion(region));
    }

    private DbCluster findClusterByArn(String accountId, String arn) {
        for (DbCluster candidate : clusters.scan(k -> true)) {
            if (arn.equalsIgnoreCase(candidate.getDbClusterArn())
                    && accountId.equals(accountIdFromArn(candidate.getDbClusterArn()))) {
                return findClusterForScope(accountId, regionResolver.regionOf(candidate.getDbClusterArn()),
                        candidate.getDbClusterIdentifier());
            }
        }
        return null;
    }

    // ── DB Proxies (AWS::RDS::DBProxy) ──────────────────────────────────────────

    /**
     * Creates a DB Proxy. No relay is started here: the backend target is unknown until a target
     * group registers a cluster/instance (see {@link #registerDbProxyTargets}). The relay listens on
     * the engine family's default port when available, otherwise an allocated pool port.
     */
    public DbProxy createDbProxy(String dbProxyName, String engineFamily, boolean requireTls,
                                 boolean iamAuth, String roleArn, List<String> vpcSubnetIds,
                                 List<String> vpcSecurityGroupIds, List<DbProxyAuth> auth,
                                 Map<String, String> tags) {
        return createDbProxy(dbProxyName, engineFamily, requireTls, iamAuth, roleArn,
                vpcSubnetIds, vpcSecurityGroupIds, auth, 1800, false, tags,
                regionResolver.getDefaultRegion());
    }

    public DbProxy createDbProxy(String dbProxyName, String engineFamily, boolean requireTls,
                                 boolean iamAuth, String roleArn, List<String> vpcSubnetIds,
                                 List<String> vpcSecurityGroupIds, List<DbProxyAuth> auth,
                                 int idleClientTimeout, boolean debugLogging,
                                 Map<String, String> tags, String region) {
        return createDbProxy(dbProxyName, engineFamily, requireTls, iamAuth, "NONE", roleArn,
                vpcSubnetIds, vpcSecurityGroupIds, auth, idleClientTimeout, debugLogging, tags, region);
    }

    public DbProxy createDbProxy(String dbProxyName, String engineFamily, boolean requireTls,
                                 boolean iamAuth, String defaultAuthScheme, String roleArn,
                                 List<String> vpcSubnetIds,
                                 List<String> vpcSecurityGroupIds, List<DbProxyAuth> auth,
                                 int idleClientTimeout, boolean debugLogging,
                                 Map<String, String> tags, String region) {
        return createDbProxy(dbProxyName, engineFamily, requireTls, iamAuth, defaultAuthScheme, roleArn,
                vpcSubnetIds, vpcSecurityGroupIds, auth, idleClientTimeout, debugLogging, tags, region,
                null, null);
    }

    public synchronized DbProxy createDbProxy(String dbProxyName, String engineFamily, boolean requireTls,
                                               boolean iamAuth, String defaultAuthScheme, String roleArn,
                                               List<String> vpcSubnetIds,
                                               List<String> vpcSecurityGroupIds, List<DbProxyAuth> auth,
                                               int idleClientTimeout, boolean debugLogging,
                                               Map<String, String> tags, String region,
                                               String endpointNetworkType, String targetConnectionNetworkType) {
        String effectiveDefaultAuthScheme = normalizeDefaultAuthScheme(defaultAuthScheme);
        validateDbProxyCreate(dbProxyName, engineFamily, roleArn, vpcSubnetIds, auth,
                effectiveDefaultAuthScheme, idleClientTimeout);
        String effectiveRegion = effectiveRegion(region);
        String vpcId = resolveDbProxyVpc(vpcSubnetIds, effectiveRegion);
        if (requiresIpv6VpcCidrBlock(endpointNetworkType, targetConnectionNetworkType)) {
            validateVpcHasIpv6CidrBlock(vpcId, effectiveRegion);
            validateSubnetsHaveIpv6CidrBlock(vpcSubnetIds, effectiveRegion);
        }
        String proxyKey = dbProxyKey(effectiveRegion, dbProxyName);
        String accountId = currentAccountId();
        // A proxy's endpoint hostname is built from its name and DNS names ignore case, so names that differ only
        // in case would be one hostname.
        if (findDbProxy(dbProxyName, effectiveRegion).isPresent()
                || scopedKeyExists(proxies, accountId, proxyKey)
                || listDbProxies(null, effectiveRegion).stream()
                        .anyMatch(existing -> existing.getDbProxyName().equalsIgnoreCase(dbProxyName))) {
            throw new AwsException("DBProxyAlreadyExistsFault",
                    "DB proxy " + dbProxyName + " already exists.", 400);
        }

        boolean mock = config.services().rds().mock();
        // Proxies share a hostname, so each needs its own listener port. In their VPC each endpoint serves the engine
        // family's port at its own address, so the listener's is any free one.
        int proxyPort = endpointsInVpc() ? allocateProxyPort()
                : reserveOrAllocateProxyPort(defaultPortForEngineFamily(engineFamily));
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName(dbProxyName);
        proxy.setEngineFamily(engineFamily.toUpperCase());
        proxy.setRequireTls(requireTls);
        proxy.setIamAuth(iamAuth || "IAM_AUTH".equals(effectiveDefaultAuthScheme)
                || (auth != null && auth.stream()
                .anyMatch(entry -> isIamEnabledAuthMode(entry.getIamAuth()))));
        proxy.setDefaultAuthScheme(effectiveDefaultAuthScheme);
        proxy.setRoleArn(roleArn);
        proxy.setVpcSubnetIds(vpcSubnetIds);
        proxy.setVpcSecurityGroupIds(vpcSecurityGroupIds);
        proxy.setAuth(auth);
        proxy.setIdleClientTimeout(idleClientTimeout);
        proxy.setDebugLogging(debugLogging);
        if (endpointNetworkType != null && !endpointNetworkType.isBlank()) {
            proxy.setEndpointNetworkType(endpointNetworkType.toUpperCase());
        }
        if (targetConnectionNetworkType != null && !targetConnectionNetworkType.isBlank()) {
            proxy.setTargetConnectionNetworkType(targetConnectionNetworkType.toUpperCase());
        }
        proxy.setTags(tags);
        proxy.setProxyPort(proxyPort);
        proxy.setEndpointHost(mock ? "localhost" : dbProxyEndpointHost());
        proxy.setStatus("available");
        Instant now = Instant.now();
        proxy.setCreatedAt(now);
        proxy.setUpdatedAt(now);
        proxy.setVpcId(vpcId);
        String resourceId = "prx-" + randomResourceSuffix();
        proxy.setDbProxyResourceId(resourceId);
        proxy.setDbProxyArn(regionResolver.buildArn("rds", effectiveRegion, "db-proxy:" + resourceId));
        if (assignProxyEndpoint(proxy)) {
            try {
                serveProxyInVpc(proxy);
            } catch (RuntimeException serveFailure) {
                endpointAddresses.discard(proxy.getVpcEndpointId());
                releaseProxyPort(proxyPort);
                throw serveFailure;
            }
        }

        DbProxyTargetGroup targetGroup = new DbProxyTargetGroup();
        targetGroup.setDbProxyName(dbProxyName);
        targetGroup.setTargetGroupName("default");
        targetGroup.setTargetGroupArn(regionResolver.buildArn("rds", effectiveRegion,
                "target-group:prx-tg-" + randomResourceSuffix()));
        targetGroup.setDefaultTargetGroup(true);
        if ("SQLSERVER".equalsIgnoreCase(engineFamily)) {
            targetGroup.setMaxConnectionsPercent(10);
            targetGroup.setMaxIdleConnectionsPercent(5);
        }
        targetGroup.setCreatedAt(now);
        targetGroup.setUpdatedAt(now);

        try {
            putProxyForAccount(accountId, proxyKey, proxy);
            putTargetGroupForAccount(accountId, proxyKey, targetGroup);
        } catch (RuntimeException createFailure) {
            attemptRollback(createFailure,
                    () -> deleteTargetGroupKey(accountId, proxyKey));
            attemptRollback(createFailure,
                    () -> deleteProxyKey(accountId, proxyKey));
            boolean stateRemoved = false;
            try {
                stateRemoved = getProxyForAccount(accountId, proxyKey).isEmpty()
                        && getTargetGroupForAccount(accountId, proxyKey).isEmpty();
            } catch (RuntimeException verificationFailure) {
                createFailure.addSuppressed(verificationFailure);
            }
            if (stateRemoved) {
                if (proxyInVpc(proxy)) {
                    endpointAddresses.discard(proxy.getVpcEndpointId());
                }
                releaseProxyPort(proxyPort);
                throw createFailure;
            }
            attemptRollback(createFailure,
                    () -> putProxyForAccount(accountId, proxyKey, proxy));
            attemptRollback(createFailure,
                    () -> putTargetGroupForAccount(accountId, proxyKey, targetGroup));
            throw createFailure;
        }
        LOG.infov("DB proxy {0} created (mock={1}), endpoint={2}",
                dbProxyName, String.valueOf(mock), proxy.getEndpoint());
        return proxy;
    }

    public synchronized DbProxy modifyDbProxy(
            String dbProxyName, String defaultAuthScheme, List<DbProxyAuth> auth,
            Boolean requireTls, Integer idleClientTimeout, Boolean debugLogging,
            String roleArn, List<String> vpcSecurityGroupIds, Map<String, String> tags,
            String region) {
        String effectiveRegion = effectiveRegion(region);
        String proxyKey = dbProxyKey(effectiveRegion, dbProxyName);
        DbProxy existing = getDbProxy(dbProxyName, effectiveRegion);
        DbProxy updated = copyDbProxy(existing);

        if (defaultAuthScheme != null) {
            updated.setDefaultAuthScheme(normalizeDefaultAuthScheme(defaultAuthScheme));
        } else if (updated.getDefaultAuthScheme() == null) {
            updated.setDefaultAuthScheme("NONE");
        }
        if (auth != null) {
            updated.setAuth(auth);
        }
        if (requireTls != null) {
            updated.setRequireTls(requireTls);
        }
        if (idleClientTimeout != null) {
            updated.setIdleClientTimeout(idleClientTimeout);
        }
        if (debugLogging != null) {
            updated.setDebugLogging(debugLogging);
        }
        if (roleArn != null) {
            updated.setRoleArn(roleArn);
        }
        if (vpcSecurityGroupIds != null) {
            updated.setVpcSecurityGroupIds(vpcSecurityGroupIds);
        }
        if (tags != null) {
            updated.setTags(tags);
        }
        boolean effectiveIamAuth = "IAM_AUTH".equals(updated.getDefaultAuthScheme())
                || updated.getAuth().stream()
                .anyMatch(entry -> isIamEnabledAuthMode(entry.getIamAuth()));
        updated.setIamAuth(effectiveIamAuth);

        validateDbProxyCreate(updated.getDbProxyName(), updated.getEngineFamily(),
                updated.getRoleArn(), updated.getVpcSubnetIds(), updated.getAuth(),
                normalizeDefaultAuthScheme(updated.getDefaultAuthScheme()),
                updated.getIdleClientTimeout());
        if (sameDbProxyState(existing, updated)) {
            return existing;
        }

        DbProxyTargetGroup targetGroup = getDefaultProxyTargetGroup(
                dbProxyName, "default", effectiveRegion);
        DbProxyTarget registeredTarget = targetGroup.getTargets().isEmpty()
                ? null : targetGroup.getTargets().get(0);
        if (registeredTarget != null && !config.services().rds().mock()) {
            rejectRelayIamUnsupported(updated);
        }

        updated.setUpdatedAt(Instant.now());
        String accountId = accountIdFromArn(existing.getDbProxyArn());
        if (registeredTarget == null || config.services().rds().mock()
                || existing.isIamAuth() == updated.isIamAuth()) {
            try {
                putProxyForAccount(accountId, proxyKey, updated);
                return updated;
            } catch (RuntimeException updateFailure) {
                attemptRollback(updateFailure,
                        () -> putProxyForAccount(accountId, proxyKey, existing));
                throw updateFailure;
            }
        }

        try {
            proxyManager.stopProxy(dbProxyRelayKey(existing));
        } catch (RuntimeException stopFailure) {
            attemptRollback(stopFailure,
                    () -> startDbProxyRelay(existing, registeredTarget));
            throw stopFailure;
        }
        try {
            startDbProxyRelay(updated, registeredTarget);
            putProxyForAccount(accountId, proxyKey, updated);
            return updated;
        } catch (RuntimeException updateFailure) {
            attemptRollback(updateFailure,
                    () -> proxyManager.stopProxy(dbProxyRelayKey(updated)));
            attemptRollback(updateFailure,
                    () -> putProxyForAccount(accountId, proxyKey, existing));
            attemptRollback(updateFailure,
                    () -> startDbProxyRelay(existing, registeredTarget));
            throw updateFailure;
        }
    }

    /**
     * Registers the target cluster/instance for a proxy's (single, "default") target group and — in
     * real mode — starts the auth relay forwarding the proxy endpoint to the target's backend
     * container. This is the point where the backend host/port become known.
     */
    public DbProxyTargetGroup registerDbProxyTargets(String dbProxyName, String targetGroupName,
                                                      List<String> dbClusterIdentifiers,
                                                      List<String> dbInstanceIdentifiers,
                                                      int maxConnectionsPercent,
                                                      int maxIdleConnectionsPercent) {
        return registerDbProxyTargets(dbProxyName, targetGroupName, dbClusterIdentifiers,
                dbInstanceIdentifiers, maxConnectionsPercent, maxIdleConnectionsPercent,
                regionResolver.getDefaultRegion());
    }

    public synchronized DbProxyTargetGroup registerDbProxyTargets(
            String dbProxyName, String targetGroupName,
            List<String> dbClusterIdentifiers, List<String> dbInstanceIdentifiers,
            int maxConnectionsPercent, int maxIdleConnectionsPercent, String region) {
        String effectiveRegion = effectiveRegion(region);
        String proxyKey = dbProxyKey(effectiveRegion, dbProxyName);
        DbProxy proxy = getDbProxy(dbProxyName, effectiveRegion);
        DbProxyTargetGroup targetGroup = getDefaultProxyTargetGroup(
                dbProxyName, targetGroupName, effectiveRegion);
        if (!config.services().rds().mock()) {
            rejectRelayIamUnsupported(proxy);
        }

        int clusterCount = dbClusterIdentifiers == null ? 0 : dbClusterIdentifiers.size();
        int instanceCount = dbInstanceIdentifiers == null ? 0 : dbInstanceIdentifiers.size();
        if (clusterCount + instanceCount == 0) {
            throw new AwsException("InvalidParameterValue",
                    "RegisterDBProxyTargets requires a DBClusterIdentifier or DBInstanceIdentifier.", 400);
        }
        if (clusterCount + instanceCount != 1) {
            throw new AwsException("InvalidParameterCombination",
                    "Floci currently supports exactly one DB cluster or DB instance per proxy target group.", 400);
        }
        Integer configuredMaxConnections = maxConnectionsPercent > 0 ? maxConnectionsPercent : null;
        Integer configuredMaxIdle = maxIdleConnectionsPercent > 0 ? maxIdleConnectionsPercent : null;
        validatePoolConfiguration(configuredMaxConnections, configuredMaxIdle);

        String backendHost;
        int backendPort;
        String backendRuntimeId;
        DatabaseEngine engine;
        String masterUser;
        String masterPassword;
        String dbName;
        DbProxyTarget target;
        String proxyAccountId = accountIdFromArn(proxy.getDbProxyArn());

        if (clusterCount == 1) {
            String clusterId = dbClusterIdentifiers.get(0);
            DbCluster cluster = Optional.ofNullable(findClusterForScope(
                            proxyAccountId, effectiveRegion, clusterId))
                    .orElseThrow(() ->
                    new AwsException("DBClusterNotFoundFault", "DB cluster " + clusterId + " not found.", 404));
            if (cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
                throw new AwsException("InvalidDBClusterStateFault",
                        "DB cluster " + clusterId + " is not available.", 400);
            }
            validateProxyTargetScope(cluster.getDbClusterArn(), proxyAccountId,
                    effectiveRegion, "DB cluster", clusterId);
            backendHost = cluster.getContainerHost();
            backendPort = cluster.getContainerPort();
            backendRuntimeId = cluster.getDbClusterArn();
            engine = cluster.getEngine();
            masterUser = cluster.getMasterUsername();
            masterPassword = cluster.getMasterPassword();
            dbName = cluster.getDatabaseName();
            target = new DbProxyTarget("TRACKED_CLUSTER", clusterId, cluster.getDbClusterArn(),
                    cluster.getContainerHost(), cluster.getContainerPort());
        } else {
            String instanceId = dbInstanceIdentifiers.get(0);
            DbInstance instance = Optional.ofNullable(findInstanceForScope(
                            proxyAccountId, effectiveRegion, instanceId))
                    .orElseThrow(() ->
                    new AwsException("DBInstanceNotFound", "DB instance " + instanceId + " not found.", 404));
            if (instance.getStatus() != DbInstanceStatus.AVAILABLE) {
                throw new AwsException("InvalidDBInstanceState",
                        "DB instance " + instanceId + " is not available.", 400);
            }
            validateProxyTargetScope(instance.getDbInstanceArn(), proxyAccountId,
                    effectiveRegion, "DB instance", instanceId);
            backendHost = instance.getContainerHost();
            backendPort = instance.getContainerPort();
            backendRuntimeId = instanceBackendIdentity(instance).runtimeId();
            engine = instance.getEngine();
            masterUser = instance.getMasterUsername();
            masterPassword = instance.getMasterPassword();
            dbName = instance.getDbName();
            target = new DbProxyTarget("RDS_INSTANCE", instanceId, instance.getDbInstanceArn(),
                    instance.getContainerHost(), instance.getContainerPort());
        }

        validateTargetEngineFamily(proxy, engine, clusterCount == 1);
        if (targetGroup.getTargets().stream().anyMatch(existing ->
                existing.getType().equals(target.getType())
                        && existing.getRdsResourceId().equals(target.getRdsResourceId()))) {
            throw new AwsException("DBProxyTargetAlreadyRegisteredFault",
                    "The target is already registered with proxy " + dbProxyName + ".", 400);
        }
        if (!targetGroup.getTargets().isEmpty()) {
            throw new AwsException("InvalidDBProxyStateFault",
                    "The default target group already has a registered target.", 400);
        }

        boolean realMode = !config.services().rds().mock();
        if (realMode) {
            if (backendHost == null || backendPort <= 0) {
                throw new AwsException("InvalidDBProxyStateFault",
                        "Target backend for proxy " + dbProxyName + " is not available.", 400);
            }
        }

        DbProxyTargetGroup updatedTargetGroup = copyProxyTargetGroup(targetGroup);
        if (configuredMaxConnections != null) {
            updatedTargetGroup.setMaxConnectionsPercent(configuredMaxConnections);
        }
        if (configuredMaxIdle != null) {
            updatedTargetGroup.setMaxIdleConnectionsPercent(configuredMaxIdle);
        } else if (configuredMaxConnections != null) {
            updatedTargetGroup.setMaxIdleConnectionsPercent(configuredMaxConnections / 2);
        }
        updatedTargetGroup.getTargets().add(target);
        updatedTargetGroup.setUpdatedAt(Instant.now());
        DbProxy updatedProxy = null;
        if (!"available".equals(proxy.getStatus())) {
            updatedProxy = copyDbProxy(proxy);
            updatedProxy.setStatus("available");
            updatedProxy.setUpdatedAt(Instant.now());
        }
        try {
            if (realMode) {
                String effectiveMasterUser = masterUser != null ? masterUser : "root";
                final String targetId = target.getRdsResourceId();
                final boolean isCluster = "TRACKED_CLUSTER".equals(target.getType());
                final String targetRegion = regionResolver.regionOf(proxy.getDbProxyArn());
                proxyManager.startProxy(dbProxyRelayKey(proxy), backendRuntimeId, engine, proxy.isIamAuth(),
                        proxy.getProxyPort(), backendHost, backendPort, proxy.getEndpointHost(),
                        effectiveMasterUser, masterPassword, dbName,
                        (user, pw) -> isCluster
                                ? validateDbClusterPasswordForScope(
                                        proxyAccountId, targetRegion, targetId, user, pw)
                                : validateDbPasswordForScope(
                                        proxyAccountId, targetRegion, targetId, user, pw),
                        proxyBinding(engine, proxy.getEndpointHost(), proxyPublishedPort(proxy),
                                targetRegion, proxyAccountId, proxy.getDbProxyResourceId()),
                        RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY);
            }
            putTargetGroupForAccount(proxyAccountId, proxyKey, updatedTargetGroup);
            if (updatedProxy != null) {
                putProxyForAccount(proxyAccountId, proxyKey, updatedProxy);
            }
        } catch (RuntimeException e) {
            if (realMode) {
                attemptRollback(e,
                        () -> proxyManager.stopProxy(dbProxyRelayKey(proxy)));
            }
            attemptRollback(e,
                    () -> putTargetGroupForAccount(proxyAccountId, proxyKey, targetGroup));
            if (updatedProxy != null) {
                attemptRollback(e,
                        () -> putProxyForAccount(proxyAccountId, proxyKey, proxy));
            }
            throw e;
        }
        LOG.infov("DB proxy {0} target group default registered target {1}",
                dbProxyName, target.getRdsResourceId());
        return updatedTargetGroup;
    }

    public DbProxyTargetGroup configureDbProxyTargetGroup(String dbProxyName,
                                                           String targetGroupName,
                                                           Integer maxConnectionsPercent,
                                                           Integer maxIdleConnectionsPercent) {
        return configureDbProxyTargetGroup(dbProxyName, targetGroupName, maxConnectionsPercent,
                maxIdleConnectionsPercent, null, null, null, regionResolver.getDefaultRegion());
    }

    public DbProxyTargetGroup configureDbProxyTargetGroup(
            String dbProxyName, String targetGroupName,
            Integer maxConnectionsPercent, Integer maxIdleConnectionsPercent, String region) {
        return configureDbProxyTargetGroup(dbProxyName, targetGroupName, maxConnectionsPercent,
                maxIdleConnectionsPercent, null, null, null, region);
    }

    public synchronized DbProxyTargetGroup configureDbProxyTargetGroup(
            String dbProxyName, String targetGroupName,
            Integer maxConnectionsPercent, Integer maxIdleConnectionsPercent,
            Integer connectionBorrowTimeout, String initQuery,
            List<String> sessionPinningFilters, String region) {
        String effectiveRegion = effectiveRegion(region);
        DbProxy proxy = getDbProxy(dbProxyName, effectiveRegion);
        DbProxyTargetGroup targetGroup = getDefaultProxyTargetGroup(
                dbProxyName, targetGroupName, effectiveRegion);
        validatePoolConfiguration(maxConnectionsPercent, maxIdleConnectionsPercent,
                connectionBorrowTimeout, sessionPinningFilters);
        DbProxyTargetGroup updatedTargetGroup = copyProxyTargetGroup(targetGroup);
        if (maxConnectionsPercent != null) {
            updatedTargetGroup.setMaxConnectionsPercent(maxConnectionsPercent);
        }
        if (maxIdleConnectionsPercent != null) {
            updatedTargetGroup.setMaxIdleConnectionsPercent(maxIdleConnectionsPercent);
        } else if (maxConnectionsPercent != null) {
            updatedTargetGroup.setMaxIdleConnectionsPercent(maxConnectionsPercent / 2);
        }
        if (connectionBorrowTimeout != null) {
            updatedTargetGroup.setConnectionBorrowTimeout(connectionBorrowTimeout);
        }
        if (initQuery != null) {
            updatedTargetGroup.setInitQuery(initQuery.isBlank() ? null : initQuery);
        }
        if (sessionPinningFilters != null) {
            updatedTargetGroup.setSessionPinningFilters(sessionPinningFilters);
        }
        if (sameProxyTargetGroupConfiguration(targetGroup, updatedTargetGroup)) {
            return targetGroup;
        }
        updatedTargetGroup.setUpdatedAt(Instant.now());
        String proxyKey = dbProxyKey(effectiveRegion, dbProxyName);
        String accountId = accountIdFromArn(proxy.getDbProxyArn());
        try {
            putTargetGroupForAccount(accountId, proxyKey, updatedTargetGroup);
            return updatedTargetGroup;
        } catch (RuntimeException updateFailure) {
            attemptRollback(updateFailure,
                    () -> putTargetGroupForAccount(accountId, proxyKey, targetGroup));
            throw updateFailure;
        }
    }

    public synchronized DbProxyTargetGroup reconcileDbProxyTargetGroup(
            String dbProxyName, String targetGroupName,
            List<String> dbClusterIdentifiers, List<String> dbInstanceIdentifiers,
            int maxConnectionsPercent, int maxIdleConnectionsPercent,
            int connectionBorrowTimeout, String initQuery,
            List<String> sessionPinningFilters, String region) {
        String effectiveRegion = effectiveRegion(region);
        DbProxy proxy = getDbProxy(dbProxyName, effectiveRegion);
        DbProxyTargetGroup original = getDefaultProxyTargetGroup(
                dbProxyName, targetGroupName, effectiveRegion);
        List<String> clusterIds = dbClusterIdentifiers != null
                ? dbClusterIdentifiers : List.of();
        List<String> instanceIds = dbInstanceIdentifiers != null
                ? dbInstanceIdentifiers : List.of();
        validateProxyTargetSelection(proxy, clusterIds, instanceIds, effectiveRegion);
        validatePoolConfiguration(maxConnectionsPercent, maxIdleConnectionsPercent,
                connectionBorrowTimeout, sessionPinningFilters);

        DbProxyTarget currentTarget = original.getTargets().isEmpty()
                ? null : original.getTargets().get(0);
        String desiredType = !clusterIds.isEmpty() ? "TRACKED_CLUSTER"
                : (!instanceIds.isEmpty() ? "RDS_INSTANCE" : null);
        String desiredId = !clusterIds.isEmpty() ? clusterIds.get(0)
                : (!instanceIds.isEmpty() ? instanceIds.get(0) : null);
        boolean targetUnchanged = currentTarget == null
                ? desiredType == null
                : Objects.equals(currentTarget.getType(), desiredType)
                && Objects.equals(currentTarget.getRdsResourceId(), desiredId);

        if (targetUnchanged) {
            return applyExactProxyTargetGroupConfiguration(proxy, original,
                    maxConnectionsPercent, maxIdleConnectionsPercent,
                    connectionBorrowTimeout, initQuery, sessionPinningFilters, effectiveRegion);
        }

        try {
            if (currentTarget != null) {
                deregisterDbProxyTargets(dbProxyName, targetGroupName,
                        "TRACKED_CLUSTER".equals(currentTarget.getType())
                                ? List.of(currentTarget.getRdsResourceId()) : List.of(),
                        "RDS_INSTANCE".equals(currentTarget.getType())
                                ? List.of(currentTarget.getRdsResourceId()) : List.of(),
                        effectiveRegion);
            }
            DbProxyTargetGroup reconciled = desiredType == null
                    ? getDefaultProxyTargetGroup(dbProxyName, targetGroupName, effectiveRegion)
                    : registerDbProxyTargets(dbProxyName, targetGroupName,
                    clusterIds, instanceIds, 0, 0, effectiveRegion);
            return applyExactProxyTargetGroupConfiguration(proxy, reconciled,
                    maxConnectionsPercent, maxIdleConnectionsPercent,
                    connectionBorrowTimeout, initQuery, sessionPinningFilters, effectiveRegion);
        } catch (RuntimeException reconciliationFailure) {
            if (!config.services().rds().mock()) {
                attemptRollback(reconciliationFailure,
                        () -> proxyManager.stopProxy(dbProxyRelayKey(proxy)));
            }
            String proxyKey = dbProxyKey(effectiveRegion, dbProxyName);
            String accountId = accountIdFromArn(proxy.getDbProxyArn());
            attemptRollback(reconciliationFailure,
                    () -> putTargetGroupForAccount(accountId, proxyKey, original));
            restartDbProxyRelayAfterFailure(proxy, original, reconciliationFailure);
            throw reconciliationFailure;
        }
    }

    private DbProxyTargetGroup applyExactProxyTargetGroupConfiguration(
            DbProxy proxy, DbProxyTargetGroup targetGroup,
            int maxConnectionsPercent, int maxIdleConnectionsPercent,
            int connectionBorrowTimeout, String initQuery,
            List<String> sessionPinningFilters, String region) {
        DbProxyTargetGroup updated = copyProxyTargetGroup(targetGroup);
        updated.setMaxConnectionsPercent(maxConnectionsPercent);
        updated.setMaxIdleConnectionsPercent(maxIdleConnectionsPercent);
        updated.setConnectionBorrowTimeout(connectionBorrowTimeout);
        updated.setInitQuery(initQuery == null || initQuery.isBlank() ? null : initQuery);
        updated.setSessionPinningFilters(sessionPinningFilters);
        if (sameProxyTargetGroupConfiguration(targetGroup, updated)) {
            return targetGroup;
        }
        updated.setUpdatedAt(Instant.now());
        String proxyKey = dbProxyKey(region, proxy.getDbProxyName());
        String accountId = accountIdFromArn(proxy.getDbProxyArn());
        try {
            putTargetGroupForAccount(accountId, proxyKey, updated);
            return updated;
        } catch (RuntimeException updateFailure) {
            attemptRollback(updateFailure,
                    () -> putTargetGroupForAccount(accountId, proxyKey, targetGroup));
            throw updateFailure;
        }
    }

    public void deregisterDbProxyTargets(String dbProxyName, String targetGroupName,
                                         List<String> dbClusterIdentifiers,
                                         List<String> dbInstanceIdentifiers) {
        deregisterDbProxyTargets(dbProxyName, targetGroupName, dbClusterIdentifiers,
                dbInstanceIdentifiers, regionResolver.getDefaultRegion());
    }

    public synchronized void deregisterDbProxyTargets(
            String dbProxyName, String targetGroupName,
            List<String> dbClusterIdentifiers, List<String> dbInstanceIdentifiers, String region) {
        String effectiveRegion = effectiveRegion(region);
        DbProxy proxy = getDbProxy(dbProxyName, effectiveRegion);
        DbProxyTargetGroup targetGroup = getDefaultProxyTargetGroup(
                dbProxyName, targetGroupName, effectiveRegion);
        List<String> clusterIds = dbClusterIdentifiers == null ? List.of() : dbClusterIdentifiers;
        List<String> instanceIds = dbInstanceIdentifiers == null ? List.of() : dbInstanceIdentifiers;
        if (clusterIds.isEmpty() && instanceIds.isEmpty()) {
            throw new AwsException("InvalidParameterValue",
                    "DeregisterDBProxyTargets requires a DBClusterIdentifier or DBInstanceIdentifier.", 400);
        }

        DbProxyTargetGroup updatedTargetGroup = copyProxyTargetGroup(targetGroup);
        int before = updatedTargetGroup.getTargets().size();
        updatedTargetGroup.getTargets().removeIf(target ->
                ("TRACKED_CLUSTER".equals(target.getType()) && clusterIds.contains(target.getRdsResourceId()))
                        || ("RDS_INSTANCE".equals(target.getType())
                        && instanceIds.contains(target.getRdsResourceId())));
        if (updatedTargetGroup.getTargets().size() == before) {
            throw new AwsException("DBProxyTargetNotFoundFault",
                    "The specified target is not registered with proxy " + dbProxyName + ".", 404);
        }
        updatedTargetGroup.setUpdatedAt(Instant.now());
        persistTargetGroupAfterRelayStop(proxy, targetGroup, updatedTargetGroup, effectiveRegion);
    }

    public DbProxy getDbProxy(String name) {
        return getDbProxy(name, regionResolver.getDefaultRegion());
    }

    public DbProxy getDbProxy(String name, String region) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterValue", "DBProxyName is required.", 400);
        }
        String effectiveRegion = effectiveRegion(region);
        return findDbProxy(name, effectiveRegion).orElseThrow(() ->
                new AwsException("DBProxyNotFoundFault", "DB proxy " + name + " not found.", 404));
    }

    public Collection<DbProxy> listDbProxies(String filterName) {
        return listDbProxies(filterName, regionResolver.getDefaultRegion());
    }

    public Collection<DbProxy> listDbProxies(String filterName, String region) {
        String effectiveRegion = effectiveRegion(region);
        if (filterName != null && !filterName.isBlank()) {
            return List.of(getDbProxy(filterName, effectiveRegion));
        }
        String accountId = currentAccountId();
        Map<String, DbProxy> unique = new LinkedHashMap<>();
        proxies.scan(k -> true).stream()
                .filter(proxy -> proxyBelongsTo(proxy, accountId, effectiveRegion))
                .forEach(proxy -> findDbProxy(proxy.getDbProxyName(), effectiveRegion)
                        .ifPresent(canonical -> unique.put(
                                canonical.getDbProxyArn(), canonical)));
        return List.copyOf(unique.values());
    }

    public Collection<DbProxyTargetGroup> describeDbProxyTargetGroups(String dbProxyName) {
        return describeDbProxyTargetGroups(dbProxyName, null);
    }

    public Collection<DbProxyTargetGroup> describeDbProxyTargetGroups(String dbProxyName,
                                                                       String targetGroupName) {
        return describeDbProxyTargetGroups(dbProxyName, targetGroupName,
                regionResolver.getDefaultRegion());
    }

    public Collection<DbProxyTargetGroup> describeDbProxyTargetGroups(
            String dbProxyName, String targetGroupName, String region) {
        String effectiveRegion = effectiveRegion(region);
        getDbProxy(dbProxyName, effectiveRegion);
        return List.of(getDefaultProxyTargetGroup(dbProxyName, targetGroupName, effectiveRegion));
    }

    public Collection<DbProxyTarget> describeDbProxyTargets(String dbProxyName, String targetGroupName) {
        return describeDbProxyTargets(dbProxyName, targetGroupName,
                regionResolver.getDefaultRegion());
    }

    public Collection<DbProxyTarget> describeDbProxyTargets(
            String dbProxyName, String targetGroupName, String region) {
        String effectiveRegion = effectiveRegion(region);
        getDbProxy(dbProxyName, effectiveRegion);
        return new ArrayList<>(getDefaultProxyTargetGroup(
                dbProxyName, targetGroupName, effectiveRegion).getTargets());
    }

    public synchronized void clearDbProxyTargetGroupByArn(String targetGroupArn) {
        clearDbProxyTargetGroupByArn(targetGroupArn, regionResolver.regionOf(targetGroupArn));
    }

    public synchronized void clearDbProxyTargetGroupByArn(String targetGroupArn, String region) {
        String effectiveRegion = effectiveRegion(region);
        DbProxyTargetGroup targetGroup = getDbProxyTargetGroupByArn(targetGroupArn, effectiveRegion);
        DbProxyTargetGroup clearedTargetGroup = copyProxyTargetGroup(targetGroup);
        clearedTargetGroup.getTargets().clear();
        DbProxy proxy = getDbProxy(targetGroup.getDbProxyName(), effectiveRegion);
        boolean sqlServer = "SQLSERVER".equals(proxy.getEngineFamily());
        clearedTargetGroup.setMaxConnectionsPercent(sqlServer ? 10 : 100);
        clearedTargetGroup.setMaxIdleConnectionsPercent(sqlServer ? 5 : 50);
        clearedTargetGroup.setConnectionBorrowTimeout(120);
        clearedTargetGroup.setInitQuery(null);
        clearedTargetGroup.setSessionPinningFilters(List.of());
        clearedTargetGroup.setUpdatedAt(Instant.now());
        persistTargetGroupAfterRelayStop(proxy, targetGroup, clearedTargetGroup, effectiveRegion);
    }

    public synchronized DbProxyTargetGroup getDbProxyTargetGroupByArn(
            String targetGroupArn, String region) {
        String effectiveRegion = effectiveRegion(region);
        validateResourceRegion(targetGroupArn, effectiveRegion, "DB proxy target group");
        DbProxyTargetGroup targetGroup = proxyTargetGroups.scan(k -> true).stream()
                .filter(candidate -> effectiveRegion.equals(regionResolver.regionOf(candidate.getTargetGroupArn())))
                .filter(candidate -> Objects.equals(targetGroupArn, candidate.getTargetGroupArn()))
                .findFirst()
                .orElseThrow(() -> new AwsException("DBProxyTargetGroupNotFoundFault",
                        "DB proxy target group " + targetGroupArn + " not found.", 404));
        return findProxyTargetGroup(targetGroup.getDbProxyName(), effectiveRegion)
                .filter(candidate -> Objects.equals(targetGroupArn, candidate.getTargetGroupArn()))
                .orElseThrow(() -> new AwsException("DBProxyTargetGroupNotFoundFault",
                        "DB proxy target group " + targetGroupArn + " not found.", 404));
    }

    public synchronized void deleteDbProxy(String name) {
        deleteDbProxy(name, regionResolver.getDefaultRegion());
    }

    public synchronized void deleteDbProxy(String name, String region) {
        String effectiveRegion = effectiveRegion(region);
        String proxyKey = dbProxyKey(effectiveRegion, name);
        DbProxy proxy = getDbProxy(name, effectiveRegion);
        String accountId = accountIdFromArn(proxy.getDbProxyArn());
        Optional<DbProxyTargetGroup> canonicalTargetGroup =
                getTargetGroupForAccount(accountId, proxyKey);
        Optional<DbProxyTargetGroup> legacyTargetGroup =
                getTargetGroupForAccount(accountId, name)
                        .filter(candidate -> targetGroupBelongsTo(
                                candidate, accountId, effectiveRegion)
                                && Objects.equals(name, candidate.getDbProxyName()));
        Optional<DbProxy> legacyProxy = getProxyForAccount(accountId, name)
                .filter(candidate -> proxyBelongsTo(candidate, accountId, effectiveRegion)
                        && Objects.equals(name, candidate.getDbProxyName()));
        DbProxyTargetGroup relayTargetGroup = canonicalTargetGroup
                .filter(candidate -> targetGroupMatchesProxy(candidate, proxy))
                .or(() -> legacyTargetGroup
                        .filter(candidate -> targetGroupMatchesProxy(candidate, proxy)))
                .orElse(null);
        List<DbProxyEndpoint> endpoints = proxyEndpointsOf(effectiveRegion, name);
        boolean realMode = !config.services().rds().mock();
        if (realMode) {
            try {
                proxyManager.stopProxy(dbProxyRelayKey(proxy));
            } catch (RuntimeException stopFailure) {
                restartDbProxyRelayAfterFailure(proxy, relayTargetGroup, stopFailure);
                throw stopFailure;
            }
        }
        try {
            // A proxy's endpoints go with it.
            for (DbProxyEndpoint endpoint : endpoints) {
                proxyEndpoints.delete(proxyEndpointKey(effectiveRegion, endpoint.getDbProxyEndpointName()));
            }
            deleteTargetGroupKey(accountId, proxyKey);
            if (legacyTargetGroup.isPresent()) {
                deleteTargetGroupKey(accountId, name);
            }
            if (legacyProxy.isPresent()) {
                deleteProxyKey(accountId, name);
            }
            deleteProxyKey(accountId, proxyKey);
        } catch (RuntimeException deleteFailure) {
            for (DbProxyEndpoint endpoint : endpoints) {
                attemptRollback(deleteFailure, () -> proxyEndpoints.put(
                        proxyEndpointKey(effectiveRegion, endpoint.getDbProxyEndpointName()), endpoint));
            }
            attemptRollback(deleteFailure,
                    () -> putProxyForAccount(accountId, proxyKey, proxy));
            canonicalTargetGroup.ifPresent(targetGroup -> attemptRollback(deleteFailure,
                    () -> putTargetGroupForAccount(accountId, proxyKey, targetGroup)));
            legacyProxy.ifPresent(candidate -> attemptRollback(deleteFailure,
                    () -> putProxyForAccount(accountId, name, candidate)));
            legacyTargetGroup.ifPresent(targetGroup -> attemptRollback(deleteFailure,
                    () -> putTargetGroupForAccount(accountId, name, targetGroup)));
            restartDbProxyRelayAfterFailure(proxy, relayTargetGroup, deleteFailure);
            throw deleteFailure;
        }
        // Gone with the records: a relay Docker keeps still holds the port it forwards to from other databases.
        discardProxyRelays(proxy, endpoints);
        releaseProxyPort(proxy.getProxyPort());
        LOG.infov("DB proxy {0} deleted", name);
    }

    // ── Certificates ──────────────────────────────────────────────────────────

    /** A certificate authority as DescribeCertificates and ModifyCertificates report it. */
    public record Certificate(String certificateIdentifier, String thumbprint, Instant validFrom,
                              Instant validTill, String certificateArn, boolean customerOverride,
                              Instant customerOverrideValidTill) {}

    public record CertificatePage(List<Certificate> certificates, String defaultForNewLaunches, String marker) {}

    /** The CA an instance reports and the end of its validity. */
    public record InstanceCertificate(String caIdentifier, Instant validTill) {}

    /**
     * The Region's certificate authorities in identifier order, or the one named, with the CA a new
     * instance gets. {@code Filters} is not taken: the API reference says it isn't supported.
     */
    public synchronized CertificatePage describeCertificates(String region, String certificateIdentifier,
                                                             Integer maxRecords, String marker) {
        String effectiveRegion = effectiveRegion(region);
        requireValidMaxRecords(maxRecords);
        String override = certificateOverrides.get(effectiveRegion).orElse(null);
        List<Certificate> matching = new ArrayList<>();
        for (RdsCaCertificates.CaCertificate ca : RdsCaCertificates.forRegion(effectiveRegion)) {
            if (isBlank(certificateIdentifier) || ca.identifier().equalsIgnoreCase(certificateIdentifier)) {
                matching.add(certificate(ca, effectiveRegion, ca.identifier().equals(override)));
            }
        }
        if (!isBlank(certificateIdentifier) && matching.isEmpty()) {
            throw certificateNotFound(certificateIdentifier);
        }
        OffsetPage<Certificate> page = offsetPage(matching, maxRecords, marker);
        return new CertificatePage(page.items(), defaultCaCertificate(effectiveRegion), page.marker());
    }

    /**
     * Sets the CA new instances in the Region get, or with {@code removeCustomerOverride} puts back
     * RDS's default. The answer is the CA set, or after a removal the one that was overridden.
     */
    public synchronized Certificate modifyCertificates(String region, String certificateIdentifier,
                                                       Boolean removeCustomerOverride) {
        String effectiveRegion = effectiveRegion(region);
        boolean remove = Boolean.TRUE.equals(removeCustomerOverride);
        if (remove == !isBlank(certificateIdentifier)) {
            throw new AwsException("InvalidParameterCombination",
                    "Specify either CertificateIdentifier or RemoveCustomerOverride, but not both.", 400);
        }
        if (remove) {
            String previous = certificateOverrides.get(effectiveRegion)
                    .orElse(RdsCaCertificates.DEFAULT_FOR_NEW_LAUNCHES);
            certificateOverrides.delete(effectiveRegion);
            return certificate(RdsCaCertificates.find(effectiveRegion, previous)
                    .orElseThrow(() -> certificateNotFound(previous)), effectiveRegion, false);
        }
        RdsCaCertificates.CaCertificate ca = RdsCaCertificates.find(effectiveRegion, certificateIdentifier)
                .orElseThrow(() -> certificateNotFound(certificateIdentifier));
        certificateOverrides.put(effectiveRegion, ca.identifier());
        return certificate(ca, effectiveRegion, true);
    }

    /**
     * The CA an instance reports. One stored before CAs were recorded reports RDS's default, since an
     * override applies only to instances created after it.
     */
    public InstanceCertificate instanceCertificate(DbInstance instance) {
        String region = regionResolver.regionOf(instance.getDbInstanceArn());
        String identifier = instance.getCaCertificateIdentifier() != null
                ? instance.getCaCertificateIdentifier() : RdsCaCertificates.DEFAULT_FOR_NEW_LAUNCHES;
        return RdsCaCertificates.find(region, identifier)
                .map(ca -> new InstanceCertificate(ca.identifier(), ca.validTill()))
                .orElse(new InstanceCertificate(identifier, null));
    }

    /** The account's override for the Region, else RDS's default. */
    private String defaultCaCertificate(String region) {
        return certificateOverrides.get(region).orElse(RdsCaCertificates.DEFAULT_FOR_NEW_LAUNCHES);
    }

    /** The requested CA in its canonical case, or the Region's default when none is requested. */
    private String resolveCaCertificate(String requested, String region) {
        if (isBlank(requested)) {
            return defaultCaCertificate(region);
        }
        return RdsCaCertificates.find(region, requested)
                .map(RdsCaCertificates.CaCertificate::identifier)
                .orElseThrow(() -> certificateNotFound(requested));
    }

    private Certificate certificate(RdsCaCertificates.CaCertificate ca, String region, boolean override) {
        String arn = new AwsArnUtils.Arn(regionResolver.partitionForRegion(region), "rds", region, "",
                "cert:" + ca.identifier()).toString();
        return new Certificate(ca.identifier(), ca.thumbprint(), ca.validFrom(), ca.validTill(), arn, override,
                override ? ca.validTill() : null);
    }

    private static AwsException certificateNotFound(String identifier) {
        return new AwsException("CertificateNotFound", "Certificate " + identifier + " not found.", 404);
    }

    // ── DB Proxy endpoints ────────────────────────────────────────────────────

    /** AWS's limit on the endpoints a caller adds to one proxy, besides its default endpoint. */
    private static final int MAX_ENDPOINTS_PER_PROXY = 20;
    private static final String DEFAULT_PROXY_ENDPOINT_NAME = "default";
    private static final Set<String> PROXY_ENDPOINT_TARGET_ROLES = Set.of("READ_WRITE", "READ_ONLY");
    private static final Set<String> PROXY_ENDPOINT_NETWORK_TYPES = Set.of("IPV4", "IPV6", "DUAL");

    public record ProxyEndpointPage(List<DbProxyEndpoint> endpoints, String marker) {}

    /**
     * Adds an endpoint to a proxy. It reports the proxy's own host, so a client reaches the proxy's
     * listener through it, and an IAM token signed for that host verifies there.
     */
    public synchronized DbProxyEndpoint createDbProxyEndpoint(String region, String dbProxyName, String endpointName,
                                                              List<String> vpcSubnetIds,
                                                              List<String> vpcSecurityGroupIds, String targetRole,
                                                              String endpointNetworkType, Map<String, String> tags) {
        String effectiveRegion = effectiveRegion(region);
        requireParameter(dbProxyName, "DBProxyName");
        String name = requireProxyEndpointName(endpointName, "DBProxyEndpointName");
        if (vpcSubnetIds == null || vpcSubnetIds.isEmpty()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter VpcSubnetIds.", 400);
        }
        DbProxy proxy = getDbProxy(dbProxyName, effectiveRegion);
        String role = isBlank(targetRole) ? "READ_WRITE" : targetRole;
        if (!PROXY_ENDPOINT_TARGET_ROLES.contains(role)) {
            throw new AwsException("InvalidParameterValue", "TargetRole must be READ_WRITE or READ_ONLY.", 400);
        }
        if ("READ_ONLY".equals(role) && "SQLSERVER".equalsIgnoreCase(proxy.getEngineFamily())) {
            throw new AwsException("InvalidParameterCombination",
                    "A DB proxy for RDS for SQL Server supports only the READ_WRITE target role.", 400);
        }
        String networkType = isBlank(endpointNetworkType) ? "IPV4" : endpointNetworkType;
        if (!PROXY_ENDPOINT_NETWORK_TYPES.contains(networkType)) {
            throw new AwsException("InvalidParameterValue", "EndpointNetworkType must be IPV4, IPV6, or DUAL.", 400);
        }
        if (!"available".equals(proxy.getStatus())) {
            throw new AwsException("InvalidDBProxyStateFault",
                    "DB proxy " + proxy.getDbProxyName() + " is not available.", 400);
        }
        String key = proxyEndpointKey(effectiveRegion, name);
        if (proxyEndpointNameTaken(effectiveRegion, name, null)) {
            throw new AwsException("DBProxyEndpointAlreadyExistsFault",
                    "DB proxy endpoint " + name + " already exists.", 400);
        }
        if (proxyEndpointsOf(effectiveRegion, proxy.getDbProxyName()).size() >= MAX_ENDPOINTS_PER_PROXY) {
            throw new AwsException("DBProxyEndpointQuotaExceededFault",
                    "DB proxy " + proxy.getDbProxyName() + " already has " + MAX_ENDPOINTS_PER_PROXY
                            + " endpoints.", 400);
        }
        String vpcId = resolveDbProxyVpc(vpcSubnetIds, effectiveRegion);
        if (!"IPV4".equals(networkType)) {
            validateVpcHasIpv6CidrBlock(vpcId, effectiveRegion);
            validateSubnetsHaveIpv6CidrBlock(vpcSubnetIds, effectiveRegion);
        }

        DbProxyEndpoint endpoint = new DbProxyEndpoint();
        endpoint.setDbProxyEndpointName(name);
        endpoint.setDbProxyEndpointArn(regionResolver.buildArn("rds", effectiveRegion,
                "db-proxy-endpoint:prx-endpoint-" + randomResourceSuffix()));
        endpoint.setDbProxyName(proxy.getDbProxyName());
        endpoint.setStatus("available");
        endpoint.setVpcId(vpcId);
        endpoint.setVpcSubnetIds(vpcSubnetIds);
        endpoint.setVpcSecurityGroupIds(
                RdsSecurityGroups.orVpcDefault(ec2Service, effectiveRegion, vpcSecurityGroupIds, vpcId));
        endpoint.setCreatedDate(Instant.now());
        endpoint.setTargetRole(role);
        endpoint.setEndpointNetworkType(networkType);
        endpoint.setTags(tags);
        if (assignProxyEndpoint(proxy, endpoint)) {
            try {
                serveProxyInVpc(proxy, endpoint);
            } catch (RuntimeException serveFailure) {
                endpointAddresses.discard(endpoint.getVpcEndpointId());
                throw serveFailure;
            }
        }
        try {
            proxyEndpoints.put(key, endpoint);
        } catch (RuntimeException storeFailure) {
            if (proxyEndpointInVpc(endpoint)) {
                endpointAddresses.discard(endpoint.getVpcEndpointId());
            }
            throw storeFailure;
        }
        return withProxyHost(endpoint, proxy);
    }

    /**
     * Each proxy in scope's default endpoint, then the endpoints added to it by name, narrowed by
     * the request's proxy and endpoint names.
     */
    public synchronized ProxyEndpointPage describeDbProxyEndpoints(String region, String dbProxyName,
                                                                   String endpointName, Integer maxRecords,
                                                                   String marker) {
        String effectiveRegion = effectiveRegion(region);
        requireValidMaxRecords(maxRecords);
        List<DbProxy> scope = !isBlank(dbProxyName)
                ? List.of(getDbProxy(dbProxyName, effectiveRegion))
                : listDbProxies(null, effectiveRegion).stream()
                        .sorted(Comparator.comparing(DbProxy::getDbProxyName))
                        .toList();
        List<DbProxyEndpoint> all = new ArrayList<>();
        for (DbProxy proxy : scope) {
            all.add(defaultProxyEndpoint(proxy));
            proxyEndpointsOf(effectiveRegion, proxy.getDbProxyName()).stream()
                    .sorted(Comparator.comparing(DbProxyEndpoint::getDbProxyEndpointName))
                    .map(endpoint -> withProxyHost(endpoint, proxy))
                    .forEach(all::add);
        }
        List<DbProxyEndpoint> matching = all.stream()
                .filter(e -> isBlank(endpointName) || endpointName.equals(e.getDbProxyEndpointName()))
                .toList();
        if (!isBlank(endpointName) && matching.isEmpty()) {
            throw proxyEndpointNotFound(endpointName);
        }
        OffsetPage<DbProxyEndpoint> page = offsetPage(matching, maxRecords, marker);
        return new ProxyEndpointPage(page.items(), page.marker());
    }

    /** Renames an endpoint or replaces its security groups; a proxy's default endpoint cannot change. */
    public synchronized DbProxyEndpoint modifyDbProxyEndpoint(String region, String endpointName, String newName,
                                                              List<String> vpcSecurityGroupIds) {
        String effectiveRegion = effectiveRegion(region);
        DbProxyEndpoint endpoint = requireProxyEndpoint(effectiveRegion, endpointName);
        DbProxy proxy = getDbProxy(endpoint.getDbProxyName(), effectiveRegion);
        if (!"available".equals(proxy.getStatus())) {
            throw new AwsException("InvalidDBProxyStateFault",
                    "DB proxy " + proxy.getDbProxyName() + " is not available.", 400);
        }
        String name = isBlank(newName) ? endpoint.getDbProxyEndpointName()
                : requireProxyEndpointName(newName, "NewDBProxyEndpointName");
        boolean renamed = !name.equals(endpoint.getDbProxyEndpointName());
        if (renamed && proxyEndpointNameTaken(effectiveRegion, name, endpoint)) {
            throw new AwsException("DBProxyEndpointAlreadyExistsFault",
                    "DB proxy endpoint " + name + " already exists.", 400);
        }
        String oldName = endpoint.getDbProxyEndpointName();
        List<String> oldGroups = endpoint.getVpcSecurityGroupIds();
        String oldKey = proxyEndpointKey(effectiveRegion, oldName);
        String newKey = proxyEndpointKey(effectiveRegion, name);
        endpoint.setDbProxyEndpointName(name);
        if (vpcSecurityGroupIds != null) {
            endpoint.setVpcSecurityGroupIds(vpcSecurityGroupIds);
        }
        try {
            proxyEndpoints.put(newKey, endpoint);
            if (renamed) {
                proxyEndpoints.delete(oldKey);
            }
        } catch (RuntimeException storeFailure) {
            // The endpoint keeps the name it had, the one its DNS entry and IAM tokens still name.
            endpoint.setDbProxyEndpointName(oldName);
            endpoint.setVpcSecurityGroupIds(oldGroups);
            if (renamed) {
                attemptRollback(storeFailure, () -> proxyEndpoints.delete(newKey));
            }
            attemptRollback(storeFailure, () -> proxyEndpoints.put(oldKey, endpoint));
            throw storeFailure;
        }
        if (renamed && proxyEndpointInVpc(endpoint)) {
            // The relay and address stay; the endpoint answers by its new name only.
            String host = proxyEndpointHost(proxy, endpoint);
            endpointAddresses.remember(host, endpoint.getVpcEndpointId(), proxy.getDbProxyResourceId());
            coverTlsHost(host);
        }
        return withProxyHost(endpoint, proxy);
    }

    /** Deletes an endpoint; the response reports it as {@code deleting}. */
    public synchronized DbProxyEndpoint deleteDbProxyEndpoint(String region, String endpointName) {
        String effectiveRegion = effectiveRegion(region);
        DbProxyEndpoint endpoint = requireProxyEndpoint(effectiveRegion, endpointName);
        proxyEndpoints.delete(proxyEndpointKey(effectiveRegion, endpoint.getDbProxyEndpointName()));
        if (proxyEndpointInVpc(endpoint)) {
            endpointAddresses.discard(endpoint.getVpcEndpointId());
        }
        endpoint.setStatus("deleting");
        return withProxyHost(endpoint, getDbProxy(endpoint.getDbProxyName(), effectiveRegion));
    }

    /** A stored endpoint by name; the default endpoint is in a state no change can be made in. */
    private DbProxyEndpoint requireProxyEndpoint(String region, String endpointName) {
        String name = requireProxyEndpointName(endpointName, "DBProxyEndpointName");
        if (DEFAULT_PROXY_ENDPOINT_NAME.equals(name)) {
            throw new AwsException("InvalidDBProxyEndpointStateFault",
                    "The default endpoint of a DB proxy cannot be modified or deleted.", 400);
        }
        return proxyEndpoints.get(proxyEndpointKey(region, name)).orElseThrow(() -> proxyEndpointNotFound(name));
    }

    private static String requireProxyEndpointName(String name, String parameter) {
        requireParameter(name, parameter);
        if (name.length() > 63 || !DB_PROXY_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("InvalidParameterValue", parameter + " must be 1-63 characters, begin with a "
                    + "letter, and contain only letters, digits, and single hyphens.", 400);
        }
        return name;
    }

    /**
     * Reports the endpoint's host: its own name in its VPC, otherwise the proxy's current host, which a restore can
     * change after the endpoint was created.
     */
    private DbProxyEndpoint withProxyHost(DbProxyEndpoint endpoint, DbProxy proxy) {
        endpoint.setEndpoint(endpoint.getVpcEndpointId() != null ? proxyEndpointHost(proxy, endpoint)
                : proxy.getEndpoint());
        return endpoint;
    }

    private static AwsException proxyEndpointNotFound(String name) {
        return new AwsException("DBProxyEndpointNotFoundFault", "DB proxy endpoint " + name + " not found.", 404);
    }

    /** The endpoint RDS gives every proxy: read/write, in the proxy's VPC, at the proxy's host. */
    private static DbProxyEndpoint defaultProxyEndpoint(DbProxy proxy) {
        DbProxyEndpoint endpoint = new DbProxyEndpoint();
        endpoint.setDbProxyEndpointName(DEFAULT_PROXY_ENDPOINT_NAME);
        endpoint.setDbProxyName(proxy.getDbProxyName());
        endpoint.setStatus(proxy.getStatus());
        endpoint.setVpcId(proxy.getVpcId());
        endpoint.setVpcSubnetIds(proxy.getVpcSubnetIds());
        endpoint.setVpcSecurityGroupIds(proxy.getVpcSecurityGroupIds());
        endpoint.setEndpoint(proxy.getEndpoint());
        endpoint.setCreatedDate(proxy.getCreatedAt());
        endpoint.setTargetRole("READ_WRITE");
        endpoint.setDefault(true);
        endpoint.setEndpointNetworkType(proxy.getEndpointNetworkType());
        return endpoint;
    }

    private List<DbProxyEndpoint> proxyEndpointsOf(String region, String dbProxyName) {
        String prefix = effectiveRegion(region) + "::";
        return proxyEndpoints.scan(key -> key.startsWith(prefix)).stream()
                .filter(endpoint -> dbProxyName.equals(endpoint.getDbProxyName()))
                .toList();
    }

    private String proxyEndpointKey(String region, String endpointName) {
        return effectiveRegion(region) + "::" + endpointName;
    }

    /**
     * Whether {@code name} is the default endpoint's or another endpoint's of the Region, ignoring case: an endpoint's
     * hostname is built from its name and DNS names ignore case, so names that differ only in case would be one
     * hostname. {@code self}, an endpoint being renamed, does not count.
     */
    private boolean proxyEndpointNameTaken(String region, String name, DbProxyEndpoint self) {
        if (DEFAULT_PROXY_ENDPOINT_NAME.equalsIgnoreCase(name)) {
            return true;
        }
        String prefix = effectiveRegion(region) + "::";
        return proxyEndpoints.scan(key -> key.startsWith(prefix)).stream()
                .filter(endpoint -> self == null
                        || !endpoint.getDbProxyEndpointName().equals(self.getDbProxyEndpointName()))
                .anyMatch(endpoint -> endpoint.getDbProxyEndpointName().equalsIgnoreCase(name));
    }

    /** Whether endpoints go in their VPC, as a new proxy's and its endpoints' do. */
    private boolean endpointsInVpc() {
        return endpointAddresses != null && endpointAddresses.enabled();
    }

    /** Whether the proxy's endpoints are in its VPC, each served at its own address. */
    private boolean proxyInVpc(DbProxy proxy) {
        return endpointAddresses != null && proxy.getVpcEndpointId() != null;
    }

    /** Whether an endpoint added to a proxy is in its VPC, served at its own address. */
    private boolean proxyEndpointInVpc(DbProxyEndpoint endpoint) {
        return endpointAddresses != null && endpoint.getVpcEndpointId() != null;
    }

    /**
     * The port a proxy's endpoints serve in its VPC: its engine family's, as "all proxies listen on port 5432 for
     * PostgreSQL" and "on port 3306 for MySQL" (RDS user guide); SQL Server's 1433, which the guide does not name.
     */
    private int proxyServedPort(DbProxy proxy) {
        return defaultPortForEngineFamily(proxy.getEngineFamily());
    }

    /** The port an IAM token for the proxy names, which its listener checks: the one its endpoints serve. */
    private int proxyPublishedPort(DbProxy proxy) {
        return proxyInVpc(proxy) ? proxyServedPort(proxy) : proxy.getProxyPort();
    }

    /**
     * Gives a proxy its default endpoint in its VPC, served in the first of its subnets under the name RDS gives it,
     * when endpoints go in their VPC; false, leaving the proxy as it was, otherwise.
     */
    private boolean assignProxyEndpoint(DbProxy proxy) {
        if (!endpointsInVpc() || proxy.getVpcSubnetIds().isEmpty()) {
            return false;
        }
        proxy.setVpcEndpointId(RdsEndpointAddresses.newRelayId());
        proxy.setVpcEndpointSubnetId(proxy.getVpcSubnetIds().getFirst());
        proxy.setVpcEndpointAddress(null);
        proxy.setEndpointHost(AwsEndpoints.rdsProxyHost(proxy.getDbProxyName(),
                accountIdFromArn(proxy.getDbProxyArn()), regionResolver.regionOf(proxy.getDbProxyArn())));
        return true;
    }

    /** {@link #assignProxyEndpoint(DbProxy)} for an endpoint added to a proxy, in the first of its own subnets. */
    private boolean assignProxyEndpoint(DbProxy proxy, DbProxyEndpoint endpoint) {
        if (!proxyInVpc(proxy) || endpoint.getVpcSubnetIds().isEmpty()) {
            return false;
        }
        endpoint.setVpcEndpointId(RdsEndpointAddresses.newRelayId());
        endpoint.setVpcEndpointSubnetId(endpoint.getVpcSubnetIds().getFirst());
        endpoint.setVpcEndpointAddress(null);
        return true;
    }

    /** The name of an endpoint added to a proxy, in its VPC. */
    private String proxyEndpointHost(DbProxy proxy, DbProxyEndpoint endpoint) {
        return AwsEndpoints.rdsProxyEndpointHost(endpoint.getDbProxyEndpointName(),
                accountIdFromArn(proxy.getDbProxyArn()), regionResolver.regionOf(proxy.getDbProxyArn()));
    }

    /**
     * Serves the proxy's default endpoint at its address, relayed to the proxy's listener, records the address and
     * makes the name known. Nothing listens until a target is registered, as an RDS proxy without one takes no
     * connections.
     *
     * @throws IllegalStateException when the subnet has no address to give
     */
    private void serveProxyInVpc(DbProxy proxy) {
        String accountId = accountIdFromArn(proxy.getDbProxyArn());
        endpointAddresses.remember(proxy.getEndpointHost(), proxy.getVpcEndpointId(), proxy.getDbProxyResourceId());
        proxy.setVpcEndpointAddress(endpointAddresses.serve(proxy.getVpcEndpointId(), accountId,
                regionResolver.regionOf(proxy.getDbProxyArn()), proxy.getVpcId(), proxy.getVpcEndpointSubnetId(),
                proxyServedPort(proxy), proxy.getProxyPort(), "DB proxy " + proxy.getDbProxyName(),
                proxy.getVpcEndpointAddress()));
    }

    /**
     * {@link #serveProxyInVpc(DbProxy)} for an endpoint added to the proxy, in its own VPC. An IAM token generated
     * for its name is good at the proxy, and the proxies' certificate covers the name.
     */
    private void serveProxyInVpc(DbProxy proxy, DbProxyEndpoint endpoint) {
        String host = proxyEndpointHost(proxy, endpoint);
        endpointAddresses.remember(host, endpoint.getVpcEndpointId(), proxy.getDbProxyResourceId());
        coverTlsHost(host);
        endpoint.setVpcEndpointAddress(endpointAddresses.serve(endpoint.getVpcEndpointId(),
                accountIdFromArn(proxy.getDbProxyArn()), regionResolver.regionOf(proxy.getDbProxyArn()),
                endpoint.getVpcId(), endpoint.getVpcEndpointSubnetId(), proxyServedPort(proxy), proxy.getProxyPort(),
                "DB proxy endpoint " + endpoint.getDbProxyEndpointName(), endpoint.getVpcEndpointAddress()));
    }

    /** Discards the relays of a proxy's endpoints and its default endpoint ({@link RdsEndpointAddresses#discard}). */
    private void discardProxyRelays(DbProxy proxy, List<DbProxyEndpoint> endpoints) {
        endpoints.stream().filter(this::proxyEndpointInVpc)
                .forEach(endpoint -> endpointAddresses.discard(endpoint.getVpcEndpointId()));
        if (proxyInVpc(proxy)) {
            endpointAddresses.discard(proxy.getVpcEndpointId());
        }
    }

    // ── DB Subnet Groups ──────────────────────────────────────────────────────

    public DbSubnetGroup createDbSubnetGroup(String name, String description, List<String> subnetIds) {
        return createDbSubnetGroup(name, description, subnetIds, regionResolver.getDefaultRegion());
    }

    public DbSubnetGroup createDbSubnetGroup(String name, String description, List<String> subnetIds, String region) {
        return createDbSubnetGroup(name, description, subnetIds, region, Map.of());
    }

    /**
     * Tags given at create are stored with the group in the same write — a live account reads
     * them back from ListTagsForResource straight after CreateDBSubnetGroup.
     */
    public DbSubnetGroup createDbSubnetGroup(String name, String description, List<String> subnetIds,
                                             String region, Map<String, String> tags) {
        if (name == null || name.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter DBSubnetGroupName.", 400);
        }
        name = subnetGroupName(name);
        String effectiveRegion = effectiveRegion(region);
        if (findSubnetGroupForScope(currentAccountId(), effectiveRegion, name) != null
                || scopedKeyExists(subnetGroups, currentAccountId(),
                dbResourceKey(effectiveRegion, name))
                || "default".equalsIgnoreCase(name)) {
            throw new AwsException("DBSubnetGroupAlreadyExists",
                    "DB subnet group " + name + " already exists.", 400);
        }
        if (subnetIds == null || subnetIds.isEmpty()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter SubnetIds.", 400);
        }

        DbSubnetGroup group = buildSubnetGroup(name, description, subnetIds, effectiveRegion);
        if (tags != null && !tags.isEmpty()) {
            group.setTags(new LinkedHashMap<>(tags));
        }
        putSubnetGroupForScope(currentAccountId(), effectiveRegion, name, group);
        return group;
    }

    public Collection<DbSubnetGroup> listDbSubnetGroups(String filterName) {
        return listDbSubnetGroups(filterName, regionResolver.getDefaultRegion());
    }

    public Collection<DbSubnetGroup> listDbSubnetGroups(String filterName, String region) {
        String accountId = currentAccountId();
        String effectiveRegion = effectiveRegion(region);
        List<DbSubnetGroup> groups = new ArrayList<>();
        if (filterName == null || filterName.isBlank() || "default".equalsIgnoreCase(filterName)) {
            groups.add(buildDefaultSubnetGroup(effectiveRegion));
        }
        if (filterName != null && !filterName.isBlank()) {
            if (!"default".equalsIgnoreCase(filterName)) {
                // Specific name: AWS DescribeDBSubnetGroups faults when absent (not empty 200).
                groups.add(resolveDbSubnetGroupView(filterName, effectiveRegion));
            }
            return groups;
        }
        Map<String, DbSubnetGroup> unique = new LinkedHashMap<>();
        List<DbSubnetGroup> storedGroups;
        if (subnetGroups instanceof AccountAwareStorageBackend<DbSubnetGroup> aware) {
            storedGroups = new ArrayList<>(aware.scanForAccount(accountId, k -> true));
            storedGroups.addAll(aware.scanUnscopedLegacy(group ->
                    group != null
                            && hasRdsResourceIdentity(
                            group.getDbSubnetGroupArn(), accountId, effectiveRegion,
                            "subgrp", group.getDbSubnetGroupName())));
        } else {
            storedGroups = subnetGroups.scan(k -> true);
        }
        for (DbSubnetGroup group : storedGroups) {
            if (hasRdsResourceIdentity(
                    group.getDbSubnetGroupArn(), accountId, effectiveRegion,
                    "subgrp", group.getDbSubnetGroupName())) {
                DbSubnetGroup canonical = findSubnetGroupForScope(
                        accountId, effectiveRegion, group.getDbSubnetGroupName());
                if (canonical != null) {
                    unique.put(canonical.getDbSubnetGroupArn(), canonical);
                }
            }
        }
        groups.addAll(unique.values());
        return groups;
    }

    public DbSubnetGroup resolveDbSubnetGroupView(String name) {
        return resolveDbSubnetGroupView(name, regionResolver.getDefaultRegion());
    }

    public DbSubnetGroup resolveDbSubnetGroupView(String name, String region) {
        String effectiveName = (name == null || name.isBlank()) ? "default" : subnetGroupName(name);
        if ("default".equalsIgnoreCase(effectiveName)) {
            return buildDefaultSubnetGroup(effectiveRegion(region));
        }
        DbSubnetGroup group = findSubnetGroupForScope(
                currentAccountId(), effectiveRegion(region), effectiveName);
        if (group == null) {
            throw new AwsException("DBSubnetGroupNotFoundFault",
                    "DB Subnet group '" + effectiveName + "' not found.", 404);
        }
        return group;
    }

    // ── Parameter Groups ──────────────────────────────────────────────────────

    public DbParameterGroup createDbParameterGroup(String name, String family, String description) {
        return createDbParameterGroup(
                name, family, description, regionResolver.getDefaultRegion());
    }

    public DbParameterGroup createDbParameterGroup(
            String name, String family, String description, String region) {
        String effectiveRegion = effectiveRegion(region);
        requireParameterGroupIdentifier(name);
        if (findParameterGroupForRegion(name, effectiveRegion) != null
                || scopedKeyExists(parameterGroups, currentAccountId(),
                dbResourceKey(effectiveRegion, name))) {
            throw new AwsException("DBParameterGroupAlreadyExists",
                    "DB parameter group " + name + " already exists.", 400);
        }
        DbParameterGroup group = new DbParameterGroup(name, family, description);
        group.setRegion(effectiveRegion);
        group.setDbParameterGroupArn(regionResolver.buildArn("rds", effectiveRegion, "pg:" + name));
        putParameterGroupForRegion(name, effectiveRegion, group);
        return group;
    }

    public DbParameterGroup getDbParameterGroup(String name) {
        return getDbParameterGroup(name, regionResolver.getDefaultRegion());
    }

    public DbParameterGroup getDbParameterGroup(String name, String region) {
        DbParameterGroup group = findParameterGroupForRegion(name, effectiveRegion(region));
        if (group == null) {
            group = managedParameterGroup(name, effectiveRegion(region));
        }
        if (group == null) {
            throw parameterGroupNotFound(name);
        }
        return group;
    }

    private static AwsException parameterGroupNotFound(String name) {
        return new AwsException("DBParameterGroupNotFound", "DBParameterGroup not found: " + name, 404);
    }

    /** A parameter group the account holds; a default group is not one, so it cannot carry tags. */
    private DbParameterGroup getStoredDbParameterGroup(String name, String region) {
        if (isDefaultParameterGroupName(name)) {
            throw parameterGroupNotFound(name);
        }
        return getDbParameterGroup(name, region);
    }

    public Collection<DbParameterGroup> listDbParameterGroups(String filterName) {
        return listDbParameterGroups(filterName, regionResolver.getDefaultRegion());
    }

    public Collection<DbParameterGroup> listDbParameterGroups(
            String filterName, String region) {
        if (filterName != null && !filterName.isBlank()) {
            return List.of(getDbParameterGroup(filterName, region));
        }
        String effectiveRegion = effectiveRegion(region);
        Map<String, DbParameterGroup> unique = new LinkedHashMap<>();
        for (String family : LISTED_DEFAULT_PARAMETER_GROUP_FAMILIES) {
            DbParameterGroup managed = managedParameterGroup("default." + family, effectiveRegion);
            unique.put(managed.getDbParameterGroupName(), managed);
        }
        List<DbParameterGroup> storedGroups;
        if (parameterGroups instanceof AccountAwareStorageBackend<DbParameterGroup> aware) {
            storedGroups = new ArrayList<>(aware.scanForAccount(currentAccountId(), k -> true));
            if (Objects.equals(currentAccountId(), defaultAccountId())) {
                storedGroups.addAll(aware.scanUnscopedLegacy(group ->
                        parameterGroupBelongsToRegion(group, effectiveRegion)));
            }
        } else {
            storedGroups = parameterGroups.scan(k -> true);
        }
        for (DbParameterGroup group : storedGroups) {
            if (parameterGroupBelongsToRegion(group, effectiveRegion)) {
                DbParameterGroup canonical = findParameterGroupForRegion(
                        group.getDbParameterGroupName(), effectiveRegion);
                if (canonical != null) {
                    unique.put(canonical.getDbParameterGroupName(), canonical);
                }
            }
        }
        return unique.values().stream()
                .sorted(Comparator.comparing(DbParameterGroup::getDbParameterGroupName)).toList();
    }

    public void deleteDbParameterGroup(String name) {
        deleteDbParameterGroup(name, regionResolver.getDefaultRegion());
    }

    public void deleteDbParameterGroup(String name, String region) {
        String effectiveRegion = effectiveRegion(region);
        refuseDefaultParameterGroupDelete(name);
        if (findParameterGroupForRegion(name, effectiveRegion) == null) {
            throw parameterGroupNotFound(name);
        }
        deleteParameterGroupForRegion(name, effectiveRegion);
    }

    public DbParameterGroup modifyDbParameterGroup(String name,
                                                    Map<String, String> parameters) {
        return modifyDbParameterGroup(
                name, parameters, null, regionResolver.getDefaultRegion());
    }

    public DbParameterGroup modifyDbParameterGroup(
            String name, Map<String, String> parameters, Map<String, String> applyMethods, String region) {
        String effectiveRegion = effectiveRegion(region);
        refuseDefaultParameterGroupChange(name);
        DbParameterGroup group = getDbParameterGroup(name, effectiveRegion);
        if (parameters != null) {
            group.getParameters().putAll(parameters);
            parameters.keySet().forEach(k -> group.getApplyMethods().put(
                    k, applyMethods == null ? "immediate" : applyMethods.getOrDefault(k, "immediate")));
        }
        putParameterGroupForRegion(name, effectiveRegion, group);
        return group;
    }

    private static List<String> defaultParameterGroupFamilies() {
        Set<String> families = new TreeSet<>();
        RdsEngineCatalog.VERSIONS.forEach(v -> families.add(v.family()));
        MANAGED_CLUSTER_PARAMETER_GROUPS.stream().map(ManagedClusterParameterGroup::family)
                .filter(f -> !f.startsWith("docdb")).forEach(families::add);
        families.add("mysql5.7");
        // the catalogue's bare sqlserver15 is not a family AWS publishes; its editions' families are
        if (families.remove("sqlserver15")) {
            List.of("ee", "ex", "se", "web").forEach(edition -> families.add("sqlserver-" + edition + "-15.0"));
        }
        families.removeIf(f -> !DEFAULT_PARAMETER_GROUP_FAMILY.matcher(f).matches());
        return List.copyOf(families);
    }

    /** Every {@code default.*} name is AWS's, whether or not its family is one Floci lists. */
    private static boolean isDefaultParameterGroupName(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).startsWith("default.");
    }

    /** The default group {@code name} resolves to, or null when it does not name an engine version family. */
    private DbParameterGroup managedParameterGroup(String name, String region) {
        if (!isDefaultParameterGroupName(name)) {
            return null;
        }
        String family = name.substring("default.".length()).toLowerCase(Locale.ROOT);
        if (!DEFAULT_PARAMETER_GROUP_FAMILY.matcher(family).matches()) {
            return null;
        }
        String groupName = "default." + family;
        DbParameterGroup group = new DbParameterGroup(groupName, family, "Default parameter group for " + family);
        group.setRegion(region);
        group.setDbParameterGroupArn(regionResolver.buildArn("rds", region, "pg:" + groupName));
        return group;
    }

    /** AWS refuses a delete of a default group with its own sentence; checked before any lookup. */
    private static void refuseDefaultParameterGroupDelete(String name) {
        if (isDefaultParameterGroupName(name)) {
            throw new AwsException("InvalidDBParameterGroupState",
                    "Default DBParameterGroup cannot be deleted: " + name, 400);
        }
    }

    private static void refuseDefaultParameterGroupChange(String name) {
        if (isDefaultParameterGroupName(name)) {
            throw new AwsException("InvalidParameterValue", "Cannot modify a default parameter group.", 400);
        }
    }

    /**
     * CopyDBParameterGroup: a new group with the source's family and parameter overrides. The
     * source may be named by identifier or ARN; the target must not exist yet. Both names must
     * be valid identifiers, which is how AWS refuses to copy a {@code default.*} group: its name
     * contains periods, and the reference says to create a custom group for the family instead.
     */
    public DbParameterGroup copyDbParameterGroup(
            String sourceIdentifier, String targetName, String targetDescription, String region) {
        String effectiveRegion = effectiveRegion(region);
        String sourceName = groupNameFromIdentifier(sourceIdentifier);
        requireParameterGroupIdentifier(sourceName);
        requireParameterGroupIdentifier(targetName);
        DbParameterGroup source = getDbParameterGroup(sourceName, effectiveRegion);
        DbParameterGroup target = createDbParameterGroup(
                targetName, source.getDbParameterGroupFamily(), targetDescription, effectiveRegion);
        target.getParameters().putAll(source.getParameters());
        target.getApplyMethods().putAll(source.getApplyMethods());
        putParameterGroupForRegion(targetName, effectiveRegion, target);
        return target;
    }

    /**
     * ResetDBParameterGroup: drops the overrides for the named parameters, or every override when
     * {@code resetAllParameters} is set, so the group answers with engine defaults again.
     */
    public DbParameterGroup resetDbParameterGroup(
            String name, boolean resetAllParameters, List<String> parameterNames, String region) {
        String effectiveRegion = effectiveRegion(region);
        requireResetScope(resetAllParameters, parameterNames);
        if (parameterNames != null && parameterNames.size() > 20) {
            throw new AwsException("InvalidParameterValue", "Parameters carries " + parameterNames.size()
                    + " entries: a maximum of 20 parameters can be reset in a single request", 400);
        }
        refuseDefaultParameterGroupChange(name);
        DbParameterGroup group = getDbParameterGroup(name, effectiveRegion);
        resetParameters(group.getParameters(), resetAllParameters, parameterNames);
        resetParameters(group.getApplyMethods(), resetAllParameters, parameterNames);
        putParameterGroupForRegion(name, effectiveRegion, group);
        return group;
    }

    /**
     * The identifier rule AWS applies to a copy's source and target parameter group names. A
     * managed {@code default.*} group fails it on the period, which is the documented way a
     * default group cannot be copied.
     */
    private static void requireParameterGroupIdentifier(String name) {
        if (name == null || name.length() > 255
                || !name.matches("[A-Za-z](?:[A-Za-z0-9]|-(?!-))*") || name.endsWith("-")) {
            throw new AwsException("InvalidParameterValue",
                    "The parameter DBParameterGroupName is not a valid identifier. Identifiers must begin with a "
                            + "letter; must contain only ASCII letters, digits, and hyphens; and must not end with "
                            + "a hyphen or contain two consecutive hyphens.", 400);
        }
    }

    /**
     * The group name behind an identifier that may be an ARN
     * ({@code arn:aws:rds:region:account:pg:name}); names cannot contain a colon.
     */
    private static String groupNameFromIdentifier(String identifier) {
        if (AwsArnUtils.looksLikeArn(identifier)) {
            return identifier.substring(identifier.lastIndexOf(':') + 1);
        }
        return identifier;
    }

    /** The scope checks a reset makes before it looks at the group, so a default group gets them too. */
    private static void requireResetScope(boolean resetAllParameters, List<String> parameterNames) {
        boolean namesGiven = parameterNames != null && !parameterNames.isEmpty();
        if (resetAllParameters && namesGiven) {
            throw new AwsException("InvalidParameterCombination",
                    "You can't specify Parameters when ResetAllParameters is enabled.", 400);
        }
    }

    private static void resetParameters(Map<String, String> overrides, boolean resetAllParameters,
                                        List<String> parameterNames) {
        if (parameterNames != null && !parameterNames.isEmpty()) {
            parameterNames.forEach(overrides::remove);
        } else {
            overrides.clear();
        }
    }

    public DbSubnetGroup getDbSubnetGroup(String name) {
        return getDbSubnetGroup(name, regionResolver.getDefaultRegion());
    }

    /** The group a DB instance is placed in; AWS words its absence differently from the calls that act on a group. */
    private DbSubnetGroup getInstanceSubnetGroup(String name, String region) {
        try {
            return getDbSubnetGroup(name, region);
        } catch (AwsException e) {
            if ("DBSubnetGroupNotFoundFault".equals(e.getErrorCode())) {
                throw new AwsException("DBSubnetGroupNotFoundFault",
                        "DBSubnetGroup '" + subnetGroupName(name) + "' not found.", 404);
            }
            throw e;
        }
    }

    /**
     * A tag call reaches only the group stored under the exact ARN it was given, as on main, so an ARN
     * spelled in another case is not found. Only the built-in default group has no stored record.
     */
    private DbSubnetGroup subnetGroupNamedByArn(String name, String region) {
        if ("default".equalsIgnoreCase(name)) {
            return getDbSubnetGroup(name, region);
        }
        throw new AwsException("DBSubnetGroupNotFoundFault", "DB subnet group '" + name + "' does not exist.", 404);
    }

    public DbSubnetGroup getDbSubnetGroup(String name, String region) {
        name = subnetGroupName(name);
        if ("default".equalsIgnoreCase(name)) {
            return buildDefaultSubnetGroup(effectiveRegion(region));
        }
        DbSubnetGroup group = findSubnetGroupForScope(
                currentAccountId(), effectiveRegion(region), name);
        if (group == null) {
            throw new AwsException("DBSubnetGroupNotFoundFault",
                    "DB subnet group '" + name + "' does not exist.", 404);
        }
        return group;
    }

    public DbSubnetGroup modifyDbSubnetGroup(String name, List<String> subnetIds) {
        return modifyDbSubnetGroup(name, subnetIds, regionResolver.getDefaultRegion());
    }

    public synchronized DbSubnetGroup modifyDbSubnetGroup(String name, List<String> subnetIds, String region) {
        name = subnetGroupName(name);
        DbSubnetGroup existing = getDbSubnetGroup(name, region);
        if (subnetIds == null || subnetIds.isEmpty()) {
            throw new AwsException("InvalidParameterValue",
                    "SubnetIds must contain at least one subnet.", 400);
        }
        DbSubnetGroup group = buildSubnetGroup(name, existing.getDescription(), subnetIds, effectiveRegion(region));
        Collection<String> zones = group.getSubnetAvailabilityZones().values();
        Set<String> removedZones = new HashSet<>(existing.getSubnetAvailabilityZones().values());
        removedZones.removeAll(zones);
        for (DbInstance instance : listDbInstances(null, region)) {
            if (!name.equals(subnetGroupName(instance.getDbSubnetGroupName())) || isClusterMember(instance)) {
                continue;
            }
            String standby = standbyAvailabilityZone(instance);
            if (removedZones.contains(instance.getAvailabilityZone())
                    || (standby != null && removedZones.contains(standby))) {
                throw new AwsException("SubnetAlreadyInUse",
                        "The DB subnet is already in use in the Availability Zone.", 400);
            }
        }
        group.setTags(existing.getTags());
        putSubnetGroupForScope(
                currentAccountId(), effectiveRegion(region), name, group);
        return group;
    }

    public void deleteDbSubnetGroup(String name) {
        deleteDbSubnetGroup(name, regionResolver.getDefaultRegion());
    }

    public void deleteDbSubnetGroup(String name, String region) {
        name = subnetGroupName(name);
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        if (findSubnetGroupForScope(accountId, effectiveRegion, name) == null) {
            throw new AwsException("DBSubnetGroupNotFoundFault",
                    "DB subnet group '" + name + "' does not exist.", 404);
        }
        deleteSubnetGroupForScope(accountId, effectiveRegion, name);
        // A legacy copy a failed migration stranded would be migrated back by the next lookup.
        synchronized (this) {
            legacySubnetGroups(accountId, effectiveRegion, name)
                    .forEach(legacy -> dropLegacySubnetGroupKeys(accountId, effectiveRegion, legacy));
        }
    }

    // ── Cluster Parameter Groups ──────────────────────────────────────────────

    public DbClusterParameterGroup createDbClusterParameterGroup(String name, String family, String description) {
        return createDbClusterParameterGroup(
                name, family, description, regionResolver.getDefaultRegion());
    }

    public DbClusterParameterGroup createDbClusterParameterGroup(
            String name, String family, String description, String region) {
        String effectiveRegion = effectiveRegion(region);
        if (managedClusterParameterGroup(name) != null
                || findClusterParameterGroupForRegion(name, effectiveRegion) != null
                || scopedKeyExists(clusterParameterGroups, currentAccountId(),
                dbResourceKey(effectiveRegion, name))) {
            throw new AwsException("DBParameterGroupAlreadyExists",
                    "DB cluster parameter group " + name + " already exists.", 400);
        }
        DbClusterParameterGroup group = new DbClusterParameterGroup(name, family, description);
        group.setRegion(effectiveRegion);
        group.setDbClusterParameterGroupArn(regionResolver.buildArn("rds", effectiveRegion, "cluster-pg:" + name));
        putClusterParameterGroupForRegion(name, effectiveRegion, group);
        return group;
    }

    public DbClusterParameterGroup getDbClusterParameterGroup(String name) {
        return getDbClusterParameterGroup(name, regionResolver.getDefaultRegion());
    }

    public DbClusterParameterGroup getDbClusterParameterGroup(String name, String region) {
        DbClusterParameterGroup group = findClusterParameterGroupForRegion(
                name, effectiveRegion(region));
        if (group == null) {
            ManagedClusterParameterGroup managed = managedClusterParameterGroup(name);
            if (managed != null) {
                group = managed.toModel(effectiveRegion(region), regionResolver);
            }
        }
        if (group == null) {
            throw new AwsException("DBClusterParameterGroupNotFound",
                    "DBClusterParameterGroupName doesn't refer to an existing DB cluster parameter group.", 404);
        }
        return group;
    }

    public Collection<DbClusterParameterGroup> listDbClusterParameterGroups(String filterName) {
        return listDbClusterParameterGroups(filterName, regionResolver.getDefaultRegion());
    }

    public Collection<DbClusterParameterGroup> listDbClusterParameterGroups(
            String filterName, String region) {
        String effectiveRegion = effectiveRegion(region);
        if (filterName != null && !filterName.isBlank()) {
            try {
                return List.of(getDbClusterParameterGroup(filterName, effectiveRegion));
            } catch (AwsException e) {
                if ("DBClusterParameterGroupNotFound".equals(e.getErrorCode())) {
                    throw new AwsException("DBParameterGroupNotFound",
                            "DBParameterGroupName doesn't refer to an existing DB parameter group.", 404);
                }
                throw e;
            }
        }
        Map<String, DbClusterParameterGroup> unique = new LinkedHashMap<>();
        for (ManagedClusterParameterGroup managed : MANAGED_CLUSTER_PARAMETER_GROUPS) {
            DbClusterParameterGroup group = managed.toModel(effectiveRegion, regionResolver);
            unique.put(group.getDbClusterParameterGroupName(), group);
        }
        List<DbClusterParameterGroup> storedGroups;
        if (clusterParameterGroups
                instanceof AccountAwareStorageBackend<DbClusterParameterGroup> aware) {
            storedGroups = new ArrayList<>(aware.scanForAccount(currentAccountId(), k -> true));
            if (Objects.equals(currentAccountId(), defaultAccountId())) {
                storedGroups.addAll(aware.scanUnscopedLegacy(group ->
                        clusterParameterGroupBelongsToRegion(group, effectiveRegion)));
            }
        } else {
            storedGroups = clusterParameterGroups.scan(k -> true);
        }
        storedGroups.stream()
                .sorted(Comparator.comparing(
                        DbClusterParameterGroup::getDbClusterParameterGroupName,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .filter(group -> clusterParameterGroupBelongsToRegion(group, effectiveRegion))
                .map(group -> findClusterParameterGroupForRegion(
                        group.getDbClusterParameterGroupName(), effectiveRegion))
                .filter(Objects::nonNull)
                .forEach(group -> unique.put(group.getDbClusterParameterGroupName(), group));
        return unique.values();
    }

    /** Whether a name is one of the default cluster parameter groups the service itself provides. */
    public boolean isManagedClusterParameterGroup(String name) {
        return managedClusterParameterGroup(name) != null;
    }

    private static ManagedClusterParameterGroup managedClusterParameterGroup(String name) {
        for (ManagedClusterParameterGroup group : MANAGED_CLUSTER_PARAMETER_GROUPS) {
            if (group.name().equals(name)) {
                return group;
            }
        }
        return null;
    }

    private static ManagedClusterParameterGroup managedDefault(String family) {
        return new ManagedClusterParameterGroup(
                "default." + family,
                family,
                "Default cluster parameter group");
    }

    private record ManagedClusterParameterGroup(String name, String family, String description) {
        private DbClusterParameterGroup toModel(String region, RegionResolver regionResolver) {
            DbClusterParameterGroup group = new DbClusterParameterGroup(name, family, description);
            group.setRegion(region);
            group.setDbClusterParameterGroupArn(regionResolver.buildArn("rds", region, "cluster-pg:" + name));
            return group;
        }
    }

    public void deleteDbClusterParameterGroup(String name) {
        deleteDbClusterParameterGroup(name, regionResolver.getDefaultRegion());
    }

    public void deleteDbClusterParameterGroup(String name, String region) {
        String effectiveRegion = effectiveRegion(region);
        if (managedClusterParameterGroup(name) != null) {
            throw new AwsException("InvalidDBParameterGroupState",
                    "The default DB cluster parameter group cannot be deleted.", 400);
        }
        if (findClusterParameterGroupForRegion(name, effectiveRegion) == null) {
            throw new AwsException("DBClusterParameterGroupNotFound",
                    "DBClusterParameterGroupName doesn't refer to an existing DB cluster parameter group.", 404);
        }
        deleteClusterParameterGroupForRegion(name, effectiveRegion);
    }

    public DbClusterParameterGroup modifyDbClusterParameterGroup(String name,
                                                                  Map<String, String> parameters) {
        return modifyDbClusterParameterGroup(
                name, parameters, null, regionResolver.getDefaultRegion());
    }

    public DbClusterParameterGroup modifyDbClusterParameterGroup(
            String name, Map<String, String> parameters, Map<String, String> applyMethods, String region) {
        String effectiveRegion = effectiveRegion(region);
        if (managedClusterParameterGroup(name) != null) {
            throw new AwsException("InvalidDBParameterGroupState",
                    "The default DB cluster parameter group cannot be modified.", 400);
        }
        DbClusterParameterGroup group = getDbClusterParameterGroup(name, effectiveRegion);
        if (parameters != null) {
            group.getParameters().putAll(parameters);
            parameters.keySet().forEach(k -> group.getApplyMethods().put(
                    k, applyMethods == null ? "immediate" : applyMethods.getOrDefault(k, "immediate")));
        }
        putClusterParameterGroupForRegion(name, effectiveRegion, group);
        return group;
    }

    /**
     * CopyDBClusterParameterGroup: a new group with the source's family and parameter overrides.
     * The source is a customer group named by identifier or ARN; a managed {@code default.*}
     * group fails the identifier rule, as on AWS. The target must not exist yet.
     */
    public DbClusterParameterGroup copyDbClusterParameterGroup(
            String sourceIdentifier, String targetName, String targetDescription, String region) {
        String effectiveRegion = effectiveRegion(region);
        String sourceName = groupNameFromIdentifier(sourceIdentifier);
        requireParameterGroupIdentifier(sourceName);
        requireParameterGroupIdentifier(targetName);
        DbClusterParameterGroup source = getDbClusterParameterGroup(sourceName, effectiveRegion);
        DbClusterParameterGroup target = createDbClusterParameterGroup(
                targetName, source.getDbParameterGroupFamily(), targetDescription, effectiveRegion);
        target.getParameters().putAll(source.getParameters());
        target.getApplyMethods().putAll(source.getApplyMethods());
        putClusterParameterGroupForRegion(targetName, effectiveRegion, target);
        return target;
    }

    /** ResetDBClusterParameterGroup; the managed {@code default.*} groups cannot be reset. */
    public DbClusterParameterGroup resetDbClusterParameterGroup(
            String name, boolean resetAllParameters, List<String> parameterNames, String region) {
        String effectiveRegion = effectiveRegion(region);
        if (managedClusterParameterGroup(name) != null) {
            throw new AwsException("InvalidDBParameterGroupState",
                    "The default DB cluster parameter group cannot be modified.", 400);
        }
        DbClusterParameterGroup group = getDbClusterParameterGroup(name, effectiveRegion);
        requireResetScope(resetAllParameters, parameterNames);
        resetParameters(group.getParameters(), resetAllParameters, parameterNames);
        resetParameters(group.getApplyMethods(), resetAllParameters, parameterNames);
        putClusterParameterGroupForRegion(name, effectiveRegion, group);
        return group;
    }

    // ── Option Groups ─────────────────────────────────────────────────────────

    public OptionGroup createOptionGroup(
            String name, String engineName, String majorEngineVersion, String description) {
        return createOptionGroup(name, engineName, majorEngineVersion, description,
                Map.of(), regionResolver.getDefaultRegion());
    }

    public OptionGroup createOptionGroup(
            String name, String engineName, String majorEngineVersion, String description,
            Map<String, String> tags, String region) {
        String effectiveRegion = effectiveRegion(region);
        validateOptionGroupName(name);
        validateOptionGroupEngine(engineName);
        if (findOptionGroupForRegion(name, effectiveRegion) != null
                || scopedKeyExists(optionGroups, currentAccountId(),
                dbResourceKey(effectiveRegion, name))) {
            throw new AwsException("OptionGroupAlreadyExistsFault",
                    "Option group " + name + " already exists.", 400);
        }
        OptionGroup group = new OptionGroup(name, engineName, majorEngineVersion, description);
        group.setRegion(effectiveRegion);
        group.setOptionGroupArn(regionResolver.buildArn("rds", effectiveRegion, "og:" + name));
        group.setTags(tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags));
        putOptionGroupForRegion(name, effectiveRegion, group);
        return group;
    }

    /**
     * CopyOptionGroup: a new group for the source's engine and major version carrying copies of
     * its options. The source may be a customer group or a managed {@code default:*} group, named
     * by identifier or ARN; the target must not exist yet.
     */
    public OptionGroup copyOptionGroup(String sourceIdentifier, String targetName,
                                       String targetDescription, Map<String, String> tags, String region) {
        String effectiveRegion = effectiveRegion(region);
        OptionGroup source = getOptionGroup(groupNameFromIdentifier(sourceIdentifier), effectiveRegion);
        OptionGroup target = createOptionGroup(targetName, source.getEngineName(),
                source.getMajorEngineVersion(), targetDescription, tags, effectiveRegion);
        for (OptionGroupOption option : source.getOptions()) {
            target.getOptions().add(copyOption(option));
        }
        putOptionGroupForRegion(targetName, effectiveRegion, target);
        return target;
    }

    private static OptionGroupOption copyOption(OptionGroupOption source) {
        OptionGroupOption copy = new OptionGroupOption(source.getOptionName());
        copy.setOptionDescription(source.getOptionDescription());
        copy.setOptionVersion(source.getOptionVersion());
        copy.setPort(source.getPort());
        copy.setPersistent(source.isPersistent());
        copy.setPermanent(source.isPermanent());
        copy.setOptionSettings(new LinkedHashMap<>(source.getOptionSettings()));
        copy.setVpcSecurityGroupMemberships(new ArrayList<>(source.getVpcSecurityGroupMemberships()));
        copy.setDbSecurityGroupMemberships(new ArrayList<>(source.getDbSecurityGroupMemberships()));
        return copy;
    }

    public OptionGroup getOptionGroup(String name) {
        return getOptionGroup(name, regionResolver.getDefaultRegion());
    }

    public OptionGroup getOptionGroup(String name, String region) {
        String effectiveRegion = effectiveRegion(region);
        OptionGroup group = findOptionGroupForRegion(name, effectiveRegion);
        if (group == null) {
            ManagedOptionGroup managed = managedOptionGroup(name);
            if (managed != null) {
                group = managed.toModel(effectiveRegion, regionResolver);
            }
        }
        if (group == null) {
            throw new AwsException("OptionGroupNotFoundFault",
                    "Option group " + name + " not found.", 404);
        }
        return group;
    }

    public Collection<OptionGroup> listOptionGroups(
            String filterName, String engineName, String majorEngineVersion) {
        return listOptionGroups(filterName, engineName, majorEngineVersion,
                regionResolver.getDefaultRegion());
    }

    public Collection<OptionGroup> listOptionGroups(
            String filterName, String engineName, String majorEngineVersion, String region) {
        String effectiveRegion = effectiveRegion(region);
        boolean hasName = filterName != null && !filterName.isBlank();
        boolean hasEngine = engineName != null && !engineName.isBlank();
        boolean hasVersion = majorEngineVersion != null && !majorEngineVersion.isBlank();
        if (hasName && (hasEngine || hasVersion)) {
            throw new AwsException("InvalidParameterCombination",
                    "OptionGroupName can't be supplied together with EngineName "
                            + "or MajorEngineVersion.", 400);
        }
        if (hasVersion && !hasEngine) {
            throw new AwsException("InvalidParameterCombination",
                    "MajorEngineVersion must be used with EngineName.", 400);
        }
        if (hasName) {
            return List.of(getOptionGroup(filterName, effectiveRegion));
        }

        Map<String, OptionGroup> unique = new LinkedHashMap<>();
        for (ManagedOptionGroup managed : MANAGED_OPTION_GROUPS) {
            OptionGroup group = managed.toModel(effectiveRegion, regionResolver);
            unique.put(group.getOptionGroupName(), group);
        }
        List<OptionGroup> storedGroups;
        if (optionGroups instanceof AccountAwareStorageBackend<OptionGroup> aware) {
            storedGroups = new ArrayList<>(aware.scanForAccount(currentAccountId(), k -> true));
            if (Objects.equals(currentAccountId(), defaultAccountId())) {
                storedGroups.addAll(aware.scanUnscopedLegacy(group ->
                        optionGroupBelongsToRegion(group, effectiveRegion)));
            }
        } else {
            storedGroups = optionGroups.scan(k -> true);
        }
        storedGroups.stream()
                .sorted(Comparator.comparing(OptionGroup::getOptionGroupName,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .filter(group -> optionGroupBelongsToRegion(group, effectiveRegion))
                .map(group -> findOptionGroupForRegion(
                        group.getOptionGroupName(), effectiveRegion))
                .filter(Objects::nonNull)
                .forEach(group -> unique.put(group.getOptionGroupName(), group));

        return unique.values().stream()
                .filter(group -> !hasEngine || engineName.equalsIgnoreCase(group.getEngineName()))
                .filter(group -> !hasVersion
                        || majorEngineVersion.equalsIgnoreCase(group.getMajorEngineVersion()))
                .toList();
    }

    public OptionGroup modifyOptionGroup(String name,
                                         List<OptionGroupOption> optionsToInclude,
                                         List<String> optionsToRemove) {
        return modifyOptionGroup(name, optionsToInclude, optionsToRemove,
                regionResolver.getDefaultRegion());
    }

    public OptionGroup modifyOptionGroup(String name,
                                         List<OptionGroupOption> optionsToInclude,
                                         List<String> optionsToRemove,
                                         String region) {
        String effectiveRegion = effectiveRegion(region);
        if (managedOptionGroup(name) != null) {
            throw new AwsException("InvalidOptionGroupStateFault",
                    "The default option group " + name + " cannot be modified.", 400);
        }
        OptionGroup group = getOptionGroup(name, effectiveRegion);
        if (optionsToRemove != null && !optionsToRemove.isEmpty()) {
            group.getOptions().removeIf(option ->
                    optionsToRemove.contains(option.getOptionName()));
        }
        if (optionsToInclude != null) {
            for (OptionGroupOption option : optionsToInclude) {
                mergeOption(group, option);
            }
        }
        putOptionGroupForRegion(name, effectiveRegion, group);
        return group;
    }

    public void deleteOptionGroup(String name) {
        deleteOptionGroup(name, regionResolver.getDefaultRegion());
    }

    public void deleteOptionGroup(String name, String region) {
        String effectiveRegion = effectiveRegion(region);
        if (managedOptionGroup(name) != null) {
            throw new AwsException("InvalidOptionGroupStateFault",
                    "The default option group " + name + " cannot be deleted.", 400);
        }
        if (findOptionGroupForRegion(name, effectiveRegion) == null) {
            throw new AwsException("OptionGroupNotFoundFault",
                    "Option group " + name + " not found.", 404);
        }
        boolean attached = listDbInstances(null, effectiveRegion).stream()
                .anyMatch(instance -> name.equals(instance.getOptionGroupName()));
        if (attached) {
            throw new AwsException("InvalidOptionGroupStateFault",
                    "The option group " + name + " is still associated with a DB instance.", 400);
        }
        deleteOptionGroupForRegion(name, effectiveRegion);
    }

    /**
     * Merges an incoming {@code OptionsToInclude} entry: an option that is already present
     * has its configuration updated in place, mirroring the AWS upsert semantics.
     */
    private static void mergeOption(OptionGroup group, OptionGroupOption incoming) {
        if (incoming == null || incoming.getOptionName() == null
                || incoming.getOptionName().isBlank()) {
            throw new AwsException("InvalidParameterValue",
                    "OptionName is required for every option in OptionsToInclude.", 400);
        }
        OptionGroupOption existing = group.getOptions().stream()
                .filter(option -> incoming.getOptionName().equals(option.getOptionName()))
                .findFirst()
                .orElse(null);
        if (existing == null) {
            group.getOptions().add(incoming);
            return;
        }
        existing.setOptionDescription(incoming.getOptionDescription());
        existing.setOptionVersion(incoming.getOptionVersion());
        existing.setPort(incoming.getPort());
        existing.getOptionSettings().putAll(incoming.getOptionSettings());
        existing.setVpcSecurityGroupMemberships(incoming.getVpcSecurityGroupMemberships());
        existing.setDbSecurityGroupMemberships(incoming.getDbSecurityGroupMemberships());
    }

    private static void validateOptionGroupName(String name) {
        if (name == null || name.isBlank()
                || name.length() > OPTION_GROUP_NAME_MAX_LENGTH
                || !OPTION_GROUP_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("InvalidParameterValue",
                    "OptionGroupName must be 1 to " + OPTION_GROUP_NAME_MAX_LENGTH
                            + " letters, numbers or hyphens, must start with a letter, and "
                            + "can't end with a hyphen or contain two consecutive hyphens.", 400);
        }
    }

    private static void validateOptionGroupEngine(String engineName) {
        if (engineName == null || engineName.isBlank()
                || !OPTION_GROUP_ENGINES.contains(engineName.toLowerCase())) {
            throw new AwsException("InvalidParameterValue",
                    "EngineName " + engineName + " is not a valid option group engine.", 400);
        }
    }

    private void validateInstanceOptionGroup(
            String optionGroupName, String engineParam, String engineVersion, String region) {
        if (optionGroupName == null || optionGroupName.isBlank()) {
            return;
        }
        OptionGroup group = getOptionGroup(optionGroupName, region);
        String engine = effectiveEngineName(engineParam);
        if (!engine.equalsIgnoreCase(group.getEngineName())) {
            throw new AwsException("InvalidParameterCombination",
                    invalidParameterCombinationMessage(), 400);
        }
        // An option group is scoped to one major engine version, so a group built for another
        // major version can't be attached even when the engine itself matches.
        String majorVersion = optionGroupMajorVersion(engine, engineVersion);
        if (!majorVersion.isEmpty()
                && !majorVersion.equalsIgnoreCase(group.getMajorEngineVersion())) {
            throw new AwsException("InvalidParameterCombination",
                    invalidParameterCombinationMessage(), 400);
        }
    }

    /**
     * AWS keys an option group on the engine's major version, which is the leading component for
     * postgres and {@code major.minor} for the MySQL-family engines. Returns an empty string when
     * the version is unknown.
     */
    public static String optionGroupMajorVersion(String engineName, String engineVersion) {
        if (engineVersion == null || engineVersion.isBlank()) {
            return "";
        }
        String[] parts = engineVersion.trim().split("\\.");
        if ("postgres".equalsIgnoreCase(engineName) || parts.length < 2) {
            return parts[0];
        }
        return parts[0] + "." + parts[1];
    }

    private static ManagedOptionGroup managedOptionGroup(String name) {
        for (ManagedOptionGroup group : MANAGED_OPTION_GROUPS) {
            if (group.name().equals(name)) {
                return group;
            }
        }
        return null;
    }

    private static ManagedOptionGroup managedOptionGroup(
            String engineName, String majorEngineVersion) {
        return new ManagedOptionGroup(
                defaultOptionGroupName(engineName, majorEngineVersion),
                engineName,
                majorEngineVersion,
                "Default option group for " + engineName + " " + majorEngineVersion);
    }

    /** AWS names implicit option groups {@code default:<engine>-<major version>}, dots as dashes. */
    public static String defaultOptionGroupName(String engineName, String majorEngineVersion) {
        return "default:" + engineName + "-" + majorEngineVersion.replace('.', '-');
    }

    private record ManagedOptionGroup(String name, String engineName,
                                      String majorEngineVersion, String description) {
        private OptionGroup toModel(String region, RegionResolver regionResolver) {
            OptionGroup group = new OptionGroup(
                    name, engineName, majorEngineVersion, description);
            group.setRegion(region);
            group.setOptionGroupArn(regionResolver.buildArn("rds", region, "og:" + name));
            return group;
        }
    }

    // ── Password validation callbacks ─────────────────────────────────────────

    public boolean validateDbPassword(String instanceId, String clientUser, String password) {
        return validateDbPasswordForScope(
                null, regionResolver.getDefaultRegion(), instanceId, clientUser, password);
    }

    private boolean validateDbPasswordForScope(
            String accountId, String region, String instanceId,
            String clientUser, String password) {
        DbInstance instance = findInstanceForScope(accountId, effectiveRegion(region), instanceId);
        if (instance == null) {
            return false;
        }
        if (!instance.getMasterUsername().equals(clientUser)) {
            return true; // non-master user: backend is the authority
        }
        return password != null && password.equals(instance.getMasterPassword());
    }

    public boolean validateDbClusterPassword(String clusterId, String clientUser, String password) {
        return validateDbClusterPasswordForScope(
                null, regionResolver.getDefaultRegion(), clusterId, clientUser, password);
    }

    private boolean validateDbClusterPasswordForScope(
            String accountId, String region, String clusterId,
            String clientUser, String password) {
        DbCluster cluster = findClusterForScope(accountId, effectiveRegion(region), clusterId);
        if (cluster == null) {
            return false;
        }
        if (!cluster.getMasterUsername().equals(clientUser)) {
            return true; // non-master user: backend is the authority
        }
        return password != null && password.equals(cluster.getMasterPassword());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private DatabaseEngine resolveEngine(String engineParam) {
        if (engineParam == null) {
            return DatabaseEngine.POSTGRES;
        }
        return switch (engineParam.toLowerCase()) {
            case "postgres", "aurora-postgresql" -> DatabaseEngine.POSTGRES;
            // "aurora" (bare) is the legacy Aurora MySQL 5.6 identifier, which reached
            // end of life in February 2023; real AWS no longer accepts it for new
            // clusters and rejects it with InvalidParameterValue, so it falls through
            // to the default case below instead of silently becoming aurora-mysql.
            case "mysql", "aurora-mysql" -> DatabaseEngine.MYSQL;
            case "mariadb" -> DatabaseEngine.MARIADB;
            case "sqlserver-ee", "sqlserver-se", "sqlserver-ex", "sqlserver-web" -> DatabaseEngine.SQLSERVER;
            default -> throw new AwsException("InvalidParameterValue", invalidParameterValueMessage(), 400);
        };
    }

    private String imageForEngine(DatabaseEngine engine, String engineVersion) {
        return switch (engine) {
            case POSTGRES -> config.services().rds().defaultPostgresImage()
                    .orElseGet(() -> imageForRequestedVersion(
                            EmulatorConfig.RdsServiceConfig.DEFAULT_POSTGRES_IMAGE, engineVersion));
            case MYSQL -> config.services().rds().defaultMysqlImage()
                    .orElseGet(() -> imageForRequestedVersion(
                            EmulatorConfig.RdsServiceConfig.DEFAULT_MYSQL_IMAGE, engineVersion));
            case MARIADB -> config.services().rds().defaultMariadbImage()
                    .orElseGet(() -> imageForRequestedVersion(
                            EmulatorConfig.RdsServiceConfig.DEFAULT_MARIADB_IMAGE, engineVersion));
            case SQLSERVER -> config.services().rds().defaultSqlServerImage();
        };
    }

    private void validateInstanceParameterGroup(
            String paramGroupName, String engineParam, String engineVersion, String region) {
        if (paramGroupName == null || paramGroupName.isBlank()) {
            return;
        }
        DbParameterGroup group = getDbParameterGroup(paramGroupName, region);
        validateParameterGroupFamily(paramGroupName, group.getDbParameterGroupFamily(), engineParam, engineVersion);
    }

    private void validateClusterParameterGroup(
            String paramGroupName, String engineParam, String engineVersion, String region) {
        if (paramGroupName == null || paramGroupName.isBlank()) {
            return;
        }
        DbClusterParameterGroup group = getDbClusterParameterGroup(paramGroupName, region);
        String family = group.getDbParameterGroupFamily();
        String expectedFamily = expectedClusterParameterGroupFamily(engineParam, engineVersion);
        if (family == null || !family.equalsIgnoreCase(expectedFamily)) {
            throw new AwsException("InvalidParameterCombination", invalidParameterCombinationMessage(), 400);
        }
    }

    String expectedClusterParameterGroupFamily(String engineParam, String engineVersion) {
        String normalizedEngine = effectiveEngineName(engineParam).toLowerCase();
        String effectiveVersion = engineVersion;
        if (effectiveVersion == null || effectiveVersion.isBlank()) {
            effectiveVersion = RdsEngineCatalog.defaultVersion(normalizedEngine);
            if (effectiveVersion == null) {
                throw new AwsException("InvalidParameterValue", invalidParameterValueMessage(), 400);
            }
        }

        Matcher matcher = IMAGE_TAG_VERSION_PATTERN.matcher(effectiveVersion.trim());
        if (!matcher.matches()) {
            throw new AwsException("InvalidParameterValue", invalidParameterValueMessage(), 400);
        }
        String[] versionParts = matcher.group(1).split("\\.");
        String familyVersion = switch (normalizedEngine) {
            case "postgres", "aurora-postgresql" -> versionParts[0];
            case "mysql", "aurora", "aurora-mysql", "mariadb" -> {
                if (versionParts.length < 2) {
                    throw new AwsException("InvalidParameterValue", invalidParameterValueMessage(), 400);
                }
                yield versionParts[0] + "." + versionParts[1];
            }
            case "sqlserver-ee", "sqlserver-se", "sqlserver-ex", "sqlserver-web" -> versionParts[0];
            default -> throw new AwsException("InvalidParameterValue", invalidParameterValueMessage(), 400);
        };
        return expectedFamilyPrefix(normalizedEngine) + familyVersion;
    }

    private void validateParameterGroupFamily(String groupName, String family, String engineParam, String engineVersion) {
        String normalizedFamily = family == null ? "" : family.toLowerCase();
        String expectedPrefix = expectedFamilyPrefix(engineParam);
        if (!normalizedFamily.startsWith(expectedPrefix)) {
            throw new AwsException("InvalidParameterCombination", invalidParameterCombinationMessage(), 400);
        }
        // SQL Server is skipped: create computes sqlserver15 where AWS uses sqlserver-se-15.0.
        if (isDefaultParameterGroupName(groupName) && !expectedPrefix.equals("sqlserver")) {
            String expected = expectedDefaultFamily(engineParam, engineVersion, normalizedFamily, expectedPrefix);
            if (expected != null) {
                throw new AwsException("InvalidParameterCombination", "The parameter group " + groupName
                        + " with DBParameterGroupFamily " + normalizedFamily + " can't be used for this instance. "
                        + "Use a parameter group with DBParameterGroupFamily " + expected + ".", 400);
            }
        }
    }

    /**
     * The instance's own family when a default group's family is not it, else null. Never answers
     * for a version this cannot read, bar a major-only one whose major the group's family does not
     * share, or one the group's own version prefixes (postgres 9.6.x), so the check refuses nothing
     * that was accepted before it.
     */
    private String expectedDefaultFamily(String engineParam, String engineVersion, String groupFamily,
                                         String enginePrefix) {
        String expected;
        try {
            expected = expectedClusterParameterGroupFamily(engineParam, engineVersion);
        } catch (AwsException unreadableVersion) {
            // shortcut: a major-only MySQL-family version maps to <major>.0, though 8 has 8.0 and 8.4; upgrade when a refusal needs the catalogue's minor
            String major = engineVersion == null ? "" : engineVersion.trim();
            boolean otherMajor = major.matches("\\d+")
                    && !groupFamily.substring(enginePrefix.length()).split("\\.")[0].equals(major);
            return otherMajor ? enginePrefix + major + ".0" : null;
        }
        String groupVersion = groupFamily.substring(enginePrefix.length());
        String version = engineVersion == null ? "" : engineVersion.trim();
        boolean prefixes = version.equals(groupVersion) || version.startsWith(groupVersion + ".");
        return groupFamily.equals(expected) || prefixes ? null : expected;
    }

    private String expectedFamilyPrefix(String engineParam) {
        String normalizedEngine = effectiveEngineName(engineParam).toLowerCase();
        return switch (normalizedEngine) {
            case "postgres" -> "postgres";
            case "aurora-postgresql" -> "aurora-postgresql";
            case "mysql" -> "mysql";
            case "aurora", "aurora-mysql" -> "aurora-mysql";
            case "mariadb" -> "mariadb";
            case "sqlserver-ee", "sqlserver-se", "sqlserver-ex", "sqlserver-web" -> "sqlserver";
            default -> throw new AwsException("InvalidParameterValue", invalidParameterValueMessage(), 400);
        };
    }

    private String effectiveEngineName(String engineParam) {
        return engineParam == null || engineParam.isBlank() ? "postgres" : engineParam;
    }

    private String invalidParameterValueMessage() {
        return "A value that you provided for a parameter isn't valid. Check the parameter constraints and try again.";
    }

    private String invalidParameterCombinationMessage() {
        return "Parameters that must not be used together were used together. Remove one of the conflicting parameters and try again.";
    }

    static String imageForRequestedVersion(String defaultImage, String engineVersion) {
        if (engineVersion == null || engineVersion.isBlank()) {
            return defaultImage;
        }

        String requestedTag = engineVersion.trim();
        // Aurora MySQL versions read 8.0.mysql_aurora.3.08.0. The MySQL image tag is the part in front.
        int auroraSuffix = requestedTag.indexOf(".mysql_aurora.");
        if (auroraSuffix > 0) {
            requestedTag = requestedTag.substring(0, auroraSuffix);
        }
        if (!SAFE_IMAGE_TAG_PATTERN.matcher(requestedTag).matches()) {
            throw new AwsException("InvalidParameterValue",
                    "Unsupported engine version tag: " + engineVersion, 400);
        }

        int tagSeparator = defaultImage.lastIndexOf(':');
        int lastSlash = defaultImage.lastIndexOf('/');
        if (tagSeparator <= lastSlash) {
            return defaultImage + ":" + requestedTag;
        }

        String imageName = defaultImage.substring(0, tagSeparator);
        String defaultTag = defaultImage.substring(tagSeparator + 1);
        Matcher matcher = IMAGE_TAG_VERSION_PATTERN.matcher(defaultTag);
        if (!matcher.matches()) {
            return imageName + ":" + requestedTag;
        }

        String suffix = matcher.group(2);
        if (!suffix.isEmpty() && !requestedTag.endsWith(suffix)) {
            requestedTag += suffix;
        }
        return imageName + ":" + requestedTag;
    }

    private int reserveProxyPort(Integer requestedPort) {
        if (requestedPort == null) {
            return allocateProxyPort();
        }
        if (requestedPort < 1150 || requestedPort > 65535) {
            throw new AwsException("InvalidParameterValue", "Port must be between 1150 and 65535.", 400);
        }
        int base = config.services().rds().proxyBasePort();
        int max = config.services().rds().proxyMaxPort();
        if (requestedPort >= base && requestedPort <= max) {
            if (!reserveAvailableProxyPort(requestedPort)) {
                throw new AwsException("InvalidParameterValue",
                        "Port " + requestedPort + " is already reserved by another database service resource.", 400);
            }
            return requestedPort;
        }
        return allocateProxyPort();
    }

    /**
     * The Port an instance made from a source takes in its VPC when its request names none: RDS gives a restore "the
     * same port as the original DB instance" and a read replica the port it "inherits ... from the source DB
     * instance" (the API reference's defaults), and a green instance is made from its blue one. A cluster restored
     * from a snapshot takes "the same port as the original DB cluster", the one its snapshot reports. Outside a VPC
     * the Port stays as the request gave it, which leaves the proxy endpoint as it was.
     */
    private Integer portFromSource(Integer requested, Integer sourcePort) {
        if (requested != null || endpointAddresses == null || !endpointAddresses.enabled()) {
            return requested;
        }
        return sourcePort != null && sourcePort > 0 ? sourcePort : null;
    }

    /** The Port a source instance serves, or was created with, for {@link #portFromSource}. */
    private static Integer portOf(DbInstance source) {
        if (RdsEndpointAddresses.inVpc(source)) {
            return RdsEndpointAddresses.servedPort(source);
        }
        return source.getRequestedPort();
    }

    /** A free proxy port for an endpoint in its VPC, which serves {@code requestedPort} itself; the Port is checked. */
    private int reserveProxyPortBehindVpcEndpoint(Integer requestedPort) {
        if (requestedPort != null && (requestedPort < 1150 || requestedPort > 65535)) {
            throw new AwsException("InvalidParameterValue", "Port must be between 1150 and 65535.", 400);
        }
        return allocateProxyPort();
    }

    private int allocateProxyPort() {
        int base = config.services().rds().proxyBasePort();
        int max = config.services().rds().proxyMaxPort();
        for (int port = base; port <= max; port++) {
            if (reserveAvailableProxyPort(port)) {
                return port;
            }
        }
        throw new AwsException("InsufficientDBInstanceCapacity",
                "No available proxy ports in range " + base + "-" + max, 503);
    }

    private boolean reserveAvailableProxyPort(int port) {
        return !isDsqlReservedPort(port) && !relayTargets(port) && usedPorts.add(port);
    }

    /**
     * Reserves a port a stored resource already owns, as a restart does: a relay that still forwards to it is that
     * resource's own, so it does not keep the port from its owner.
     */
    private boolean reserveOwnedProxyPort(int port) {
        return !isDsqlReservedPort(port) && usedPorts.add(port);
    }

    /**
     * Whether a relay of an endpoint in a VPC that may still run forwards to {@code port}: one Docker did not confirm
     * removed outlives its instance's hold on the port, and a database given the port would get its clients.
     */
    private boolean relayTargets(int port) {
        return endpointAddresses != null && endpointAddresses.targetsPort(port);
    }

    private boolean isDsqlReservedPort(int port) {
        EmulatorConfig.DsqlServiceConfig dsql = config.services().dsql();
        return dsql != null && dsql.enabled() && !dsql.mock() && dsql.port() == port;
    }

    private void releaseProxyPort(int port) {
        usedPorts.remove(port);
    }

    /**
     * The endpoint a standalone instance on {@code proxyPort} reports: its endpoint in its VPC when it has one,
     * otherwise the proxy endpoint.
     */
    private DbEndpoint instanceEndpoint(DbInstance instance, int proxyPort) {
        if (RdsEndpointAddresses.inVpc(instance)) {
            return RdsEndpointAddresses.endpoint(instance, accountIdFromArn(instance.getDbInstanceArn()),
                    regionResolver.regionOf(instance.getDbInstanceArn()));
        }
        return advertised(proxyEndpoint(proxyPort), instance.getRequestedPort());
    }

    /**
     * The cluster endpoint a cluster on {@code proxyPort} reports: its name in its VPC when its endpoints are there,
     * otherwise the proxy endpoint.
     */
    private DbEndpoint clusterEndpoint(DbCluster cluster, int proxyPort) {
        if (clusterInVpc(cluster)) {
            return RdsEndpointAddresses.clusterEndpoint(cluster, accountIdFromArn(cluster.getDbClusterArn()),
                    regionResolver.regionOf(cluster.getDbClusterArn()));
        }
        return advertised(proxyEndpoint(proxyPort), cluster.getRequestedPort());
    }

    /** The reader endpoint a cluster on {@code proxyPort} reports; outside its VPC, the cluster endpoint. */
    private DbEndpoint clusterReaderEndpoint(DbCluster cluster, int proxyPort) {
        if (clusterInVpc(cluster)) {
            return RdsEndpointAddresses.readerEndpoint(cluster, accountIdFromArn(cluster.getDbClusterArn()),
                    regionResolver.regionOf(cluster.getDbClusterArn()));
        }
        return clusterEndpoint(cluster, proxyPort);
    }

    private void setClusterEndpoints(DbCluster cluster, int proxyPort) {
        cluster.setEndpoint(clusterEndpoint(cluster, proxyPort));
        cluster.setReaderEndpoint(clusterReaderEndpoint(cluster, proxyPort));
    }

    /** {@link #clusterInVpc(DbCluster)} for the cluster of the request's account named {@code clusterId}. */
    private boolean clusterInVpc(String region, String clusterId) {
        DbCluster cluster = findClusterForScope(currentAccountId(), region, clusterId);
        return cluster != null && clusterInVpc(cluster);
    }

    /** Whether the cluster's endpoints are in its VPC, where its instances serve them. */
    private boolean clusterInVpc(DbCluster cluster) {
        return endpointAddresses != null
                && namesResolveToInstances(cluster.getEngineIdentifier(), cluster.getEngineMode())
                && endpointAddresses.inVpc(cluster);
    }

    /**
     * Whether a cluster's endpoint names have instances to resolve to: an Aurora cluster's do, the instances
     * CreateDBInstance adds to it. A Multi-AZ DB cluster, whose instances Floci does not create, and an Aurora
     * Serverless v1 cluster ({@code EngineMode} {@code serverless}), which has none, keep the proxy endpoint, where
     * their database is reached.
     */
    private static boolean namesResolveToInstances(String engineIdentifier, String engineMode) {
        return isAuroraEngine(engineIdentifier) && !"serverless".equalsIgnoreCase(engineMode);
    }

    /** Whether the cluster reports the endpoint names of its VPC, as a restart that turned the setting off finds. */
    private boolean namedInVpc(DbCluster cluster) {
        if (cluster.getEndpoint() == null || cluster.getDbClusterArn() == null) {
            return false;
        }
        return cluster.getEndpoint().address().equals(RdsEndpointAddresses.clusterEndpoint(cluster,
                accountIdFromArn(cluster.getDbClusterArn()), regionResolver.regionOf(cluster.getDbClusterArn()))
                .address());
    }

    /**
     * Makes a cluster's endpoint names resolve to its instances as they stand now, as Aurora points them: the cluster
     * endpoint at the writer, the reader endpoint at the other instances, or at the writer when there are none, and
     * each custom endpoint at the instances it holds. Called whenever the instances, the writer or a custom endpoint
     * change; outside its VPC the cluster has no such names. The proxies' certificate covers the names, which TLS
     * clients check the instances' certificate against.
     */
    private void routeClusterNames(DbCluster cluster) {
        if (endpointAddresses == null || cluster.getDbClusterResourceId() == null) {
            return;
        }
        Collection<String> hosts;
        synchronized (clusterNameRoutes) {
            hosts = publishClusterNames(cluster);
        }
        hosts.forEach(this::coverTlsHost);
    }

    /** Puts {@code host} on the proxies' certificate, which TLS clients check a name they connect by against. */
    private void coverTlsHost(String host) {
        try {
            proxyManager.coverTlsHost(host);
        } catch (RuntimeException e) {
            // The name still resolves; only a client that checks the certificate's names refuses it.
            LOG.warnv(e, "The RDS proxies'' certificate does not cover {0}", host);
        }
    }

    /** Publishes the cluster's endpoint names as {@link #routeClusterNames} describes, and returns them. */
    private Collection<String> publishClusterNames(DbCluster cluster) {
        String resourceId = cluster.getDbClusterResourceId();
        if (!clusterInVpc(cluster)) {
            endpointAddresses.forgetCluster(resourceId);
            return List.of();
        }
        String accountId = accountIdFromArn(cluster.getDbClusterArn());
        String region = regionResolver.regionOf(cluster.getDbClusterArn());
        String writer = cluster.resolveWriterIdentifier();
        List<String> members = List.copyOf(cluster.getDbClusterMembers());
        Function<List<String>, List<String>> hostsOf = ids -> ids.stream()
                .map(id -> AwsEndpoints.rdsInstanceHost(id, accountId, region))
                .toList();
        List<String> writerHosts = hostsOf.apply(writer == null ? List.of() : List.of(writer));
        Map<String, RdsEndpointAddresses.ClusterName> names = new LinkedHashMap<>();
        names.put(RdsEndpointAddresses.clusterEndpoint(cluster, accountId, region).address(),
                new RdsEndpointAddresses.ClusterName(resourceId, writerHosts, List.of()));
        names.put(RdsEndpointAddresses.readerEndpoint(cluster, accountId, region).address(),
                new RdsEndpointAddresses.ClusterName(resourceId,
                        hostsOf.apply(members.stream().filter(member -> !member.equals(writer)).toList()),
                        writerHosts));
        // In the cluster's account, which a restart reads outside any request.
        List<DbClusterEndpoint> customs = RequestScopes.callAs(accountId, region,
                () -> clusterEndpointsOf(region, cluster.getDbClusterIdentifier()));
        for (DbClusterEndpoint custom : customs) {
            String host = RdsEndpointAddresses.customEndpointHost(custom.getDbClusterEndpointIdentifier(), accountId,
                    region);
            names.put(host, new RdsEndpointAddresses.ClusterName(resourceId,
                    hostsOf.apply(customEndpointMembers(custom, members, writer)), List.of()));
        }
        endpointAddresses.route(resourceId, names);
        return names.keySet();
    }

    /**
     * Gives an instance of a cluster whose endpoints are in its VPC its own endpoint there, as a standalone instance
     * gets one: it serves the cluster's port, as the API reference says an Aurora instance's port "is managed by the
     * cluster", and the cluster's names resolve to it.
     */
    private void placeMemberEndpoint(DbInstance member, DbCluster cluster, int proxyPort) {
        if (!clusterInVpc(cluster)) {
            return;
        }
        member.setRequestedPort(cluster.getRequestedPort());
        if (endpointAddresses.assign(member)) {
            member.setEndpoint(instanceEndpoint(member, proxyPort));
            // Known from now on, so the name resolves to no address rather than to Floci until it is served.
            endpointAddresses.remember(member, accountIdFromArn(member.getDbInstanceArn()),
                    regionResolver.regionOf(member.getDbInstanceArn()));
        }
    }

    /**
     * The instances a custom endpoint holds now: for one with an exclusion list, every instance it does not exclude,
     * as the API reference says of ExcludedMembers ("All other eligible instances are reachable through the custom
     * endpoint"); otherwise its static members, and none once deletes have taken them all. A {@code READER} endpoint
     * leaves out the writer.
     */
    static List<String> customEndpointMembers(DbClusterEndpoint endpoint, List<String> members, String writer) {
        boolean readerOnly = "READER".equals(endpoint.getCustomEndpointType());
        List<String> excluded = endpoint.getExcludedMembers();
        boolean exclusionList = endpoint.isExclusionList() || !excluded.isEmpty();
        return members.stream()
                .filter(member -> exclusionList ? !excluded.contains(member)
                        : endpoint.getStaticMembers().contains(member))
                .filter(member -> !readerOnly || !member.equals(writer))
                .toList();
    }

    /** Serves a standalone instance's endpoint in its VPC, relayed to its running proxy, when it has one there. */
    private void serveInVpc(DbInstance instance) {
        serveInVpc(instance, instance.getProxyPort());
    }

    /**
     * Serves the endpoint, first making a move to another DB subnet group that could not be served when it was made:
     * a relay that still serves in the old subnet gives way only once one in the new subnet serves
     * ({@link #moveServedEndpoint}), and an endpoint no relay serves takes a subnet of the group it is in now.
     */
    private void serveInVpc(DbInstance instance, int proxyPort) {
        if (endpointAddresses == null || !RdsEndpointAddresses.inVpc(instance) || !endpointAddresses.enabled()) {
            return;
        }
        String accountId = accountIdFromArn(instance.getDbInstanceArn());
        String region = regionResolver.regionOf(instance.getDbInstanceArn());
        if (endpointMovePending(instance)) {
            if (endpointAddresses.serving(instance)) {
                moveServedEndpoint(instance, accountId, region, proxyPort);
                return;
            }
            instance.setVpcEndpointSubnetId(RdsEndpointAddresses.subnetFor(instance));
            instance.setVpcEndpointAddress(null);
        }
        endpointAddresses.serve(instance, accountId, region, proxyPort);
    }

    /**
     * Stops serving an instance's endpoint in its VPC; the record keeps the address for the next start.
     *
     * @throws IllegalStateException when Docker does not confirm the relay removed
     */
    private void stopServingInVpc(DbInstance instance) {
        if (endpointAddresses != null && RdsEndpointAddresses.inVpc(instance)) {
            endpointAddresses.stop(instance);
        }
    }

    /** Stops serving the endpoint of an instance that stops, which stops all the same when Docker keeps the relay. */
    private void stopServingStoppedInVpc(DbInstance instance) {
        try {
            stopServingInVpc(instance);
        } catch (RuntimeException e) {
            // Still tracked, the relay forwards to the port the stopped instance keeps; the next start or a
            // delete removes it.
            LOG.warnv(e, "DB instance {0} stops with its relay still present", instance.getDbInstanceIdentifier());
        }
    }

    /**
     * Whether a relay of the instance's endpoint in its VPC may still run, forwarding to its proxy port: one that
     * serves, or one whose start Docker left unclear. A new instance has no relay it moved off.
     */
    private boolean servedInVpc(DbInstance instance) {
        return endpointAddresses != null && RdsEndpointAddresses.inVpc(instance) && endpointAddresses.serving(instance);
    }

    /**
     * Stops serving an instance's endpoint in its VPC for good, as the instance goes.
     *
     * @throws IllegalStateException when Docker does not confirm the relay removed: the relay still forwards to the
     *                               instance's proxy port, so the caller keeps the record and the port
     */
    private void forgetInVpc(DbInstance instance) {
        if (endpointAddresses != null && RdsEndpointAddresses.inVpc(instance)) {
            endpointAddresses.forget(instance);
        }
    }

    /**
     * Puts a restored instance's endpoint in its VPC, or takes it out, as {@code endpoints-in-vpc} now says: the
     * setting may have changed across the restart. An instance of a cluster goes in with its cluster.
     */
    private void placeRestoredEndpoint(DbInstance instance) {
        if (endpointAddresses == null) {
            return;
        }
        DbCluster cluster = isBlank(instance.getDbClusterIdentifier()) ? null
                : findClusterForScope(accountIdFromArn(instance.getDbInstanceArn()),
                        regionResolver.regionOf(instance.getDbInstanceArn()), instance.getDbClusterIdentifier());
        boolean wanted = cluster != null ? clusterInVpc(cluster)
                : isBlank(instance.getDbClusterIdentifier()) && endpointAddresses.enabled();
        endpointAddresses.removeStaleRelays(instance);
        if (RdsEndpointAddresses.inVpc(instance) && !wanted) {
            try {
                endpointAddresses.unassign(instance);
            } catch (RuntimeException e) {
                LOG.warnv(e, "DB instance {0} keeps its endpoint in its VPC until its relay can be removed",
                        instance.getDbInstanceIdentifier());
            }
        } else if (!RdsEndpointAddresses.inVpc(instance) && wanted) {
            if (cluster != null) {
                instance.setRequestedPort(cluster.getRequestedPort());
            }
            endpointAddresses.assign(instance);
        }
        if (RdsEndpointAddresses.inVpc(instance)) {
            // Its name is known whatever comes of serving it, with no address until it is served.
            endpointAddresses.remember(instance, accountIdFromArn(instance.getDbInstanceArn()),
                    regionResolver.regionOf(instance.getDbInstanceArn()));
        }
    }

    /**
     * With {@code advertise-requested-port} on, reports the Port the client asked for instead of the
     * proxy port. The proxy still listens on its own port; real clients connect there.
     */
    private DbEndpoint advertised(DbEndpoint endpoint, Integer requestedPort) {
        return advertises(requestedPort) ? new DbEndpoint(endpoint.address(), requestedPort) : endpoint;
    }

    private boolean advertises(Integer requestedPort) {
        return requestedPort != null && config.services().rds().advertiseRequestedPort();
    }

    /**
     * The port a client connects to {@code instance} on, which a connection secret must carry: its endpoint's, unless
     * the endpoint advertises the requested Port, which nothing listens on. An endpoint in its VPC serves the port it
     * reports.
     */
    public int connectablePort(DbInstance instance) {
        if (RdsEndpointAddresses.inVpc(instance) && instance.getEndpoint() != null) {
            return instance.getEndpoint().port();
        }
        return advertises(instance.getRequestedPort())
                ? connectablePort(instance.getProxyPort()) : instance.getEndpoint().port();
    }

    /** {@link #connectablePort(DbInstance)} for a cluster. */
    public int connectablePort(DbCluster cluster) {
        if (clusterInVpc(cluster) && cluster.getEndpoint() != null) {
            return cluster.getEndpoint().port();
        }
        return advertises(cluster.getRequestedPort())
                ? connectablePort(cluster.getProxyPort()) : cluster.getEndpoint().port();
    }

    private int connectablePort(int proxyPort) {
        return config.services().rds().mock() ? proxyPort : proxyEndpoint(proxyPort).port();
    }

    /** The port an endpoint on {@code proxyPort} reports under the current setting. */
    private int reportedPort(int proxyPort, Integer requestedPort) {
        return advertises(requestedPort) ? requestedPort : connectablePort(proxyPort);
    }

    private DbEndpoint proxyEndpoint(int proxyPort) {
        Optional<String> endpointHost = config.services().rds().endpointHost()
                .filter(host -> !host.isBlank());
        if (endpointHost.isEmpty()) {
            return new DbEndpoint(proxyEndpointHost(), proxyPort);
        }

        int endpointPort = currentContainerNetworkResolver == null
                ? proxyPort
                : currentContainerNetworkResolver.resolvePublishedPort(proxyPort).orElse(proxyPort);
        return new DbEndpoint(endpointHost.get(), endpointPort);
    }

    private String proxyEndpointHost() {
        return dockerHostResolver != null ? dockerHostResolver.resolve() : "localhost";
    }

    /** The host a DB proxy advertises: the configured endpoint host when set, as for instances. */
    private String dbProxyEndpointHost() {
        return config.services().rds().endpointHost()
                .filter(host -> !host.isBlank())
                .orElseGet(this::proxyEndpointHost);
    }

    private void validateDbProxyCreate(String name, String engineFamily, String roleArn,
                                       List<String> subnetIds, List<DbProxyAuth> auth,
                                       String defaultAuthScheme, int idleClientTimeout) {
        if (name == null || name.isBlank() || name.length() > 63
                || !DB_PROXY_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("InvalidParameterValue",
                    "DBProxyName must be 1-63 characters, begin with a letter, and contain only letters, digits, and single hyphens.",
                    400);
        }
        if (engineFamily == null || !("MYSQL".equalsIgnoreCase(engineFamily)
                || "POSTGRESQL".equalsIgnoreCase(engineFamily)
                || "SQLSERVER".equalsIgnoreCase(engineFamily))) {
            throw new AwsException("InvalidParameterValue",
                    "EngineFamily must be MYSQL, POSTGRESQL, or SQLSERVER.", 400);
        }
        if (roleArn == null || roleArn.length() < 20 || roleArn.length() > 2048) {
            throw new AwsException("InvalidParameterValue", "RoleArn is required.", 400);
        }
        if (subnetIds == null || subnetIds.stream()
                .filter(subnetId -> subnetId != null && !subnetId.isBlank())
                .distinct()
                .count() < 2) {
            throw new AwsException("InvalidParameterValue",
                    "VpcSubnetIds must contain at least two distinct subnet IDs.", 400);
        }
        if ("NONE".equals(defaultAuthScheme) && (auth == null || auth.isEmpty())) {
            throw new AwsException("InvalidParameterValue",
                    "Auth is required when DefaultAuthScheme is NONE.", 400);
        }
        if ("SQLSERVER".equalsIgnoreCase(engineFamily)
                && "IAM_AUTH".equals(defaultAuthScheme)) {
            throw new AwsException("InvalidParameterValue",
                    "DefaultAuthScheme IAM_AUTH is not supported for SQLSERVER DB proxies.", 400);
        }
        validateDbProxyAuth(engineFamily, auth);
        if (idleClientTimeout < 1 || idleClientTimeout > 28_800) {
            throw new AwsException("InvalidParameterValue",
                    "IdleClientTimeout must be between 1 and 28800 seconds.", 400);
        }
    }

    private String normalizeDefaultAuthScheme(String defaultAuthScheme) {
        if (defaultAuthScheme == null || "NONE".equalsIgnoreCase(defaultAuthScheme)) {
            return "NONE";
        }
        if ("IAM_AUTH".equalsIgnoreCase(defaultAuthScheme)) {
            return "IAM_AUTH";
        }
        throw new AwsException("InvalidParameterValue",
                "DefaultAuthScheme must be NONE or IAM_AUTH.", 400);
    }

    private static boolean isIamEnabledAuthMode(String iamAuth) {
        return "REQUIRED".equalsIgnoreCase(iamAuth)
                || "ENABLED".equalsIgnoreCase(iamAuth);
    }

    private void validateDbProxyAuth(String engineFamily, List<DbProxyAuth> auth) {
        if (auth == null) {
            return;
        }
        if (auth.size() > 200) {
            throw new AwsException("InvalidParameterValue",
                    "Auth cannot contain more than 200 entries.", 400);
        }
        for (DbProxyAuth entry : auth) {
            if (entry == null) {
                throw new AwsException("InvalidParameterValue",
                        "Auth entries must not be null.", 400);
            }
            validateOptionalEnum("AuthScheme", entry.getAuthScheme(), DB_PROXY_AUTH_SCHEMES);
            validateOptionalEnum("IAMAuth", entry.getIamAuth(), DB_PROXY_IAM_AUTH_MODES);
            validateOptionalEnum("ClientPasswordAuthType", entry.getClientPasswordAuthType(),
                    DB_PROXY_CLIENT_PASSWORD_AUTH_TYPES);
            if ("ENABLED".equals(entry.getIamAuth())
                    && !"SQLSERVER".equalsIgnoreCase(engineFamily)) {
                throw new AwsException("InvalidParameterValue",
                        "IAMAuth ENABLED is supported only for SQLSERVER DB proxies.", 400);
            }
            validateOptionalLength("Description", entry.getDescription(), 1, 1_000);
            validateOptionalLength("SecretArn", entry.getSecretArn(), 20, 2_048);
            validateOptionalLength("UserName", entry.getUserName(), 1, 128);
        }
    }

    private void validateOptionalEnum(String name, String value, Set<String> validValues) {
        if (value != null && !validValues.contains(value)) {
            throw new AwsException("InvalidParameterValue",
                    name + " must be one of " + String.join(", ", validValues) + ".", 400);
        }
    }

    private void validateOptionalLength(String name, String value, int minimum, int maximum) {
        if (value != null && (value.length() < minimum || value.length() > maximum)) {
            throw new AwsException("InvalidParameterValue",
                    name + " must be between " + minimum + " and " + maximum + " characters.",
                    400);
        }
    }

    private DbProxyTargetGroup getDefaultProxyTargetGroup(String dbProxyName, String targetGroupName) {
        return getDefaultProxyTargetGroup(
                dbProxyName, targetGroupName, regionResolver.getDefaultRegion());
    }

    private DbProxyTargetGroup getDefaultProxyTargetGroup(
            String dbProxyName, String targetGroupName, String region) {
        String effectiveName = targetGroupName == null || targetGroupName.isBlank()
                ? "default" : targetGroupName;
        if (!"default".equals(effectiveName)) {
            throw new AwsException("DBProxyTargetGroupNotFoundFault",
                    "DB proxy target group " + effectiveName + " not found for proxy " + dbProxyName + ".", 404);
        }
        return findProxyTargetGroup(dbProxyName, effectiveRegion(region)).orElseThrow(() ->
                new AwsException("DBProxyTargetGroupNotFoundFault",
                        "DB proxy target group default not found for proxy " + dbProxyName + ".", 404));
    }

    private synchronized Optional<DbProxy> findDbProxy(String dbProxyName, String region) {
        String key = dbProxyKey(region, dbProxyName);
        String accountId = currentAccountId();
        Optional<DbProxy> proxy;
        Optional<DbProxy> legacy;
        if (proxies instanceof AccountAwareStorageBackend<DbProxy> aware) {
            proxy = aware.getForAccount(accountId, key);
            legacy = aware.getForAccount(accountId, dbProxyName);
        } else {
            proxy = proxies.get(key);
            legacy = proxies.get(dbProxyName);
        }
        if (proxy.isPresent()) {
            if (!proxyBelongsTo(proxy.get(), accountId, region)
                    || !Objects.equals(dbProxyName, proxy.get().getDbProxyName())) {
                return Optional.empty();
            }
            if (legacy.filter(candidate -> sameProxyScope(candidate, proxy.get())).isPresent()) {
                deleteProxyKey(accountId, dbProxyName);
            }
            return proxy;
        }
        if (legacy.filter(candidate -> proxyBelongsTo(candidate, accountId, region)
                && Objects.equals(dbProxyName, candidate.getDbProxyName())).isPresent()) {
            putProxyForAccount(accountId, key, legacy.get());
            deleteProxyKey(accountId, dbProxyName);
            return legacy;
        }
        return Optional.empty();
    }

    private synchronized Optional<DbProxyTargetGroup> findProxyTargetGroup(
            String dbProxyName, String region) {
        String key = dbProxyKey(region, dbProxyName);
        String accountId = currentAccountId();
        Optional<DbProxy> ownerProxy = findDbProxy(dbProxyName, region);
        Predicate<DbProxyTargetGroup> owner = candidate ->
                ownerProxy.isPresent()
                        && targetGroupBelongsTo(candidate, accountId, region)
                        && targetGroupMatchesProxy(candidate, ownerProxy.get());
        Optional<DbProxyTargetGroup> targetGroup;
        Optional<DbProxyTargetGroup> legacy;
        if (proxyTargetGroups instanceof AccountAwareStorageBackend<DbProxyTargetGroup> aware) {
            targetGroup = aware.getForAccount(accountId, key);
            legacy = aware.getForAccount(accountId, dbProxyName);
        } else {
            targetGroup = proxyTargetGroups.get(key);
            legacy = proxyTargetGroups.get(dbProxyName);
        }
        if (targetGroup.isPresent()) {
            if (!owner.test(targetGroup.get())) {
                return Optional.empty();
            }
            if (legacy.filter(candidate -> sameTargetGroupScope(
                    candidate, targetGroup.get())).isPresent()) {
                deleteTargetGroupKey(accountId, dbProxyName);
            }
            return targetGroup;
        }
        if (legacy.filter(owner).isPresent()) {
            putTargetGroupForAccount(accountId, key, legacy.get());
            deleteTargetGroupKey(accountId, dbProxyName);
            return legacy;
        }
        return Optional.empty();
    }

    private String currentAccountId() {
        String accountId = regionResolver.getAccountId();
        return accountId == null || accountId.isBlank() ? defaultAccountId() : accountId;
    }

    private boolean proxyBelongsTo(DbProxy proxy, String accountId, String region) {
        if (proxy == null || proxy.getDbProxyResourceId() == null
                || proxy.getDbProxyResourceId().isBlank()) {
            return false;
        }
        return hasRdsResourceIdentity(
                proxy.getDbProxyArn(), accountId, region, "db-proxy",
                proxy.getDbProxyResourceId());
    }

    private boolean targetGroupBelongsTo(
            DbProxyTargetGroup targetGroup, String accountId, String region) {
        if (targetGroup == null || targetGroup.getTargetGroupArn() == null) {
            return false;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(targetGroup.getTargetGroupArn());
            return regionResolver.partitionForRegion(region).equals(arn.partition())
                    && "rds".equals(arn.service())
                    && Objects.equals(accountId, arn.accountId())
                    && Objects.equals(region, arn.region())
                    && arn.resource().matches("target-group:prx-tg-[A-Za-z0-9-]+");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void putProxyForAccount(String accountId, String key, DbProxy proxy) {
        if (proxies instanceof AccountAwareStorageBackend<DbProxy> aware) {
            aware.putForAccount(accountId, key, proxy);
        } else {
            proxies.put(key, proxy);
        }
    }

    private Optional<DbProxy> getProxyForAccount(String accountId, String key) {
        if (proxies instanceof AccountAwareStorageBackend<DbProxy> aware) {
            return aware.getForAccount(accountId, key);
        }
        return proxies.get(key);
    }

    private void deleteProxyKey(String accountId, String key) {
        if (proxies instanceof AccountAwareStorageBackend<DbProxy> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            proxies.delete(key);
        }
    }

    private void putTargetGroupForAccount(
            String accountId, String key, DbProxyTargetGroup targetGroup) {
        if (proxyTargetGroups instanceof AccountAwareStorageBackend<DbProxyTargetGroup> aware) {
            aware.putForAccount(accountId, key, targetGroup);
        } else {
            proxyTargetGroups.put(key, targetGroup);
        }
    }

    private Optional<DbProxyTargetGroup> getTargetGroupForAccount(
            String accountId, String key) {
        if (proxyTargetGroups instanceof AccountAwareStorageBackend<DbProxyTargetGroup> aware) {
            return aware.getForAccount(accountId, key);
        }
        return proxyTargetGroups.get(key);
    }

    private void deleteTargetGroupKey(String accountId, String key) {
        if (proxyTargetGroups instanceof AccountAwareStorageBackend<DbProxyTargetGroup> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            proxyTargetGroups.delete(key);
        }
    }

    private void attemptRollback(RuntimeException failure, Runnable rollback) {
        try {
            rollback.run();
        } catch (RuntimeException rollbackFailure) {
            addSuppressedUnlessSelf(failure, rollbackFailure);
        }
    }

    private static void addSuppressedUnlessSelf(Throwable failure, Throwable extra) {
        if (extra != failure) {
            failure.addSuppressed(extra);
        }
    }

    private void restartDbProxyRelayAfterFailure(
            DbProxy proxy, DbProxyTargetGroup targetGroup, RuntimeException failure) {
        if (config.services().rds().mock()
                || targetGroup == null || targetGroup.getTargets().isEmpty()
                || !targetGroupMatchesProxy(targetGroup, proxy)
                || !"available".equals(proxy.getStatus())
                || relayIamUnsupported(proxy)) {
            return;
        }
        attemptRollback(failure,
                () -> startDbProxyRelay(proxy, targetGroup.getTargets().getFirst()));
    }

    private void persistTargetGroupAfterRelayStop(
            DbProxy proxy, DbProxyTargetGroup original,
            DbProxyTargetGroup updated, String region) {
        String accountId = accountIdFromArn(proxy.getDbProxyArn());
        String proxyKey = dbProxyKey(region, proxy.getDbProxyName());
        boolean realMode = !config.services().rds().mock();
        DbProxyTarget desiredTarget = updated.getTargets().isEmpty()
                ? null : updated.getTargets().getFirst();
        boolean relayTransition = realMode
                && (!original.getTargets().isEmpty() || desiredTarget != null);
        try {
            if (relayTransition && !original.getTargets().isEmpty()) {
                proxyManager.stopProxy(dbProxyRelayKey(proxy));
            }
            putTargetGroupForAccount(accountId, proxyKey, updated);
            if (relayTransition && desiredTarget != null) {
                startDbProxyRelay(proxy, desiredTarget);
            }
        } catch (RuntimeException transitionFailure) {
            if (relayTransition) {
                attemptRollback(transitionFailure,
                        () -> proxyManager.stopProxy(dbProxyRelayKey(proxy)));
            }
            attemptRollback(transitionFailure,
                    () -> putTargetGroupForAccount(accountId, proxyKey, original));
            restartDbProxyRelayAfterFailure(proxy, original, transitionFailure);
            throw transitionFailure;
        }
    }

    private String dbProxyKey(String region, String dbProxyName) {
        return effectiveRegion(region) + "::" + dbProxyName;
    }

    private void validateProxyTargetScope(
            String targetArn, String proxyAccountId, String proxyRegion,
            String resourceType, String resourceId) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(targetArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValue",
                    resourceType + " " + resourceId + " has an invalid ARN.", 400);
        }
        if (!"rds".equals(parsed.service())
                || !Objects.equals(proxyAccountId, parsed.accountId())
                || !Objects.equals(proxyRegion, parsed.region())) {
            throw new AwsException("InvalidParameterValue",
                    resourceType + " " + resourceId
                            + " is not in the proxy account and region.", 400);
        }
    }

    private void validateResourceRegion(String arn, String expectedRegion, String resourceType) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            if (!"rds".equals(parsed.service())
                    || !expectedRegion.equals(parsed.region())
                    || !Objects.equals(currentAccountId(), parsed.accountId())) {
                throw new AwsException("InvalidParameterValue",
                        resourceType + " is not in the current account and region "
                                + expectedRegion + ".", 400);
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid " + resourceType + " ARN: " + arn, 400);
        }
    }

    /**
     * Why the real-mode relay cannot serve this proxy, or null when it can. The relay cannot check
     * IAM tokens; SQL Server's arrive in TDS Login7 (not implemented). The one place the refused set
     * is decided: the restart skip, the register and modify guards and the relay start all read it.
     */
    private static String relayIamRefusal(DbProxy proxy) {
        if ("IAM_AUTH".equals(proxy.getDefaultAuthScheme())) {
            return "DefaultAuthScheme IAM_AUTH is available for control-plane emulation only; "
                    + "the real-mode relay does not support end-to-end IAM authentication.";
        }
        if ("SQLSERVER".equals(proxy.getEngineFamily()) && proxy.isIamAuth()) {
            return "IAMAuth is available for control-plane emulation only on SQLSERVER DB proxies; "
                    + "the real-mode relay does not support IAM authentication for SQL Server.";
        }
        return null;
    }

    private static boolean relayIamUnsupported(DbProxy proxy) {
        return relayIamRefusal(proxy) != null;
    }

    private static void rejectRelayIamUnsupported(DbProxy proxy) {
        String refusal = relayIamRefusal(proxy);
        if (refusal != null) {
            throw new AwsException("InvalidDBProxyStateFault", refusal, 400);
        }
    }

    private void validateTargetEngineFamily(DbProxy proxy, DatabaseEngine targetEngine, boolean clusterTarget) {
        boolean compatible = switch (proxy.getEngineFamily()) {
            case "POSTGRESQL" -> targetEngine == DatabaseEngine.POSTGRES;
            case "MYSQL" -> targetEngine == DatabaseEngine.MYSQL || targetEngine == DatabaseEngine.MARIADB;
            case "SQLSERVER" -> targetEngine == DatabaseEngine.SQLSERVER && !clusterTarget;
            default -> false;
        };
        if (!compatible) {
            throw new AwsException("InvalidParameterValue",
                    "Target engine " + targetEngine + " is incompatible with proxy engine family "
                            + proxy.getEngineFamily() + ".", 400);
        }
    }

    private void validateProxyTargetSelection(
            DbProxy proxy, List<String> clusterIds, List<String> instanceIds, String region) {
        if (clusterIds.size() + instanceIds.size() > 1) {
            throw new AwsException("InvalidParameterCombination",
                    "Floci currently supports at most one DB cluster or DB instance per proxy target group.",
                    400);
        }
        if (!clusterIds.isEmpty()) {
            String clusterId = clusterIds.get(0);
            String proxyAccountId = accountIdFromArn(proxy.getDbProxyArn());
            DbCluster cluster = Optional.ofNullable(findClusterForScope(
                            proxyAccountId, region, clusterId))
                    .orElseThrow(() ->
                    new AwsException("DBClusterNotFoundFault",
                            "DB cluster " + clusterId + " not found.", 404));
            if (cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
                throw new AwsException("InvalidDBClusterStateFault",
                        "DB cluster " + clusterId + " is not available.", 400);
            }
            validateProxyTargetScope(cluster.getDbClusterArn(), proxyAccountId, region,
                    "DB cluster", clusterId);
            validateTargetEngineFamily(proxy, cluster.getEngine(), true);
        } else if (!instanceIds.isEmpty()) {
            String instanceId = instanceIds.get(0);
            String proxyAccountId = accountIdFromArn(proxy.getDbProxyArn());
            DbInstance instance = Optional.ofNullable(findInstanceForScope(
                            proxyAccountId, region, instanceId))
                    .orElseThrow(() ->
                    new AwsException("DBInstanceNotFoundFault",
                            "DB instance " + instanceId + " not found.", 404));
            if (instance.getStatus() != DbInstanceStatus.AVAILABLE) {
                throw new AwsException("InvalidDBInstanceState",
                        "DB instance " + instanceId + " is not available.", 400);
            }
            validateProxyTargetScope(instance.getDbInstanceArn(), proxyAccountId, region,
                    "DB instance", instanceId);
            validateTargetEngineFamily(proxy, instance.getEngine(), false);
        }
    }

    private void validatePercent(String name, int value, int minimum, int maximum) {
        if (value < minimum || value > maximum) {
            throw new AwsException("InvalidParameterValue",
                    name + " must be between " + minimum + " and " + maximum + ".", 400);
        }
    }

    private void validatePoolConfiguration(Integer maxConnectionsPercent,
                                           Integer maxIdleConnectionsPercent) {
        validatePoolConfiguration(maxConnectionsPercent, maxIdleConnectionsPercent,
                null, null);
    }

    private void validatePoolConfiguration(
            Integer maxConnectionsPercent, Integer maxIdleConnectionsPercent,
            Integer connectionBorrowTimeout, List<String> sessionPinningFilters) {
        if (maxConnectionsPercent != null) {
            validatePercent("MaxConnectionsPercent", maxConnectionsPercent, 1, 100);
        }
        if (maxIdleConnectionsPercent != null) {
            if (maxConnectionsPercent == null) {
                throw new AwsException("InvalidParameterValue",
                        "MaxConnectionsPercent is required when MaxIdleConnectionsPercent is specified.", 400);
            }
            validatePercent("MaxIdleConnectionsPercent", maxIdleConnectionsPercent,
                    0, maxConnectionsPercent);
        }
        if (connectionBorrowTimeout != null) {
            validatePercent("ConnectionBorrowTimeout", connectionBorrowTimeout, 0, 300);
        }
        if (sessionPinningFilters != null && !sessionPinningFilters.isEmpty()) {
            if (sessionPinningFilters.stream()
                    .anyMatch(filter -> !"EXCLUDE_VARIABLE_SETS".equals(filter))) {
                throw new AwsException("InvalidParameterValue",
                        "SessionPinningFilters supports only EXCLUDE_VARIABLE_SETS.", 400);
            }
        }
    }

    private boolean sameProxyTargetGroupConfiguration(
            DbProxyTargetGroup left, DbProxyTargetGroup right) {
        return left.getMaxConnectionsPercent() == right.getMaxConnectionsPercent()
                && left.getMaxIdleConnectionsPercent() == right.getMaxIdleConnectionsPercent()
                && left.getConnectionBorrowTimeout() == right.getConnectionBorrowTimeout()
                && Objects.equals(left.getInitQuery(), right.getInitQuery())
                && Objects.equals(left.getSessionPinningFilters(), right.getSessionPinningFilters());
    }

    private boolean isRegisteredProxyTarget(String type, String resourceId, String region) {
        String effectiveRegion = effectiveRegion(region);
        return proxyTargetGroups.scan(k -> true).stream()
                .filter(targetGroup -> targetGroupBelongsTo(
                        targetGroup, currentAccountId(), effectiveRegion))
                .filter(targetGroup -> findDbProxy(
                        targetGroup.getDbProxyName(), effectiveRegion)
                        .filter(proxy -> targetGroupMatchesProxy(targetGroup, proxy))
                        .isPresent())
                .flatMap(targetGroup -> targetGroup.getTargets().stream())
                .anyMatch(target -> type.equals(target.getType())
                        && resourceId.equals(target.getRdsResourceId()));
    }

    private DbProxy copyDbProxy(DbProxy source) {
        DbProxy copy = new DbProxy();
        copy.setDbProxyName(source.getDbProxyName());
        copy.setDbProxyArn(source.getDbProxyArn());
        copy.setDbProxyResourceId(source.getDbProxyResourceId());
        copy.setEndpointHost(source.getEndpointHost());
        copy.setProxyPort(source.getProxyPort());
        copy.setEngineFamily(source.getEngineFamily());
        copy.setRequireTls(source.isRequireTls());
        copy.setIamAuth(source.isIamAuth());
        copy.setDefaultAuthScheme(source.getDefaultAuthScheme() != null
                ? source.getDefaultAuthScheme() : "NONE");
        copy.setRoleArn(source.getRoleArn());
        copy.setIdleClientTimeout(source.getIdleClientTimeout());
        copy.setDebugLogging(source.isDebugLogging());
        copy.setStatus(source.getStatus());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        copy.setVpcId(source.getVpcId());
        copy.setEndpointNetworkType(source.getEndpointNetworkType() != null
                ? source.getEndpointNetworkType() : "IPV4");
        copy.setTargetConnectionNetworkType(source.getTargetConnectionNetworkType() != null
                ? source.getTargetConnectionNetworkType() : "IPV4");
        copy.setVpcSubnetIds(source.getVpcSubnetIds());
        copy.setVpcSecurityGroupIds(source.getVpcSecurityGroupIds());
        copy.setVpcEndpointId(source.getVpcEndpointId());
        copy.setVpcEndpointSubnetId(source.getVpcEndpointSubnetId());
        copy.setVpcEndpointAddress(source.getVpcEndpointAddress());
        copy.setAuth(source.getAuth().stream().map(this::copyDbProxyAuth).toList());
        copy.setTags(source.getTags());
        return copy;
    }

    private DbProxyAuth copyDbProxyAuth(DbProxyAuth source) {
        DbProxyAuth copy = new DbProxyAuth(
                source.getAuthScheme(), source.getSecretArn(), source.getIamAuth(),
                source.getClientPasswordAuthType(), source.getDescription());
        copy.setUserName(source.getUserName());
        return copy;
    }

    private boolean sameDbProxyState(DbProxy left, DbProxy right) {
        return left.isRequireTls() == right.isRequireTls()
                && left.isIamAuth() == right.isIamAuth()
                && left.getIdleClientTimeout() == right.getIdleClientTimeout()
                && left.isDebugLogging() == right.isDebugLogging()
                && Objects.equals(normalizeDefaultAuthScheme(left.getDefaultAuthScheme()),
                        normalizeDefaultAuthScheme(right.getDefaultAuthScheme()))
                && Objects.equals(left.getRoleArn(), right.getRoleArn())
                && Objects.equals(left.getVpcSecurityGroupIds(), right.getVpcSecurityGroupIds())
                && sameDbProxyAuth(left.getAuth(), right.getAuth())
                && Objects.equals(left.getTags(), right.getTags());
    }

    private boolean sameDbProxyAuth(List<DbProxyAuth> left, List<DbProxyAuth> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int index = 0; index < left.size(); index++) {
            DbProxyAuth a = left.get(index);
            DbProxyAuth b = right.get(index);
            if (!Objects.equals(a.getAuthScheme(), b.getAuthScheme())
                    || !Objects.equals(a.getSecretArn(), b.getSecretArn())
                    || !Objects.equals(a.getIamAuth(), b.getIamAuth())
                    || !Objects.equals(a.getClientPasswordAuthType(), b.getClientPasswordAuthType())
                    || !Objects.equals(a.getDescription(), b.getDescription())
                    || !Objects.equals(a.getUserName(), b.getUserName())) {
                return false;
            }
        }
        return true;
    }

    private void startDbProxyRelay(DbProxy proxy, DbProxyTarget target) {
        rejectRelayIamUnsupported(proxy);
        String accountId = accountIdFromArn(proxy.getDbProxyArn());
        String proxyRegion = regionResolver.regionOf(proxy.getDbProxyArn());
        if (!"TRACKED_CLUSTER".equals(target.getType())
                && !"RDS_INSTANCE".equals(target.getType())) {
            throw new AwsException("InvalidDBProxyStateFault",
                    "Unsupported persisted DB proxy target type " + target.getType() + ".", 400);
        }
        boolean clusterTarget = "TRACKED_CLUSTER".equals(target.getType());
        DatabaseEngine engine;
        String backendRuntimeId;
        String backendHost;
        int backendPort;
        String masterUser;
        String masterPassword;
        String dbName;
        if (clusterTarget) {
            DbCluster cluster = findClusterForScope(
                    accountId, proxyRegion, target.getRdsResourceId());
            if (cluster == null) {
                throw new AwsException("DBClusterNotFoundFault",
                        "DB cluster " + target.getRdsResourceId() + " not found.", 404);
            }
            validateProxyTargetScope(cluster.getDbClusterArn(), accountId, proxyRegion,
                    "DB cluster", target.getRdsResourceId());
            engine = cluster.getEngine();
            backendRuntimeId = cluster.getDbClusterArn();
            backendHost = cluster.getContainerHost();
            backendPort = cluster.getContainerPort();
            masterUser = cluster.getMasterUsername();
            masterPassword = cluster.getMasterPassword();
            dbName = cluster.getDatabaseName();
        } else {
            DbInstance instance = findInstanceForScope(
                    accountId, proxyRegion, target.getRdsResourceId());
            if (instance == null) {
                throw new AwsException("DBInstanceNotFoundFault",
                        "DB instance " + target.getRdsResourceId() + " not found.", 404);
            }
            validateProxyTargetScope(instance.getDbInstanceArn(), accountId, proxyRegion,
                    "DB instance", target.getRdsResourceId());
            engine = instance.getEngine();
            backendRuntimeId = instanceBackendIdentity(instance).runtimeId();
            backendHost = instance.getContainerHost();
            backendPort = instance.getContainerPort();
            masterUser = instance.getMasterUsername();
            masterPassword = instance.getMasterPassword();
            dbName = instance.getDbName();
        }
        if (backendHost == null || backendPort <= 0) {
            throw new AwsException("InvalidDBProxyStateFault",
                    "Target backend for proxy " + proxy.getDbProxyName() + " is not available.", 400);
        }
        validateTargetEngineFamily(proxy, engine, clusterTarget);
        String effectiveMasterUser = masterUser != null ? masterUser : "root";
        String targetId = target.getRdsResourceId();
        proxyManager.startProxy(dbProxyRelayKey(proxy), backendRuntimeId, engine, proxy.isIamAuth(), proxy.getProxyPort(),
                backendHost, backendPort, proxy.getEndpointHost(), effectiveMasterUser, masterPassword, dbName,
                (user, password) -> clusterTarget
                        ? validateDbClusterPasswordForScope(
                                accountId, proxyRegion, targetId, user, password)
                        : validateDbPasswordForScope(
                                accountId, proxyRegion, targetId, user, password),
                proxyBinding(engine, proxy.getEndpointHost(), proxyPublishedPort(proxy),
                        proxyRegion, accountId, proxy.getDbProxyResourceId()),
                RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY);
    }

    private DbProxyTargetGroup copyProxyTargetGroup(DbProxyTargetGroup source) {
        DbProxyTargetGroup copy = new DbProxyTargetGroup();
        copy.setDbProxyName(source.getDbProxyName());
        copy.setTargetGroupName(source.getTargetGroupName());
        copy.setTargetGroupArn(source.getTargetGroupArn());
        copy.setStatus(source.getStatus());
        copy.setDefaultTargetGroup(source.isDefaultTargetGroup());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        copy.setMaxConnectionsPercent(source.getMaxConnectionsPercent());
        copy.setMaxIdleConnectionsPercent(source.getMaxIdleConnectionsPercent());
        copy.setConnectionBorrowTimeout(source.getConnectionBorrowTimeout());
        copy.setInitQuery(source.getInitQuery());
        copy.setSessionPinningFilters(source.getSessionPinningFilters());
        copy.setTargets(source.getTargets());
        copy.setTags(source.getTags());
        return copy;
    }

    private String randomResourceSuffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 17);
    }

    /** The preferred listener port, used when no other proxy has reserved it. */
    private int defaultPortForEngineFamily(String engineFamily) {
        if (engineFamily == null) {
            return 5432;
        }
        return switch (engineFamily.toUpperCase()) {
            case "MYSQL" -> 3306;
            case "SQLSERVER" -> 1433;
            default -> 5432;   // POSTGRESQL
        };
    }

    private void refreshManagedMasterUserSecret(DbInstance instance, String region) {
        synchronized (instance) {
            try {
                refreshManagedMasterUserSecret(instance.getMasterUserSecretArn(), instance.getEndpoint(),
                        connectablePort(instance), accountIdFromArn(instance.getDbInstanceArn()), region);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Failed to refresh managed secret endpoint for RDS instance {0}",
                        instance.getDbInstanceIdentifier());
            }
        }
    }

    private void refreshManagedMasterUserSecret(DbCluster cluster, String region) {
        synchronized (cluster) {
            try {
                refreshManagedMasterUserSecret(cluster.getMasterUserSecretArn(), cluster.getEndpoint(),
                        connectablePort(cluster), accountIdFromArn(cluster.getDbClusterArn()), region);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Failed to refresh managed secret endpoint for RDS cluster {0}",
                        cluster.getDbClusterIdentifier());
            }
        }
    }

    private void refreshManagedMasterUserSecret(String secretArn, DbEndpoint endpoint, int port,
                                                String accountId, String region) {
        if (secretArn == null || secretsManagerService == null) {
            return;
        }
        RequestScopes.runAs(accountId, region, () -> {
            String current = secretsManagerService.getSecretValue(secretArn, null, null, region).getSecretString();
            try {
                Map<String, Object> fields = JSON.readValue(current, new TypeReference<Map<String, Object>>() {});
                if (Objects.equals(fields.get("host"), endpoint.address())
                        && fields.get("port") instanceof Number number && number.intValue() == port) {
                    return;
                }
                fields.put("host", endpoint.address());
                fields.put("port", port);
                secretsManagerService.putSecretValue(secretArn, JSON.writeValueAsString(fields),
                        null, null, region, null);
            } catch (JacksonException e) {
                throw new IllegalStateException("Unable to update managed RDS secret endpoint");
            }
        });
    }

    private void restoreClusters(Map<Integer, String> persistedPortOwners) {
        for (DbCluster cluster : allClusters()) {
            if (cluster.getStatus() == DbInstanceStatus.DELETING) {
                continue;
            }
            if (cluster.getStatus() == DbInstanceStatus.STOPPED) {
                try {
                    // A stopped cluster stays stopped across an emulator restart; StartDBCluster
                    // brings its container back. Its endpoint keeps its port when that port is free.
                    int port = claimRestoredProxyPort(
                            persistedPortOwners, cluster.getDbClusterArn(), cluster.getProxyPort());
                    // endpoints-in-vpc may have changed across the restart, which moves the names in or out.
                    if (port != cluster.getProxyPort() || clusterInVpc(cluster) || namedInVpc(cluster)) {
                        cluster.setProxyPort(port);
                        setClusterEndpoints(cluster, port);
                        putClusterForScope(accountIdFromArn(cluster.getDbClusterArn()),
                                regionResolver.regionOf(cluster.getDbClusterArn()), cluster.getDbClusterIdentifier(),
                                cluster);
                    } else if (cluster.getEndpoint() != null
                            && cluster.getEndpoint().port() != reportedPort(port, cluster.getRequestedPort())) {
                        // advertise-requested-port changed across the restart: report the port it names now, at the
                        // address clients know.
                        DbEndpoint endpoint = new DbEndpoint(cluster.getEndpoint().address(),
                                reportedPort(port, cluster.getRequestedPort()));
                        cluster.setEndpoint(endpoint);
                        cluster.setReaderEndpoint(endpoint);
                        putClusterForScope(accountIdFromArn(cluster.getDbClusterArn()),
                                regionResolver.regionOf(cluster.getDbClusterArn()), cluster.getDbClusterIdentifier(),
                                cluster);
                    }
                    refreshManagedMasterUserSecret(cluster, regionResolver.regionOf(cluster.getDbClusterArn()));
                    routeClusterNames(cluster);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Failed to restore stopped RDS cluster {0}", cluster.getDbClusterIdentifier());
                }
                continue;
            }
            String accountId = accountIdFromArn(cluster.getDbClusterArn());
            String clusterRegion = regionResolver.regionOf(cluster.getDbClusterArn());
            String storageResourceId = resolvedClusterStorageResourceId(cluster);
            String dockerVolumeName = resolvedClusterDockerVolumeName(cluster);
            cluster.setContainerStorageResourceId(storageResourceId);
            cluster.setDockerVolumeName(dockerVolumeName);
            String persistedContainerId = cluster.getContainerId();
            RdsContainerHandle restoredHandle = null;
            int proxyPort = 0;
            boolean portReserved = false;
            try {
                proxyPort = claimRestoredProxyPort(
                        persistedPortOwners, cluster.getDbClusterArn(), cluster.getProxyPort());
                portReserved = true;
                cluster.setProxyPort(proxyPort);
                if (config.services().rds().mock()) {
                    DbEndpoint mockEndpoint = advertised(new DbEndpoint("localhost", proxyPort), cluster.getRequestedPort());
                    cluster.setEndpoint(mockEndpoint);
                    cluster.setReaderEndpoint(mockEndpoint);
                    refreshManagedMasterUserSecret(cluster, clusterRegion);
                    cluster.setStatus(DbInstanceStatus.AVAILABLE);
                    putClusterForScope(accountId, clusterRegion,
                            cluster.getDbClusterIdentifier(), cluster);
                    continue;
                }
                setClusterEndpoints(cluster, proxyPort);
                refreshManagedMasterUserSecret(cluster, clusterRegion);
                // Known whatever comes of the backend, so the names resolve to the instances once they are served.
                routeClusterNames(cluster);
                String image = imageForEngine(cluster.getEngine(), cluster.getEngineVersion());
                restoredHandle = containerManager.tryStart(
                        cluster.getDbClusterArn(), cluster.getDbClusterIdentifier(),
                        storageResourceId, dockerVolumeName, cluster.getEngine(), image,
                        cluster.getMasterUsername(), cluster.getMasterPassword(), cluster.getDatabaseName(),
                        clusterEngineParameters(cluster));
                cluster.setContainerId(restoredHandle != null ? restoredHandle.getContainerId() : null);
                cluster.setContainerHost(restoredHandle != null ? restoredHandle.getHost() : null);
                cluster.setContainerPort(restoredHandle != null ? restoredHandle.getPort() : 0);

                // With no reachable daemon the record survives the restart without a container;
                // the container is retried the next time something needs the live database.
                if (restoredHandle != null) {
                    cluster.setBackendNeverStarted(false);
                    String effectiveMasterUser = cluster.getMasterUsername() != null
                            ? cluster.getMasterUsername() : "root";
                    proxyManager.startProxy(rdsResourceRelayKey(
                                    cluster.getDbClusterArn(), cluster.getDbClusterIdentifier()),
                            cluster.getDbClusterArn(), cluster.getEngine(),
                            cluster.isIamDatabaseAuthenticationEnabled(), proxyPort,
                            restoredHandle.getHost(), restoredHandle.getPort(), cluster.getEndpoint().address(),
                            effectiveMasterUser, cluster.getMasterPassword(), cluster.getDatabaseName(),
                            (user, pw) -> validateDbClusterPasswordForScope(
                                    accountId, clusterRegion,
                                    cluster.getDbClusterIdentifier(), user, pw),
                            proxyBinding(cluster.getEngine(), cluster.getEndpoint().address(), cluster.getEndpoint().port(),
                                    clusterRegion, accountId, cluster.getDbClusterResourceId()));
                }
                cluster.setStatus(DbInstanceStatus.AVAILABLE);
                putClusterForScope(accountId, clusterRegion,
                        cluster.getDbClusterIdentifier(), cluster);
                applyAutoPause(cluster);
            } catch (Exception e) {
                if (!config.services().rds().mock()) {
                    try {
                        proxyManager.stopProxy(rdsResourceRelayKey(
                                cluster.getDbClusterArn(), cluster.getDbClusterIdentifier()));
                    } catch (RuntimeException stopFailure) {
                        e.addSuppressed(stopFailure);
                    }
                }
                RdsContainerHandle cleanupHandle = restoredHandle != null
                        ? restoredHandle
                        : containerManager.getActiveHandle(cluster.getDbClusterArn());
                boolean containerCleaned = stopRestoredContainer(cleanupHandle, e, "cluster",
                        cluster.getDbClusterIdentifier());
                // A reserved port stays with the cluster, so a retry or the next boot reclaims
                // the same endpoint instead of handing it to another database.
                if (!portReserved) {
                    cluster.setProxyPort(0);
                    cluster.setEndpoint(null);
                    cluster.setReaderEndpoint(null);
                }
                cluster.setStatus(portReserved ? DbInstanceStatus.AVAILABLE : DbInstanceStatus.FAILED);
                String retainedContainerId = !containerCleaned && cleanupHandle != null
                        ? cleanupHandle.getContainerId()
                        : restoredHandle == null ? persistedContainerId : null;
                cluster.setContainerId(retainedContainerId);
                cluster.setContainerHost(null);
                cluster.setContainerPort(0);
                try {
                    putClusterForScope(accountId, clusterRegion,
                            cluster.getDbClusterIdentifier(), cluster);
                } catch (RuntimeException persistFailure) {
                    e.addSuppressed(persistFailure);
                }
                LOG.warnv(e, "Failed to restore RDS cluster {0}", cluster.getDbClusterIdentifier());
            }
        }
    }

    private void finishDeferredInstanceDelete(DbInstance instance, String region) {
        Boolean deleteBackups = instance.getDeleteAutomatedBackupsAfterStart();
        if (deleteBackups != null) {
            try {
                deleteDbInstance(instance.getDbInstanceIdentifier(), region, deleteBackups);
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Could not finish deleting DB instance {0}", instance.getDbInstanceArn());
            }
        }
    }

    private void restoreInstances(Map<Integer, String> persistedPortOwners) {
        for (DbInstance instance : allInstances()) {
            if (instance.getStatus() == DbInstanceStatus.DELETING) {
                if (instance.getDeleteAutomatedBackupsAfterStart() != null) {
                    String region = regionResolver.regionOf(instance.getDbInstanceArn());
                    RequestScopes.runAs(accountIdFromArn(instance.getDbInstanceArn()), region,
                            () -> finishDeferredInstanceDelete(instance, region));
                }
                continue;
            }
            boolean previouslyUnready = instance.getStatus() == DbInstanceStatus.CREATING
                    || instance.getStatus() == DbInstanceStatus.FAILED;
            boolean wasInVpc = RdsEndpointAddresses.inVpc(instance);
            placeRestoredEndpoint(instance);
            boolean inVpc = RdsEndpointAddresses.inVpc(instance);
            if (instance.getStatus() == DbInstanceStatus.STOPPED) {
                try {
                    // Stays stopped across a restart; StartDBInstance brings the container back.
                    int port = claimRestoredProxyPort(
                            persistedPortOwners, instance.getDbInstanceArn(), instance.getProxyPort());
                    if (port != instance.getProxyPort() || inVpc || wasInVpc) {
                        instance.setProxyPort(port);
                        instance.setEndpoint(instanceEndpoint(instance, port));
                        putInstanceForScope(accountIdFromArn(instance.getDbInstanceArn()),
                                regionResolver.regionOf(instance.getDbInstanceArn()), instance.getDbInstanceIdentifier(),
                                instance);
                    } else if (instance.getEndpoint() != null
                            && instance.getEndpoint().port() != reportedPort(port, instance.getRequestedPort())) {
                        // advertise-requested-port changed across the restart: report the port it names now, at the
                        // address clients know.
                        instance.setEndpoint(new DbEndpoint(instance.getEndpoint().address(),
                                reportedPort(port, instance.getRequestedPort())));
                        putInstanceForScope(accountIdFromArn(instance.getDbInstanceArn()),
                                regionResolver.regionOf(instance.getDbInstanceArn()), instance.getDbInstanceIdentifier(),
                                instance);
                    }
                    refreshManagedMasterUserSecret(instance, regionResolver.regionOf(instance.getDbInstanceArn()));
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Failed to restore stopped RDS instance {0}", instance.getDbInstanceIdentifier());
                }
                continue;
            }
            String accountId = accountIdFromArn(instance.getDbInstanceArn());
            String instanceRegion = regionResolver.regionOf(instance.getDbInstanceArn());
            String clusterId = instance.getDbClusterIdentifier();
            if (clusterId != null && !clusterId.isBlank()) {
                DbCluster owningCluster = findClusterForScope(accountId, instanceRegion, clusterId);
                if (owningCluster != null) {
                    instance.setContainerStorageResourceId(
                            resolvedClusterStorageResourceId(owningCluster));
                    instance.setDockerVolumeName(resolvedClusterDockerVolumeName(owningCluster));
                }
            } else {
                instance.setContainerStorageResourceId(
                        resolvedInstanceStorageResourceId(instance));
                instance.setDockerVolumeName(resolvedInstanceDockerVolumeName(instance));
            }
            String persistedContainerId = instance.getContainerId();
            RdsContainerHandle restoredHandle = null;
            int proxyPort = 0;
            boolean portReserved = false;
            try {
                proxyPort = claimRestoredProxyPort(
                        persistedPortOwners, instance.getDbInstanceArn(), instance.getProxyPort());
                portReserved = true;
                instance.setProxyPort(proxyPort);
                if (config.services().rds().mock()) {
                    instance.setEndpoint(advertised(new DbEndpoint("localhost", proxyPort), instance.getRequestedPort()));
                    refreshManagedMasterUserSecret(instance, instanceRegion);
                    instance.setStatus(DbInstanceStatus.AVAILABLE);
                    putInstanceForScope(accountId, instanceRegion,
                            instance.getDbInstanceIdentifier(), instance);
                    continue;
                }
                instance.setEndpoint(instanceEndpoint(instance, proxyPort));
                refreshManagedMasterUserSecret(instance, instanceRegion);
                String backendHost;
                int backendPort;
                if (clusterId != null && !clusterId.isBlank()) {
                    DbCluster cluster = findClusterForScope(
                            accountId,
                            instanceRegion, clusterId);
                    if (cluster == null) {
                        throw new AwsException("DBClusterNotFoundFault",
                                "DB cluster " + clusterId + " not found.", 404);
                    }
                    backendHost = cluster.getContainerHost();
                    backendPort = cluster.getContainerPort();
                    // A cluster restored 'available' without a container had no reachable daemon;
                    // its members share that state and are retried together with it.
                    if (!hasBackend(backendHost, backendPort)
                            && cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
                        throw new AwsException("InvalidDBClusterStateFault",
                                "DB cluster " + clusterId + " runtime is not available.", 400);
                    }
                    instance.setContainerId(cluster.getContainerId());
                    instance.setContainerHost(cluster.getContainerHost());
                    instance.setContainerPort(cluster.getContainerPort());
                } else {
                    restoredHandle = startInstanceContainer(instance);
                    backendHost = restoredHandle != null ? restoredHandle.getHost() : null;
                    backendPort = restoredHandle != null ? restoredHandle.getPort() : 0;
                    instance.setContainerId(restoredHandle != null ? restoredHandle.getContainerId() : null);
                    instance.setContainerHost(backendHost);
                    instance.setContainerPort(backendPort);
                }

                if (hasBackend(backendHost, backendPort)) {
                    String effectiveMasterUser = instance.getMasterUsername() != null
                            ? instance.getMasterUsername() : "root";
                    InstanceBackendIdentity backendIdentity = instanceBackendIdentity(instance);
                    proxyManager.startProxy(rdsResourceRelayKey(
                                    instance.getDbInstanceArn(), instance.getDbInstanceIdentifier()),
                            backendIdentity.runtimeId(), instance.getEngine(),
                            instance.isIamDatabaseAuthenticationEnabled(), proxyPort,
                            backendHost, backendPort, instance.getEndpoint().address(),
                            effectiveMasterUser, instance.getMasterPassword(), instance.getDbName(),
                            (user, pw) -> validateDbPasswordForScope(
                                    accountId, instanceRegion,
                                    instance.getDbInstanceIdentifier(), user, pw),
                            proxyBinding(instance.getEngine(), instance.getEndpoint().address(),
                                    instance.getEndpoint().port(), instanceRegion, accountId,
                                    backendIdentity.dbUserResourceId()));
                    serveInVpc(instance);
                }
                instance.setStatus(DbInstanceStatus.AVAILABLE);
                putInstanceForScope(accountId, instanceRegion,
                        instance.getDbInstanceIdentifier(), instance);
            } catch (Exception e) {
                if (!config.services().rds().mock()) {
                    try {
                        proxyManager.stopProxy(rdsResourceRelayKey(
                                instance.getDbInstanceArn(), instance.getDbInstanceIdentifier()));
                    } catch (RuntimeException stopFailure) {
                        e.addSuppressed(stopFailure);
                    }
                    try {
                        stopServingInVpc(instance);
                    } catch (RuntimeException stopFailure) {
                        e.addSuppressed(stopFailure);
                    }
                }
                RdsContainerHandle cleanupHandle = restoredHandle != null
                        ? restoredHandle
                        : containerManager.getActiveHandle(instance.getDbInstanceArn());
                boolean containerCleaned = stopRestoredContainer(cleanupHandle, e, "instance",
                        instance.getDbInstanceIdentifier());
                // A reserved port stays with the instance, so a retry or the next boot reclaims
                // the same endpoint instead of handing it to another database.
                if (!portReserved) {
                    instance.setProxyPort(0);
                    instance.setEndpoint(null);
                }
                instance.setStatus(portReserved && !previouslyUnready ? DbInstanceStatus.AVAILABLE : DbInstanceStatus.FAILED);
                String retainedContainerId = !containerCleaned && cleanupHandle != null
                        ? cleanupHandle.getContainerId()
                        : restoredHandle == null ? persistedContainerId : null;
                instance.setContainerId(retainedContainerId);
                instance.setContainerHost(null);
                instance.setContainerPort(0);
                try {
                    putInstanceForScope(accountId, instanceRegion,
                            instance.getDbInstanceIdentifier(), instance);
                } catch (RuntimeException persistFailure) {
                    e.addSuppressed(persistFailure);
                }
                LOG.warnv(e, "Failed to restore RDS instance {0}", instance.getDbInstanceIdentifier());
            }
        }
    }

    private boolean stopRestoredContainer(
            RdsContainerHandle handle, Exception restoreFailure,
            String resourceType, String resourceId) {
        if (handle == null) {
            return true;
        }
        try {
            containerManager.stop(handle);
            return true;
        } catch (RuntimeException | Error cleanupFailure) {
            restoreFailure.addSuppressed(cleanupFailure);
            LOG.errorv(cleanupFailure,
                    "Failed to clean up container after restoring RDS {0} {1}",
                    resourceType, resourceId);
            return false;
        }
    }

    /** Re-arms each persisted DB proxy's relay after a restart (clusters/instances restored first). */
    private void restoreProxies(Map<Integer, String> persistedPortOwners) {
        for (DbProxy proxy : allProxies()) {
            if (proxy.getDefaultAuthScheme() == null || proxy.getDefaultAuthScheme().isBlank()) {
                proxy.setDefaultAuthScheme("NONE");
            }
            if (proxy.getEndpointNetworkType() == null
                    || proxy.getEndpointNetworkType().isBlank()) {
                proxy.setEndpointNetworkType("IPV4");
            }
            if (proxy.getTargetConnectionNetworkType() == null
                    || proxy.getTargetConnectionNetworkType().isBlank()) {
                proxy.setTargetConnectionNetworkType("IPV4");
            }
            if (proxy.getCreatedAt() == null && proxy.getUpdatedAt() != null) {
                proxy.setCreatedAt(proxy.getUpdatedAt());
            }
            if (proxy.getUpdatedAt() == null && proxy.getCreatedAt() != null) {
                proxy.setUpdatedAt(proxy.getCreatedAt());
            }
            String proxyAccountId = accountIdFromArn(proxy.getDbProxyArn());
            if (proxy.getVpcId() == null && proxy.getVpcSubnetIds().size() >= 2
                    && Objects.equals(proxyAccountId, defaultAccountId())) {
                try {
                    proxy.setVpcId(resolveDbProxyVpc(
                            proxy.getVpcSubnetIds(), regionResolver.regionOf(proxy.getDbProxyArn())));
                } catch (AwsException migrationFailure) {
                    LOG.warnv(migrationFailure,
                            "Could not derive VPC for persisted RDS proxy {0}; preserving existing state",
                            proxy.getDbProxyName());
                }
            }
            boolean portReserved = false;
            try {
                int proxyPort = claimRestoredProxyPort(
                        persistedPortOwners, proxy.getDbProxyArn(), proxy.getProxyPort());
                portReserved = true;
                proxy.setProxyPort(proxyPort);
                if (config.services().rds().mock()) {
                    proxy.setEndpointHost("localhost");
                    placeRestoredProxy(proxy);
                    proxy.setStatus("available");
                    persistRestoredProxy(proxy);
                    ensureRestoredDefaultTargetGroup(proxy);
                    continue;
                }
                proxy.setEndpointHost(dbProxyEndpointHost());
                placeRestoredProxy(proxy);
                persistRestoredProxy(proxy);
                DbProxyTargetGroup targetGroup = ensureRestoredDefaultTargetGroup(proxy);
                if (targetGroup.getTargets().isEmpty()) {
                    proxy.setStatus("available");
                    persistRestoredProxy(proxy);
                    continue;   // no target registered yet; nothing to relay to
                }
                startDbProxyRelay(proxy, targetGroup.getTargets().get(0));
                proxy.setStatus("available");
                persistRestoredProxy(proxy);
            } catch (Exception e) {
                if (!config.services().rds().mock()) {
                    try {
                        proxyManager.stopProxy(dbProxyRelayKey(proxy));
                    } catch (RuntimeException stopFailure) {
                        e.addSuppressed(stopFailure);
                    }
                }
                if (!portReserved) {
                    proxy.setProxyPort(0);
                    proxy.setEndpointHost(null);
                }
                proxy.setStatus("insufficient-resource-limits");
                try {
                    persistRestoredProxy(proxy);
                } catch (RuntimeException persistFailure) {
                    e.addSuppressed(persistFailure);
                }
                LOG.warnv(e, "Failed to restore RDS proxy {0}", proxy.getDbProxyName());
            }
        }
    }

    /**
     * Puts a restored proxy's endpoints in its VPC, or takes them out, as {@code endpoints-in-vpc} now says: the
     * setting may have changed across the restart. Those in it are served again at the addresses they had; one whose
     * relay cannot be served keeps its name, with no address.
     */
    private void placeRestoredProxy(DbProxy proxy) {
        if (endpointAddresses == null) {
            return;
        }
        String accountId = accountIdFromArn(proxy.getDbProxyArn());
        String region = regionResolver.regionOf(proxy.getDbProxyArn());
        // In the proxy's account, which a restart reads outside any request.
        List<DbProxyEndpoint> endpoints = RequestScopes.callAs(accountId, region,
                () -> proxyEndpointsOf(region, proxy.getDbProxyName()));
        if (!endpointsInVpc()) {
            if (!proxyInVpc(proxy) && endpoints.stream().noneMatch(this::proxyEndpointInVpc)) {
                return;
            }
            // Out of the VPC whatever Docker says: a relay it keeps stays tracked until it is removed.
            discardProxyRelays(proxy, endpoints);
            proxy.setVpcEndpointId(null);
            proxy.setVpcEndpointSubnetId(null);
            proxy.setVpcEndpointAddress(null);
            for (DbProxyEndpoint endpoint : endpoints) {
                endpoint.setVpcEndpointId(null);
                endpoint.setVpcEndpointSubnetId(null);
                endpoint.setVpcEndpointAddress(null);
            }
            persistRestoredProxyEndpoints(accountId, region, endpoints);
            return;
        }
        if (proxyInVpc(proxy)) {
            proxy.setEndpointHost(AwsEndpoints.rdsProxyHost(proxy.getDbProxyName(), accountId, region));
        } else if (!assignProxyEndpoint(proxy)) {
            return;
        }
        try {
            serveProxyInVpc(proxy);
        } catch (RuntimeException e) {
            LOG.warnv(e, "DB proxy {0} is known by its name with no address until its relay can be served",
                    proxy.getDbProxyName());
        }
        for (DbProxyEndpoint endpoint : endpoints) {
            if (!proxyEndpointInVpc(endpoint)) {
                assignProxyEndpoint(proxy, endpoint);
            }
            try {
                serveProxyInVpc(proxy, endpoint);
            } catch (RuntimeException e) {
                LOG.warnv(e, "DB proxy endpoint {0} is known by its name with no address until its relay can be "
                        + "served", endpoint.getDbProxyEndpointName());
            }
        }
        persistRestoredProxyEndpoints(accountId, region, endpoints);
    }

    private void persistRestoredProxyEndpoints(String accountId, String region, List<DbProxyEndpoint> endpoints) {
        RequestScopes.runAs(accountId, region, () -> endpoints.forEach(endpoint -> proxyEndpoints.put(
                proxyEndpointKey(region, endpoint.getDbProxyEndpointName()), endpoint)));
    }

    private void persistRestoredProxy(DbProxy proxy) {
        String accountId = AwsArnUtils.accountOrDefault(proxy.getDbProxyArn(), defaultAccountId());
        String proxyKey = dbProxyKey(regionResolver.regionOf(proxy.getDbProxyArn()), proxy.getDbProxyName());
        if (proxies instanceof AccountAwareStorageBackend<DbProxy> aware) {
            Optional<DbProxy> canonical = aware.getForAccount(accountId, proxyKey);
            if (canonical.isPresent() && !sameProxyScope(canonical.get(), proxy)) {
                throw new IllegalStateException(
                        "Refusing to overwrite corrupt canonical RDS proxy "
                                + proxy.getDbProxyName());
            }
            aware.getForAccountMigratingLegacyKeys(
                    accountId, proxyKey, List.of(proxy.getDbProxyName()),
                    candidate -> sameProxyScope(candidate, proxy));
            aware.putForAccount(accountId, proxyKey, proxy);
        } else {
            Optional<DbProxy> canonical = proxies.get(proxyKey);
            if (canonical.isPresent() && !sameProxyScope(canonical.get(), proxy)) {
                throw new IllegalStateException(
                        "Refusing to overwrite corrupt canonical RDS proxy "
                                + proxy.getDbProxyName());
            }
            Optional<DbProxy> legacy = proxies.get(proxy.getDbProxyName());
            proxies.put(proxyKey, proxy);
            if (legacy.filter(candidate -> sameProxyScope(candidate, proxy)).isPresent()) {
                proxies.delete(proxy.getDbProxyName());
            }
        }
    }

    private boolean sameProxyScope(DbProxy left, DbProxy right) {
        if (left == null || right == null
                || !Objects.equals(left.getDbProxyName(), right.getDbProxyName())
                || !Objects.equals(left.getDbProxyArn(), right.getDbProxyArn())) {
            return false;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(left.getDbProxyArn());
            return proxyBelongsTo(left, arn.accountId(), arn.region())
                    && proxyBelongsTo(right, arn.accountId(), arn.region());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private DbProxyTargetGroup ensureRestoredDefaultTargetGroup(DbProxy proxy) {
        String defaultAccountId = defaultAccountId();
        String accountId = AwsArnUtils.accountOrDefault(proxy.getDbProxyArn(), defaultAccountId);
        String region = regionResolver.regionOf(proxy.getDbProxyArn());
        String proxyKey = dbProxyKey(region, proxy.getDbProxyName());
        Predicate<DbProxyTargetGroup> legacyOwner = candidate ->
                targetGroupCanMigrateToProxy(candidate, proxy);
        DbProxyTargetGroup targetGroup;
        if (proxyTargetGroups instanceof AccountAwareStorageBackend<DbProxyTargetGroup> aware) {
            Optional<DbProxyTargetGroup> canonical = aware.getForAccount(accountId, proxyKey);
            if (canonical.isPresent() && canonical.filter(legacyOwner).isEmpty()) {
                throw new IllegalStateException(
                        "Refusing to overwrite corrupt canonical target group for RDS proxy "
                                + proxy.getDbProxyName());
            }
            targetGroup = canonical.orElse(null);
            if (canonical.isEmpty()) {
                targetGroup = aware.getForAccountMigratingLegacyKeys(
                                accountId, proxyKey, List.of(proxy.getDbProxyName()), legacyOwner)
                        .filter(legacyOwner)
                        .orElse(null);
            }
        } else {
            Optional<DbProxyTargetGroup> canonical = proxyTargetGroups.get(proxyKey);
            if (canonical.isPresent() && canonical.filter(legacyOwner).isEmpty()) {
                throw new IllegalStateException(
                        "Refusing to overwrite corrupt canonical target group for RDS proxy "
                                + proxy.getDbProxyName());
            }
            targetGroup = canonical.orElseGet(() -> proxyTargetGroups
                    .get(proxy.getDbProxyName()).filter(legacyOwner).orElse(null));
        }
        if (targetGroup != null) {
            Instant generation = proxy.getCreatedAt() != null
                    ? proxy.getCreatedAt()
                    : targetGroup.getCreatedAt() != null
                    ? targetGroup.getCreatedAt()
                    : Instant.now();
            proxy.setCreatedAt(generation);
            if (proxy.getUpdatedAt() == null) {
                proxy.setUpdatedAt(generation);
            }
            targetGroup.setDbProxyName(proxy.getDbProxyName());
            targetGroup.setTargetGroupName("default");
            targetGroup.setDefaultTargetGroup(true);
            targetGroup.setCreatedAt(generation);
            if (targetGroup.getUpdatedAt() == null) {
                targetGroup.setUpdatedAt(generation);
            }
            persistRestoredProxy(proxy);
            persistRestoredTargetGroup(accountId, proxyKey, proxy.getDbProxyName(), targetGroup);
            return targetGroup;
        }

        Instant now = proxy.getCreatedAt() != null ? proxy.getCreatedAt() : Instant.now();
        proxy.setCreatedAt(now);
        if (proxy.getUpdatedAt() == null) {
            proxy.setUpdatedAt(now);
        }
        persistRestoredProxy(proxy);
        targetGroup = new DbProxyTargetGroup();
        targetGroup.setDbProxyName(proxy.getDbProxyName());
        targetGroup.setTargetGroupName("default");
        targetGroup.setTargetGroupArn(regionResolver.buildArn("rds", region,
                accountId, "target-group:prx-tg-" + randomResourceSuffix()));
        targetGroup.setDefaultTargetGroup(true);
        targetGroup.setCreatedAt(now);
        targetGroup.setUpdatedAt(now);
        persistRestoredTargetGroup(accountId, proxyKey, proxy.getDbProxyName(), targetGroup);
        return targetGroup;
    }

    private boolean targetGroupCanMigrateToProxy(
            DbProxyTargetGroup targetGroup, DbProxy proxy) {
        if (targetGroup == null || proxy == null
                || !Objects.equals(proxy.getDbProxyName(), targetGroup.getDbProxyName())
                || (targetGroup.getTargetGroupName() != null
                && !targetGroup.getTargetGroupName().isBlank()
                && !"default".equals(targetGroup.getTargetGroupName()))) {
            return false;
        }
        try {
            AwsArnUtils.Arn proxyArn = AwsArnUtils.parse(proxy.getDbProxyArn());
            if (!proxyBelongsTo(proxy, proxyArn.accountId(), proxyArn.region())
                    || !targetGroupBelongsTo(
                    targetGroup, proxyArn.accountId(), proxyArn.region())) {
                return false;
            }
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (proxy.getCreatedAt() != null && targetGroup.getCreatedAt() == null) {
            return false;
        }
        return proxy.getCreatedAt() == null
                || Objects.equals(proxy.getCreatedAt(), targetGroup.getCreatedAt());
    }

    private void persistRestoredTargetGroup(
            String accountId, String proxyKey, String legacyKey, DbProxyTargetGroup targetGroup) {
        if (proxyTargetGroups instanceof AccountAwareStorageBackend<DbProxyTargetGroup> aware) {
            Optional<DbProxyTargetGroup> canonical = aware.getForAccount(accountId, proxyKey);
            if (canonical.isPresent()
                    && !sameTargetGroupScope(canonical.get(), targetGroup)) {
                throw new IllegalStateException(
                        "Refusing to overwrite corrupt canonical RDS proxy target group "
                                + targetGroup.getDbProxyName());
            }
            aware.getForAccountMigratingLegacyKeys(
                    accountId, proxyKey, List.of(legacyKey),
                    candidate -> sameTargetGroupScope(candidate, targetGroup));
            aware.putForAccount(accountId, proxyKey, targetGroup);
        } else {
            Optional<DbProxyTargetGroup> canonical = proxyTargetGroups.get(proxyKey);
            if (canonical.isPresent()
                    && !sameTargetGroupScope(canonical.get(), targetGroup)) {
                throw new IllegalStateException(
                        "Refusing to overwrite corrupt canonical RDS proxy target group "
                                + targetGroup.getDbProxyName());
            }
            Optional<DbProxyTargetGroup> legacy = proxyTargetGroups.get(legacyKey);
            proxyTargetGroups.put(proxyKey, targetGroup);
            if (legacy.filter(candidate -> sameTargetGroupScope(candidate, targetGroup)).isPresent()) {
                proxyTargetGroups.delete(legacyKey);
            }
        }
    }

    private boolean targetGroupMatchesProxy(DbProxyTargetGroup targetGroup, DbProxy proxy) {
        if (proxy == null || targetGroup == null
                || !Objects.equals(proxy.getDbProxyName(), targetGroup.getDbProxyName())
                || !"default".equals(targetGroup.getTargetGroupName())
                || !targetGroup.isDefaultTargetGroup()
                || proxy.getCreatedAt() == null
                || !Objects.equals(proxy.getCreatedAt(), targetGroup.getCreatedAt())) {
            return false;
        }
        try {
            AwsArnUtils.Arn proxyArn = AwsArnUtils.parse(proxy.getDbProxyArn());
            return proxyBelongsTo(proxy, proxyArn.accountId(), proxyArn.region())
                    && targetGroupBelongsTo(
                    targetGroup, proxyArn.accountId(), proxyArn.region());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean sameTargetGroupScope(
            DbProxyTargetGroup left, DbProxyTargetGroup right) {
        if (left == null || right == null
                || !Objects.equals(left.getDbProxyName(), right.getDbProxyName())
                || !Objects.equals(left.getTargetGroupArn(), right.getTargetGroupArn())) {
            return false;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(left.getTargetGroupArn());
            return targetGroupBelongsTo(left, arn.accountId(), arn.region())
                    && targetGroupBelongsTo(right, arn.accountId(), arn.region());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private DbCluster getClusterForRestore(DbProxy proxy, String clusterId) {
        DbCluster cluster = findClusterForScope(
                accountIdFromArn(proxy.getDbProxyArn()),
                regionResolver.regionOf(proxy.getDbProxyArn()), clusterId);
        if (cluster == null) {
            throw new AwsException("DBClusterNotFoundFault",
                    "DB cluster " + clusterId + " not found.", 404);
        }
        return cluster;
    }

    private DbInstance getInstanceForRestore(DbProxy proxy, String instanceId) {
        DbInstance instance = findInstanceForScope(
                accountIdFromArn(proxy.getDbProxyArn()),
                regionResolver.regionOf(proxy.getDbProxyArn()), instanceId);
        if (instance == null) {
            throw new AwsException("DBInstanceNotFoundFault",
                    "DB instance " + instanceId + " not found.", 404);
        }
        return instance;
    }

    private DbCluster findClusterForScope(
            String accountId, String region, String clusterId) {
        String effectiveAccountId = accountId != null ? accountId : currentAccountId();
        String effectiveRegion = effectiveRegion(region);
        String key = dbResourceKey(effectiveRegion, clusterId);
        Predicate<DbCluster> owner = cluster -> hasRdsResourceIdentity(
                cluster.getDbClusterArn(), effectiveAccountId, effectiveRegion,
                "cluster", clusterId);
        if (clusters instanceof AccountAwareStorageBackend<DbCluster> aware) {
            // The store already serializes legacy migration, independently of container starts.
            return aware.getForAccountMigratingLegacyKeys(
                            effectiveAccountId, key, List.of(clusterId), owner)
                    .filter(owner)
                    .orElse(null);
        }

        synchronized (this) {
            Optional<DbCluster> canonical = clusters.get(key).filter(owner);
            if (canonical.isPresent()) {
                clusters.get(clusterId).filter(owner).ifPresent(ignored -> clusters.delete(clusterId));
                return canonical.get();
            }
            Optional<DbCluster> legacy = clusters.get(clusterId).filter(owner);
            if (legacy.isPresent()) {
                clusters.put(key, legacy.get());
                clusters.delete(clusterId);
            }
            return legacy.orElse(null);
        }
    }

    private DbInstance findInstanceForScope(
            String accountId, String region, String instanceId) {
        String effectiveAccountId = accountId != null ? accountId : currentAccountId();
        String effectiveRegion = effectiveRegion(region);
        String key = dbResourceKey(effectiveRegion, instanceId);
        Predicate<DbInstance> owner = instance -> hasRdsResourceIdentity(
                instance.getDbInstanceArn(), effectiveAccountId, effectiveRegion,
                "db", instanceId);
        if (instances instanceof AccountAwareStorageBackend<DbInstance> aware) {
            // The store already serializes legacy migration, independently of container starts.
            return aware.getForAccountMigratingLegacyKeys(
                            effectiveAccountId, key, List.of(instanceId), owner)
                    .filter(owner)
                    .orElse(null);
        }

        synchronized (this) {
            Optional<DbInstance> canonical = instances.get(key).filter(owner);
            if (canonical.isPresent()) {
                instances.get(instanceId).filter(owner).ifPresent(ignored -> instances.delete(instanceId));
                return canonical.get();
            }
            Optional<DbInstance> legacy = instances.get(instanceId).filter(owner);
            if (legacy.isPresent()) {
                instances.put(key, legacy.get());
                instances.delete(instanceId);
            }
            return legacy.orElse(null);
        }
    }

    private void putClusterForScope(
            String accountId, String region, String clusterId, DbCluster cluster) {
        String key = dbResourceKey(region, clusterId);
        if (clusters instanceof AccountAwareStorageBackend<DbCluster> aware) {
            aware.putForAccount(accountId, key, cluster);
        } else {
            clusters.put(key, cluster);
        }
    }

    private void deleteClusterForScope(String accountId, String region, String clusterId) {
        String key = dbResourceKey(region, clusterId);
        if (clusters instanceof AccountAwareStorageBackend<DbCluster> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            clusters.delete(key);
        }
    }

    private void putInstanceForScope(
            String accountId, String region, String instanceId, DbInstance instance) {
        String key = dbResourceKey(region, instanceId);
        if (instances instanceof AccountAwareStorageBackend<DbInstance> aware) {
            aware.putForAccount(accountId, key, instance);
        } else {
            instances.put(key, instance);
        }
    }

    private void deleteInstanceForScope(String accountId, String region, String instanceId) {
        String key = dbResourceKey(region, instanceId);
        if (instances instanceof AccountAwareStorageBackend<DbInstance> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            instances.delete(key);
        }
    }

    private synchronized DbSnapshot findSnapshotForScope(String accountId, String region, String snapshotId) {
        String effectiveAccountId = accountId != null ? accountId : currentAccountId();
        String effectiveRegion = effectiveRegion(region);
        String key = dbResourceKey(effectiveRegion, snapshotId);
        Predicate<DbSnapshot> owner = snapshot -> hasRdsResourceIdentity(
                snapshot.getDbSnapshotArn(), effectiveAccountId, effectiveRegion, "snapshot", snapshotId);
        if (snapshots instanceof AccountAwareStorageBackend<DbSnapshot> aware) {
            return aware.getForAccountMigratingLegacyKeys(
                            effectiveAccountId, key, List.of(snapshotId), owner)
                    .filter(owner)
                    .orElse(null);
        }

        Optional<DbSnapshot> canonical = snapshots.get(key).filter(owner);
        if (canonical.isPresent()) {
            snapshots.get(snapshotId).filter(owner).ifPresent(ignored -> snapshots.delete(snapshotId));
            return canonical.get();
        }
        Optional<DbSnapshot> legacy = snapshots.get(snapshotId).filter(owner);
        if (legacy.isPresent()) {
            snapshots.put(key, legacy.get());
            snapshots.delete(snapshotId);
        }
        return legacy.orElse(null);
    }

    private void putSnapshotForScope(String accountId, String region, String snapshotId, DbSnapshot snapshot) {
        String key = dbResourceKey(region, snapshotId);
        if (snapshots instanceof AccountAwareStorageBackend<DbSnapshot> aware) {
            aware.putForAccount(accountId, key, snapshot);
        } else {
            snapshots.put(key, snapshot);
        }
    }

    private void deleteSnapshotForScope(String accountId, String region, String snapshotId) {
        String key = dbResourceKey(region, snapshotId);
        if (snapshots instanceof AccountAwareStorageBackend<DbSnapshot> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            snapshots.delete(key);
        }
    }

    /**
     * The group named {@code groupName}. A group an older build stored under a mixed-case name is
     * renamed to lower case the first time it is looked up, so it keeps working.
     */
    private synchronized DbSubnetGroup findSubnetGroupForScope(
            String accountId, String region, String requestedName) {
        String groupName = subnetGroupName(requestedName);
        DbSubnetGroup found = findExactSubnetGroupForScope(accountId, region, groupName);
        if (found != null || groupName == null) {
            return found;
        }
        String effectiveRegion = effectiveRegion(region);
        for (DbSubnetGroup group : legacySubnetGroups(accountId, effectiveRegion, groupName)) {
            String oldName = group.getDbSubnetGroupName();
            String oldArn = group.getDbSubnetGroupArn();
            // Build a detached record: the stored one stays untouched until the replacement is
            // written, so a failure below leaves it findable under its legacy key for a retry.
            DbSubnetGroup migrated = new DbSubnetGroup(groupName, group.getDescription(), group.getVpcId(),
                    group.getSubnetIds(), group.getSubnetAvailabilityZones());
            migrated.setSubnetGroupStatus(group.getSubnetGroupStatus());
            migrated.setTags(group.getTags());
            migrated.setDbSubnetGroupArn(regionResolver.buildArn("rds", effectiveRegion, accountId, "subgrp:" + groupName));
            // Tags first, in one step the tagging service locks: a failure there leaves the legacy
            // record in place, and a retry finds nothing left to move.
            moveTags(effectiveRegion, oldArn, migrated.getDbSubnetGroupArn());
            putSubnetGroupForScope(accountId, effectiveRegion, groupName, migrated);
            dropLegacySubnetGroupKeys(accountId, effectiveRegion, group);
            return migrated;
        }
        return null;
    }

    /**
     * Stored groups whose name is {@code groupName} in another case, owned by this account and region. Every
     * group is created in lower case now, so once a scan finds none, the account has none until a reset.
     */
    private List<DbSubnetGroup> legacySubnetGroups(String accountId, String region, String groupName) {
        if (subnetGroupsWithoutLegacyNames.contains(accountId)) {
            return List.of();
        }
        List<DbSubnetGroup> stored = new ArrayList<>();
        if (subnetGroups instanceof AccountAwareStorageBackend<DbSubnetGroup> aware) {
            stored.addAll(aware.scanForAccount(accountId, k -> true));
            // Keys from before accounts were prefixed; the list reads these too.
            stored.addAll(aware.scanUnscopedLegacy(g -> g != null && g.getDbSubnetGroupName() != null));
        } else {
            stored.addAll(subnetGroups.scan(k -> true));
        }
        if (stored.stream().allMatch(g -> g.getDbSubnetGroupName() == null
                || g.getDbSubnetGroupName().equals(subnetGroupName(g.getDbSubnetGroupName())))) {
            subnetGroupsWithoutLegacyNames.add(accountId);
            return List.of();
        }
        return stored.stream()
                .filter(g -> g.getDbSubnetGroupName() != null
                        && !g.getDbSubnetGroupName().equals(groupName)
                        && g.getDbSubnetGroupName().equalsIgnoreCase(groupName)
                        && hasRdsResourceIdentity(g.getDbSubnetGroupArn(), accountId, region,
                        "subgrp", g.getDbSubnetGroupName()))
                .toList();
    }

    /** Removes {@code legacy} from every key an older build could have stored it under. */
    private void dropLegacySubnetGroupKeys(String accountId, String region, DbSubnetGroup legacy) {
        String oldName = legacy.getDbSubnetGroupName();
        String oldKey = dbResourceKey(region, oldName);
        List<String> rawKeys = subnetGroups instanceof AccountAwareStorageBackend
                ? List.of(AccountAwareStorageBackend.rawKey(accountId, oldKey),
                AccountAwareStorageBackend.rawKey(accountId, oldName), oldKey, oldName)
                : List.of(oldKey, oldName);
        for (String rawKey : rawKeys) {
            // Only the key that holds this very record: another group may share a spelling.
            List<DbSubnetGroup> held = subnetGroups instanceof AccountAwareStorageBackend<DbSubnetGroup> aware
                    ? aware.scanRaw(rawKey::equals)
                    : subnetGroups.get(rawKey).map(List::of).orElse(List.of());
            if (held.stream().anyMatch(g -> Objects.equals(g.getDbSubnetGroupArn(), legacy.getDbSubnetGroupArn()))) {
                if (subnetGroups instanceof AccountAwareStorageBackend<DbSubnetGroup> aware) {
                    aware.deleteRaw(rawKey);
                } else {
                    subnetGroups.delete(rawKey);
                }
            }
        }
    }

    /** Tags applied through the tagging API live under the ARN, so a renamed group's follow its new one. */
    private void moveTags(String region, String oldArn, String newArn) {
        if (taggingService != null) {
            taggingService.moveResourceTags(oldArn, newArn, region);
        }
    }

    private DbSubnetGroup findExactSubnetGroupForScope(
            String accountId, String region, String groupName) {
        String effectiveRegion = effectiveRegion(region);
        String key = dbResourceKey(effectiveRegion, groupName);
        Predicate<DbSubnetGroup> owner = group ->
                Objects.equals(groupName, group.getDbSubnetGroupName())
                        && hasRdsResourceIdentity(
                        group.getDbSubnetGroupArn(), accountId, effectiveRegion,
                        "subgrp", groupName);
        if (subnetGroups instanceof AccountAwareStorageBackend<DbSubnetGroup> aware) {
            return aware.getForAccountMigratingLegacyKeys(
                            accountId, key, List.of(groupName), owner)
                    .filter(owner)
                    .orElse(null);
        }

        Optional<DbSubnetGroup> canonicalValue = subnetGroups.get(key);
        Optional<DbSubnetGroup> canonical = canonicalValue.filter(owner);
        if (canonical.isPresent()) {
            subnetGroups.get(groupName).filter(owner)
                    .ifPresent(ignored -> subnetGroups.delete(groupName));
            return canonical.get();
        }
        if (canonicalValue.isPresent()) {
            return null;
        }
        Optional<DbSubnetGroup> legacy = subnetGroups.get(groupName).filter(owner);
        if (legacy.isPresent()) {
            subnetGroups.put(key, legacy.get());
            subnetGroups.delete(groupName);
        }
        return legacy.orElse(null);
    }

    /** The overrides of a standalone instance's DB parameter group, which its engine runs with. */
    private Map<String, String> instanceEngineParameters(DbInstance instance) {
        return instanceEngineParameters(accountIdFromArn(instance.getDbInstanceArn()),
                regionResolver.regionOf(instance.getDbInstanceArn()), instance.getParameterGroupName());
    }

    /**
     * The overrides a DB parameter group sets, read in the account and region of the resource
     * that uses it. A managed default group has none, and neither has a missing group.
     */
    private Map<String, String> instanceEngineParameters(
            String accountId, String region, String groupName) {
        if (groupName == null || groupName.isBlank()) {
            return Map.of();
        }
        String effectiveRegion = effectiveRegion(region);
        DbParameterGroup group;
        if (parameterGroups instanceof AccountAwareStorageBackend<DbParameterGroup> aware) {
            group = aware.getForAccountMigratingLegacyKeys(
                    accountId, dbResourceKey(effectiveRegion, groupName), List.of(groupName),
                    candidate -> Objects.equals(groupName, candidate.getDbParameterGroupName())
                            && parameterGroupBelongsToRegion(candidate, effectiveRegion),
                    Objects.equals(accountId, defaultAccountId())).orElse(null);
        } else {
            group = findParameterGroupForRegion(groupName, effectiveRegion);
        }
        return group == null || group.getParameters() == null
                ? Map.of() : new HashMap<>(group.getParameters());
    }

    /**
     * The overrides a cluster's engine runs with: those of its DB cluster parameter group, with
     * those of its writer's DB parameter group on top, as an instance-level value such as
     * {@code max_connections} overrides the cluster's on AWS.
     */
    private Map<String, String> clusterEngineParameters(DbCluster cluster) {
        String writerId = cluster.resolveWriterIdentifier();
        DbInstance writer = writerId == null ? null : findInstanceForScope(
                accountIdFromArn(cluster.getDbClusterArn()),
                effectiveRegion(regionResolver.regionOf(cluster.getDbClusterArn())), writerId);
        return clusterEngineParameters(cluster, writer == null ? null : writer.getParameterGroupName());
    }

    private Map<String, String> clusterEngineParameters(
            DbCluster cluster, String writerParameterGroupName) {
        String accountId = accountIdFromArn(cluster.getDbClusterArn());
        String region = regionResolver.regionOf(cluster.getDbClusterArn());
        Map<String, String> parameters = new HashMap<>(
                clusterEngineParameters(accountId, region, cluster.getParameterGroupName()));
        parameters.putAll(instanceEngineParameters(accountId, region, writerParameterGroupName));
        return parameters;
    }

    /**
     * The overrides a DB cluster parameter group sets, read in the account and region of the
     * cluster that uses it. A managed default group has none, and neither has a missing group.
     */
    private Map<String, String> clusterEngineParameters(
            String accountId, String region, String groupName) {
        if (groupName == null || groupName.isBlank()) {
            return Map.of();
        }
        String effectiveRegion = effectiveRegion(region);
        DbClusterParameterGroup group;
        if (clusterParameterGroups
                instanceof AccountAwareStorageBackend<DbClusterParameterGroup> aware) {
            group = aware.getForAccountMigratingLegacyKeys(
                    accountId, dbResourceKey(effectiveRegion, groupName), List.of(groupName),
                    candidate -> Objects.equals(groupName, candidate.getDbClusterParameterGroupName())
                            && clusterParameterGroupBelongsToRegion(candidate, effectiveRegion),
                    Objects.equals(accountId, defaultAccountId())).orElse(null);
        } else {
            group = findClusterParameterGroupForRegion(groupName, effectiveRegion);
        }
        return group == null || group.getParameters() == null
                ? Map.of() : new HashMap<>(group.getParameters());
    }

    private synchronized DbParameterGroup findParameterGroupForRegion(
            String groupName, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        String key = dbResourceKey(effectiveRegion, groupName);
        Predicate<DbParameterGroup> owner = group ->
                Objects.equals(groupName, group.getDbParameterGroupName())
                        && parameterGroupBelongsToRegion(group, effectiveRegion);
        Optional<DbParameterGroup> resolved;
        if (parameterGroups instanceof AccountAwareStorageBackend<DbParameterGroup> aware) {
            resolved = aware.getForAccountMigratingLegacyKeys(
                    accountId, key, List.of(groupName), owner,
                    Objects.equals(accountId, defaultAccountId()));
        } else {
            Optional<DbParameterGroup> canonicalValue = parameterGroups.get(key);
            Optional<DbParameterGroup> canonical = canonicalValue.filter(owner);
            if (canonical.isPresent()) {
                parameterGroups.get(groupName).filter(owner)
                        .ifPresent(ignored -> parameterGroups.delete(groupName));
                resolved = canonical;
            } else if (canonicalValue.isPresent()) {
                resolved = Optional.empty();
            } else {
                Optional<DbParameterGroup> legacy = parameterGroups.get(groupName).filter(owner);
                if (legacy.isPresent()) {
                    parameterGroups.put(key, legacy.get());
                    parameterGroups.delete(groupName);
                }
                resolved = legacy;
            }
        }
        resolved.ifPresent(group -> {
            // A group persisted before either field existed reads back without them. The ARN is
            // what a caller tags by, so a group that never gets one cannot be tagged at all.
            boolean regionMissing = group.getRegion() == null || group.getRegion().isBlank();
            boolean arnMissing = group.getDbParameterGroupArn() == null
                    || group.getDbParameterGroupArn().isBlank();
            if (regionMissing || arnMissing) {
                if (regionMissing) {
                    group.setRegion(effectiveRegion);
                }
                if (arnMissing) {
                    group.setDbParameterGroupArn(
                            regionResolver.buildArn("rds", group.getRegion(), "pg:" + groupName));
                }
                putParameterGroupForRegion(groupName, effectiveRegion, group);
            }
        });
        return resolved.orElse(null);
    }

    private boolean parameterGroupBelongsToRegion(
            DbParameterGroup group, String region) {
        if (group == null) {
            return false;
        }
        String storedRegion = group.getRegion();
        return storedRegion == null || storedRegion.isBlank()
                ? Objects.equals(regionResolver.getDefaultRegion(), region)
                : Objects.equals(storedRegion, region);
    }

    private void putParameterGroupForRegion(
            String groupName, String region, DbParameterGroup group) {
        String key = dbResourceKey(region, groupName);
        if (parameterGroups instanceof AccountAwareStorageBackend<DbParameterGroup> aware) {
            aware.putForAccount(currentAccountId(), key, group);
        } else {
            parameterGroups.put(key, group);
        }
    }

    private void deleteParameterGroupForRegion(String groupName, String region) {
        String key = dbResourceKey(region, groupName);
        if (parameterGroups instanceof AccountAwareStorageBackend<DbParameterGroup> aware) {
            aware.deleteForAccount(currentAccountId(), key);
        } else {
            parameterGroups.delete(key);
        }
    }

    private synchronized DbClusterParameterGroup findClusterParameterGroupForRegion(
            String groupName, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        String key = dbResourceKey(effectiveRegion, groupName);
        Predicate<DbClusterParameterGroup> owner = group ->
                Objects.equals(groupName, group.getDbClusterParameterGroupName())
                        && clusterParameterGroupBelongsToRegion(group, effectiveRegion);
        Optional<DbClusterParameterGroup> resolved;
        if (clusterParameterGroups
                instanceof AccountAwareStorageBackend<DbClusterParameterGroup> aware) {
            resolved = aware.getForAccountMigratingLegacyKeys(
                    accountId, key, List.of(groupName), owner,
                    Objects.equals(accountId, defaultAccountId()));
        } else {
            Optional<DbClusterParameterGroup> canonicalValue =
                    clusterParameterGroups.get(key);
            Optional<DbClusterParameterGroup> canonical = canonicalValue.filter(owner);
            if (canonical.isPresent()) {
                clusterParameterGroups.get(groupName).filter(owner)
                        .ifPresent(ignored -> clusterParameterGroups.delete(groupName));
                resolved = canonical;
            } else if (canonicalValue.isPresent()) {
                resolved = Optional.empty();
            } else {
                Optional<DbClusterParameterGroup> legacy =
                        clusterParameterGroups.get(groupName).filter(owner);
                if (legacy.isPresent()) {
                    clusterParameterGroups.put(key, legacy.get());
                    clusterParameterGroups.delete(groupName);
                }
                resolved = legacy;
            }
        }
        resolved.ifPresent(group -> {
            boolean regionMissing = group.getRegion() == null || group.getRegion().isBlank();
            boolean arnMissing = group.getDbClusterParameterGroupArn() == null
                    || group.getDbClusterParameterGroupArn().isBlank();
            if (regionMissing || arnMissing) {
                if (regionMissing) {
                    group.setRegion(effectiveRegion);
                }
                if (arnMissing) {
                    group.setDbClusterParameterGroupArn(regionResolver.buildArn(
                            "rds", group.getRegion(), "cluster-pg:" + groupName));
                }
                putClusterParameterGroupForRegion(groupName, effectiveRegion, group);
            }
        });
        return resolved.orElse(null);
    }

    private boolean clusterParameterGroupBelongsToRegion(
            DbClusterParameterGroup group, String region) {
        if (group == null) {
            return false;
        }
        String storedRegion = group.getRegion();
        return storedRegion == null || storedRegion.isBlank()
                ? Objects.equals(regionResolver.getDefaultRegion(), region)
                : Objects.equals(storedRegion, region);
    }

    private void putClusterParameterGroupForRegion(
            String groupName, String region, DbClusterParameterGroup group) {
        String key = dbResourceKey(region, groupName);
        if (clusterParameterGroups
                instanceof AccountAwareStorageBackend<DbClusterParameterGroup> aware) {
            aware.putForAccount(currentAccountId(), key, group);
        } else {
            clusterParameterGroups.put(key, group);
        }
    }

    private void deleteClusterParameterGroupForRegion(String groupName, String region) {
        String key = dbResourceKey(region, groupName);
        if (clusterParameterGroups
                instanceof AccountAwareStorageBackend<DbClusterParameterGroup> aware) {
            aware.deleteForAccount(currentAccountId(), key);
        } else {
            clusterParameterGroups.delete(key);
        }
    }

    private synchronized OptionGroup findOptionGroupForRegion(String groupName, String region) {
        String effectiveRegion = effectiveRegion(region);
        String accountId = currentAccountId();
        String key = dbResourceKey(effectiveRegion, groupName);
        Predicate<OptionGroup> owner = group ->
                Objects.equals(groupName, group.getOptionGroupName())
                        && optionGroupBelongsToRegion(group, effectiveRegion);
        Optional<OptionGroup> resolved;
        if (optionGroups instanceof AccountAwareStorageBackend<OptionGroup> aware) {
            resolved = aware.getForAccountMigratingLegacyKeys(
                    accountId, key, List.of(groupName), owner,
                    Objects.equals(accountId, defaultAccountId()));
        } else {
            Optional<OptionGroup> canonicalValue = optionGroups.get(key);
            Optional<OptionGroup> canonical = canonicalValue.filter(owner);
            if (canonical.isPresent()) {
                optionGroups.get(groupName).filter(owner)
                        .ifPresent(ignored -> optionGroups.delete(groupName));
                resolved = canonical;
            } else if (canonicalValue.isPresent()) {
                resolved = Optional.empty();
            } else {
                Optional<OptionGroup> legacy = optionGroups.get(groupName).filter(owner);
                if (legacy.isPresent()) {
                    optionGroups.put(key, legacy.get());
                    optionGroups.delete(groupName);
                }
                resolved = legacy;
            }
        }
        resolved.ifPresent(group -> {
            if (group.getRegion() == null || group.getRegion().isBlank()) {
                group.setRegion(effectiveRegion);
                putOptionGroupForRegion(groupName, effectiveRegion, group);
            }
        });
        return resolved.orElse(null);
    }

    private boolean optionGroupBelongsToRegion(OptionGroup group, String region) {
        if (group == null) {
            return false;
        }
        String storedRegion = group.getRegion();
        return storedRegion == null || storedRegion.isBlank()
                ? Objects.equals(regionResolver.getDefaultRegion(), region)
                : Objects.equals(storedRegion, region);
    }

    private void putOptionGroupForRegion(String groupName, String region, OptionGroup group) {
        String key = dbResourceKey(region, groupName);
        if (optionGroups instanceof AccountAwareStorageBackend<OptionGroup> aware) {
            aware.putForAccount(currentAccountId(), key, group);
        } else {
            optionGroups.put(key, group);
        }
    }

    private void deleteOptionGroupForRegion(String groupName, String region) {
        String key = dbResourceKey(region, groupName);
        if (optionGroups instanceof AccountAwareStorageBackend<OptionGroup> aware) {
            aware.deleteForAccount(currentAccountId(), key);
        } else {
            optionGroups.delete(key);
        }
    }

    private void putSubnetGroupForScope(
            String accountId, String region, String groupName, DbSubnetGroup group) {
        String key = dbResourceKey(region, groupName);
        if (subnetGroups instanceof AccountAwareStorageBackend<DbSubnetGroup> aware) {
            aware.putForAccount(accountId, key, group);
        } else {
            subnetGroups.put(key, group);
        }
    }

    private void deleteSubnetGroupForScope(
            String accountId, String region, String groupName) {
        String key = dbResourceKey(region, groupName);
        if (subnetGroups instanceof AccountAwareStorageBackend<DbSubnetGroup> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            subnetGroups.delete(key);
        }
    }

    private String dbResourceKey(String region, String resourceId) {
        return effectiveRegion(region) + "::" + resourceId;
    }

    private <T> boolean scopedKeyExists(
            StorageBackend<String, T> storage, String accountId, String key) {
        if (storage instanceof AccountAwareStorageBackend<T> aware) {
            return aware.getForAccount(accountId, key).isPresent();
        }
        return storage.get(key).isPresent();
    }

    private boolean hasRdsResourceIdentity(
            String arn, String accountId, String region,
            String resourceType, String resourceId) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            return regionResolver.partitionForRegion(region).equals(parsed.partition())
                    && "rds".equals(parsed.service())
                    && Objects.equals(accountId, parsed.accountId())
                    && Objects.equals(region, parsed.region())
                    && Objects.equals(resourceType + ":" + resourceId, parsed.resource());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private String accountIdFromArn(String arn) {
        return AwsArnUtils.accountOrDefault(arn, defaultAccountId());
    }

    private String defaultAccountId() {
        String configured = config.defaultAccountId();
        return configured == null || configured.isBlank() ? regionResolver.getAccountId() : configured;
    }

    private String dbProxyRelayKey(DbProxy proxy) {
        String identity = proxy.getDbProxyArn();
        if (identity == null || identity.isBlank()) {
            identity = proxy.getDbProxyName();
        }
        return "db-proxy:" + identity;
    }

    private String rdsResourceRelayKey(String resourceArn, String resourceId) {
        String identity = resourceArn;
        if (identity == null || identity.isBlank()) {
            identity = currentAccountId() + ":" + resourceId;
        }
        return RDS_RESOURCE_RELAY_PREFIX + identity;
    }

    private boolean relayForcesSsl(String relayKey) {
        if (!relayKey.startsWith(RDS_RESOURCE_RELAY_PREFIX)) {
            return false;
        }
        String arn = relayKey.substring(RDS_RESOURCE_RELAY_PREFIX.length());
        return AwsArnUtils.resourceIfArnFor(arn, "rds")
                .map(resource -> relayEngineParameters(arn, resource))
                .map(parameters -> "1".equals(parameters.get("rds.force_ssl")))
                .orElse(false);
    }

    private Map<String, String> relayEngineParameters(String arn, String resource) {
        String accountId = accountIdFromArn(arn);
        String region = effectiveRegion(regionResolver.regionOf(arn));
        DbCluster cluster;
        if (resource.startsWith("cluster:")) {
            cluster = findClusterForScope(accountId, region, resource.substring("cluster:".length()));
        } else {
            DbInstance instance = findInstanceByArnOrNull(accountId, region, arn);
            if (instance == null) {
                return Map.of();
            }
            if (instance.getDbClusterIdentifier() == null) {
                return instanceEngineParameters(instance);
            }
            cluster = findClusterForScope(accountId, region, instance.getDbClusterIdentifier());
        }
        return cluster == null ? Map.of()
                : clusterEngineParameters(accountId, region, cluster.getParameterGroupName());
    }

    private Collection<DbCluster> allClusters() {
        Collection<DbCluster> stored = clusters instanceof AccountAwareStorageBackend<DbCluster> aware
                ? aware.scanAllAccounts() : clusters.scan(k -> true);
        Map<String, DbCluster> unique = new LinkedHashMap<>();
        for (DbCluster cluster : stored) {
            try {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(cluster.getDbClusterArn());
                if (!"rds".equals(arn.service())
                        || !Objects.equals("cluster:" + cluster.getDbClusterIdentifier(), arn.resource())) {
                    continue;
                }
                DbCluster canonical = findClusterForScope(
                        arn.accountId(), arn.region(), cluster.getDbClusterIdentifier());
                if (canonical != null) {
                    unique.put(canonical.getDbClusterArn(), canonical);
                }
            } catch (IllegalArgumentException e) {
                LOG.warnv("Skipping persisted RDS cluster with invalid ARN: {0}",
                        cluster.getDbClusterIdentifier());
            }
        }
        return unique.values();
    }

    /**
     * Reads current settings from RDS storage on every poll, including the first poll after startup.
     * For an Aurora backend shared by multiple members, only the current writer represents the backend.
     */
    public List<PostgresTelemetryTarget> postgresTelemetryTargets() {
        List<PostgresTelemetryTarget> targets = new ArrayList<>();
        for (DbInstance instance : allInstances()) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(instance.getDbInstanceArn());
            DbCluster cluster = telemetryCluster(instance, arn.accountId(), arn.region());
            PostgresTelemetryTarget target = postgresTelemetryTarget(instance, cluster, arn.accountId(), arn.region());
            if (target != null) {
                targets.add(target);
            }
        }
        return targets;
    }

    /**
     * Drops an in-flight sample if its target changed. Use the instance or cluster publication monitor
     * shared by settings changes, so history writes do not hold the service-wide monitor.
     */
    public void publishPostgresTelemetrySample(PostgresTelemetryTarget target, Consumer<PostgresTelemetryTarget> publish) {
        DbInstance instance = findInstanceForScope(target.account(), target.region(), target.instanceId());
        if (instance == null) {
            return;
        }
        DbCluster cluster = telemetryCluster(instance, target.account(), target.region());
        synchronized (cluster != null ? cluster : instance) {
            if (instance == findInstanceForScope(target.account(), target.region(), target.instanceId())
                    && cluster == telemetryCluster(instance, target.account(), target.region())
                    && target.equals(postgresTelemetryTarget(instance, cluster, target.account(), target.region()))) {
                publish.accept(target);
            }
        }
    }

    private DbCluster telemetryCluster(DbInstance instance, String account, String region) {
        String clusterId = instance.getDbClusterIdentifier();
        return isBlank(clusterId) ? null : findClusterForScope(account, region, clusterId);
    }

    private PostgresTelemetryTarget postgresTelemetryTarget(DbInstance instance, DbCluster cluster,
                                                             String account, String region) {
        if (instance.getEngine() != DatabaseEngine.POSTGRES || instance.getStatus() != DbInstanceStatus.AVAILABLE
                || isBlank(instance.getDbiResourceId())) {
            return null;
        }
        if (isBlank(instance.getDbClusterIdentifier())) {
            PerformanceInsightsSettings settings = PerformanceInsightsSettings.forInstance(instance);
            return settings.enabled()
                    ? new PostgresTelemetryTarget(account, region, instance.getDbiResourceId(),
                            instance.getDbInstanceIdentifier(), instance.getDbInstanceArn(),
                            instance.getDbName(), instance.getMasterUsername(), instance.getMasterPassword(), settings,
                            instance.telemetryRevision(), null)
                    : null;
        }
        if (cluster == null || cluster.getStatus() != DbInstanceStatus.AVAILABLE
                || !instance.getDbInstanceIdentifier().equals(cluster.resolveWriterIdentifier())) {
            return null;
        }
        PerformanceInsightsSettings settings = effectiveMemberInsights(instance, cluster);
        return settings.enabled()
                ? new PostgresTelemetryTarget(account, region, instance.getDbiResourceId(),
                        instance.getDbInstanceIdentifier(), cluster.getDbClusterArn(),
                        cluster.getDatabaseName(), cluster.getMasterUsername(), cluster.getMasterPassword(), settings,
                        instance.telemetryRevision(), cluster.telemetryRevision())
                : null;
    }

    public PerformanceInsightsSettings effectivePerformanceInsights(DbInstance instance) {
        if (isClusterMember(instance) && instance.getEngine() == DatabaseEngine.POSTGRES) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(instance.getDbInstanceArn());
            DbCluster cluster = telemetryCluster(instance, arn.accountId(), arn.region());
            if (cluster != null) {
                return effectiveMemberInsights(instance, cluster);
            }
        }
        return PerformanceInsightsSettings.forInstance(instance);
    }

    private static PerformanceInsightsSettings effectiveMemberInsights(DbInstance instance, DbCluster cluster) {
        String mode = Objects.requireNonNullElse(
                cluster.getDatabaseInsightsMode(), DbClusterMonitoringSettings.DATABASE_INSIGHTS_STANDARD);
        // An enabled cluster saved before cluster ownership was tracked is already cluster-managed.
        if (cluster.isPerformanceInsightsManaged() || cluster.isPerformanceInsightsEnabled()) {
            return new PerformanceInsightsSettings(cluster.isPerformanceInsightsEnabled(),
                    Objects.requireNonNullElse(cluster.getPerformanceInsightsRetentionPeriod(), 7), mode);
        }
        return instance == null ? new PerformanceInsightsSettings(false, 7, mode)
                : new PerformanceInsightsSettings(instance.isPerformanceInsightsEnabled(),
                        instance.getPerformanceInsightsRetentionPeriod(), mode);
    }

    public record PerformanceInsightsSettings(boolean enabled, int retentionDays, String mode) {
        public static PerformanceInsightsSettings forInstance(DbInstance instance) {
            String mode = instance.getDatabaseInsightsMode();
            if (mode == null && instance.getEngine() == DatabaseEngine.POSTGRES) {
                mode = DbClusterMonitoringSettings.DATABASE_INSIGHTS_STANDARD;
            }
            return new PerformanceInsightsSettings(
                    instance.isPerformanceInsightsEnabled(), instance.getPerformanceInsightsRetentionPeriod(), mode);
        }
    }

    /** Connection details for an internal telemetry poll. */
    public record PostgresTelemetryTarget(String account, String region, String resourceId, String instanceId,
                                          String runtimeId, String database, String username, String password,
                                          PerformanceInsightsSettings settings, Object instanceRevision,
                                          Object clusterRevision) {
        @Override
        public String toString() {
            return runtimeId;
        }
    }

    private Collection<DbInstance> allInstances() {
        Collection<DbInstance> stored = instances instanceof AccountAwareStorageBackend<DbInstance> aware
                ? aware.scanAllAccounts() : instances.scan(k -> true);
        Map<String, DbInstance> unique = new LinkedHashMap<>();
        for (DbInstance instance : stored) {
            try {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(instance.getDbInstanceArn());
                if (!"rds".equals(arn.service())
                        || !Objects.equals("db:" + instance.getDbInstanceIdentifier(), arn.resource())) {
                    continue;
                }
                DbInstance canonical = findInstanceForScope(
                        arn.accountId(), arn.region(), instance.getDbInstanceIdentifier());
                if (canonical != null) {
                    unique.put(canonical.getDbInstanceArn(), canonical);
                }
            } catch (IllegalArgumentException e) {
                LOG.warnv("Skipping persisted RDS instance with invalid ARN: {0}",
                        instance.getDbInstanceIdentifier());
            }
        }
        return unique.values();
    }

    private Collection<DbProxy> allProxies() {
        boolean accountAware = proxies instanceof AccountAwareStorageBackend<DbProxy>;
        Map<String, DbProxy> stored = new LinkedHashMap<>();
        if (proxies instanceof AccountAwareStorageBackend<DbProxy> aware) {
            stored.putAll(aware.scanAllAccountsWithRawKeys());
        } else {
            for (String rawKey : proxies.keys()) {
                proxies.get(rawKey).ifPresent(proxy -> stored.put(rawKey, proxy));
            }
        }
        List<Map.Entry<String, DbProxy>> candidates = new ArrayList<>(stored.entrySet());
        candidates.sort(Comparator.comparingInt(entry -> {
            try {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(entry.getValue().getDbProxyArn());
                return proxyStorageKeyPriority(
                        entry.getKey(), entry.getValue(), arn, accountAware);
            } catch (IllegalArgumentException e) {
                return Integer.MAX_VALUE;
            }
        }));
        Map<String, DbProxy> unique = new LinkedHashMap<>();
        for (Map.Entry<String, DbProxy> entry : candidates) {
            String rawKey = entry.getKey();
            DbProxy proxy = entry.getValue();
            try {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(proxy.getDbProxyArn());
                if (!validPersistedProxyIdentity(proxy, arn)
                        || !proxyBelongsTo(proxy, arn.accountId(), arn.region())
                        || proxyStorageKeyPriority(rawKey, proxy, arn, accountAware)
                        == Integer.MAX_VALUE) {
                    LOG.warnv("Skipping persisted RDS proxy with invalid ARN identity: {0}",
                            proxy.getDbProxyName());
                    continue;
                }
                String key = dbProxyKey(arn.region(), proxy.getDbProxyName());
                DbProxy canonical = proxies instanceof AccountAwareStorageBackend<DbProxy> aware
                        ? aware.getForAccount(arn.accountId(), key).orElse(proxy)
                        : proxies.get(key).orElse(proxy);
                if (!proxyBelongsTo(canonical, arn.accountId(), arn.region())
                        || !sameProxyScope(canonical, proxy)) {
                    LOG.warnv("Skipping persisted RDS proxy with corrupt canonical state: {0}",
                            proxy.getDbProxyName());
                    continue;
                }
                String identity = arn.accountId() + "/" + arn.region()
                        + "/" + proxy.getDbProxyName();
                unique.putIfAbsent(identity, canonical);
            } catch (IllegalArgumentException e) {
                LOG.warnv("Skipping persisted RDS proxy with malformed ARN: {0}",
                        proxy.getDbProxyName());
            }
        }
        return unique.values();
    }

    private boolean validPersistedProxyIdentity(DbProxy proxy, AwsArnUtils.Arn arn) {
        String name = proxy.getDbProxyName();
        return !arn.accountId().isBlank()
                && !arn.region().isBlank()
                && name != null
                && !name.isBlank()
                && name.length() <= 63
                && DB_PROXY_NAME_PATTERN.matcher(name).matches();
    }

    private int proxyStorageKeyPriority(
            String rawKey, DbProxy proxy, AwsArnUtils.Arn arn, boolean accountAware) {
        if (rawKey == null || proxy.getDbProxyName() == null) {
            return Integer.MAX_VALUE;
        }
        String canonicalKey = dbProxyKey(arn.region(), proxy.getDbProxyName());
        if (!accountAware) {
            if (rawKey.equals(canonicalKey)) {
                return 0;
            }
            return rawKey.equals(proxy.getDbProxyName()) ? 1 : Integer.MAX_VALUE;
        }
        if (rawKey.equals(arn.accountId() + "/" + canonicalKey)) {
            return 0;
        }
        if (rawKey.equals(canonicalKey)) {
            return 1;
        }
        if (rawKey.equals(arn.accountId() + "/" + proxy.getDbProxyName())) {
            return 2;
        }
        return rawKey.equals(proxy.getDbProxyName()) ? 3 : Integer.MAX_VALUE;
    }

    /**
     * Reserves every persisted endpoint port, including a deleting resource's retained listener,
     * before any restore allocates one. When two records persisted the same port, the first one
     * seen keeps it.
     */
    private Map<Integer, String> reservePersistedProxyPorts() {
        Map<Integer, String> owners = new HashMap<>();
        for (DbCluster cluster : allClusters()) {
            reservePersistedProxyPort(owners, cluster.getDbClusterArn(), cluster.getProxyPort());
        }
        for (DbInstance instance : allInstances()) {
            reservePersistedProxyPort(owners, instance.getDbInstanceArn(), instance.getProxyPort());
        }
        for (DbProxy proxy : allProxies()) {
            reservePersistedProxyPort(owners, proxy.getDbProxyArn(), proxy.getProxyPort());
        }
        return owners;
    }

    private void reservePersistedProxyPort(Map<Integer, String> owners, String ownerArn, int port) {
        if (port > 0 && ownerArn != null && !owners.containsKey(port) && reserveOwnedProxyPort(port)) {
            owners.put(port, ownerArn);
        }
    }

    private int claimRestoredProxyPort(Map<Integer, String> owners, String ownerArn, int persistedPort) {
        if (persistedPort > 0 && ownerArn != null && ownerArn.equals(owners.get(persistedPort))) {
            return persistedPort;
        }
        return allocateProxyPort();
    }

    /**
     * {@code preferredPort} when it is free, as a new proxy's engine-default port, otherwise a free port of the range.
     * A port a relay that may still run forwards to is not free, whoever it served.
     */
    private int reserveOrAllocateProxyPort(int preferredPort) {
        if (preferredPort > 0 && reserveAvailableProxyPort(preferredPort)) {
            return preferredPort;
        }
        return allocateProxyPort();
    }

    private PlacementResolution resolvePlacement(String dbSubnetGroupName, String availabilityZone, boolean multiAz) {
        return resolvePlacement(dbSubnetGroupName, availabilityZone, multiAz, regionResolver.getDefaultRegion());
    }

    private PlacementResolution resolvePlacement(String dbSubnetGroupName, String availabilityZone, boolean multiAz,
                                                 String region) {
        String effectiveSubnetGroupName = (dbSubnetGroupName == null || dbSubnetGroupName.isBlank())
                ? "default"
                : subnetGroupName(dbSubnetGroupName);
        DbSubnetGroup group = "default".equals(effectiveSubnetGroupName)
                ? buildDefaultSubnetGroup(region)
                : getDbSubnetGroup(effectiveSubnetGroupName, region);

        Map<String, String> subnetAvailabilityZones = group.getSubnetAvailabilityZones();
        String vpcId = group.getVpcId();

        if (multiAz && availabilityZone != null && !availabilityZone.isBlank()) {
            throw new AwsException("InvalidParameterCombination",
                    "AvailabilityZone cannot be specified when MultiAZ is enabled.", 400);
        }

        String effectiveAvailabilityZone = availabilityZone;
        if (effectiveAvailabilityZone == null || effectiveAvailabilityZone.isBlank()) {
            effectiveAvailabilityZone = subnetAvailabilityZones.values().stream()
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(AvailabilityZones.defaultFor(region, config));
        } else if (!subnetAvailabilityZones.containsValue(effectiveAvailabilityZone)) {
            throw new AwsException("InvalidVPCNetworkStateFault",
                    "Availability Zone " + effectiveAvailabilityZone
                            + " is not valid for DB subnet group " + effectiveSubnetGroupName + ".", 400);
        }

        if (multiAz) {
            long distinctZoneCount = subnetAvailabilityZones.values().stream()
                    .filter(Objects::nonNull)
                    .distinct()
                    .count();
            if (distinctZoneCount < 2) {
                throw new AwsException("DBSubnetGroupDoesNotCoverEnoughAZs",
                        "DB subnet group " + effectiveSubnetGroupName
                                + " does not cover multiple Availability Zones.", 400);
            }
        }

        return new PlacementResolution(
                effectiveSubnetGroupName,
                vpcId,
                effectiveAvailabilityZone,
                multiAz,
                new LinkedHashMap<>(subnetAvailabilityZones));
    }

    private DbSubnetGroup buildDefaultSubnetGroup(String region) {
        List<Subnet> subnets = ec2Service.describeSubnets(region, List.of(),
                Map.of("vpc-id", List.of(ec2Service.resolveDefaultVpcId(region))));
        if (subnets.isEmpty()) {
            throw new AwsException("InvalidVPCNetworkStateFault",
                    "No subnets available for DB subnet group default.", 400);
        }
        return buildSubnetGroup("default", "default subnet group", extractSubnetIds(subnets), region);
    }

    private String resolveDbProxyVpc(List<String> subnetIds, String region) {
        List<Subnet> resolvedSubnets = ec2Service.describeSubnets(region, subnetIds, Map.of());
        Set<String> requestedIds = Set.copyOf(subnetIds);
        Set<String> resolvedIds = resolvedSubnets.stream()
                .map(Subnet::getSubnetId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (!resolvedIds.equals(requestedIds)) {
            throw new AwsException("InvalidSubnet",
                    "One or more VpcSubnetIds do not exist in region " + region + ".", 400);
        }

        Set<String> vpcIds = resolvedSubnets.stream()
                .map(Subnet::getVpcId)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toSet());
        if (vpcIds.size() != 1) {
            throw new AwsException("InvalidSubnet",
                    "VpcSubnetIds must belong to one VPC.", 400);
        }

        long availabilityZones = resolvedSubnets.stream()
                .map(Subnet::getAvailabilityZone)
                .filter(zone -> zone != null && !zone.isBlank())
                .distinct()
                .count();
        if (availabilityZones < 2) {
            throw new AwsException("InvalidSubnet",
                    "VpcSubnetIds must span at least two Availability Zones.", 400);
        }
        return vpcIds.iterator().next();
    }

    private boolean requiresIpv6VpcCidrBlock(String endpointNetworkType, String targetConnectionNetworkType) {
        return "IPV6".equalsIgnoreCase(endpointNetworkType) || "DUAL".equalsIgnoreCase(endpointNetworkType)
                || "IPV6".equalsIgnoreCase(targetConnectionNetworkType);
    }

    private void validateVpcHasIpv6CidrBlock(String vpcId, String region) {
        boolean hasIpv6 = ec2Service.describeVpcs(region, List.of(vpcId), Map.of()).stream()
                .flatMap(vpc -> vpc.getIpv6CidrBlockAssociationSet().stream())
                .anyMatch(assoc -> "associated".equalsIgnoreCase(assoc.getIpv6CidrBlockState()));
        if (!hasIpv6) {
            throw new AwsException("InvalidParameterValue",
                    "EndpointNetworkType/TargetConnectionNetworkType of IPV6 or DUAL requires VPC "
                            + vpcId + " to have an associated IPv6 CIDR block.", 400);
        }
    }

    // AWS requires every selected subnet, not just the VPC, to carry an associated IPv6 CIDR block
    // for an IPV6/DUAL proxy endpoint: https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/rds-proxy-network-prereqs.html
    private void validateSubnetsHaveIpv6CidrBlock(List<String> subnetIds, String region) {
        List<Subnet> subnets = ec2Service.describeSubnets(region, subnetIds, Map.of());
        List<String> missing = subnets.stream()
                .filter(subnet -> subnet.getIpv6CidrBlockAssociationSet().stream()
                        .noneMatch(assoc -> "associated".equalsIgnoreCase(assoc.getIpv6CidrBlockState())))
                .map(Subnet::getSubnetId)
                .toList();
        if (!missing.isEmpty()) {
            throw new AwsException("InvalidParameterValue",
                    "EndpointNetworkType/TargetConnectionNetworkType of IPV6 or DUAL requires every "
                            + "VpcSubnetIds entry to have an associated IPv6 CIDR block; missing on "
                            + missing + ".", 400);
        }
    }

    /** AWS stores DBSubnetGroupName as a lowercase string. */
    public static String subnetGroupName(String name) {
        return name == null ? null : name.toLowerCase(Locale.ROOT);
    }

    private DbSubnetGroup buildSubnetGroup(String name, String description, List<String> subnetIds, String region) {
        List<Subnet> resolvedSubnets = ec2Service.describeSubnets(region, subnetIds, Map.of());
        if (resolvedSubnets.size() != subnetIds.size()) {
            Set<String> found = resolvedSubnets.stream()
                    .map(Subnet::getSubnetId)
                    .collect(Collectors.toSet());
            List<String> missing = subnetIds.stream()
                    .filter(id -> !found.contains(id))
                    .distinct()
                    .toList();
            String detail = missing.isEmpty()
                    ? " do not exist."
                    : " do not exist: " + missing + ".";
            throw new AwsException("InvalidSubnet",
                    "One or more subnets for DB subnet group " + name + detail, 400);
        }

        String vpcId = resolvedSubnets.getFirst().getVpcId();
        boolean sameVpc = resolvedSubnets.stream()
                .map(Subnet::getVpcId)
                .filter(Objects::nonNull)
                .allMatch(vpcId::equals);
        if (!sameVpc) {
            throw new AwsException("InvalidVPCNetworkStateFault",
                    "DB subnet group " + name + " contains subnets in multiple VPCs.", 400);
        }

        Map<String, String> subnetAvailabilityZones = new LinkedHashMap<>();
        for (Subnet subnet : resolvedSubnets) {
            subnetAvailabilityZones.put(subnet.getSubnetId(), subnet.getAvailabilityZone());
        }

        DbSubnetGroup group = new DbSubnetGroup(name, description, vpcId, subnetIds, subnetAvailabilityZones);
        group.setDbSubnetGroupArn(regionResolver.buildArn("rds", region, "subgrp:" + name));
        group.setSubnetGroupStatus("Complete");
        return group;
    }

    private String effectiveRegion(String region) {
        return region == null || region.isBlank() ? regionResolver.getDefaultRegion() : region;
    }

    private static List<String> extractSubnetIds(List<Subnet> subnets) {
        return subnets.stream().map(Subnet::getSubnetId).toList();
    }

    /** Volume name for a newly created resource: always the current {@code floci-aws-} prefix. */
    private String volumeName(String volumeId, String fallbackId) {
        return ContainerStorageHelper.resourceName(config, "rds", volumeId, fallbackId);
    }

    /**
     * Volume name a pre-migration version would have produced, using the frozen legacy prefix.
     *
     * <p>Only for backfilling {@code dockerVolumeName} on records persisted before that field, or
     * before the {@code floci-aws-} migration: their data lives in the legacy-named volume. Never
     * use the live helper for a backfill, which would silently orphan that data under a freshly
     * created volume. This backfill stays in the code indefinitely; it is what makes upgrading
     * across several versions safe.
     */
    private String legacyVolumeName(String volumeId, String fallbackId) {
        return ContainerStorageHelper.legacyResourceName(config, "rds", volumeId, fallbackId);
    }

    /** {@link #newVolumeName} in its pre-migration shape, for the same backfill reason. */
    private String legacyNewVolumeName(String volumeId, String storageResourceId) {
        String qualifiedVolumeId = volumeId == null || volumeId.isBlank()
                ? null : storageResourceId + "-" + volumeId;
        return legacyVolumeName(qualifiedVolumeId, storageResourceId);
    }

    private String newVolumeName(String volumeId, String storageResourceId) {
        String qualifiedVolumeId = volumeId == null || volumeId.isBlank()
                ? null : storageResourceId + "-" + volumeId;
        return volumeName(qualifiedVolumeId, storageResourceId);
    }

    private String resolvedInstanceStorageResourceId(DbInstance instance) {
        return firstNonBlank(
                instance.getContainerStorageResourceId(),
                instance.getDbInstanceIdentifier());
    }

    private String resolvedInstanceDockerVolumeName(DbInstance instance) {
        if (instance.getDockerVolumeName() != null
                && !instance.getDockerVolumeName().isBlank()) {
            return instance.getDockerVolumeName();
        }
        if (instance.getContainerStorageResourceId() != null
                && !instance.getContainerStorageResourceId().isBlank()) {
            return legacyNewVolumeName(
                    instance.getVolumeId(), instance.getContainerStorageResourceId());
        }
        return legacyVolumeName(instance.getVolumeId(), instance.getDbInstanceIdentifier());
    }

    private String resolvedClusterStorageResourceId(DbCluster cluster) {
        return firstNonBlank(
                cluster.getContainerStorageResourceId(),
                cluster.getDbClusterIdentifier());
    }

    private String resolvedClusterDockerVolumeName(DbCluster cluster) {
        if (cluster.getDockerVolumeName() != null
                && !cluster.getDockerVolumeName().isBlank()) {
            return cluster.getDockerVolumeName();
        }
        if (cluster.getContainerStorageResourceId() != null
                && !cluster.getContainerStorageResourceId().isBlank()) {
            return legacyNewVolumeName(
                    cluster.getVolumeId(), cluster.getContainerStorageResourceId());
        }
        return legacyVolumeName(cluster.getVolumeId(), cluster.getDbClusterIdentifier());
    }

    private static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private RdsContainerHandle buildHandle(DbInstance instance) {
        return new RdsContainerHandle(
                instance.getContainerId(), instance.getDbInstanceArn(),
                instance.getDbInstanceIdentifier(),
                instance.getContainerHost(), instance.getContainerPort());
    }

    private RdsContainerHandle buildClusterHandle(DbCluster cluster) {
        return new RdsContainerHandle(
                cluster.getContainerId(), cluster.getDbClusterArn(),
                cluster.getDbClusterIdentifier(),
                cluster.getContainerHost(), cluster.getContainerPort());
    }

    private record PlacementResolution(String dbSubnetGroupName, String vpcId, String availabilityZone,
                                       boolean multiAz, Map<String, String> subnetAvailabilityZones) {
        private static PlacementResolution fromCluster(DbCluster cluster, String availabilityZone) {
            return new PlacementResolution(
                    cluster.getDbSubnetGroupName(),
                    cluster.getVpcId(),
                    isBlank(availabilityZone) ? cluster.getAvailabilityZone() : availabilityZone,
                    cluster.isMultiAz(),
                    cluster.getSubnetAvailabilityZones());
        }
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (DbInstance instance : listDbInstances(null)) {
            String arn = instance.getDbInstanceArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(arn, "rds:db", "rds",
                    parsed.region(), parsed.accountId(),
                    instance.getCreatedAt() != null ? instance.getCreatedAt() : Instant.now(),
                    tagsFor(parsed.region(), arn)));
        }
        for (DbCluster cluster : listDbClusters(null)) {
            String arn = cluster.getDbClusterArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(arn, "rds:cluster", "rds",
                    parsed.region(), parsed.accountId(),
                    cluster.getCreatedAt() != null ? cluster.getCreatedAt() : Instant.now(),
                    tagsFor(parsed.region(), arn)));
        }
        return resources;
    }

    /**
     * Resolves tags for a resource, tolerating a null taggingService. The CDI constructor always
     * supplies one; the storage-backed test constructors pass null, and unit tests that exercise
     * getResources() would otherwise NPE.
     */
    private Map<String, String> tagsFor(String region, String arn) {
        return taggingService != null ? taggingService.getTagsForResource(region, arn) : Map.of();
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(
                new SupportedResourceType("rds:db", "rds", true),
                new SupportedResourceType("rds:cluster", "rds", true));
    }
    // ── Event notification subscriptions ────────────────────────────────────

    private static final int MAX_SUBSCRIPTION_NAME = 255;
    /** The model documents MaxRecords as minimum 20, maximum 100, default 100. */
    private static final int MIN_MAX_RECORDS = 20;
    private static final int MAX_MAX_RECORDS = 100;
    private static final int DEFAULT_MAX_RECORDS = 100;

    private static void requireValidMaxRecords(Integer maxRecords) {
        if (maxRecords != null && (maxRecords < MIN_MAX_RECORDS || maxRecords > MAX_MAX_RECORDS)) {
            throw new AwsException("InvalidParameterValue",
                    "MaxRecords must be between " + MIN_MAX_RECORDS + " and " + MAX_MAX_RECORDS + ".", 400);
        }
    }

    private record OffsetPage<T>(List<T> items, String marker) {}

    /**
     * One page of a list whose marker is the offset of the page's first item, as
     * DescribeDBEngineVersions and DescribeDBClusterEndpoints page. The next marker is null on the
     * last page.
     */
    private static <T> OffsetPage<T> offsetPage(List<T> matching, Integer maxRecords, String marker) {
        int from = 0;
        if (!isBlank(marker)) {
            try {
                from = Integer.parseInt(marker);
            } catch (NumberFormatException e) {
                throw new AwsException("InvalidParameterValue", "Invalid marker: " + marker, 400);
            }
            if (from < 0) {
                throw new AwsException("InvalidParameterValue", "Invalid marker: " + marker, 400);
            }
        }
        int limit = maxRecords == null ? DEFAULT_MAX_RECORDS : maxRecords;
        int start = Math.min(from, matching.size());
        int to = Math.min(matching.size(), start + limit);
        return new OffsetPage<>(matching.subList(start, to), to < matching.size() ? Integer.toString(to) : null);
    }

    private static void requireEventSourceType(String sourceType) {
        if (!RdsEventCategories.sourceTypes().contains(sourceType)) {
            throw new AwsException("InvalidParameterValue",
                    "SourceType must be one of " + RdsEventCategories.sourceTypes() + ".", 400);
        }
    }

    private static void requireEventCategories(String sourceType, List<String> eventCategories) {
        if (eventCategories == null) {
            return;
        }
        for (String category : eventCategories) {
            if (!RdsEventCategories.accepts(sourceType, category)) {
                throw new AwsException("SubscriptionCategoryNotFound",
                        "The supplied category " + category + " does not exist"
                                + (isBlank(sourceType) ? "." : " for source type " + sourceType + "."), 404);
            }
        }
    }

    /** The event categories of every source type, or of the one the request names. */
    public Map<String, List<String>> describeEventCategories(String sourceType) {
        if (isBlank(sourceType)) {
            return RdsEventCategories.all();
        }
        requireEventSourceType(sourceType);
        List<String> categories = RdsEventCategories.all().get(sourceType);
        return categories == null ? Map.of() : Map.of(sourceType, categories);
    }

    /**
     * Nothing is published to the topic. The subscription is stored and reported back so a client
     * can manage it, and no RDS event reaches SNS through it.
     */
    public synchronized EventSubscription createEventSubscription(String region, String subscriptionName,
                                                     String snsTopicArn, String sourceType,
                                                     List<String> sourceIds,
                                                     List<String> eventCategories, Boolean enabled,
                                                     Map<String, String> tags) {
        if (subscriptionName == null || subscriptionName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "SubscriptionName is required.", 400);
        }
        if (subscriptionName.length() >= MAX_SUBSCRIPTION_NAME) {
            throw new AwsException("InvalidParameterValue",
                    "SubscriptionName must be less than " + MAX_SUBSCRIPTION_NAME + " characters.", 400);
        }
        if (snsTopicArn == null || snsTopicArn.isBlank()) {
            throw new AwsException("SNSTopicArnNotFound",
                    "SnsTopicArn is required and must name an existing topic.", 404);
        }
        if (sourceType != null) {
            requireEventSourceType(sourceType);
        }
        // CreateEventSubscriptionMessage.SourceIds carries the coupling in its own member
        // documentation, not in the operation's: "Constraints: If SourceIds are supplied,
        // SourceType must also be provided." The operation docs walk through both specified,
        // SourceType alone, and neither, and never mention SourceIds alone, so the member doc is
        // the only place it is stated.
        if (sourceIds != null && !sourceIds.isEmpty() && (sourceType == null || sourceType.isBlank())) {
            throw new AwsException("InvalidParameterCombination",
                    "SourceType must be provided when SourceIds are supplied.", 400);
        }
        requireEventCategories(sourceType, eventCategories);
        String key = eventSubscriptionKey(region, subscriptionName);
        if (eventSubscriptions.get(key).isPresent()) {
            throw new AwsException("SubscriptionAlreadyExist",
                    "Subscription " + subscriptionName + " already exists.", 400);
        }
        String accountId = regionResolver.getAccountId();
        EventSubscription subscription = new EventSubscription();
        subscription.setCustomerAwsId(accountId);
        subscription.setCustSubscriptionId(subscriptionName);
        subscription.setSnsTopicArn(snsTopicArn);
        subscription.setStatus("active");
        subscription.setSubscriptionCreationTime(Instant.now().toString());
        subscription.setSourceType(sourceType);
        subscription.setSourceIdsList(sourceIds == null ? new ArrayList<>() : new ArrayList<>(sourceIds));
        subscription.setEventCategoriesList(
                eventCategories == null ? new ArrayList<>() : new ArrayList<>(eventCategories));
        // The model documents the subscription as created but inactive when Enabled is false, and
        // says nothing about a default, so an omitted Enabled activates it as the console does.
        subscription.setEnabled(enabled == null || enabled);
        subscription.setEventSubscriptionArn(regionResolver.buildArn("rds", region,
                "es:" + subscriptionName));
        subscription.setTags(tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags));
        eventSubscriptions.put(key, subscription);
        return subscription;
    }

    /** ModifyEventSubscription applies only the members the request names. */
    public synchronized EventSubscription modifyEventSubscription(String region, String subscriptionName,
                                                     String snsTopicArn, String sourceType,
                                                     List<String> eventCategories, Boolean enabled) {
        EventSubscription subscription = requireEventSubscription(region, subscriptionName);
        // Validated before anything is applied. The store hands back the live instance, so setting
        // the topic first would leave it written when a later member is rejected, and a describe
        // would report a change the request was answered 400 for.
        boolean namesSourceType = sourceType != null && !sourceType.isBlank();
        if (namesSourceType) {
            requireEventSourceType(sourceType);
        }
        requireEventCategories(namesSourceType ? sourceType : subscription.getSourceType(), eventCategories);
        if (snsTopicArn != null && !snsTopicArn.isBlank()) {
            subscription.setSnsTopicArn(snsTopicArn);
        }
        if (namesSourceType) {
            subscription.setSourceType(sourceType);
        }
        if (eventCategories != null && !eventCategories.isEmpty()) {
            subscription.setEventCategoriesList(new ArrayList<>(eventCategories));
        }
        if (enabled != null) {
            subscription.setEnabled(enabled);
        }
        eventSubscriptions.put(eventSubscriptionKey(region, subscriptionName), subscription);
        return subscription;
    }

    /**
     * AddSourceIdentifierToSubscription. The list is otherwise write-once, because
     * ModifyEventSubscription carries no SourceIds member.
     *
     * <p>Adding an id the subscription already carries is a no-op rather than an error. The model
     * declares only SourceNotFoundFault and SubscriptionNotFoundFault for this operation, so there
     * is no fault to raise for a duplicate.
     */
    public synchronized EventSubscription addSourceIdentifierToSubscription(
            String region, String subscriptionName, String sourceIdentifier) {
        requireSourceIdentifierRequest(subscriptionName, sourceIdentifier);
        EventSubscription subscription = requireEventSubscription(region, subscriptionName);
        List<String> ids = new ArrayList<>(subscription.getSourceIdsList());
        if (!ids.contains(sourceIdentifier)) {
            ids.add(sourceIdentifier);
            subscription.setSourceIdsList(ids);
            eventSubscriptions.put(eventSubscriptionKey(region, subscriptionName), subscription);
        }
        return subscription;
    }

    /**
     * RemoveSourceIdentifierFromSubscription. An id the subscription does not carry is
     * SourceNotFound, which is the fault the model declares and the only one that fits.
     */
    public synchronized EventSubscription removeSourceIdentifierFromSubscription(
            String region, String subscriptionName, String sourceIdentifier) {
        requireSourceIdentifierRequest(subscriptionName, sourceIdentifier);
        EventSubscription subscription = requireEventSubscription(region, subscriptionName);
        List<String> ids = new ArrayList<>(subscription.getSourceIdsList());
        if (!ids.remove(sourceIdentifier)) {
            throw new AwsException("SourceNotFound",
                    "Source " + sourceIdentifier + " not found in subscription " + subscriptionName + ".", 404);
        }
        subscription.setSourceIdsList(ids);
        eventSubscriptions.put(eventSubscriptionKey(region, subscriptionName), subscription);
        return subscription;
    }

    /**
     * Both members are required by the model, so both fail the same way. Letting a missing
     * SubscriptionName fall through to the lookup would answer SubscriptionNotFound, which tells
     * the caller the subscription does not exist when the request simply did not name one.
     */
    private static void requireSourceIdentifierRequest(String subscriptionName, String sourceIdentifier) {
        if (subscriptionName == null || subscriptionName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "SubscriptionName is required.", 400);
        }
        if (sourceIdentifier == null || sourceIdentifier.isBlank()) {
            throw new AwsException("InvalidParameterValue", "SourceIdentifier is required.", 400);
        }
    }

    public synchronized EventSubscription deleteEventSubscription(String region, String subscriptionName) {
        EventSubscription subscription = requireEventSubscription(region, subscriptionName);
        eventSubscriptions.delete(eventSubscriptionKey(region, subscriptionName));
        return subscription;
    }

    /** Every subscription in the region, or the one the request names. */
    /** One page of subscriptions, plus the marker to continue from, or null at the end. */
    public record EventSubscriptionPage(List<EventSubscription> subscriptions, String marker) {}

    public synchronized EventSubscriptionPage describeEventSubscriptions(
            String region, String subscriptionName, Integer maxRecords, String marker) {
        // Ahead of the named-subscription shortcut, so a bad page size is rejected whether or not
        // the request also names a subscription. Request validation does not depend on which branch
        // serves the read.
        requireValidMaxRecords(maxRecords);
        if (subscriptionName != null && !subscriptionName.isBlank()) {
            return new EventSubscriptionPage(
                    List.of(requireEventSubscription(region, subscriptionName)), null);
        }
        String prefix = eventSubscriptionKey(region, "");
        List<EventSubscription> all = eventSubscriptions.scan(k -> k.startsWith(prefix)).stream()
                .map(subscription -> normalizeEventSubscriptionArn(region, subscription))
                .sorted(Comparator.comparing(EventSubscription::getCustSubscriptionId))
                .toList();
        // The marker is the last name of the previous page and the next page starts after it.
        // Resuming at the first name strictly greater than the marker rather than at the marker's
        // own index means a subscription deleted between calls does not restart the walk, which an
        // exact-match lookup would do by silently leaving the offset at zero.
        int from = 0;
        if (marker != null && !marker.isBlank()) {
            while (from < all.size() && all.get(from).getCustSubscriptionId().compareTo(marker) <= 0) {
                from++;
            }
        }
        int limit = maxRecords == null ? DEFAULT_MAX_RECORDS : maxRecords;
        int to = Math.min(all.size(), from + limit);
        List<EventSubscription> page = all.subList(Math.min(from, all.size()), to);
        String next = to < all.size() && !page.isEmpty()
                ? page.get(page.size() - 1).getCustSubscriptionId() : null;
        return new EventSubscriptionPage(page, next);
    }

    private EventSubscription requireEventSubscription(String region, String subscriptionName) {
        return eventSubscriptions.get(eventSubscriptionKey(region, subscriptionName))
                .map(subscription -> normalizeEventSubscriptionArn(region, subscription))
                .orElseThrow(() -> new AwsException("SubscriptionNotFound",
                        "Subscription " + subscriptionName + " not found.", 404));
    }

    private EventSubscription normalizeEventSubscriptionArn(String region, EventSubscription subscription) {
        String accountId = subscription.getCustomerAwsId();
        String name = subscription.getCustSubscriptionId();
        if (accountId == null || name == null) {
            return subscription;
        }
        String resource = "es:" + name;
        String legacyArn = AwsArnUtils.Arn.of("rds", region, accountId, resource).toString();
        String expectedArn = regionResolver.buildArn("rds", region, accountId, resource);
        // Earlier versions minted custom-region subscriptions with the catalog's fallback
        // partition. Repair only that exact legacy identity, preserving its stored owner.
        if (legacyArn.equals(subscription.getEventSubscriptionArn()) && !legacyArn.equals(expectedArn)) {
            subscription.setEventSubscriptionArn(expectedArn);
            eventSubscriptions.put(eventSubscriptionKey(region, name), subscription);
        }
        return subscription;
    }

    // ── Data API endpoint ─────────────────────────────────────────────────────

    /**
     * Turns a cluster's Data API endpoint on or off by the cluster's ARN, as EnableHttpEndpoint and
     * DisableHttpEndpoint do. An ARN that names no cluster here is {@code ResourceNotFoundFault}, a
     * cluster that is not available {@code InvalidResourceStateFault}. The flag is recorded and
     * reported; the Data API does not consult it.
     */
    public synchronized DbCluster setHttpEndpointByArn(String region, String resourceArn, boolean enabled) {
        requireParameter(resourceArn, "ResourceArn");
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = clusterForResourceArn(resourceArn, effectiveRegion);
        if (cluster.getStatus() != null && cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidResourceStateFault",
                    "DB cluster " + cluster.getDbClusterIdentifier() + " is not in available state.", 400);
        }
        return setHttpEndpoint(effectiveRegion, cluster, enabled);
    }

    /** Sets the flag on a cluster named by identifier, for CreateDBCluster, ModifyDBCluster and CloudFormation. */
    public synchronized DbCluster setHttpEndpoint(String region, String clusterId, boolean enabled) {
        String effectiveRegion = effectiveRegion(region);
        return setHttpEndpoint(effectiveRegion, getDbCluster(clusterId, effectiveRegion), enabled);
    }

    private DbCluster setHttpEndpoint(String effectiveRegion, DbCluster cluster, boolean enabled) {
        if (enabled) {
            requireDataApiEngine(engineName(cluster));
        }
        cluster.setHttpEndpointEnabled(enabled);
        putClusterForScope(currentAccountId(), effectiveRegion, cluster.getDbClusterIdentifier(), cluster);
        LOG.infov("Data API endpoint {0} for DB cluster {1}", enabled ? "enabled" : "disabled",
                cluster.getDbClusterIdentifier());
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    public static void validateBackupRetentionPeriod(int backupRetentionPeriod) {
        if (backupRetentionPeriod < 1 || backupRetentionPeriod > 35) {
            throw new AwsException("InvalidParameterValue",
                    "BackupRetentionPeriod must be between 1 and 35.", 400);
        }
    }

    public synchronized DbCluster setBackupRetentionPeriod(String region, String clusterId, int backupRetentionPeriod) {
        validateBackupRetentionPeriod(backupRetentionPeriod);
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
        cluster.setBackupRetentionPeriod(backupRetentionPeriod);
        putClusterForScope(currentAccountId(), effectiveRegion, cluster.getDbClusterIdentifier(), cluster);
        LOG.infov("Backup retention period set to {0} for DB cluster {1}", backupRetentionPeriod,
                cluster.getDbClusterIdentifier());
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    public synchronized DbCluster setDeletionProtection(String region, String clusterId, boolean deletionProtection) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
        cluster.setDeletionProtection(deletionProtection);
        putClusterForScope(currentAccountId(), effectiveRegion, cluster.getDbClusterIdentifier(), cluster);
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    public synchronized DbCluster setClusterSnapshotAndLogSettings(String region, String clusterId,
            Boolean copyTagsToSnapshot, List<String> exports, LogExportChanges changes) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
        if (copyTagsToSnapshot != null) {
            cluster.setCopyTagsToSnapshot(copyTagsToSnapshot);
        }
        if (exports != null) {
            cluster.setEnabledCloudwatchLogsExports(exports);
        }
        if (changes != null) {
            cluster.setEnabledCloudwatchLogsExports(changes.applyTo(cluster.getEnabledCloudwatchLogsExports()));
        }
        putClusterForScope(currentAccountId(), effectiveRegion, cluster.getDbClusterIdentifier(), cluster);
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    public static void validatePromotionTier(Integer tier) {
        if (tier != null && (tier < 0 || tier > 15)) {
            throw new AwsException("InvalidParameterValue", "PromotionTier must be between 0 and 15.", 400);
        }
    }

    public synchronized DbInstance setInstancePromotionTier(String region, String instanceId, int tier) {
        validatePromotionTier(tier);
        String effectiveRegion = effectiveRegion(region);
        DbInstance instance = getDbInstance(instanceId, effectiveRegion);
        instance.setPromotionTier(tier);
        putInstanceForScope(currentAccountId(), effectiveRegion, instance.getDbInstanceIdentifier(), instance);
        return RESPONSE_COPIER.convertValue(instance, DbInstance.class);
    }

    public int clusterMemberPromotionTier(DbCluster cluster, String memberId) {
        DbInstance member = findInstanceForScope(accountIdFromArn(cluster.getDbClusterArn()),
                AwsArnUtils.regionOrDefault(cluster.getDbClusterArn(), regionResolver.getDefaultRegion()), memberId);
        return member == null ? 1 : member.getPromotionTier();
    }

    /**
     * Refuses {@code vpcSecurityGroupIds} unless each names a security group of the cluster's Region in
     * the cluster's VPC, as CreateDBCluster and ModifyDBCluster do. A null or empty list passes.
     */
    public void requireClusterSecurityGroups(String region, String clusterId, List<String> vpcSecurityGroupIds) {
        if (vpcSecurityGroupIds == null || vpcSecurityGroupIds.isEmpty()) {
            return;
        }
        String effectiveRegion = effectiveRegion(region);
        RdsSecurityGroups.requireInVpc(ec2Service, effectiveRegion, vpcSecurityGroupIds,
                getDbCluster(clusterId, effectiveRegion).getVpcId());
    }

    /**
     * Applies the Enhanced Monitoring, Performance Insights and Database Insights members of a
     * CreateDBCluster ({@code create} true) or ModifyDBCluster request. On create a member left out
     * takes the AWS default (no monitoring, Database Insights {@code standard}); on modify it keeps
     * the cluster's value. The monitoring pair and the Database Insights mode are judged on the
     * values in effect after the request.
     */
    public DbCluster setClusterMonitoringSettings(String region, String clusterId,
                                                   DbClusterMonitoringSettings settings, boolean create) {
        String effectiveRegion = effectiveRegion(region);
        return withClusterPublication(clusterId, effectiveRegion, () -> {
            DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
            applyClusterMonitoringSettings(cluster, settings, create);
            putClusterForScope(currentAccountId(), effectiveRegion, cluster.getDbClusterIdentifier(), cluster);
            return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
        });
    }

    /**
     * Runs the checks of {@link #setClusterMonitoringSettings} against the cluster as it stands, storing
     * nothing, so a ModifyDBCluster can refuse the request before any of its other changes is stored.
     */
    public synchronized void validateClusterMonitoringSettings(String region, String clusterId,
                                                               DbClusterMonitoringSettings settings) {
        DbCluster copy = RESPONSE_COPIER.convertValue(getDbCluster(clusterId, effectiveRegion(region)),
                DbCluster.class);
        applyClusterMonitoringSettings(copy, settings, false);
    }

    private static void applyClusterMonitoringSettings(DbCluster cluster, DbClusterMonitoringSettings settings,
                                                       boolean create) {
        settings.validate();
        int interval = settings.monitoringInterval() != null
                ? settings.monitoringInterval() : cluster.getMonitoringInterval();
        String role = settings.monitoringRoleArn() != null
                ? settings.monitoringRoleArn() : cluster.getMonitoringRoleArn();
        if (create) {
            DbInstanceSettings.validateMonitoringPairOnCreate(interval, role);
        } else if (interval != 0 && (role == null || role.isBlank())) {
            throw new AwsException("InvalidParameterCombination",
                    "A MonitoringRoleArn value is required if you specify a MonitoringInterval value "
                            + "other than 0.", 400);
        }
        boolean insightsEnabled = settings.performanceInsightsEnabled() != null
                ? settings.performanceInsightsEnabled() : cluster.isPerformanceInsightsEnabled();
        Integer retention = settings.performanceInsightsRetentionPeriod() != null
                ? settings.performanceInsightsRetentionPeriod() : cluster.getPerformanceInsightsRetentionPeriod();
        if (insightsEnabled && retention == null) {
            retention = 7;
        }
        String mode = settings.databaseInsightsMode() != null
                ? settings.databaseInsightsMode() : cluster.getDatabaseInsightsMode();
        if (create && mode == null) {
            mode = DbClusterMonitoringSettings.DATABASE_INSIGHTS_STANDARD;
        }
        DbClusterMonitoringSettings.validateEffectiveMode(
                mode, insightsEnabled, Objects.requireNonNullElse(retention, 7));
        cluster.setMonitoringInterval(interval);
        cluster.setMonitoringRoleArn(role);
        if (settings.performanceInsightsEnabled() != null || cluster.isPerformanceInsightsEnabled()) {
            cluster.setPerformanceInsightsManaged(true);
        }
        cluster.setPerformanceInsightsEnabled(insightsEnabled);
        cluster.setPerformanceInsightsRetentionPeriod(insightsEnabled ? retention : null);
        cluster.setDatabaseInsightsMode(mode);
    }

    /** Stores what a Create/ModifyDBCluster request carries; a null argument leaves that field as it is. */
    public synchronized DbCluster setDbClusterRequestSettings(String id, String region,
            List<String> vpcSecurityGroupIds, String backupWindow, String maintenanceWindow) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(id, effectiveRegion);
        BackupWindows.effectiveWindows(false, backupWindow, maintenanceWindow,
                cluster.getPreferredBackupWindow(), cluster.getPreferredMaintenanceWindow());
        if (vpcSecurityGroupIds != null) {
            cluster.setVpcSecurityGroupIds(vpcSecurityGroupIds);
        }
        if (backupWindow != null) {
            cluster.setPreferredBackupWindow(backupWindow);
        }
        if (maintenanceWindow != null) {
            cluster.setPreferredMaintenanceWindow(BackupWindows.lowerCase(maintenanceWindow));
        }
        putClusterForScope(currentAccountId(), effectiveRegion, id, cluster);
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    private static final Set<String> DATA_API_ENGINES = Set.of("aurora-postgresql", "aurora-mysql");

    /**
     * The Data API is offered for Aurora PostgreSQL and Aurora MySQL only, so turning it on for any
     * other engine is refused; a create checks this before the cluster exists.
     */
    public static void requireDataApiEngine(String engine) {
        String name = engine == null ? "postgres" : engine.toLowerCase(Locale.ROOT);
        if (!DATA_API_ENGINES.contains(name)) {
            throw new AwsException("InvalidParameterCombination", "The Data API (HTTP endpoint) is available for "
                    + "Aurora PostgreSQL and Aurora MySQL DB clusters only, not for engine " + name + ".", 400);
        }
    }

    private DbCluster clusterForResourceArn(String resourceArn, String region) {
        Supplier<AwsException> notFound = () -> new AwsException("ResourceNotFoundFault",
                "The specified resource ARN " + resourceArn + " doesn't refer to an existing DB cluster.", 404);
        DbCluster cluster = findClusterForScope(currentAccountId(), region,
                clusterIdFromArn(resourceArn, region, notFound, notFound));
        if (cluster == null || !resourceArn.equals(cluster.getDbClusterArn())) {
            throw notFound.get();
        }
        return cluster;
    }

    // ── Log files ─────────────────────────────────────────────────────────────

    /** One page of an instance's log files, plus the marker to continue from. */
    public record LogFilePage(List<RdsLogFiles.LogFile> files, String marker) {}

    /**
     * The instance's log files, read from its database container's log and named as RDS names them.
     * An instance without a container (mock RDS) has none.
     */
    public LogFilePage describeDbLogFiles(String region, String instanceId, String filenameContains,
                                          Long fileLastWritten, Long fileSize, Integer maxRecords, String marker) {
        requireParameter(instanceId, "DBInstanceIdentifier");
        requireValidMaxRecords(maxRecords);
        if (fileLastWritten != null && fileLastWritten < 0) {
            throw new AwsException("InvalidParameterValue", "FileLastWritten must not be negative.", 400);
        }
        if (fileSize != null && fileSize < 0) {
            throw new AwsException("InvalidParameterValue", "FileSize must not be negative.", 400);
        }
        List<RdsLogFiles.LogFile> files = RdsLogFiles.matching(logFiles(region, instanceId),
                filenameContains, fileLastWritten, fileSize);
        OffsetPage<RdsLogFiles.LogFile> page = offsetPage(files, maxRecords, marker);
        return new LogFilePage(page.items(), page.marker());
    }

    /** One block of a log file; see {@link RdsLogFiles#portion}. */
    public RdsLogFiles.Portion downloadDbLogFilePortion(String region, String instanceId, String logFileName,
                                                        String marker, Integer numberOfLines) {
        requireParameter(instanceId, "DBInstanceIdentifier");
        requireParameter(logFileName, "LogFileName");
        RdsLogFiles.LogFile file = logFiles(region, instanceId).stream()
                .filter(f -> f.name().equals(logFileName))
                .findFirst()
                .orElseThrow(() -> new AwsException("DBLogFileNotFoundFault",
                        "DBLogFile " + logFileName + " not found for DB instance " + instanceId + ".", 404));
        return RdsLogFiles.portion(file, marker, numberOfLines);
    }

    private List<RdsLogFiles.LogFile> logFiles(String region, String instanceId) {
        String effectiveRegion = effectiveRegion(region);
        DbInstance instance = getDbInstance(instanceId, effectiveRegion);
        if (instance.getStatus() != null && instance.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("DBInstanceNotReady",
                    "DB instance " + instanceId + " is not in available state.", 400);
        }
        if (config.services().rds().mock()) {
            return List.of();
        }
        // Container ids are not persisted, and a container can be removed outside Floci: when there is
        // no id, or Docker no longer knows it, the backend is found or started once before giving up.
        String containerId = instance.getContainerId();
        List<String> raw = containerId != null ? readContainerLog(containerId) : null;
        if (raw == null) {
            containerId = ensureInstanceBackend(instanceId, effectiveRegion).getContainerId();
            raw = containerId != null ? readContainerLog(containerId) : null;
        }
        if (raw == null) {
            throw new AwsException("DBInstanceNotReady",
                    "DB instance " + instanceId + " has no running database container.", 400);
        }
        String engine = !isBlank(instance.getEngineIdentifier()) ? instance.getEngineIdentifier()
                : instance.getEngine() != null ? instance.getEngine().name() : null;
        return RdsLogFiles.files(engine, RdsLogFiles.parseDockerLines(raw));
    }

    private List<String> readContainerLog(String containerId) {
        try {
            return containerManager.readLog(containerId);
        } catch (IllegalStateException e) {
            throw new AwsException("InternalFailure", e.getMessage(), 500);
        }
    }

    // ── IAM role associations ─────────────────────────────────────────────────

    /**
     * Associates an IAM role with a DB cluster. A cluster names each role once, so the same role
     * twice is refused ({@code DBClusterRoleAlreadyExists} covers the role ARN only). The role is
     * {@code ACTIVE} at once and is not looked up in IAM.
     */
    public synchronized DbCluster addRoleToDbCluster(String region, String clusterId, String roleArn,
                                                     String featureName) {
        requireParameter(clusterId, "DBClusterIdentifier");
        requireParameter(roleArn, "RoleArn");
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
        requireAvailableCluster(cluster, clusterId);
        requireSupportedFeature(engineName(cluster), featureName);
        requireRoleNotAssociated(cluster, clusterId, roleArn);
        cluster.getAssociatedRoles().add(new DbRoleAssociation(roleArn, blankToNull(featureName)));
        putClusterForScope(currentAccountId(), effectiveRegion, clusterId, cluster);
        LOG.infov("Role {0} associated with DB cluster {1}", roleArn, clusterId);
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    /** Stores the KmsKeyId a CreateDBCluster request carries, which {@code createDbCluster} has no argument for. */
    public synchronized DbCluster setNewDbClusterKmsKeyId(String region, String clusterId, String kmsKeyId) {
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
        cluster.setKmsKeyId(kmsKeyId);
        putClusterForScope(currentAccountId(), effectiveRegion, clusterId, cluster);
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    /**
     * Gives a cluster {@code CreateDBCluster} just made the roles the request named, all in one
     * step: either every role is associated or none is. The handler deletes the new cluster when
     * this refuses, so a failed create leaves nothing behind.
     */
    public synchronized DbCluster addRolesToNewDbCluster(String region, String clusterId,
                                                         List<DbRoleAssociation> roles) {
        // The features are checked below against the cluster's own engine.
        validateClusterRoleAssociations(clusterId, null, roles);
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
        requireAvailableCluster(cluster, clusterId);
        for (DbRoleAssociation role : roles) {
            requireSupportedFeature(engineName(cluster), role.getFeatureName());
            requireRoleNotAssociated(cluster, clusterId, role.getRoleArn());
        }
        for (DbRoleAssociation role : roles) {
            cluster.getAssociatedRoles().add(new DbRoleAssociation(role.getRoleArn(),
                    blankToNull(role.getFeatureName())));
        }
        putClusterForScope(currentAccountId(), effectiveRegion, clusterId, cluster);
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    private static void requireRoleNotAssociated(DbCluster cluster, String clusterId, String roleArn) {
        for (DbRoleAssociation existing : cluster.getAssociatedRoles()) {
            if (existing.getRoleArn().equals(roleArn)) {
                throw new AwsException("DBClusterRoleAlreadyExists", "Role ARN " + roleArn
                        + " is already associated with DB cluster " + clusterId + ".", 400);
            }
        }
    }

    /**
     * Removes a role from a DB cluster. When a feature name is given, the role must be associated
     * for that feature.
     */
    public synchronized DbCluster removeRoleFromDbCluster(String region, String clusterId, String roleArn,
                                                          String featureName) {
        requireParameter(clusterId, "DBClusterIdentifier");
        requireParameter(roleArn, "RoleArn");
        String effectiveRegion = effectiveRegion(region);
        DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
        requireAvailableCluster(cluster, clusterId);
        String feature = blankToNull(featureName);
        boolean removed = cluster.getAssociatedRoles().removeIf(existing -> existing.getRoleArn().equals(roleArn)
                && (feature == null || feature.equalsIgnoreCase(existing.getFeatureName())));
        if (!removed) {
            throw new AwsException("DBClusterRoleNotFound", "Role ARN " + roleArn
                    + (feature == null ? "" : " for feature " + feature)
                    + " is not associated with DB cluster " + clusterId + ".", 404);
        }
        putClusterForScope(currentAccountId(), effectiveRegion, clusterId, cluster);
        LOG.infov("Role {0} disassociated from DB cluster {1}", roleArn, clusterId);
        return RESPONSE_COPIER.convertValue(cluster, DbCluster.class);
    }

    /**
     * Associates an IAM role with a DB instance for one feature. The role and the feature are each
     * associated at most once, so either one already present is refused.
     */
    public synchronized DbInstance addRoleToDbInstance(String region, String instanceId, String roleArn,
                                                       String featureName) {
        requireParameter(instanceId, "DBInstanceIdentifier");
        requireParameter(roleArn, "RoleArn");
        requireParameter(featureName, "FeatureName");
        String effectiveRegion = effectiveRegion(region);
        DbInstance instance = getDbInstance(instanceId, effectiveRegion);
        requireAvailableInstance(instance, instanceId);
        requireSupportedFeature(engineName(instance), featureName);
        for (DbRoleAssociation existing : instance.getAssociatedRoles()) {
            if (existing.getRoleArn().equals(roleArn) || featureName.equalsIgnoreCase(existing.getFeatureName())) {
                throw new AwsException("DBInstanceRoleAlreadyExists", "Role ARN " + existing.getRoleArn()
                        + " is already associated with DB instance " + instanceId + " for feature "
                        + existing.getFeatureName() + ".", 400);
            }
        }
        instance.getAssociatedRoles().add(new DbRoleAssociation(roleArn, featureName));
        putInstanceForScope(currentAccountId(), effectiveRegion, instanceId, instance);
        LOG.infov("Role {0} associated with DB instance {1} for feature {2}", roleArn, instanceId, featureName);
        return RESPONSE_COPIER.convertValue(instance, DbInstance.class);
    }

    /** Removes a role from a DB instance; the role must be associated for the feature named. */
    public synchronized DbInstance removeRoleFromDbInstance(String region, String instanceId, String roleArn,
                                                            String featureName) {
        requireParameter(instanceId, "DBInstanceIdentifier");
        requireParameter(roleArn, "RoleArn");
        requireParameter(featureName, "FeatureName");
        String effectiveRegion = effectiveRegion(region);
        DbInstance instance = getDbInstance(instanceId, effectiveRegion);
        requireAvailableInstance(instance, instanceId);
        boolean removed = instance.getAssociatedRoles().removeIf(existing -> existing.getRoleArn().equals(roleArn)
                && featureName.equalsIgnoreCase(existing.getFeatureName()));
        if (!removed) {
            throw new AwsException("DBInstanceRoleNotFound", "Role ARN " + roleArn
                    + " is not associated with DB instance " + instanceId + " for feature " + featureName + ".", 404);
        }
        putInstanceForScope(currentAccountId(), effectiveRegion, instanceId, instance);
        LOG.infov("Role {0} disassociated from DB instance {1}", roleArn, instanceId);
        return RESPONSE_COPIER.convertValue(instance, DbInstance.class);
    }

    /**
     * Checks the roles a {@code CreateDBCluster} request names before the cluster exists, by the
     * rules {@link #addRoleToDbCluster} applies one at a time, so a list that would be refused part
     * way through refuses the create instead of leaving a cluster with half its roles. The feature
     * names are checked against {@code engine} when the request names one; a create that takes its
     * engine from a global cluster has them checked once the cluster exists.
     */
    public void validateClusterRoleAssociations(String clusterId, String engine, List<DbRoleAssociation> roles) {
        Set<String> roleArns = new HashSet<>();
        for (DbRoleAssociation role : roles) {
            requireParameter(role.getRoleArn(), "AssociatedRoles.RoleArn");
            if (!isBlank(engine)) {
                requireSupportedFeature(engine, role.getFeatureName());
            }
            if (!roleArns.add(role.getRoleArn())) {
                throw new AwsException("DBClusterRoleAlreadyExists", "Role ARN " + role.getRoleArn()
                        + " is named more than once for DB cluster " + clusterId + ".", 400);
            }
        }
    }

    /**
     * Refuses a feature name the engine's {@code SupportedFeatureNames} does not list, matched
     * without regard to case. No feature name (a cluster role may have none) and an engine the
     * catalogue does not list pass, so Floci never refuses a feature it cannot judge.
     */
    private static void requireSupportedFeature(String engine, String featureName) {
        if (isBlank(featureName)) {
            return;
        }
        List<String> supported = RdsEngineCatalog.featureNamesForEngine(engine);
        if (supported == null || supported.stream().anyMatch(name -> name.equalsIgnoreCase(featureName))) {
            return;
        }
        throw new AwsException("InvalidParameterValue", "The feature " + featureName
                + " is not supported for engine " + engine.toLowerCase(Locale.ROOT) + ". Supported features: "
                + (supported.isEmpty() ? "none" : String.join(", ", supported)) + ".", 400);
    }

    /** The engine name the request gave, or the engine's own name for state recorded without one. */
    private static String engineName(DbCluster cluster) {
        return !isBlank(cluster.getEngineIdentifier()) ? cluster.getEngineIdentifier()
                : cluster.getEngine() != null ? cluster.getEngine().name() : null;
    }

    private static String engineName(DbInstance instance) {
        return !isBlank(instance.getEngineIdentifier()) ? instance.getEngineIdentifier()
                : instance.getEngine() != null ? instance.getEngine().name() : null;
    }

    private static void requireParameter(String value, String name) {
        if (isBlank(value)) {
            throw new AwsException("MissingParameter", "The request must contain the parameter " + name + ".", 400);
        }
    }

    private static void requireAvailableCluster(DbCluster cluster, String clusterId) {
        if (cluster.getStatus() != null && cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + clusterId + " is not in available state.", 400);
        }
    }

    private static void requireAvailableInstance(DbInstance instance, String instanceId) {
        if (instance.getStatus() != null && instance.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + instanceId + " is not in available state.", 400);
        }
    }

    // ── Cluster endpoints ─────────────────────────────────────────────────────

    private static final int MAX_CUSTOM_ENDPOINTS_PER_CLUSTER = 5;
    private static final int MAX_CLUSTER_ENDPOINT_IDENTIFIER_LENGTH = 63;
    // The Aurora user guide's custom endpoint types; WRITER is the built-in endpoint's type.
    private static final Set<String> CUSTOM_ENDPOINT_TYPES = Set.of("READER", "ANY");

    public record ClusterEndpointPage(List<DbClusterEndpoint> endpoints, String marker) {}

    /**
     * Creates an Aurora custom endpoint. It is modelled, not routed: it reports the cluster's own
     * endpoint host, so connections through it go where the cluster endpoint sends them.
     */
    public synchronized DbClusterEndpoint createDbClusterEndpoint(String region, String clusterId, String endpointId,
                                                                  String endpointType, List<String> staticMembers,
                                                                  List<String> excludedMembers, Map<String, String> tags) {
        String effectiveRegion = effectiveRegion(region);
        if (isBlank(clusterId)) {
            throw new AwsException("InvalidParameterValue", "DBClusterIdentifier is required.", 400);
        }
        String id = requireClusterEndpointIdentifier(endpointId);
        DbCluster cluster = getDbCluster(clusterId, effectiveRegion);
        requireAuroraCluster(cluster);
        if (cluster.getStatus() != null && cluster.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + cluster.getDbClusterIdentifier() + " is not in available state.", 400);
        }
        String customType = requireCustomEndpointType(endpointType);
        staticMembers = clusterMembersNamed(cluster, staticMembers);
        excludedMembers = clusterMembersNamed(cluster, excludedMembers);
        requireEndpointMembers(cluster, customType, staticMembers, excludedMembers);
        String key = clusterEndpointKey(effectiveRegion, id);
        if (clusterEndpoints.get(key).isPresent()) {
            throw new AwsException("DBClusterEndpointAlreadyExistsFault",
                    "DB cluster endpoint " + id + " already exists.", 400);
        }
        if (clusterEndpointsOf(effectiveRegion, cluster.getDbClusterIdentifier()).size()
                >= MAX_CUSTOM_ENDPOINTS_PER_CLUSTER) {
            throw new AwsException("DBClusterEndpointQuotaExceededFault",
                    "DB cluster " + cluster.getDbClusterIdentifier() + " already has "
                    + MAX_CUSTOM_ENDPOINTS_PER_CLUSTER + " custom endpoints.", 403);
        }
        DbClusterEndpoint endpoint = new DbClusterEndpoint();
        endpoint.setDbClusterEndpointIdentifier(id);
        endpoint.setDbClusterIdentifier(cluster.getDbClusterIdentifier());
        endpoint.setDbClusterEndpointResourceIdentifier("cluster-endpoint-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 24).toLowerCase(Locale.ROOT));
        endpoint.setEndpoint(customEndpointHost(cluster, id));
        endpoint.setStatus("available");
        endpoint.setEndpointType("CUSTOM");
        endpoint.setCustomEndpointType(customType);
        endpoint.setStaticMembers(staticMembers != null ? new ArrayList<>(staticMembers) : new ArrayList<>());
        endpoint.setExcludedMembers(excludedMembers != null ? new ArrayList<>(excludedMembers) : new ArrayList<>());
        endpoint.setExclusionList(staticMembers == null || staticMembers.isEmpty());
        endpoint.setDbClusterEndpointArn(regionResolver.buildArn("rds", effectiveRegion, "cluster-endpoint:" + id));
        endpoint.setTags(tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>());
        clusterEndpoints.put(key, endpoint);
        routeClusterNames(cluster);
        return endpoint;
    }

    /**
     * Changes a custom endpoint's type or member lists. A list in the request replaces the
     * endpoint's list type: static members clear the exclusion list and the other way round.
     */
    public synchronized DbClusterEndpoint modifyDbClusterEndpoint(String region, String endpointId, String endpointType,
                                                                  List<String> staticMembers,
                                                                  List<String> excludedMembers) {
        String effectiveRegion = effectiveRegion(region);
        DbClusterEndpoint endpoint = requireClusterEndpoint(effectiveRegion, endpointId);
        DbCluster cluster = getDbCluster(endpoint.getDbClusterIdentifier(), effectiveRegion);
        requireAuroraCluster(cluster);
        String customType = isBlank(endpointType) ? endpoint.getCustomEndpointType() : requireCustomEndpointType(endpointType);
        boolean listsGiven = staticMembers != null || excludedMembers != null;
        List<String> newStatic = listsGiven ? clusterMembersNamed(cluster, staticMembers) : endpoint.getStaticMembers();
        List<String> newExcluded = listsGiven ? clusterMembersNamed(cluster, excludedMembers) : endpoint.getExcludedMembers();
        // The writer rule applies to a list the request supplies. A kept list may name an instance
        // that failover has since made the writer; it stays stored, so it is a member again after a
        // failback, and the endpoint's view leaves it out while it is the writer.
        requireEndpointMembers(cluster, listsGiven ? customType : null, newStatic, newExcluded);
        endpoint.setCustomEndpointType(customType);
        endpoint.setStaticMembers(newStatic != null ? new ArrayList<>(newStatic) : new ArrayList<>());
        endpoint.setExcludedMembers(newExcluded != null ? new ArrayList<>(newExcluded) : new ArrayList<>());
        if (listsGiven) {
            endpoint.setExclusionList(newStatic == null || newStatic.isEmpty());
        }
        clusterEndpoints.put(clusterEndpointKey(effectiveRegion, endpoint.getDbClusterEndpointIdentifier()), endpoint);
        routeClusterNames(cluster);
        return currentView(endpoint, cluster);
    }

    /** Deletes a custom endpoint; the response reports it as {@code deleting}, as AWS does. */
    public synchronized DbClusterEndpoint deleteDbClusterEndpoint(String region, String endpointId) {
        String effectiveRegion = effectiveRegion(region);
        DbClusterEndpoint endpoint = requireClusterEndpoint(effectiveRegion, endpointId);
        clusterEndpoints.delete(clusterEndpointKey(effectiveRegion, endpoint.getDbClusterEndpointIdentifier()));
        DbCluster cluster = findClusterForScope(currentAccountId(), effectiveRegion, endpoint.getDbClusterIdentifier());
        if (cluster != null) {
            routeClusterNames(cluster);
        }
        DbClusterEndpoint deleted = currentView(endpoint, cluster);
        deleted.setStatus("deleting");
        return deleted;
    }

    /**
     * The built-in WRITER and READER endpoints of each cluster in scope, followed by its custom
     * endpoints, narrowed by the request's cluster, endpoint identifier and filters. Filter names
     * and values are those the API reference lists; values match case-insensitively.
     */
    public synchronized ClusterEndpointPage describeDbClusterEndpoints(String region, String clusterId, String endpointId,
                                                                       Map<String, List<String>> filters,
                                                                       Integer maxRecords, String marker) {
        String effectiveRegion = effectiveRegion(region);
        requireValidMaxRecords(maxRecords);
        List<DbCluster> scope = !isBlank(clusterId)
                ? List.of(getDbCluster(clusterId, effectiveRegion))
                : listDbClusters(null, effectiveRegion).stream()
                        .sorted(Comparator.comparing(DbCluster::getDbClusterIdentifier))
                        .toList();
        List<DbClusterEndpoint> all = new ArrayList<>();
        for (DbCluster cluster : scope) {
            if (isBlank(endpointId)) {
                if (cluster.getEndpoint() != null) {
                    all.add(builtInClusterEndpoint(cluster, "WRITER", cluster.getEndpoint().address()));
                }
                if (cluster.getReaderEndpoint() != null) {
                    all.add(builtInClusterEndpoint(cluster, "READER", cluster.getReaderEndpoint().address()));
                }
            }
            clusterEndpointsOf(effectiveRegion, cluster.getDbClusterIdentifier()).stream()
                    .filter(e -> isBlank(endpointId)
                            || e.getDbClusterEndpointIdentifier().equals(endpointId.toLowerCase(Locale.ROOT)))
                    .sorted(Comparator.comparing(DbClusterEndpoint::getDbClusterEndpointIdentifier))
                    .map(e -> currentView(e, cluster))
                    .forEach(all::add);
        }
        List<DbClusterEndpoint> matching = all.stream()
                .filter(e -> matchesFilter(filters, "db-cluster-endpoint-type", e.getEndpointType()))
                .filter(e -> matchesFilter(filters, "db-cluster-endpoint-custom-type", e.getCustomEndpointType()))
                .filter(e -> matchesFilter(filters, "db-cluster-endpoint-id", e.getDbClusterEndpointIdentifier()))
                .filter(e -> matchesFilter(filters, "db-cluster-endpoint-status", e.getStatus()))
                .toList();
        OffsetPage<DbClusterEndpoint> page = offsetPage(matching, maxRecords, marker);
        return new ClusterEndpointPage(page.items(), page.marker());
    }

    private static void requireAuroraCluster(DbCluster cluster) {
        if (!isAuroraEngine(cluster.getEngineIdentifier())) {
            throw new AwsException("InvalidParameterValue",
                    "Custom endpoints are supported only for Aurora DB clusters.", 400);
        }
    }

    private static boolean matchesFilter(Map<String, List<String>> filters, String name, String value) {
        List<String> wanted = filters != null ? filters.get(name) : null;
        if (wanted == null || wanted.isEmpty()) {
            return true;
        }
        return value != null && wanted.stream().anyMatch(w -> w.equalsIgnoreCase(value));
    }

    private DbClusterEndpoint builtInClusterEndpoint(DbCluster cluster, String type, String address) {
        DbClusterEndpoint endpoint = new DbClusterEndpoint();
        endpoint.setDbClusterIdentifier(cluster.getDbClusterIdentifier());
        endpoint.setEndpoint(address);
        endpoint.setStatus("available");
        endpoint.setEndpointType(type);
        return endpoint;
    }

    /**
     * A custom endpoint as it stands now. Its address is its own name in the cluster's VPC, and
     * otherwise follows the cluster's endpoint, which a restart can move to another proxy port. A
     * READER endpoint leaves out the cluster's current writer, as Aurora adjusts READER membership
     * on failover and promotion (user guide).
     */
    private DbClusterEndpoint currentView(DbClusterEndpoint stored, DbCluster cluster) {
        DbClusterEndpoint view = new DbClusterEndpoint();
        view.setDbClusterEndpointIdentifier(stored.getDbClusterEndpointIdentifier());
        view.setDbClusterIdentifier(stored.getDbClusterIdentifier());
        view.setDbClusterEndpointResourceIdentifier(stored.getDbClusterEndpointResourceIdentifier());
        view.setStatus(stored.getStatus());
        view.setEndpointType(stored.getEndpointType());
        view.setCustomEndpointType(stored.getCustomEndpointType());
        view.setDbClusterEndpointArn(stored.getDbClusterEndpointArn());
        view.setTags(stored.getTags());
        view.setExcludedMembers(new ArrayList<>(stored.getExcludedMembers()));
        List<String> staticMembers = new ArrayList<>(stored.getStaticMembers());
        String host = stored.getEndpoint();
        if (cluster != null) {
            String current = customEndpointHost(cluster, stored.getDbClusterEndpointIdentifier());
            host = current != null ? current : host;
            String writer = cluster.resolveWriterIdentifier();
            if ("READER".equals(stored.getCustomEndpointType()) && writer != null) {
                staticMembers.removeIf(writer::equalsIgnoreCase);
            }
        }
        view.setEndpoint(host);
        view.setStaticMembers(staticMembers);
        return view;
    }

    /**
     * The members as the cluster spells them: instance identifiers match regardless of case, as
     * the failover lookup does. A name that is no instance of the cluster is kept as given, so the
     * membership check reports it.
     */
    private static List<String> clusterMembersNamed(DbCluster cluster, List<String> members) {
        if (members == null) {
            return null;
        }
        return members.stream()
                .map(member -> cluster.getDbClusterMembers().stream()
                        .filter(member::equalsIgnoreCase)
                        .findFirst()
                        .orElse(member))
                .toList();
    }

    private static String clusterEndpointHost(DbCluster cluster) {
        return cluster.getEndpoint() != null ? cluster.getEndpoint().address() : null;
    }

    /**
     * A custom endpoint's address: its own name in its cluster's VPC, where it resolves to the instances it holds;
     * otherwise the cluster's endpoint host, which reaches the cluster's database.
     */
    private String customEndpointHost(DbCluster cluster, String endpointId) {
        if (clusterInVpc(cluster)) {
            return RdsEndpointAddresses.customEndpointHost(endpointId, accountIdFromArn(cluster.getDbClusterArn()),
                    regionResolver.regionOf(cluster.getDbClusterArn()));
        }
        return clusterEndpointHost(cluster);
    }

    private DbClusterEndpoint requireClusterEndpoint(String region, String endpointId) {
        if (isBlank(endpointId)) {
            throw new AwsException("InvalidParameterValue", "DBClusterEndpointIdentifier is required.", 400);
        }
        String id = endpointId.toLowerCase(Locale.ROOT);
        return clusterEndpoints.get(clusterEndpointKey(region, id))
                .orElseThrow(() -> new AwsException("DBClusterEndpointNotFoundFault",
                        "DB cluster endpoint " + id + " not found.", 400));
    }

    /** RDS identifier rules: a letter first, letters, digits and single hyphens, no trailing hyphen. */
    private static String requireClusterEndpointIdentifier(String endpointId) {
        if (isBlank(endpointId)) {
            throw new AwsException("InvalidParameterValue", "DBClusterEndpointIdentifier is required.", 400);
        }
        if (endpointId.length() > MAX_CLUSTER_ENDPOINT_IDENTIFIER_LENGTH
                || !DB_PROXY_NAME_PATTERN.matcher(endpointId).matches()) {
            throw new AwsException("InvalidParameterValue",
                    "DBClusterEndpointIdentifier must begin with a letter, contain only letters, digits and "
                    + "single hyphens, not end with a hyphen, and be at most "
                    + MAX_CLUSTER_ENDPOINT_IDENTIFIER_LENGTH + " characters.", 400);
        }
        // Stored as a lowercase string (API reference).
        return endpointId.toLowerCase(Locale.ROOT);
    }

    private static String requireCustomEndpointType(String endpointType) {
        String type = endpointType == null ? "" : endpointType.toUpperCase(Locale.ROOT);
        if (!CUSTOM_ENDPOINT_TYPES.contains(type)) {
            throw new AwsException("InvalidParameterValue",
                    "EndpointType must be READER or ANY for a custom endpoint.", 400);
        }
        return type;
    }

    /**
     * A custom endpoint holds a static list or an exclusion list, never both; every member is an
     * instance of the cluster, and a READER endpoint cannot name the writer. A null type skips the
     * writer rule, for lists kept from before.
     */
    private static void requireEndpointMembers(DbCluster cluster, String customType,
                                               List<String> staticMembers, List<String> excludedMembers) {
        boolean hasStatic = staticMembers != null && !staticMembers.isEmpty();
        boolean hasExcluded = excludedMembers != null && !excludedMembers.isEmpty();
        if (hasStatic && hasExcluded) {
            throw new AwsException("InvalidParameterCombination",
                    "A custom endpoint takes StaticMembers or ExcludedMembers, not both.", 400);
        }
        List<String> named = hasStatic ? staticMembers : hasExcluded ? excludedMembers : List.of();
        for (String member : named) {
            if (!cluster.getDbClusterMembers().contains(member)) {
                throw new AwsException("DBInstanceNotFound",
                        "DB instance " + member + " is not a member of DB cluster "
                        + cluster.getDbClusterIdentifier() + ".", 404);
            }
        }
        if (hasStatic && "READER".equals(customType)
                && staticMembers.contains(cluster.resolveWriterIdentifier())) {
            throw new AwsException("InvalidParameterValue",
                    "A READER custom endpoint can't include the writer instance "
                    + cluster.resolveWriterIdentifier() + ".", 400);
        }
    }

    private List<DbClusterEndpoint> clusterEndpointsOf(String region, String clusterId) {
        String prefix = clusterEndpointKey(region, "");
        return clusterEndpoints.scan(k -> k.startsWith(prefix)).stream()
                .filter(e -> clusterId.equals(e.getDbClusterIdentifier()))
                .toList();
    }


    /** A deleted instance drops out of the static and exclusion lists that name it. */
    private void dropFromClusterEndpoints(String region, String clusterId, String instanceId) {
        for (DbClusterEndpoint endpoint : clusterEndpointsOf(region, clusterId)) {
            boolean changed = endpoint.getStaticMembers().remove(instanceId)
                    | endpoint.getExcludedMembers().remove(instanceId);
            if (changed) {
                clusterEndpoints.put(clusterEndpointKey(region, endpoint.getDbClusterEndpointIdentifier()), endpoint);
            }
        }
    }

    // ── Blue/Green deployments ────────────────────────────────────────────────

    private static final Pattern BLUE_GREEN_DEPLOYMENT_NAME = Pattern.compile("[a-zA-Z](?:-?[a-zA-Z0-9]+)*");
    private static final int MAX_BLUE_GREEN_DEPLOYMENT_NAME = 60;
    private static final int MAX_DB_INSTANCE_IDENTIFIER = 63;
    private static final Set<DatabaseEngine> BLUE_GREEN_ENGINES =
            Set.of(DatabaseEngine.POSTGRES, DatabaseEngine.MYSQL, DatabaseEngine.MARIADB);
    private static final Set<String> BLUE_GREEN_FILTERS = Set.of(
            "blue-green-deployment-identifier", "blue-green-deployment-name", "source", "target");
    private static final int MIN_SWITCHOVER_TIMEOUT = 30;
    private static final int MAX_SWITCHOVER_TIMEOUT = 3600;
    private static final String BLUE_GREEN_ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";

    /** The CreateBlueGreenDeployment request members Floci applies to the green instance. */
    public record BlueGreenDeploymentRequest(String name,
                                             String source,
                                             String targetEngineVersion,
                                             String targetDbParameterGroupName,
                                             String targetDbClusterParameterGroupName,
                                             String targetDbInstanceClass,
                                             Integer targetAllocatedStorage,
                                             String targetStorageType,
                                             Map<String, String> tags) {}

    /** One page of deployments, plus the marker to continue from, or null at the end. */
    public record BlueGreenDeploymentPage(List<BlueGreenDeployment> deployments, String marker) {}

    /**
     * Creates a blue/green deployment for a DB instance. The green instance is a copy of the blue
     * one named {@code <blue>-green-<suffix>}, linked to it as a read replica the way
     * DescribeDBInstances reports it on AWS, with the target engine version, parameter group,
     * class and storage applied. Its database is initialised from a dump of the blue one taken
     * now, so it holds the blue data as of creation; later writes to blue do not stream to it.
     *
     * <p>Creation runs to completion before the response, so the deployment is reported
     * {@code AVAILABLE} rather than passing through {@code PROVISIONING}.
     */
    public BlueGreenDeployment createBlueGreenDeployment(BlueGreenDeploymentRequest request, String region) {
        String effectiveRegion = effectiveRegion(region);
        String name = request.name();
        if (isBlank(name)) {
            throw new AwsException("InvalidParameterValue", "BlueGreenDeploymentName is required.", 400);
        }
        if (name.length() > MAX_BLUE_GREEN_DEPLOYMENT_NAME || !BLUE_GREEN_DEPLOYMENT_NAME.matcher(name).matches()) {
            throw new AwsException("InvalidParameterValue",
                    "BlueGreenDeploymentName must be 1 to " + MAX_BLUE_GREEN_DEPLOYMENT_NAME
                    + " letters, digits or hyphens, start with a letter, and not end with or "
                    + "contain two consecutive hyphens.", 400);
        }
        if (isBlank(request.source())) {
            throw new AwsException("InvalidParameterValue", "Source is required.", 400);
        }
        if (!isBlank(request.targetDbClusterParameterGroupName())) {
            throw new AwsException("InvalidParameterCombination",
                    "TargetDBClusterParameterGroupName applies only to a DB cluster source.", 400);
        }

        String provisioningKey = "bgd:" + currentAccountId() + ":" + effectiveRegion + ":" + name;
        if (!provisioningIds.add(provisioningKey)) {
            throw blueGreenDeploymentAlreadyExists(name);
        }
        try {
            return doCreateBlueGreenDeployment(request, effectiveRegion);
        } finally {
            provisioningIds.remove(provisioningKey);
        }
    }

    private BlueGreenDeployment doCreateBlueGreenDeployment(BlueGreenDeploymentRequest request, String region) {
        String name = request.name();
        DbInstance blue;
        String sourceKey;
        synchronized (this) {
            if (findBlueGreenDeploymentByName(region, name) != null) {
                throw blueGreenDeploymentAlreadyExists(name);
            }
            blue = resolveBlueGreenSource(request.source(), region);
            requireBlueGreenSourceSupported(blue, region);
            // The membership check above sees only finished deployments, so a second create naming
            // the same source while the first is still copying data is stopped here. Taken under
            // the same lock, so a delete of the source either ran first or sees this and refuses.
            sourceKey = blueGreenSourceKey(blue.getDbInstanceArn());
            if (!provisioningIds.add(sourceKey)) {
                throw new AwsException("InvalidDBInstanceState",
                        "DB instance " + blue.getDbInstanceIdentifier()
                        + " is already the source of a blue/green deployment being created.", 400);
            }
        }
        try {
            return provisionBlueGreenDeployment(request, blue, region);
        } finally {
            provisioningIds.remove(sourceKey);
        }
    }

    private BlueGreenDeployment provisionBlueGreenDeployment(
            BlueGreenDeploymentRequest request, DbInstance blue, String region) {
        String name = request.name();
        String blueId = blue.getDbInstanceIdentifier();

        String sourceVersion = blue.getEngineVersion();
        String targetVersion = firstNonBlank(request.targetEngineVersion(), sourceVersion);
        if (sourceVersion != null && RdsEngineCatalog.compareVersions(targetVersion, sourceVersion) < 0) {
            throw new AwsException("InvalidParameterCombination",
                    "TargetEngineVersion " + targetVersion + " is lower than the source engine version "
                    + sourceVersion + ".", 400);
        }
        String engineParam = blue.getEngineIdentifier() != null
                ? blue.getEngineIdentifier() : blue.getEngine().name().toLowerCase(Locale.ROOT);
        boolean sameFamily = Objects.equals(
                expectedClusterParameterGroupFamily(engineParam, sourceVersion),
                expectedClusterParameterGroupFamily(engineParam, targetVersion));
        String parameterGroupName = !isBlank(request.targetDbParameterGroupName())
                ? request.targetDbParameterGroupName()
                : sameFamily ? blue.getParameterGroupName() : null;
        if (!isBlank(request.targetDbParameterGroupName())) {
            getDbParameterGroup(request.targetDbParameterGroupName(), region);
        }

        if (request.targetAllocatedStorage() != null && request.targetAllocatedStorage() <= 0) {
            throw new AwsException("InvalidParameterValue",
                    "TargetAllocatedStorage must be a positive number of GiB.", 400);
        }
        String greenId = greenInstanceIdentifier(blueId);
        DbInstanceSettings settings = new DbInstanceSettings(
                blue.isStorageEncrypted() ? Boolean.TRUE : null,
                blue.isStorageEncrypted() ? blue.getKmsKeyId() : null,
                blue.getBackupRetentionPeriod(), blue.getPreferredBackupWindow(),
                blue.getPreferredMaintenanceWindow(), blue.isCopyTagsToSnapshot())
                .withStorageType(firstNonBlank(request.targetStorageType(), blue.getStorageType()))
                .withCaCertificateIdentifier(blue.getCaCertificateIdentifier());
        DbInstance green = createDbInstance(greenId, engineParam, targetVersion,
                blue.getMasterUsername(), blue.getMasterPassword(), blue.getDbName(),
                firstNonBlank(request.targetDbInstanceClass(), blue.getDbInstanceClass()),
                request.targetAllocatedStorage() != null
                        ? request.targetAllocatedStorage() : blue.getAllocatedStorage(),
                blue.isIamDatabaseAuthenticationEnabled(), parameterGroupName,
                blue.getDbSubnetGroupName(), null, blue.getAvailabilityZone(), blue.isMultiAz(),
                false, null, blue.getTags(), blue.getVpcSecurityGroupIds(), blue.getOptionGroupName(),
                region, blue.isAutoMinorVersionUpgrade(), settings, blue.isPubliclyAccessible(),
                portFromSource(null, portOf(blue)), false);

        linkReadReplica(blue, green);
        if (!config.services().rds().mock()
                && blue.getContainerId() != null && green.getContainerId() != null) {
            try {
                copyInstanceData(blue, green);
            } catch (Exception e) {
                try {
                    deleteDbInstance(greenId, region);
                } catch (RuntimeException cleanupError) {
                    e.addSuppressed(cleanupError);
                }
                AwsException failure = new AwsException("InvalidDBInstanceState",
                        "Failed to initialise green DB instance " + greenId + " from " + blueId + ": "
                        + e.getMessage(), 400);
                failure.initCause(e);
                throw failure;
            }
        }

        synchronized (this) {
            green.setStatus(DbInstanceStatus.AVAILABLE);
            putInstanceForScope(accountIdFromArn(green.getDbInstanceArn()), region, greenId, green);

            BlueGreenDeployment deployment = new BlueGreenDeployment();
            String id = "bgd-" + randomLowercase(16);
            deployment.setBlueGreenDeploymentIdentifier(id);
            deployment.setBlueGreenDeploymentName(name);
            deployment.setBlueGreenDeploymentArn(regionResolver.buildArn("rds", region, "deployment:" + id));
            deployment.setSource(blue.getDbInstanceArn());
            deployment.setTarget(green.getDbInstanceArn());
            deployment.setStatus(BlueGreenDeployment.AVAILABLE);
            deployment.getSwitchoverDetails().add(new BlueGreenDeployment.SwitchoverDetail(
                    blue.getDbInstanceArn(), green.getDbInstanceArn(), BlueGreenDeployment.AVAILABLE));
            deployment.getTasks().add(new BlueGreenDeployment.Task("CREATING_READ_REPLICA_OF_SOURCE", "COMPLETED"));
            if (!Objects.equals(targetVersion, sourceVersion)) {
                deployment.getTasks().add(new BlueGreenDeployment.Task("DB_ENGINE_VERSION_UPGRADE", "COMPLETED"));
            }
            deployment.getTasks().add(new BlueGreenDeployment.Task("CONFIGURE_BACKUPS", "COMPLETED"));
            deployment.setTags(request.tags());
            deployment.setCreateTime(Instant.now());
            blueGreenDeployments.put(blueGreenDeploymentKey(region, id), deployment);
            LOG.infov("Blue/green deployment {0} created: {1} -> {2}", id, blueId, greenId);
            return deployment;
        }
    }

    /**
     * Switches the green instance into production. Green takes the blue instance's identifier,
     * ARN and endpoint, so clients reconnect to the same address and reach the new database; the
     * blue instance is renamed {@code <name>-old<n>}, moves to the endpoint green had, and stays
     * running. Blue's tags replace green's, as on AWS. The switchover completes before the
     * response, so {@code SwitchoverTimeout} is validated and otherwise has nothing to bound.
     */
    public synchronized BlueGreenDeployment switchoverBlueGreenDeployment(
            String identifier, Integer switchoverTimeout, String region) {
        String effectiveRegion = effectiveRegion(region);
        if (switchoverTimeout != null
                && (switchoverTimeout < MIN_SWITCHOVER_TIMEOUT || switchoverTimeout > MAX_SWITCHOVER_TIMEOUT)) {
            throw new AwsException("InvalidParameterValue",
                    "SwitchoverTimeout must be between " + MIN_SWITCHOVER_TIMEOUT + " and "
                    + MAX_SWITCHOVER_TIMEOUT + " seconds.", 400);
        }
        // Refreshed first, so a member deleted or promoted since the last describe is caught here.
        BlueGreenDeployment deployment = refreshBlueGreenStatus(
                effectiveRegion, requireBlueGreenDeployment(effectiveRegion, identifier));
        if (!BlueGreenDeployment.AVAILABLE.equals(deployment.getStatus())) {
            throw new AwsException("InvalidBlueGreenDeploymentStateFault",
                    "Blue/green deployment " + deployment.getBlueGreenDeploymentIdentifier()
                    + " is " + deployment.getStatus() + " and can't be switched over.", 400);
        }
        String accountId = currentAccountId();
        DbInstance blue = findInstanceByArn(accountId, effectiveRegion, deployment.getSource());
        DbInstance green = findInstanceByArn(accountId, effectiveRegion, deployment.getTarget());
        for (DbInstance member : new DbInstance[] {blue, green}) {
            if (member.getStatus() != DbInstanceStatus.AVAILABLE) {
                throw new AwsException("InvalidBlueGreenDeploymentStateFault",
                        "DB instance " + member.getDbInstanceIdentifier() + " is not in available state.", 400);
            }
        }

        String blueId = blue.getDbInstanceIdentifier();
        String greenId = green.getDbInstanceIdentifier();
        String blueArn = blue.getDbInstanceArn();
        String greenArn = green.getDbInstanceArn();
        String oldId = oldBlueIdentifier(accountId, effectiveRegion, blueId);
        String oldArn = regionResolver.buildArn("rds", effectiveRegion, "db:" + oldId);
        boolean mock = config.services().rds().mock();

        if (!mock) {
            proxyManager.stopProxy(rdsResourceRelayKey(blueArn, blueId));
            proxyManager.stopProxy(rdsResourceRelayKey(greenArn, greenId));
        }
        unlinkReadReplica(green);

        DbEndpoint blueEndpoint = blue.getEndpoint();
        int bluePort = blue.getProxyPort();
        // The Port an endpoint advertises moves with it, so a rebuilt endpoint keeps reporting it.
        Integer blueRequestedPort = blue.getRequestedPort();
        blue.setEndpoint(green.getEndpoint());
        blue.setProxyPort(green.getProxyPort());
        blue.setRequestedPort(green.getRequestedPort());
        green.setEndpoint(blueEndpoint);
        green.setProxyPort(bluePort);
        green.setRequestedPort(blueRequestedPort);
        // An endpoint in the VPC moves too: its relay forwards to the proxy port that moved with it.
        swapVpcEndpoints(blue, green);

        // Blue moves off its ARN first, so it is free when green takes it.
        deleteInstanceForScope(accountId, effectiveRegion, blueId);
        deleteInstanceForScope(accountId, effectiveRegion, greenId);
        containerManager.renameRuntime(blueArn, oldArn, oldId);
        containerManager.renameRuntime(greenArn, blueArn, blueId);
        blue.setDbInstanceIdentifier(oldId);
        blue.setDbInstanceArn(oldArn);
        green.setDbInstanceIdentifier(blueId);
        green.setDbInstanceArn(blueArn);
        green.setTags(new LinkedHashMap<>(blue.getTags()));
        // An endpoint in the VPC is named after its instance, so each takes the name of its new identifier.
        for (DbInstance member : new DbInstance[] {blue, green}) {
            if (RdsEndpointAddresses.inVpc(member)) {
                member.setEndpoint(instanceEndpoint(member, member.getProxyPort()));
                if (endpointAddresses != null) {
                    endpointAddresses.remember(member, accountId, effectiveRegion);
                }
            }
        }
        putInstanceForScope(accountId, effectiveRegion, oldId, blue);
        putInstanceForScope(accountId, effectiveRegion, blueId, green);

        if (!mock) {
            startInstanceRelay(blue);
            startInstanceRelay(green);
        }

        deployment.setSource(oldArn);
        deployment.setTarget(blueArn);
        deployment.setStatus(BlueGreenDeployment.SWITCHOVER_COMPLETED);
        deployment.setSwitchoverDetails(List.of(new BlueGreenDeployment.SwitchoverDetail(
                oldArn, blueArn, BlueGreenDeployment.SWITCHOVER_COMPLETED)));
        blueGreenDeployments.put(blueGreenDeploymentKey(effectiveRegion,
                deployment.getBlueGreenDeploymentIdentifier()), deployment);
        LOG.infov("Blue/green deployment {0} switched over: {1} is now {2}, {3} is now {1}",
                deployment.getBlueGreenDeploymentIdentifier(), blueId, oldId, greenId);
        return deployment;
    }

    private static void swapVpcEndpoints(DbInstance blue, DbInstance green) {
        String blueId = blue.getVpcEndpointId();
        String blueSubnetId = blue.getVpcEndpointSubnetId();
        String blueAddress = blue.getVpcEndpointAddress();
        blue.setVpcEndpointId(green.getVpcEndpointId());
        blue.setVpcEndpointSubnetId(green.getVpcEndpointSubnetId());
        blue.setVpcEndpointAddress(green.getVpcEndpointAddress());
        green.setVpcEndpointId(blueId);
        green.setVpcEndpointSubnetId(blueSubnetId);
        green.setVpcEndpointAddress(blueAddress);
        List<String> blueStale = blue.getStaleVpcEndpointIds();
        blue.setStaleVpcEndpointIds(green.getStaleVpcEndpointIds());
        green.setStaleVpcEndpointIds(blueStale);
    }

    /**
     * Deletes the deployment record. With {@code deleteTarget} the green instance is deleted too,
     * which AWS allows only before a switchover; without it the green instance is kept as a
     * standalone instance, as RDS for PostgreSQL leaves it. The blue instance is not touched.
     */
    public synchronized BlueGreenDeployment deleteBlueGreenDeployment(
            String identifier, Boolean deleteTarget, String region) {
        String effectiveRegion = effectiveRegion(region);
        BlueGreenDeployment deployment = requireBlueGreenDeployment(effectiveRegion, identifier);
        String status = deployment.getStatus();
        if (BlueGreenDeployment.SWITCHOVER_IN_PROGRESS.equals(status)
                || BlueGreenDeployment.DELETING.equals(status)) {
            throw new AwsException("InvalidBlueGreenDeploymentStateFault",
                    "Blue/green deployment " + deployment.getBlueGreenDeploymentIdentifier()
                    + " is " + status + " and can't be deleted.", 400);
        }
        boolean switchedOver = BlueGreenDeployment.SWITCHOVER_COMPLETED.equals(status);
        if (Boolean.TRUE.equals(deleteTarget) && switchedOver) {
            throw new AwsException("InvalidBlueGreenDeploymentStateFault",
                    "DeleteTarget can't be specified after blue/green deployment "
                    + deployment.getBlueGreenDeploymentIdentifier() + " has switched over.", 400);
        }
        if (!switchedOver) {
            DbInstance green = findInstanceByArnOrNull(currentAccountId(), effectiveRegion, deployment.getTarget());
            if (green != null) {
                if (Boolean.TRUE.equals(deleteTarget)) {
                    deleteDbInstance(green.getDbInstanceIdentifier(), effectiveRegion);
                } else {
                    unlinkReadReplica(green);
                    putInstanceForScope(currentAccountId(), effectiveRegion,
                            green.getDbInstanceIdentifier(), green);
                }
            }
        }
        blueGreenDeployments.delete(blueGreenDeploymentKey(effectiveRegion,
                deployment.getBlueGreenDeploymentIdentifier()));
        deployment.setStatus(BlueGreenDeployment.DELETING);
        deployment.setDeleteTime(Instant.now());
        return deployment;
    }

    /**
     * The deployments in the Region, or the one the identifier names, narrowed by the four
     * documented filters and paged by identifier. Before switchover a deployment whose blue or
     * green instance is gone, or whose green instance was promoted, reports
     * {@code INVALID_CONFIGURATION}, as AWS does.
     */
    public synchronized BlueGreenDeploymentPage describeBlueGreenDeployments(
            String region, String identifier, Map<String, List<String>> filters,
            Integer maxRecords, String marker) {
        String effectiveRegion = effectiveRegion(region);
        requireValidMaxRecords(maxRecords);
        for (String filterName : filters.keySet()) {
            if (!BLUE_GREEN_FILTERS.contains(filterName)) {
                throw new AwsException("InvalidParameterValue",
                        "Unrecognized filter name: " + filterName + ".", 400);
            }
        }
        List<BlueGreenDeployment> all;
        if (!isBlank(identifier)) {
            all = List.of(requireBlueGreenDeployment(effectiveRegion, identifier));
        } else {
            all = blueGreenDeployments.scan(k -> k.startsWith(blueGreenDeploymentKey(effectiveRegion, "")))
                    .stream()
                    .sorted(Comparator.comparing(BlueGreenDeployment::getBlueGreenDeploymentIdentifier))
                    .toList();
        }
        List<BlueGreenDeployment> matching = all.stream()
                .filter(d -> matchesBlueGreenFilter(filters, "blue-green-deployment-identifier",
                        d.getBlueGreenDeploymentIdentifier()))
                .filter(d -> matchesBlueGreenFilter(filters, "blue-green-deployment-name",
                        d.getBlueGreenDeploymentName()))
                .filter(d -> matchesBlueGreenFilter(filters, "source", d.getSource()))
                .filter(d -> matchesBlueGreenFilter(filters, "target", d.getTarget()))
                .map(d -> refreshBlueGreenStatus(effectiveRegion, d))
                .toList();
        int from = 0;
        if (!isBlank(marker)) {
            while (from < matching.size()
                    && matching.get(from).getBlueGreenDeploymentIdentifier().compareTo(marker) <= 0) {
                from++;
            }
        }
        int limit = maxRecords == null ? DEFAULT_MAX_RECORDS : maxRecords;
        int to = Math.min(matching.size(), from + limit);
        List<BlueGreenDeployment> page = matching.subList(Math.min(from, matching.size()), to);
        String next = to < matching.size() && !page.isEmpty()
                ? page.getLast().getBlueGreenDeploymentIdentifier() : null;
        return new BlueGreenDeploymentPage(page, next);
    }

    private static boolean matchesBlueGreenFilter(Map<String, List<String>> filters, String name, String value) {
        List<String> wanted = filters.get(name);
        return wanted == null || wanted.isEmpty() || wanted.contains(value);
    }

    private BlueGreenDeployment refreshBlueGreenStatus(String region, BlueGreenDeployment deployment) {
        if (!BlueGreenDeployment.AVAILABLE.equals(deployment.getStatus())) {
            return deployment;
        }
        String accountId = currentAccountId();
        DbInstance blue = findInstanceByArnOrNull(accountId, region, deployment.getSource());
        DbInstance green = findInstanceByArnOrNull(accountId, region, deployment.getTarget());
        String memberStatus = blue == null ? "MISSING_SOURCE"
                : green == null ? "MISSING_TARGET"
                : !blue.getDbInstanceIdentifier().equals(green.getReadReplicaSourceDbInstanceIdentifier())
                        ? BlueGreenDeployment.INVALID_CONFIGURATION : null;
        if (memberStatus == null) {
            return deployment;
        }
        deployment.setStatus(BlueGreenDeployment.INVALID_CONFIGURATION);
        if (!BlueGreenDeployment.INVALID_CONFIGURATION.equals(memberStatus)) {
            deployment.setSwitchoverDetails(List.of(new BlueGreenDeployment.SwitchoverDetail(
                    deployment.getSource(), deployment.getTarget(), memberStatus)));
        }
        blueGreenDeployments.put(blueGreenDeploymentKey(region,
                deployment.getBlueGreenDeploymentIdentifier()), deployment);
        return deployment;
    }

    /** The Source of a create request: the ARN of a DB instance in this account and Region. */
    private DbInstance resolveBlueGreenSource(String source, String region) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(source);
        } catch (IllegalArgumentException malformed) {
            throw new AwsException("InvalidParameterValue",
                    "Source must be the ARN of a DB instance: " + source, 400);
        }
        String resource = arn.resource();
        int sep = resource.indexOf(':');
        if (!"rds".equals(arn.service()) || sep < 0) {
            throw new AwsException("InvalidParameterValue",
                    "Source must be the ARN of a DB instance: " + source, 400);
        }
        String type = resource.substring(0, sep);
        String id = resource.substring(sep + 1);
        boolean local = region.equals(arn.region()) && currentAccountId().equals(arn.accountId());
        if ("cluster".equals(type)) {
            if (!local || findClusterForScope(currentAccountId(), region, id) == null) {
                throw new AwsException("DBClusterNotFoundFault", "DB cluster " + id + " not found.", 404);
            }
            throw new AwsException("SourceClusterNotSupportedFault",
                    "Floci supports blue/green deployments for DB instances only, not DB cluster " + id + ".", 400);
        }
        if (!"db".equals(type)) {
            throw new AwsException("InvalidParameterValue",
                    "Source must be the ARN of a DB instance: " + source, 400);
        }
        DbInstance instance = local ? findInstanceForScope(currentAccountId(), region, id) : null;
        if (instance == null || !source.equals(instance.getDbInstanceArn())) {
            throw new AwsException("DBInstanceNotFound", "DB instance " + id + " not found.", 404);
        }
        return instance;
    }

    private void requireBlueGreenSourceSupported(DbInstance blue, String region) {
        String id = blue.getDbInstanceIdentifier();
        // Ahead of the replica check: a blue instance already has its green copy as a replica.
        String arn = blue.getDbInstanceArn();
        for (BlueGreenDeployment existing : blueGreenDeployments.scan(
                k -> k.startsWith(blueGreenDeploymentKey(region, "")))) {
            if (!BlueGreenDeployment.SWITCHOVER_COMPLETED.equals(existing.getStatus())
                    && (arn.equals(existing.getSource()) || arn.equals(existing.getTarget()))) {
                throw new AwsException("InvalidDBInstanceState",
                        "DB instance " + id + " is already part of blue/green deployment "
                        + existing.getBlueGreenDeploymentIdentifier() + ".", 400);
            }
        }
        if (!isBlank(blue.getDbClusterIdentifier())) {
            throw new AwsException("SourceDatabaseNotSupportedFault",
                    "DB instance " + id + " belongs to DB cluster " + blue.getDbClusterIdentifier()
                    + "; Floci supports blue/green deployments for standalone DB instances only.", 400);
        }
        if (!BLUE_GREEN_ENGINES.contains(blue.getEngine())) {
            throw new AwsException("SourceDatabaseNotSupportedFault",
                    "Blue/green deployments are not supported for engine "
                    + blue.getEngine().name().toLowerCase(Locale.ROOT) + ".", 400);
        }
        if (blue.getReadReplicaSourceDbInstanceIdentifier() != null
                || !blue.getReadReplicaDbInstanceIdentifiers().isEmpty()) {
            throw new AwsException("SourceDatabaseNotSupportedFault",
                    "DB instance " + id + " is a read replica or has read replicas; Floci does not "
                    + "support blue/green deployments for replicated DB instances.", 400);
        }
        if (blue.getMasterUserSecretArn() != null) {
            throw new AwsException("SourceDatabaseNotSupportedFault",
                    "Blue/green deployments are not supported for DB instance " + id
                    + " because its master user password is managed in Secrets Manager.", 400);
        }
        if (isRegisteredProxyTarget("RDS_INSTANCE", id, region)) {
            throw new AwsException("SourceDatabaseNotSupportedFault",
                    "DB instance " + id + " is registered with a DB proxy target group; Floci does not "
                    + "support blue/green deployments for DB proxy targets.", 400);
        }
        if (blue.getStatus() != DbInstanceStatus.AVAILABLE) {
            throw new AwsException("InvalidDBInstanceState",
                    "DB instance " + id + " is not in available state.", 400);
        }
        if (blue.getBackupRetentionPeriod() <= 0) {
            throw new AwsException("InvalidDBInstanceState",
                    "Automated backups must be enabled on DB instance " + id
                    + " before it can be the source of a blue/green deployment.", 400);
        }
    }

    /** {@code <blue>-green-<6 random>}, with the blue part shortened to keep it a valid identifier. */
    private String greenInstanceIdentifier(String blueId) {
        return withIdentifierSuffix(blueId, "-green-" + randomLowercase(6));
    }

    /** The first free {@code <name>-old<n>}, shortening the name when the suffix would overflow. */
    private String oldBlueIdentifier(String accountId, String region, String blueId) {
        for (int n = 1; ; n++) {
            String candidate = withIdentifierSuffix(blueId, "-old" + n);
            if (findInstanceForScope(accountId, region, candidate) == null
                    && !scopedKeyExists(instances, accountId, dbResourceKey(region, candidate))) {
                return candidate;
            }
        }
    }

    /**
     * {@code base + suffix}, with {@code base} shortened so the result fits the identifier limit
     * and trimmed of trailing hyphens, which would otherwise leave an invalid double hyphen.
     */
    private static String withIdentifierSuffix(String base, String suffix) {
        String head = base.length() + suffix.length() > MAX_DB_INSTANCE_IDENTIFIER
                ? base.substring(0, MAX_DB_INSTANCE_IDENTIFIER - suffix.length()) : base;
        while (head.endsWith("-")) {
            head = head.substring(0, head.length() - 1);
        }
        return head + suffix;
    }

    private static String blueGreenSourceKey(String sourceArn) {
        return "bgd-source:" + sourceArn;
    }

    private static String randomLowercase(int length) {
        SecureRandom random = new SecureRandom();
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(BLUE_GREEN_ID_ALPHABET.charAt(random.nextInt(BLUE_GREEN_ID_ALPHABET.length())));
        }
        return value.toString();
    }

    /** Copies the source's databases into the target with the dump and restore snapshots use. */
    private void copyInstanceData(DbInstance source, DbInstance target) {
        if (source.getEngine() == DatabaseEngine.POSTGRES) {
            String dump = containerManager.createPostgresSnapshot(
                    source.getContainerId(), source.getMasterUsername());
            containerManager.restorePostgresSnapshot(
                    target.getContainerId(), target.getMasterUsername(), dump);
        } else {
            String dump = containerManager.createMysqlSnapshot(source.getEngine(), source.getContainerId(),
                    source.getMasterUsername(), source.getMasterPassword());
            containerManager.restoreMysqlSnapshot(target.getEngine(), target.getContainerId(),
                    target.getMasterUsername(), target.getMasterPassword(), dump);
        }
    }

    /** Starts the auth relay that publishes an instance's endpoint, when it has a backend to reach. */
    private void startInstanceRelay(DbInstance instance) {
        if (!hasBackend(instance.getContainerHost(), instance.getContainerPort()) || instance.getEndpoint() == null) {
            return;
        }
        String id = instance.getDbInstanceIdentifier();
        String effectiveMasterUser = instance.getMasterUsername() != null ? instance.getMasterUsername() : "root";
        String accountId = accountIdFromArn(instance.getDbInstanceArn());
        String instanceRegion = regionResolver.regionOf(instance.getDbInstanceArn());
        InstanceBackendIdentity backendIdentity = instanceBackendIdentity(instance);
        proxyManager.startProxy(rdsResourceRelayKey(instance.getDbInstanceArn(), id),
                backendIdentity.runtimeId(),
                instance.getEngine(),
                instance.isIamDatabaseAuthenticationEnabled(),
                instance.getProxyPort(), instance.getContainerHost(), instance.getContainerPort(),
                instance.getEndpoint().address(),
                effectiveMasterUser, instance.getMasterPassword(), instance.getDbName(),
                (user, pw) -> validateDbPasswordForScope(accountId, instanceRegion, id, user, pw),
                proxyBinding(instance.getEngine(), instance.getEndpoint().address(),
                        instance.getEndpoint().port(), instanceRegion, accountId,
                        backendIdentity.dbUserResourceId()));
    }

    private DbInstance findInstanceByArn(String accountId, String region, String arn) {
        DbInstance instance = findInstanceByArnOrNull(accountId, region, arn);
        if (instance == null) {
            throw new AwsException("InvalidBlueGreenDeploymentStateFault",
                    "DB instance " + arn + " of the blue/green deployment no longer exists.", 400);
        }
        return instance;
    }

    private DbInstance findInstanceByArnOrNull(String accountId, String region, String arn) {
        if (arn == null) {
            return null;
        }
        String id = arn.substring(arn.lastIndexOf(':') + 1);
        DbInstance instance = findInstanceForScope(accountId, region, id);
        return instance != null && arn.equals(instance.getDbInstanceArn()) ? instance : null;
    }

    private BlueGreenDeployment findBlueGreenDeploymentByName(String region, String name) {
        return blueGreenDeployments.scan(k -> k.startsWith(blueGreenDeploymentKey(region, ""))).stream()
                .filter(d -> name.equals(d.getBlueGreenDeploymentName()))
                .findFirst()
                .orElse(null);
    }

    private BlueGreenDeployment requireBlueGreenDeployment(String region, String identifier) {
        if (isBlank(identifier)) {
            throw new AwsException("InvalidParameterValue", "BlueGreenDeploymentIdentifier is required.", 400);
        }
        return blueGreenDeployments.get(blueGreenDeploymentKey(region, identifier))
                .orElseThrow(() -> new AwsException("BlueGreenDeploymentNotFoundFault",
                        "Blue/green deployment " + identifier + " not found.", 404));
    }

    private static AwsException blueGreenDeploymentAlreadyExists(String name) {
        return new AwsException("BlueGreenDeploymentAlreadyExistsFault",
                "Blue/green deployment " + name + " already exists.", 400);
    }

    private static String blueGreenDeploymentKey(String region, String identifier) {
        return "bgd::" + region + "::" + identifier;
    }

    private static String clusterEndpointKey(String region, String endpointId) {
        return "cep::" + region + "::" + endpointId;
    }

    private static String eventSubscriptionKey(String region, String subscriptionName) {
        return "es::" + region + "::" + subscriptionName;
    }

}

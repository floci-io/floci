package io.floci.aws.services.docdb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.docdb.container.DocDbContainerHandle;
import io.floci.aws.services.docdb.container.DocDbContainerManager;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbClusterSettings;
import io.floci.aws.services.docdb.model.DocDbClusterSnapshot;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.docdb.model.DocDbInstanceSettings;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.rds.RdsSecurityGroups;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

@ApplicationScoped
public class DocDbService {

    private static final Logger LOG = Logger.getLogger(DocDbService.class);
    private static final String ENGINE_VERSION_DEFAULT = "5.0.0";

    /** The engine versions a live account lists for docdb, each with its parameter group family. */
    static final Map<String, String> ENGINE_VERSION_FAMILIES = Map.of(
            "3.6.0", "docdb3.6",
            "4.0.0", "docdb4.0",
            "5.0.0", "docdb5.0",
            "5.0.1", "docdb5.0",
            "8.0.0", "docdb8.0",
            "8.0.1", "docdb8.0");
    private static final int MONGO_PORT = 27017;

    private final StorageBackend<String, DocDbCluster> clusters;
    private final StorageBackend<String, DocDbInstance> instances;
    private final StorageBackend<String, DocDbClusterSnapshot> snapshots;
    /** Snapshot archives, keyed like the snapshot records they belong to. */
    private final StorageBackend<String, String> snapshotData;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final DocDbContainerManager containerManager;
    // DocumentDB subnet groups and cluster parameter groups are the RDS records reached through
    // the rds scope; security groups are EC2's; a KMS key is resolved to its ARN as on AWS
    private final RdsService rdsService;
    private final Ec2Service ec2Service;
    private final KmsService kmsService;
    /**
     * One monitor per stored record, taken by everything that writes it. A tag update is a
     * read-modify-write, so without a lock shared with delete it can put a deleted cluster back.
     */
    /**
     * One monitor per record, taken by everything that writes it, and retired with the record.
     *
     * <p>Retiring one means a straggler can hold the old monitor while a later caller takes a new
     * one for the same key, so a write must not depend on the monitor alone for its safety: the
     * writes that can outlive a delete check the record under the key is still theirs.
     */
    private final ConcurrentHashMap<String, Object> writeLocks = new ConcurrentHashMap<>();
    /** The clusters whose containers the startup restore is bringing back, by account and storage key. */
    private final Set<String> restoringClusters = ConcurrentHashMap.newKeySet();

    /**
     * Storage key for a record: AWS scopes these identifiers per region, so the region is part of
     * the key rather than something read back off the record. The shape matches
     * {@code RdsService.dbResourceKey}, which solves the same problem for the same identifiers.
     */
    private String key(String id) {
        return key(regionResolver.getRegion(), id);
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }

    /**
     * A cluster in one region, migrating a record written before regions were part of the key.
     *
     * <p>Such a record was created when every ARN came from the configured default region, so that
     * is the region it belongs to — the same assumption the ARN backfill makes. It is moved under
     * its regional key on first read, so the unscoped key is not consulted again.
     */
    private Optional<DocDbCluster> findCluster(String region, String id) {
        Optional<DocDbCluster> scoped = clusters.get(key(region, id));
        if (scoped.isPresent() || !region.equals(regionResolver.getDefaultRegion())) {
            return scoped;
        }
        // Under the record's monitor, and read again inside it: the move is a read-modify-write,
        // so a delete landing between the two would otherwise be undone by writing the record
        // back under its new key. Monitors are reentrant, so callers already holding this one —
        // delete among them — pass straight through.
        synchronized (lockFor("cluster:" + key(region, id))) {
            Optional<DocDbCluster> legacy = clusters.get(id);
            legacy.ifPresent(cluster -> {
                clusters.put(key(region, id), cluster);
                clusters.delete(id);
                LOG.debugv("Moved DocDB cluster {0} under its {1} key", id, region);
            });
            return legacy;
        }
    }

    private Optional<DocDbInstance> findInstance(String region, String id) {
        Optional<DocDbInstance> scoped = instances.get(key(region, id));
        if (scoped.isPresent() || !region.equals(regionResolver.getDefaultRegion())) {
            return scoped;
        }
        synchronized (lockFor("instance:" + key(region, id))) {
            Optional<DocDbInstance> legacy = instances.get(id);
            legacy.ifPresent(instance -> {
                instances.put(key(region, id), instance);
                instances.delete(id);
                LOG.debugv("Moved DocDB instance {0} under its {1} key", id, region);
            });
            return legacy;
        }
    }

    /**
     * Writes a record filled in on read, unless it has been deleted meanwhile.
     *
     * <p>Filling a field in on read is still a write, and a read is not otherwise serialised
     * against a delete — so without the record's monitor and a second look inside it, a reader
     * that started before a delete puts the record back after it.
     */
    private <T> void persistIfStillPresent(StorageBackend<String, T> store, String monitor,
                                           String key, T record) {
        // Two things, because a field filled in on read is still a write. The monitor is the one
        // every other writer of this record takes — naming it differently would be no mutual
        // exclusion at all — and the record stored under the key has to still be this record, so
        // that a delete, or a delete and a re-create under the same name, is not written over.
        synchronized (lockFor(monitor)) {
            if (store.get(key).orElse(null) == record) {
                store.put(key, record);
            }
        }
    }

    /**
     * Every record of one kind in one region, including any not yet moved under a regional key.
     *
     * <p>Two scans of a store a migration is moving records within can each miss what the other
     * sees, so the unscoped keys are read first and the regional ones second: a record the first
     * scan misses has been moved already, which the second scan therefore sees, and one the second
     * misses had not been moved when the first ran. Anything seen twice is one record caught
     * mid-move, so the list is reduced by identifier.
     */
    private <T> List<T> inRegion(StorageBackend<String, T> store, String region,
                                 Function<T, String> identifier) {
        Map<String, T> found = new LinkedHashMap<>();
        if (region.equals(regionResolver.getDefaultRegion())) {
            store.scan(k -> !k.contains("::")).forEach(r -> found.put(identifier.apply(r), r));
        }
        store.scan(k -> k.startsWith(region + "::")).forEach(r -> found.put(identifier.apply(r), r));
        return List.copyOf(found.values());
    }

    @Inject
    public DocDbService(EmulatorConfig config,
                        RegionResolver regionResolver,
                        DocDbContainerManager containerManager,
                        StorageFactory storageFactory,
                        RdsService rdsService,
                        Ec2Service ec2Service,
                        KmsService kmsService) {
        this.config = config;
        this.regionResolver = regionResolver;
        this.containerManager = containerManager;
        this.rdsService = rdsService;
        this.ec2Service = ec2Service;
        this.kmsService = kmsService;
        this.clusters = storageFactory.create("docdb", "docdb-clusters.json",
                new TypeReference<Map<String, DocDbCluster>>() {});
        this.instances = storageFactory.create("docdb", "docdb-instances.json",
                new TypeReference<Map<String, DocDbInstance>>() {});
        this.snapshots = storageFactory.create("docdb", "docdb-cluster-snapshots.json",
                new TypeReference<Map<String, DocDbClusterSnapshot>>() {});
        this.snapshotData = storageFactory.create("docdb", "docdb-cluster-snapshot-data.json",
                new TypeReference<Map<String, String>>() {});
    }

    // ── Clusters ──────────────────────────────────────────────────────────────

    public DocDbCluster createDbCluster(String id, String engineVersion,
                                        String masterUsername, String masterPassword,
                                        boolean iamEnabled) {
        return createDbCluster(id, engineVersion, masterUsername, masterPassword, iamEnabled,
                DocDbClusterSettings.defaults(), Map.of());
    }

    public DocDbCluster createDbCluster(String id, String engineVersion,
                                        String masterUsername, String masterPassword,
                                        boolean iamEnabled, DocDbClusterSettings settings,
                                        Map<String, String> tags) {
        String region = regionResolver.getRegion();
        settings.validate();
        String effectiveEngineVersion = requireKnownEngineVersion(engineVersion);
        // every reference checked and every default chosen before a container is started
        DocDbClusterSettings resolved = resolveClusterSettings(settings, null, effectiveEngineVersion, region);
        synchronized (lockFor("cluster:" + key(region, id))) {
            if (findCluster(region, id).isPresent()) {
                throw new AwsException("DBClusterAlreadyExistsFault",
                        "DocDB cluster " + id + " already exists.", 400);
            }

            DocDbCluster cluster = new DocDbCluster();
            cluster.setDbClusterIdentifier(id);
            cluster.setStatus("available");
            cluster.setEngineVersion(effectiveEngineVersion);
            cluster.setMasterUsername(masterUsername);
            cluster.setIamDatabaseAuthenticationEnabled(iamEnabled);
            cluster.setDbClusterArn(regionResolver.buildArn("rds", region, "cluster:" + id));
            cluster.setDbClusterResourceId("cluster-" + UUID.randomUUID().toString()
                    .replace("-", "").substring(0, 24).toUpperCase());
            cluster.setCreatedAt(Instant.now());
            cluster.setDbClusterMembers(new ArrayList<>());
            resolved.applyTo(cluster);
            if (tags != null && !tags.isEmpty()) {
                cluster.setTags(new LinkedHashMap<>(tags));
            }

            if (config.services().docdb().mock()) {
                LOG.infov("Creating DocDB cluster {0} in mock mode (no container)", id);
                cluster.setEndpoint("localhost");
                cluster.setReaderEndpoint("localhost");
                cluster.setPort(MONGO_PORT);
            } else {
                String image = config.services().docdb().defaultImage();
                LOG.infov("Creating DocDB cluster {0}, image={1}", id, image);
                if (!"memory".equals(config.storage().mode())) {
                    cluster.setVolumeId(UUID.randomUUID().toString());
                }
                cluster.setMasterPassword(masterPassword);
                // A cluster record is metadata: its identifier, ARN and tags need no Docker, so the
                // cluster is created and reaches 'available' even when no daemon is reachable. Only
                // connecting to the database needs the container.
                DocDbContainerHandle handle;
                try {
                    handle = containerManager.tryStart(id, image, masterUsername, masterPassword,
                            region, cluster.getVolumeId());
                } catch (RuntimeException e) {
                    // The cluster is not created, so the volume made for it goes too.
                    containerManager.discardStorage(cluster.getVolumeId());
                    throw e;
                }
                if (handle != null) {
                    cluster.setEndpoint(handle.getHost());
                    cluster.setReaderEndpoint(handle.getHost());
                    cluster.setPort(handle.getPort());
                    cluster.setContainerId(handle.getContainerId());
                    cluster.setContainerHost(handle.getHost());
                    cluster.setContainerPort(handle.getPort());
                } else {
                    cluster.setEndpoint(resolveEndpointHost());
                    cluster.setReaderEndpoint(resolveEndpointHost());
                    cluster.setPort(MONGO_PORT);
                    LOG.warnv("DocDB cluster {0} created without a backing MongoDB container: no "
                            + "Docker daemon is reachable. Metadata operations work; connections to "
                            + "the cluster do not until a daemon appears.", id);
                }
            }

            clusters.put(key(region, id), cluster);
            LOG.infov("DocDB cluster {0} created, endpoint={1}:{2}",
                    id, cluster.getEndpoint(), String.valueOf(cluster.getPort()));
            return cluster;
        }
    }

    /**
     * The settings that will be in effect after the request, with every reference checked the way
     * a live account checks it: the subnet group and cluster parameter group must exist (RDS
     * holds both), each security group must exist, a KMS key is resolved to its ARN. On create
     * ({@code current} null) an omitted value takes the AWS default — the default subnet group,
     * the family's default parameter group, the VPC's default security group, one day of backups
     * and windows clear of each other; on modify it keeps the cluster's.
     */

    private DocDbClusterSettings resolveClusterSettings(DocDbClusterSettings settings, DocDbCluster current,
                                                        String engineVersion, String region) {
        boolean create = current == null;
        String subnetGroup = settings.dbSubnetGroupName();
        DbSubnetGroup namedSubnetGroup = null;
        if (subnetGroup != null && !subnetGroup.isBlank()) {
            if (rdsService == null) {
                throw new IllegalStateException("DocDbService was built without an RdsService");
            }
            try {
                namedSubnetGroup = rdsService.getDbSubnetGroup(subnetGroup, region);
                subnetGroup = namedSubnetGroup.getDbSubnetGroupName();
            } catch (AwsException e) {
                throw new AwsException("DBSubnetGroupNotFoundFault",
                        "DB subnet group '" + RdsService.subnetGroupName(subnetGroup) + "' does not exist.", 404);
            }
        } else if (create) {
            subnetGroup = "default";
        }
        String parameterGroup = settings.dbClusterParameterGroupName();
        if (parameterGroup != null && !parameterGroup.isBlank()) {
            if (rdsService == null) {
                throw new IllegalStateException("DocDbService was built without an RdsService");
            }
            DbClusterParameterGroup group;
            try {
                group = rdsService.getDbClusterParameterGroup(parameterGroup, region);
            } catch (AwsException e) {
                throw new AwsException("DBClusterParameterGroupNotFound",
                        "DBClusterParameterGroup not found: " + parameterGroup, 404);
            }
            requireFamily(group, engineVersion);
        } else if (create) {
            parameterGroup = "default." + parameterGroupFamily(engineVersion);
        } else if (current.getDbClusterParameterGroupName() != null
                && !parameterGroupFamily(engineVersion).equals(parameterGroupFamily(current.getEngineVersion()))) {
            // judged by what RDS holds for the group, never by its name: a custom group may be called anything
            if (rdsService != null && rdsService.isManagedClusterParameterGroup(current.getDbClusterParameterGroupName())) {
                // an engine version change moves a cluster on a default group to the new family's default
                parameterGroup = "default." + parameterGroupFamily(engineVersion);
            } else if (rdsService != null && !parameterGroupFamily(engineVersion).equals(
                    currentParameterGroupFamily(current.getDbClusterParameterGroupName(), region))) {
                throw new AwsException("InvalidParameterCombination", "The current DB cluster parameter group "
                        + current.getDbClusterParameterGroupName() + " is custom. You must explicitly specify a "
                        + "new DB cluster parameter group, either default or custom, for the engine version upgrade.",
                        400);
            }
        }
        List<String> securityGroups = settings.vpcSecurityGroupIds();
        if (securityGroups != null && !securityGroups.isEmpty()) {
            if (ec2Service == null) {
                throw new IllegalStateException("DocDbService was built without an Ec2Service");
            }
            RdsSecurityGroups.requireInVpc(ec2Service, region, securityGroups, null);
        } else if (create) {
            securityGroups = List.of(resolveDefaultSecurityGroupId(ec2Service, region, regionResolver.getAccountId()));
        }
        List<String> zones = create
                ? resolveAvailabilityZones(settings.availabilityZones(), namedSubnetGroup, region) : null;
        String kmsKeyArn = resolveKmsKeyArn(settings.kmsKeyId(), region);
        String[] windows = BackupWindows.effectiveWindows(create, settings.preferredBackupWindow(),
                settings.preferredMaintenanceWindow(),
                create ? null : current.getPreferredBackupWindow(),
                create ? null : current.getPreferredMaintenanceWindow());
        return new DocDbClusterSettings(subnetGroup, parameterGroup, securityGroups,
                settings.storageEncrypted(), kmsKeyArn, settings.backupRetentionPeriod(),
                windows[0], windows[1], settings.deletionProtection(), zones);
    }

    /**
     * A live account reports the region's zones for every cluster, whatever the request names and
     * whatever its subnet group holds. The zones a request names are only checked: each must be a
     * zone of the region and of the subnet group, the default group's being the default VPC's subnets,
     * and the refusal lists the ones that are not.
     */
    private List<String> resolveAvailabilityZones(List<String> requested, DbSubnetGroup namedSubnetGroup,
                                                  String region) {
        if (requested != null && !requested.isEmpty()) {
            List<String> allowed = namedSubnetGroup != null ? subnetGroupZones(namedSubnetGroup, region)
                    : subnetGroupZones("default", region);
            // A HashSet on purpose: a live account lists the zones in a HashSet's iteration order.
            Set<String> unavailable = new HashSet<>();
            for (String zone : requested) {
                if (!Ec2Service.isModelledAvailabilityZone(region, zone) || !allowed.contains(zone)) {
                    unavailable.add(zone);
                }
            }
            if (!unavailable.isEmpty()) {
                String subject = unavailable.size() == 1 ? "Availability zone '" + unavailable + "' is"
                        : "Availability zones '" + unavailable + "' are";
                throw new AwsException("InvalidVPCNetworkStateFault",
                        subject + " unavailable in this region, please choose another zone set.", 400);
            }
        }
        return Ec2Service.modelledAvailabilityZones(region);
    }

    /** The distinct zones of a subnet group's subnets, in subnet order; the region's for a group with none. */
    private static List<String> subnetGroupZones(DbSubnetGroup subnetGroup, String region) {
        if (subnetGroup != null && subnetGroup.getSubnetIds() != null) {
            Map<String, String> subnetZones = subnetGroup.getSubnetAvailabilityZones();
            Set<String> zones = new LinkedHashSet<>();
            for (String subnetId : subnetGroup.getSubnetIds()) {
                String zone = subnetZones.get(subnetId);
                if (zone != null && !zone.isBlank()) {
                    zones.add(zone);
                }
            }
            if (!zones.isEmpty()) {
                return List.copyOf(zones);
            }
        }
        return Ec2Service.modelledAvailabilityZones(region);
    }

    /**
     * The zones of a cluster's subnet group as RDS holds it, the default group included, which RDS
     * builds from the default VPC's subnets; the region's when the group cannot be read.
     */
    private List<String> subnetGroupZones(String subnetGroupName, String region) {
        if (rdsService == null) {
            return Ec2Service.modelledAvailabilityZones(region);
        }
        String name = subnetGroupName == null || subnetGroupName.isBlank() ? "default" : subnetGroupName;
        try {
            return subnetGroupZones(rdsService.getDbSubnetGroup(name, region), region);
        } catch (AwsException e) {
            LOG.debugv("Subnet group {0} of a DocDB cluster cannot be read ({1}); its zones are taken as the "
                    + "region's", name, e.getErrorCode());
            return Ec2Service.modelledAvailabilityZones(region);
        }
    }

    /** A snapshot's zones; one persisted before they were recorded reads as the region's. */
    public List<String> availabilityZonesOf(DocDbClusterSnapshot snapshot) {
        return snapshot.getAvailabilityZones().isEmpty()
                ? Ec2Service.modelledAvailabilityZones(regionResolver.getRegion())
                : snapshot.getAvailabilityZones();
    }

    /** The security group a cluster's VPC security group ids fall back to: the service's
     *  resolved default when it is up, the account and region's computed default otherwise (#7307). */
    private static String resolveDefaultSecurityGroupId(Ec2Service ec2Service, String region, String accountId) {
        String resolved = ec2Service != null ? ec2Service.resolveDefaultSecurityGroupId(region) : null;
        return resolved != null ? resolved : Ec2Service.defaultSecurityGroupId(region, accountId);
    }

    /** The family of the group a cluster is on; a group deleted since is judged by nothing. */
    private String currentParameterGroupFamily(String name, String region) {
        try {
            return rdsService.getDbClusterParameterGroup(name, region).getDbParameterGroupFamily();
        } catch (AwsException e) {
            return null;
        }
    }

    private static void requireFamily(DbClusterParameterGroup group, String engineVersion) {
        String family = parameterGroupFamily(engineVersion);
        if (group.getDbParameterGroupFamily() != null && !family.equals(group.getDbParameterGroupFamily())) {
            throw new AwsException("InvalidParameterCombination", "The Parameter Group "
                    + group.getDbClusterParameterGroupName() + " with DBParameterGroupFamily "
                    + group.getDbParameterGroupFamily() + " cannot be used for this instance. "
                    + "Please use a Parameter Group with DBParameterGroupFamily " + family, 400);
        }
    }

    /**
     * The version a request names, refused as a live account refuses one it does not list. The
     * {@code major.minor} form of a listed version is accepted as given.
     */
    static String requireKnownEngineVersion(String engineVersion) {
        if (engineVersion == null || engineVersion.isBlank()) {
            return ENGINE_VERSION_DEFAULT;
        }
        if (ENGINE_VERSION_FAMILIES.containsKey(engineVersion)
                || ENGINE_VERSION_FAMILIES.containsValue("docdb" + engineVersion)) {
            return engineVersion;
        }
        throw new AwsException("InvalidParameterCombination",
                "Cannot find version " + engineVersion + " for docdb", 400);
    }

    /**
     * The parameter group family an engine version belongs to: {@code 5.0.0} is {@code docdb5.0}.
     * A version outside the catalogue can only come from a record persisted before versions were
     * checked; its family is still derived so the record keeps describing the way it always has.
     */
    static String parameterGroupFamily(String engineVersion) {
        String version = engineVersion == null || engineVersion.isBlank() ? ENGINE_VERSION_DEFAULT : engineVersion;
        String known = ENGINE_VERSION_FAMILIES.get(version);
        if (known != null) {
            return known;
        }
        String[] parts = version.split("\\.");
        return "docdb" + parts[0] + "." + (parts.length > 1 ? parts[1] : "0");
    }

    /**
     * A live account takes the key as an ARN, a key id, an alias ARN or an alias name and reports
     * the key ARN on the cluster; a key it cannot use is one fault whatever the reason.
     */
    private String resolveKmsKeyArn(String kmsKeyId, String region) {
        if (kmsKeyId == null || kmsKeyId.isBlank()) {
            return null;
        }
        if (kmsService == null) {
            throw new IllegalStateException("DocDbService was built without a KmsService; a KmsKeyId cannot be resolved");
        }
        KmsKey key;
        try {
            key = kmsService.describeKey(kmsKeyId, region);
        } catch (AwsException e) {
            throw kmsKeyNotAccessible(kmsKeyId);
        }
        if (!key.isEnabled() || "PendingDeletion".equals(key.getKeyState())) {
            throw kmsKeyNotAccessible(kmsKeyId);
        }
        return key.getArn();
    }

    private static AwsException kmsKeyNotAccessible(String kmsKeyId) {
        return new AwsException("KMSKeyNotAccessibleFault", "The specified KMS key [" + kmsKeyId
                + "] does not exist, is not enabled or you do not have permissions to access it.", 400);
    }

    public DocDbCluster getDbCluster(String id) {
        return getDbCluster(id, regionResolver.getRegion());
    }

    public DocDbCluster getDbCluster(String id, String region) {
        DocDbCluster cluster = findCluster(region, id).orElseThrow(() ->
                new AwsException("DBClusterNotFoundFault",
                        "DocDB cluster " + id + " not found.", 404));
        return filled(cluster, region);
    }

    /**
     * A cluster with what a record written by an earlier version lacks: its ARN, and the settings
     * a live account gives a cluster that names none — the default subnet group, the engine's
     * default parameter group, the VPC's default security group and the default windows.
     */
    private DocDbCluster filled(DocDbCluster cluster, String region) {
        String id = cluster.getDbClusterIdentifier();
        boolean changed = false;
        if (cluster.getDbClusterArn() == null || cluster.getDbClusterArn().isBlank()) {
            cluster.setDbClusterArn(legacyArn(region, "cluster:" + id));
            changed = true;
        }
        if (cluster.getDbSubnetGroupName() == null) {
            cluster.setDbSubnetGroupName("default");
            changed = true;
        }
        if (cluster.getDbClusterParameterGroupName() == null) {
            cluster.setDbClusterParameterGroupName("default." + parameterGroupFamily(cluster.getEngineVersion()));
            changed = true;
        }
        if (cluster.getVpcSecurityGroupIds() == null || cluster.getVpcSecurityGroupIds().isEmpty()) {
            cluster.setVpcSecurityGroupIds(List.of(
                    resolveDefaultSecurityGroupId(ec2Service, region, regionResolver.getAccountId())));
            changed = true;
        }
        if (cluster.getAvailabilityZones().isEmpty()) {
            cluster.setAvailabilityZones(Ec2Service.modelledAvailabilityZones(region));
            changed = true;
        }
        if (cluster.getPreferredBackupWindow() == null) {
            cluster.setPreferredBackupWindow(BackupWindows.DEFAULT_BACKUP_WINDOW);
            changed = true;
        }
        if (cluster.getPreferredMaintenanceWindow() == null) {
            cluster.setPreferredMaintenanceWindow(BackupWindows.DEFAULT_MAINTENANCE_WINDOW);
            changed = true;
        }
        if (changed) {
            persistIfStillPresent(clusters, "cluster:" + key(region, id), key(region, id), cluster);
        }
        return cluster;
    }

    /**
     * The ARN a record written before ARNs were stored should have had.
     *
     * <p>The region it is stored under, not the caller's: a record reaches a region's key either
     * by having been created there or, for one written before regions were part of the key, by
     * belonging to the default region. Taking the region of whoever happens to read it first would
     * let a caller elsewhere claim it, and a record with no ARN cannot be told apart from another
     * region's of the same identifier or tagged through an ARN at all.
     */
    private String legacyArn(String region, String resource) {
        return regionResolver.buildArn("rds", region, resource);
    }

    public boolean hasCluster(String id) {
        return hasCluster(id, regionResolver.getRegion());
    }

    /**
     * Whether DocumentDB holds this cluster <em>in this region</em>. An identifier belongs to one
     * region, so this is a lookup rather than a filter over every record of that name.
     */
    public boolean hasCluster(String id, String region) {
        if (id == null || id.isBlank()) {
            return false;
        }
        return findCluster(region, id).isPresent();
    }

    /** Refuses a record whose own ARN is not the one that was asked for. */
    private static void requireArnNamesRecord(String requested, String stored,
                                              String errorCode, String message) {
        // No null allowance: a record read through getDbCluster or getDbInstance has been given
        // its ARN if it lacked one, so anything reaching here can be compared.
        if (!requested.equalsIgnoreCase(stored)) {
            throw new AwsException(errorCode, message, 404);
        }
    }

    /**
     * Whether an ARN names a DocumentDB cluster or instance, matched against the stored ARN.
     *
     * <p>RDS and DocumentDB share the {@code arn:aws:rds:...} space, so the trailing identifier
     * alone does not identify a service: an RDS resource whose name a DocumentDB record happens to
     * share would be answered from the wrong store. The full ARN settles region, account, type and
     * name in one comparison, as the db-cluster-id filter already does.
     */
    public boolean hasResourceWithArn(String arn) {
        if (!AwsArnUtils.looksLikeArn(arn)) {
            return false;
        }
        return clusters.scan(k -> true).stream()
                        .anyMatch(c -> arn.equalsIgnoreCase(c.getDbClusterArn()))
                || instances.scan(k -> true).stream()
                        .anyMatch(i -> arn.equalsIgnoreCase(i.getDbInstanceArn()));
    }

    public boolean hasInstance(String id) {
        return hasInstance(id, regionResolver.getRegion());
    }

    public boolean hasInstance(String id, String region) {
        if (id == null || id.isBlank()) {
            return false;
        }
        return findInstance(region, id).isPresent();
    }

    public Collection<DocDbCluster> listDbClusters(String filterId) {
        String region = regionResolver.getRegion();
        if (filterId != null && !filterId.isBlank()) {
            // The db-cluster-id filter accepts ARNs as well as identifiers. Match the
            // full ARN against each cluster's stored ARN rather than reducing it to
            // the bare identifier, so a cross-account or cross-region ARN does not
            // resolve a same-named local cluster.
            if (AwsArnUtils.looksLikeArn(filterId)) {
                return inRegion(clusters, region, DocDbCluster::getDbClusterIdentifier).stream()
                        .map(c -> filled(c, region))
                        .filter(c -> filterId.equalsIgnoreCase(c.getDbClusterArn()))
                        .toList();
            }
            return findCluster(region, filterId).map(c -> List.of(filled(c, region))).orElseGet(List::of);
        }
        return inRegion(clusters, region, DocDbCluster::getDbClusterIdentifier).stream()
                .map(c -> filled(c, region))
                .toList();
    }

    public DocDbCluster modifyDbCluster(String id, String engineVersion, Boolean iamEnabled) {
        return modifyDbCluster(id, engineVersion, iamEnabled, DocDbClusterSettings.unchanged());
    }

    public DocDbCluster modifyDbCluster(String id, String engineVersion, Boolean iamEnabled,
                                        DocDbClusterSettings settings) {
        String region = regionResolver.getRegion();
        settings.validate();
        synchronized (lockFor("cluster:" + key(region, id))) {
            DocDbCluster cluster = getDbCluster(id);
            // every check before any change: the store hands out its own object
            String effectiveEngineVersion = engineVersion != null && !engineVersion.isBlank()
                    ? requireKnownEngineVersion(engineVersion) : cluster.getEngineVersion();
            DocDbClusterSettings resolved = resolveClusterSettings(settings, cluster, effectiveEngineVersion, region);
            cluster.setEngineVersion(effectiveEngineVersion);
            if (iamEnabled != null) {
                cluster.setIamDatabaseAuthenticationEnabled(iamEnabled);
            }
            resolved.applyTo(cluster);
            clusters.put(key(region, id), cluster);
            LOG.infov("DocDB cluster {0} modified", id);
            return cluster;
        }
    }

    public void deleteDbCluster(String id) {
        String region = regionResolver.getRegion();
        synchronized (lockFor("cluster:" + key(region, id))) {
            DocDbCluster cluster = findCluster(region, id).orElseThrow(() ->
                    new AwsException("DBClusterNotFoundFault",
                            "DocDB cluster " + id + " not found.", 404));

            if (cluster.isDeletionProtection()) {
                throw new AwsException("InvalidParameterCombination",
                        "Cannot delete protected Cluster, please disable deletion protection and try again.", 400);
            }
            if (cluster.getDbClusterMembers() != null && !cluster.getDbClusterMembers().isEmpty()) {
                throw new AwsException("InvalidDBClusterStateFault",
                        "Cannot delete DocDB cluster " + id + " — it still has DB instances.", 400);
            }
            if (restoringClusters.contains(regionResolver.getAccountId() + "/" + key(region, id))) {
                // Its container is starting again after a restart: the restore removes the cluster once it has.
                cluster.setStatus("deleting");
                clusters.put(key(region, id), cluster);
                LOG.infov("DocDB cluster {0} is deleted once its container has started", id);
                return;
            }

            removeCluster(region, cluster, false);
        }
    }

    /**
     * Stops a cluster's container and removes its record and its data volume; the caller holds the
     * cluster's lock. A deleted cluster's volume stays when the storage policy keeps volumes on
     * delete; a discarded one's, which never reached the caller, goes whatever the policy.
     */
    private void removeCluster(String region, DocDbCluster cluster, boolean discarded) {
        String id = cluster.getDbClusterIdentifier();
        cluster.setStatus("deleting");
        clusters.put(key(region, id), cluster);

        if (cluster.getContainerId() != null) {
            containerManager.stop(new DocDbContainerHandle(
                    cluster.getContainerId(), id,
                    cluster.getContainerHost(), cluster.getContainerPort()));
        }
        if (discarded) {
            containerManager.discardStorage(cluster.getVolumeId());
        } else {
            containerManager.removeStorage(cluster.getVolumeId());
        }

        clusters.delete(key(region, id));
        writeLocks.remove("cluster:" + key(region, id));
        LOG.infov("DocDB cluster {0} deleted", id);
    }

    // ── Restart ───────────────────────────────────────────────────────────────

    /**
     * Brings the stored clusters' MongoDB containers back after Floci restarts. Shutdown removes them and keeps their
     * data volumes, so a cluster read back from storage reported itself available with nothing behind its endpoint.
     * Each cluster reports {@code maintenance}, and its instances {@code starting}, at once, and its container comes
     * back in the background, so Floci does not wait for Docker or an image pull. The new container starts on the
     * cluster's volume with the master password its data was set up with, and the cluster and its instances then
     * report its endpoint and {@code available}. With no Docker daemon reachable they report {@code available} with
     * no container, as a cluster created then does.
     *
     * <p>A cluster recorded before Floci kept the master password reads it from the container it left, if one is
     * there; one recorded before it kept the data in a volume gets a volume now, its data having gone with its
     * container. A cluster whose container does not start is left with none and its instances {@code failed}, and is
     * tried again at the next start; one still {@code deleting} at startup is removed then. A cluster deleted during
     * its restore is {@code deleting} until its container has started, and goes then. Every cluster is tried, and the
     * ones that could not be restored fail the returned future together. A shutdown during the restore leaves the
     * clusters not started yet as they are, for the next start.
     */
    public CompletableFuture<Void> restorePersistedRuntime() {
        if (config.services().docdb().mock()
                || !(clusters instanceof AccountAwareStorageBackend<DocDbCluster> aware)) {
            return CompletableFuture.completedFuture(null);
        }
        Map<String, RestoringCluster> stored = new LinkedHashMap<>();
        for (AccountEntry<DocDbCluster> entry : aware.scanAllAccountEntries(storedKey -> true)) {
            String region = entry.key().contains("::")
                    ? entry.key().substring(0, entry.key().indexOf("::")) : regionResolver.getDefaultRegion();
            String id = entry.value().getDbClusterIdentifier();
            stored.putIfAbsent(entry.accountId() + "/" + key(region, id),
                    new RestoringCluster(entry.accountId(), region, id, null, false));
        }
        List<RestoringCluster> pending = new ArrayList<>();
        List<RuntimeException> prepareFailures = new ArrayList<>();
        // Marking is quick and calls no Docker, so it runs before startup goes on; Docker work is all in the background.
        for (RestoringCluster candidate : stored.values()) {
            try {
                RestoringCluster restoring = RequestScopes.callAs(candidate.accountId(), candidate.region(),
                        () -> prepareRestore(candidate));
                if (restoring != null) {
                    pending.add(restoring);
                }
            } catch (RuntimeException e) {
                prepareFailures.add(restoreFailure(candidate, e));
            }
        }
        return CompletableFuture.runAsync(() -> {
            List<RuntimeException> failures = new ArrayList<>(prepareFailures);
            for (RestoringCluster restoring : pending) {
                if (containerManager.isShuttingDown()) {
                    // Clusters not reached yet stay as they are, which the next start restores; a delete meanwhile
                    // removes one at once, as no container of it is starting.
                    pending.forEach(left -> restoringClusters.remove(left.restoringKey()));
                    break;
                }
                try {
                    RequestScopes.runAs(restoring.accountId(), restoring.region(), () -> {
                        if (restoring.deleting()) {
                            finishDelete(restoring);
                        } else {
                            restoreCluster(restoring);
                        }
                    });
                } catch (RuntimeException e) {
                    failures.add(restoreFailure(restoring, e));
                }
            }
            if (!failures.isEmpty()) {
                RuntimeException failure = failures.getFirst();
                failures.subList(1, failures.size()).forEach(failure::addSuppressed);
                throw failure;
            }
        });
    }

    private static RuntimeException restoreFailure(RestoringCluster restoring, RuntimeException cause) {
        return new IllegalStateException("Could not restore DocumentDB cluster " + restoring.id() + " of account "
                + restoring.accountId() + " in " + restoring.region(), cause);
    }

    /**
     * Marks a stored cluster as being restored, under its lock, or, for a delete Floci did not live to finish, as
     * one to remove; null for one gone meanwhile. A cluster recorded before its data was kept in a volume is given
     * one here, kept before any Docker call, so a failed start leaves no volume behind that nothing names.
     */
    private RestoringCluster prepareRestore(RestoringCluster candidate) {
        String region = candidate.region();
        String key = key(region, candidate.id());
        RestoringCluster restoring;
        List<String> members;
        synchronized (lockFor("cluster:" + key)) {
            // Read as DescribeDBClusters reads it, which moves a record stored under a legacy key onto its key.
            DocDbCluster cluster = findCluster(region, candidate.id()).orElse(null);
            if (cluster == null) {
                return null;
            }
            boolean deleting = "deleting".equals(cluster.getStatus());
            restoring = new RestoringCluster(candidate.accountId(), region, candidate.id(),
                    cluster.getDbClusterResourceId(), deleting);
            if (deleting) {
                return restoring;
            }
            members = List.copyOf(cluster.getDbClusterMembers());
            if (cluster.getVolumeId() == null && !"memory".equals(config.storage().mode())) {
                cluster.setVolumeId(UUID.randomUUID().toString());
            }
            cluster.setStatus("maintenance");
            clusters.put(key, cluster);
        }
        updateInstances(region, candidate.id(), members, "starting", null, 0);
        // Owned by the restore only once nothing here can fail, so one that did leaves no delete waiting on a restore
        // that never runs. Nothing is started before the restore runs, so a delete before this removes the cluster.
        restoringClusters.add(restoring.restoringKey());
        return restoring;
    }

    /** Removes a cluster a delete Floci did not live to finish left behind, its container and volume with it. */
    private void finishDelete(RestoringCluster restoring) {
        synchronized (lockFor("cluster:" + key(restoring.region(), restoring.id()))) {
            DocDbCluster cluster = restoreTarget(restoring);
            if (cluster != null) {
                removeCluster(restoring.region(), cluster, false);
            }
        }
    }

    private void restoreCluster(RestoringCluster restoring) {
        DocDbContainerHandle handle = null;
        try {
            DocDbCluster cluster = restoreTarget(restoring);
            if (cluster == null) {
                restoringClusters.remove(restoring.restoringKey());
                return;
            }
            String password = cluster.getMasterPassword() != null ? cluster.getMasterPassword()
                    : containerManager.survivingMasterPassword(cluster.getContainerId());
            if (password == null) {
                throw new IllegalStateException("DocumentDB cluster " + restoring.id() + " was created before Floci"
                        + " kept master passwords, and no container of it is left to read its password from;"
                        + " delete the cluster and create it again");
            }
            if (cluster.getMasterPassword() == null) {
                // Kept before the container it was read from is replaced, so a failed start does not lose it.
                keepPassword(restoring, password);
            }
            handle = containerManager.tryStart(restoring.id(), config.services().docdb().defaultImage(),
                    cluster.getMasterUsername(), password, restoring.region(), cluster.getVolumeId());
            finishRestore(restoring, handle);
        } catch (RuntimeException e) {
            if (handle != null) {
                try {
                    containerManager.stop(handle);
                } catch (RuntimeException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            if (containerManager.isShuttingDown()) {
                // Left as it is, which the next start restores.
                restoringClusters.remove(restoring.restoringKey());
                LOG.debugv("DocDB cluster {0} not restored: {1}", restoring.id(), e.getMessage());
                return;
            }
            try {
                failRestore(restoring);
            } catch (RuntimeException recordFailure) {
                e.addSuppressed(recordFailure);
            }
            throw e;
        }
    }

    /**
     * Gives the cluster and its instances the container started for it, or none when no Docker daemon is reachable,
     * and makes them available; a cluster deleted while it started is removed now.
     */
    private void finishRestore(RestoringCluster restoring, DocDbContainerHandle handle) {
        String region = restoring.region();
        String key = key(region, restoring.id());
        DocDbCluster cluster;
        List<String> members;
        synchronized (lockFor("cluster:" + key)) {
            // The restore ends here: from now on a delete removes the cluster itself.
            restoringClusters.remove(restoring.restoringKey());
            cluster = restoreTarget(restoring);
            if (cluster == null) {
                if (handle != null) {
                    containerManager.stop(handle);
                }
                return;
            }
            if (handle != null) {
                cluster.setEndpoint(handle.getHost());
                cluster.setReaderEndpoint(handle.getHost());
                cluster.setPort(handle.getPort());
                cluster.setContainerId(handle.getContainerId());
                cluster.setContainerHost(handle.getHost());
                cluster.setContainerPort(handle.getPort());
            } else {
                clearContainer(cluster);
            }
            if ("deleting".equals(cluster.getStatus())) {
                removeCluster(region, cluster, false);
                return;
            }
            cluster.setStatus("available");
            clusters.put(key, cluster);
            members = List.copyOf(cluster.getDbClusterMembers());
        }
        updateInstances(region, restoring.id(), members, "available", cluster.getEndpoint(), cluster.getPort());
    }

    /** Puts the master password read from a container left behind into the cluster's record. */
    private void keepPassword(RestoringCluster restoring, String password) {
        String key = key(restoring.region(), restoring.id());
        synchronized (lockFor("cluster:" + key)) {
            DocDbCluster cluster = restoreTarget(restoring);
            if (cluster != null) {
                cluster.setMasterPassword(password);
                clusters.put(key, cluster);
            }
        }
    }

    /** Leaves a cluster whose container did not start with none, and its instances failed, for the next start. */
    private void failRestore(RestoringCluster restoring) {
        String region = restoring.region();
        String key = key(region, restoring.id());
        DocDbCluster cluster;
        List<String> members;
        synchronized (lockFor("cluster:" + key)) {
            restoringClusters.remove(restoring.restoringKey());
            cluster = restoreTarget(restoring);
            if (cluster == null) {
                return;
            }
            if ("deleting".equals(cluster.getStatus())) {
                removeCluster(region, cluster, false);
                return;
            }
            clearContainer(cluster);
            cluster.setStatus("available");
            clusters.put(key, cluster);
            members = List.copyOf(cluster.getDbClusterMembers());
        }
        updateInstances(region, restoring.id(), members, "failed", cluster.getEndpoint(), cluster.getPort());
    }

    /** The cluster the restore is for, or null when it is gone or another cluster has taken its identifier. */
    private DocDbCluster restoreTarget(RestoringCluster restoring) {
        return findCluster(restoring.region(), restoring.id())
                .filter(cluster -> Objects.equals(cluster.getDbClusterResourceId(), restoring.resourceId()))
                .orElse(null);
    }

    /** What a cluster with no container reports, as one created with no Docker daemon reachable does. */
    private void clearContainer(DocDbCluster cluster) {
        cluster.setEndpoint(resolveEndpointHost());
        cluster.setReaderEndpoint(resolveEndpointHost());
        cluster.setPort(MONGO_PORT);
        cluster.setContainerId(null);
        cluster.setContainerHost(null);
        cluster.setContainerPort(0);
    }

    /**
     * Sets the status of a cluster's instances and, when given, the endpoint they report, each under its own lock,
     * which every path that holds both takes before the cluster's.
     */
    private void updateInstances(String region, String clusterId, List<String> members, String status,
                                 String endpoint, int port) {
        for (String instanceId : members) {
            String key = key(region, instanceId);
            synchronized (lockFor("instance:" + key)) {
                findInstance(region, instanceId)
                        .filter(instance -> clusterId.equals(instance.getDbClusterIdentifier()))
                        .ifPresent(instance -> {
                            instance.setStatus(status);
                            if (endpoint != null) {
                                instance.setEndpoint(endpoint);
                                instance.setPort(port);
                            }
                            instances.put(key, instance);
                        });
            }
        }
    }

    /**
     * A cluster the startup restore brings back, or removes when {@code deleting}, by the account and Region it is
     * stored in and the resource ID it had when marked.
     */
    private record RestoringCluster(String accountId, String region, String id, String resourceId,
                                    boolean deleting) {
        /** The key a cluster's restore owns it under, its account's and storage key. */
        String restoringKey() {
            return accountId + "/" + DocDbService.key(region, id);
        }
    }

    // ── Cluster snapshots ─────────────────────────────────────────────────────

    /** What a snapshot or a point-in-time restore takes from a cluster: its data and master password. */
    private record ClusterArchive(String data, String masterPassword) {}

    /**
     * Takes a manual snapshot: a {@code mongodump} archive of the cluster's MongoDB container,
     * complete when this returns, so the snapshot is {@code available} straight away.
     */
    public DocDbClusterSnapshot createDbClusterSnapshot(String snapshotId, String clusterId,
                                                        Map<String, String> tags) {
        String region = regionResolver.getRegion();
        requireIdentifier(snapshotId, "DBClusterSnapshotIdentifier");
        DocDbCluster cluster = getDbCluster(clusterId, region);
        synchronized (lockFor("snapshot:" + key(region, snapshotId))) {
            if (snapshots.get(key(region, snapshotId)).isPresent()) {
                throw new AwsException("DBClusterSnapshotAlreadyExistsFault",
                        "Cannot create the cluster snapshot because one with the identifier "
                        + snapshotId + " already exists.", 400);
            }
            ClusterArchive archive = archiveOf(cluster);
            DocDbClusterSnapshot snapshot = new DocDbClusterSnapshot();
            snapshot.setDbClusterSnapshotIdentifier(snapshotId);
            snapshot.setDbClusterIdentifier(clusterId);
            snapshot.setDbClusterSnapshotArn(regionResolver.buildArn("rds", region, "cluster-snapshot:" + snapshotId));
            snapshot.setStatus("available");
            snapshot.setSnapshotType("manual");
            snapshot.setEngineVersion(cluster.getEngineVersion());
            snapshot.setMasterUsername(cluster.getMasterUsername());
            snapshot.setMasterPassword(archive.masterPassword());
            snapshot.setPort(cluster.getPort());
            snapshot.setAvailabilityZones(cluster.getAvailabilityZones());
            snapshot.setStorageEncrypted(cluster.isStorageEncrypted());
            snapshot.setKmsKeyId(cluster.getKmsKeyId());
            snapshot.setSnapshotCreateTime(Instant.now());
            snapshot.setClusterCreateTime(cluster.getCreatedAt());
            snapshot.setSizeBytes(archive.data().length() * 3L / 4L);
            snapshot.setMetadataOnly(config.services().docdb().mock());
            if (tags != null && !tags.isEmpty()) {
                snapshot.setTags(new LinkedHashMap<>(tags));
            }
            snapshotData.put(key(region, snapshotId), archive.data());
            snapshots.put(key(region, snapshotId), snapshot);
            LOG.infov("DocDB cluster snapshot {0} of {1} created ({2} bytes)",
                    snapshotId, clusterId, String.valueOf(snapshot.getSizeBytes()));
            return snapshot;
        }
    }

    /**
     * The cluster's data and master password, read from its MongoDB container. A snapshot and a
     * point-in-time restore both take them this way, with the same checks: the cluster has to be
     * available and, outside mock mode, running a backend whose data can be read.
     */
    private ClusterArchive archiveOf(DocDbCluster cluster) {
        String clusterId = cluster.getDbClusterIdentifier();
        if (!"available".equals(cluster.getStatus())) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + clusterId + " is not available.", 400);
        }
        if (config.services().docdb().mock()) {
            return new ClusterArchive("", null);
        }
        if (cluster.getContainerId() == null) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + clusterId + " has no running MongoDB backend to read.", 400);
        }
        try {
            return new ClusterArchive(containerManager.dumpCluster(cluster.getContainerId()),
                    containerManager.masterPassword(cluster.getContainerId()));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Failed to read the data of DocDB cluster {0}", clusterId);
            throw new AwsException("InvalidDBClusterStateFault",
                    "Failed to read the data of DB cluster " + clusterId + ": " + e.getMessage(), 400);
        }
    }

    /**
     * Whether a request's snapshot parameter, an identifier or an ARN, names a DocumentDB snapshot
     * in this region. An ARN matches only the record stored under that exact ARN.
     */
    public boolean hasClusterSnapshot(String snapshotIdOrArn, String region) {
        if (snapshotIdOrArn == null || snapshotIdOrArn.isBlank()) {
            return false;
        }
        if (!AwsArnUtils.isArn(snapshotIdOrArn)) {
            return snapshots.get(key(region, snapshotIdOrArn)).isPresent();
        }
        String id = snapshotIdInArn(snapshotIdOrArn);
        return id != null && snapshots.get(key(region, id))
                .map(snapshot -> snapshotIdOrArn.equals(snapshot.getDbClusterSnapshotArn()))
                .orElse(false);
    }

    /** The snapshot identifier an RDS cluster-snapshot ARN names, or null when it names none. */
    private static String snapshotIdInArn(String arn) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            String prefix = "cluster-snapshot:";
            return "rds".equals(parsed.service()) && parsed.resource().startsWith(prefix)
                    ? parsed.resource().substring(prefix.length()) : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /** The snapshot a request names, by identifier or by ARN, in the caller's region. */
    public DocDbClusterSnapshot getDbClusterSnapshot(String snapshotIdOrArn) {
        String region = regionResolver.getRegion();
        String id = snapshotIdOrArn;
        if (AwsArnUtils.isArn(snapshotIdOrArn)) {
            id = snapshotIdInArn(snapshotIdOrArn);
            if (id == null) {
                throw new AwsException("InvalidParameterValue",
                        "Invalid DB cluster snapshot identifier: " + snapshotIdOrArn, 400);
            }
        }
        String name = id;
        DocDbClusterSnapshot snapshot = snapshots.get(key(region, id)).orElseThrow(() ->
                new AwsException("DBClusterSnapshotNotFoundFault",
                        "DBClusterSnapshot " + name + " not found.", 404));
        // Storage is keyed by identifier alone, so an ARN of another region or account would
        // otherwise resolve this caller's snapshot.
        if (AwsArnUtils.isArn(snapshotIdOrArn) && !snapshotIdOrArn.equals(snapshot.getDbClusterSnapshotArn())) {
            throw new AwsException("DBClusterSnapshotNotFoundFault",
                    "DBClusterSnapshot " + snapshotIdOrArn + " not found.", 404);
        }
        return snapshot;
    }

    /** Snapshots in this region matching every one of the request's identifier, cluster and type. */
    public List<DocDbClusterSnapshot> describeDbClusterSnapshots(String snapshotIdOrArn, String clusterId,
                                                                 String snapshotType) {
        List<DocDbClusterSnapshot> candidates = snapshotIdOrArn != null && !snapshotIdOrArn.isBlank()
                ? List.of(getDbClusterSnapshot(snapshotIdOrArn))
                : inRegion(snapshots, regionResolver.getRegion(), DocDbClusterSnapshot::getDbClusterSnapshotIdentifier);
        return candidates.stream()
                .filter(sn -> clusterId == null || clusterId.isBlank() || clusterId.equals(sn.getDbClusterIdentifier()))
                .filter(sn -> snapshotType == null || snapshotType.isBlank() || snapshotType.equals(sn.getSnapshotType()))
                .toList();
    }

    public DocDbClusterSnapshot deleteDbClusterSnapshot(String snapshotIdOrArn) {
        String region = regionResolver.getRegion();
        String snapshotId = getDbClusterSnapshot(snapshotIdOrArn).getDbClusterSnapshotIdentifier();
        synchronized (lockFor("snapshot:" + key(region, snapshotId))) {
            DocDbClusterSnapshot snapshot = getDbClusterSnapshot(snapshotIdOrArn);
            snapshots.delete(key(region, snapshotId));
            snapshotData.delete(key(region, snapshotId));
            writeLocks.remove("snapshot:" + key(region, snapshotId));
            snapshot.setStatus("deleted");
            return snapshot;
        }
    }

    /**
     * A new cluster holding the snapshot's data. It has no instances, as on AWS: the caller adds
     * them with CreateDBInstance. The snapshot's master user comes back with the data.
     */
    public DocDbCluster restoreDbClusterFromSnapshot(String clusterId, String snapshotIdOrArn, String engineVersion,
                                                     DocDbClusterSettings settings, Map<String, String> tags) {
        String region = regionResolver.getRegion();
        String snapshotId = getDbClusterSnapshot(snapshotIdOrArn).getDbClusterSnapshotIdentifier();
        DocDbClusterSnapshot snapshot;
        String data;
        // The record and its archive are read together under the lock delete takes, so a restore
        // sees both or neither, and a snapshot whose archive is gone is refused before any cluster
        // exists rather than restored as an empty one.
        synchronized (lockFor("snapshot:" + key(region, snapshotId))) {
            snapshot = getDbClusterSnapshot(snapshotIdOrArn);
            data = snapshotData.get(key(region, snapshotId)).orElse(null);
            boolean restorable = snapshot.isMetadataOnly()
                    ? config.services().docdb().mock()
                    : data != null && !data.isEmpty();
            if (!restorable) {
                throw new AwsException("InvalidDBClusterSnapshotStateFault",
                        "DB cluster snapshot " + snapshotId + " has no data to restore.", 400);
            }
        }
        String password = snapshot.getMasterPassword() != null ? snapshot.getMasterPassword()
                : UUID.randomUUID().toString();
        String version = engineVersion != null && !engineVersion.isBlank()
                ? engineVersion : snapshot.getEngineVersion();
        DocDbCluster cluster = createDbCluster(clusterId, version, snapshot.getMasterUsername(), password, false,
                restoredFrom(settings, snapshot.isStorageEncrypted(), snapshot.getKmsKeyId(), true), tags);
        loadInto(cluster, snapshot.isMetadataOnly() ? "" : data);
        return cluster;
    }

    /**
     * A new cluster holding the source's data as it is now, the latest restorable time. The data is
     * read as a snapshot reads it, with the same checks and faults.
     */
    public DocDbCluster restoreDbClusterToPointInTime(String clusterId, String sourceClusterId,
                                                      DocDbClusterSettings settings, Map<String, String> tags) {
        DocDbCluster source = getDbCluster(sourceClusterId);
        ClusterArchive archive = archiveOf(source);
        String password = archive.masterPassword() != null ? archive.masterPassword()
                : UUID.randomUUID().toString();
        DocDbCluster cluster = createDbCluster(clusterId, source.getEngineVersion(), source.getMasterUsername(),
                password, false, restoredFrom(settings, source.isStorageEncrypted(), source.getKmsKeyId(), false), tags);
        loadInto(cluster, archive.data());
        return cluster;
    }

    /**
     * The settings a restore creates its cluster with. A restore request carries no
     * {@code StorageEncrypted} of its own: the cluster takes its source's encryption and key unless
     * the request names a key. A snapshot restore may encrypt an unencrypted snapshot that way, as
     * the restore guide allows; a point-in-time restore may not, and a key named for an unencrypted
     * source is refused by {@code validate}, as its reference has it.
     */
    private static DocDbClusterSettings restoredFrom(DocDbClusterSettings requested, boolean sourceEncrypted,
                                                     String sourceKmsKeyId, boolean keyMayEncrypt) {
        boolean keyNamed = requested.kmsKeyId() != null && !requested.kmsKeyId().isBlank();
        String kmsKeyId = keyNamed ? requested.kmsKeyId() : (sourceEncrypted ? sourceKmsKeyId : null);
        boolean encrypted = sourceEncrypted || (keyNamed && keyMayEncrypt);
        return new DocDbClusterSettings(requested.dbSubnetGroupName(), requested.dbClusterParameterGroupName(),
                requested.vpcSecurityGroupIds(), encrypted, kmsKeyId, requested.backupRetentionPeriod(),
                requested.preferredBackupWindow(), requested.preferredMaintenanceWindow(),
                requested.deletionProtection(), requested.availabilityZones());
    }

    private void loadInto(DocDbCluster cluster, String data) {
        if (config.services().docdb().mock() || data.isEmpty()) {
            return;
        }
        try {
            String containerId = cluster.getContainerId();
            if (containerId == null) {
                throw new IllegalStateException("No running MongoDB backend is available for the restored cluster");
            }
            containerManager.restoreCluster(containerId, data);
        } catch (RuntimeException e) {
            try {
                discardRestoredCluster(cluster);
            } catch (RuntimeException cleanup) {
                LOG.warnv(cleanup, "Could not remove DocDB cluster {0} after its failed restore",
                        cluster.getDbClusterIdentifier());
                e.addSuppressed(cleanup);
            }
            throw new AwsException("InvalidRestoreFault",
                    "Failed to restore cluster " + cluster.getDbClusterIdentifier() + ": " + e.getMessage(), 400);
        }
    }

    /**
     * Removes a cluster this restore just created and could not load. It bypasses deletion
     * protection, which the request may have asked for: the caller never received the cluster.
     */
    private void discardRestoredCluster(DocDbCluster restored) {
        String id = restored.getDbClusterIdentifier();
        String region = regionResolver.getRegion();
        synchronized (lockFor("cluster:" + key(region, id))) {
            findCluster(region, id)
                    .filter(cluster -> Objects.equals(cluster.getDbClusterResourceId(), restored.getDbClusterResourceId()))
                    .ifPresent(cluster -> removeCluster(region, cluster, true));
        }
    }

    private static void requireIdentifier(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidParameterValue", name + " is required.", 400);
        }
    }

    // ── Instances ─────────────────────────────────────────────────────────────

    public DocDbInstance createDbInstance(String id, String dbClusterIdentifier,
                                          String dbInstanceClass, String engineVersion,
                                          boolean iamEnabled) {
        return createDbInstance(id, dbClusterIdentifier, dbInstanceClass, engineVersion, iamEnabled,
                DocDbInstanceSettings.defaults(), Map.of());
    }

    public DocDbInstance createDbInstance(String id, String dbClusterIdentifier,
                                          String dbInstanceClass, String engineVersion,
                                          boolean iamEnabled, DocDbInstanceSettings settings,
                                          Map<String, String> tags) {
        return createDbInstance(id, dbClusterIdentifier, dbInstanceClass, engineVersion, iamEnabled, null,
                settings, tags);
    }

    public DocDbInstance createDbInstance(String id, String dbClusterIdentifier,
                                          String dbInstanceClass, String engineVersion,
                                          boolean iamEnabled, String availabilityZone,
                                          DocDbInstanceSettings settings, Map<String, String> tags) {
        String region = regionResolver.getRegion();
        settings.validate();
        // Instance monitor before cluster monitor, the one order every path that holds both uses.
        synchronized (lockFor("instance:" + key(region, id))) {
            synchronized (lockFor("cluster:" + key(region, dbClusterIdentifier))) {
                if (findInstance(region, id).isPresent()) {
                    throw new AwsException("DBInstanceAlreadyExists",
                            "DocDB instance " + id + " already exists.", 400);
                }

                DocDbCluster cluster = getDbCluster(dbClusterIdentifier);
                if (cluster.getStatus() != null && !"available".equals(cluster.getStatus())) {
                    throw new AwsException("InvalidDBClusterStateFault",
                            "DB cluster is not available for member creation.", 400);
                }
                String instanceClass = dbInstanceClass != null ? dbInstanceClass : "db.r5.large";
                String zone = resolveInstanceAvailabilityZone(availabilityZone, instanceClass, cluster, region);

                DocDbInstance instance = new DocDbInstance();
                instance.setDbInstanceIdentifier(id);
                instance.setDbClusterIdentifier(dbClusterIdentifier);
                instance.setDbInstanceClass(instanceClass);
                instance.setAvailabilityZone(zone);
                instance.setEngineVersion(engineVersion != null ? engineVersion : cluster.getEngineVersion());
                instance.setStatus("available");
                instance.setEndpoint(cluster.getEndpoint());
                instance.setPort(cluster.getPort());
                instance.setIamDatabaseAuthenticationEnabled(iamEnabled);
                instance.setDbInstanceArn(regionResolver.buildArn("rds", region, "db:" + id));
                instance.setDbiResourceId("db-" + UUID.randomUUID().toString()
                        .replace("-", "").substring(0, 24).toUpperCase());
                instance.setCreatedAt(Instant.now());
                instance.setPreferredMaintenanceWindow(cluster.getPreferredMaintenanceWindow() != null
                        ? cluster.getPreferredMaintenanceWindow() : BackupWindows.DEFAULT_MAINTENANCE_WINDOW);
                settings.applyTo(instance);
                if (tags != null && !tags.isEmpty()) {
                    instance.setTags(new LinkedHashMap<>(tags));
                }

                cluster.getDbClusterMembers().add(id);
                clusters.put(key(region, dbClusterIdentifier), cluster);

                instances.put(key(region, id), instance);
                LOG.infov("DocDB instance {0} created in cluster {1}", id, dbClusterIdentifier);
                        return instance;
            }
        }
    }

    /** The zone must be one of the cluster's and have a subnet in the cluster's subnet group. */
    private String resolveInstanceAvailabilityZone(String requested, String instanceClass, DocDbCluster cluster,
                                                   String region) {
        if (requested == null || requested.isBlank()) {
            return defaultInstanceAvailabilityZone(cluster, region);
        }
        List<String> clusterZones = filled(cluster, region).getAvailabilityZones();
        if (!clusterZones.contains(requested)) {
            throw new AwsException("InvalidParameterCombination", "The availability zone requested is not "
                    + "supported by the DB Cluster.  Available options: " + clusterZones, 400);
        }
        List<String> subnetZones = subnetGroupZones(cluster.getDbSubnetGroupName(), region);
        if (!subnetZones.contains(requested)) {
            throw new AwsException("InvalidVPCNetworkStateFault", "You can't create a " + instanceClass
                    + " database instance because there are no subnets with available IP addresses in the "
                    + "specified Availability Zone " + requested + ". Create a new subnet in " + requested
                    + " and target that Availability Zone again, or retry the launch with no availability zone, "
                    + "or choose from these Availability Zones: " + String.join(", ", subnetZones) + ".", 400);
        }
        return requested;
    }

    /**
     * A live account picks the zone itself; the first of the subnet group's zones keeps the answer the
     * same every time and is always one an instance can be placed in.
     */
    private String defaultInstanceAvailabilityZone(DocDbCluster cluster, String region) {
        return subnetGroupZones(cluster.getDbSubnetGroupName(), region).getFirst();
    }

    public DocDbInstance getDbInstance(String id) {
        return getDbInstance(id, regionResolver.getRegion());
    }

    public DocDbInstance getDbInstance(String id, String region) {
        DocDbInstance instance = findInstance(region, id).orElseThrow(() ->
                new AwsException("DBInstanceNotFound",
                        "DocDB instance " + id + " not found.", 404));
        return filled(instance, region);
    }

    /** An instance with its ARN and, as on a live account, its cluster's maintenance window. */
    private DocDbInstance filled(DocDbInstance instance, String region) {
        String id = instance.getDbInstanceIdentifier();
        boolean changed = false;
        if (instance.getDbInstanceArn() == null || instance.getDbInstanceArn().isBlank()) {
            instance.setDbInstanceArn(legacyArn(region, "db:" + id));
            changed = true;
        }
        if (instance.getPreferredMaintenanceWindow() == null) {
            instance.setPreferredMaintenanceWindow(findCluster(region, instance.getDbClusterIdentifier())
                    .map(c -> filled(c, region).getPreferredMaintenanceWindow())
                    .orElse(BackupWindows.DEFAULT_MAINTENANCE_WINDOW));
            changed = true;
        }
        if (instance.getAvailabilityZone() == null) {
            instance.setAvailabilityZone(findCluster(region, instance.getDbClusterIdentifier())
                    .map(c -> defaultInstanceAvailabilityZone(c, region))
                    .orElse(Ec2Service.modelledAvailabilityZones(region).getFirst()));
            changed = true;
        }
        if (changed) {
            persistIfStillPresent(instances, "instance:" + key(region, id), key(region, id), instance);
        }
        return instance;
    }

    public Collection<DocDbInstance> listDbInstances(String filterId) {
        String region = regionResolver.getRegion();
        if (filterId != null && !filterId.isBlank()) {
            // The db-instance-id filter accepts ARNs as well as identifiers; see
            // listDbClusters for why the match is against the stored ARN.
            if (AwsArnUtils.looksLikeArn(filterId)) {
                return inRegion(instances, region, DocDbInstance::getDbInstanceIdentifier).stream()
                        .map(i -> filled(i, region))
                        .filter(i -> filterId.equalsIgnoreCase(i.getDbInstanceArn()))
                        .toList();
            }
            return findInstance(region, filterId).map(i -> List.of(filled(i, region))).orElseGet(List::of);
        }
        return inRegion(instances, region, DocDbInstance::getDbInstanceIdentifier).stream()
                .map(i -> filled(i, region))
                .toList();
    }

    public DocDbInstance modifyDbInstance(String id, String dbInstanceClass, Boolean iamEnabled) {
        return modifyDbInstance(id, dbInstanceClass, iamEnabled, DocDbInstanceSettings.defaults());
    }

    public DocDbInstance modifyDbInstance(String id, String dbInstanceClass, Boolean iamEnabled,
                                          DocDbInstanceSettings settings) {
        String region = regionResolver.getRegion();
        settings.validate();
        synchronized (lockFor("instance:" + key(region, id))) {
            DocDbInstance instance = getDbInstance(id);
            if (dbInstanceClass != null && !dbInstanceClass.isBlank()) {
                instance.setDbInstanceClass(dbInstanceClass);
            }
            if (iamEnabled != null) {
                instance.setIamDatabaseAuthenticationEnabled(iamEnabled);
            }
            settings.applyTo(instance);
            instances.put(key(region, id), instance);
            LOG.infov("DocDB instance {0} modified", id);
            return instance;
        }
    }

    public void deleteDbInstance(String id) {
        String region = regionResolver.getRegion();
        synchronized (lockFor("instance:" + key(region, id))) {
            DocDbInstance instance = findInstance(region, id).orElseThrow(() ->
                    new AwsException("DBInstanceNotFound",
                            "DocDB instance " + id + " not found.", 404));

            String clusterId = instance.getDbClusterIdentifier();
            synchronized (lockFor("cluster:" + key(region, clusterId))) {
                DocDbCluster cluster = findCluster(region, clusterId).orElse(null);
                if (cluster != null) {
                    cluster.getDbClusterMembers().remove(id);
                    clusters.put(key(region, clusterId), cluster);
                }
            }

            instances.delete(key(region, id));
            writeLocks.remove("instance:" + key(region, id));
            LOG.infov("DocDB instance {0} deleted", id);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String resolveEndpointHost() {
        return config.hostname().orElse("localhost");
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    /** A resolved tag target: the record's key, its tags, and a sink that persists an update. */
    private record TagTarget(String lockKey, Map<String, String> tags,
                             Consumer<Map<String, String>> save) {}

    public Optional<String> findStoredSnapshotArn(String name, String region) {
        String arn = AwsArnUtils.isArnFor(name, "rds") ? name
                : regionResolver.buildArn("rds", region, "cluster-snapshot:" + name);
        if (!AwsArnUtils.isArnFor(arn, "rds")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId()) || !parsed.region().equals(region)
                || !parsed.partition().equals(regionResolver.partitionForRegion(region))
                || !parsed.resource().startsWith("cluster-snapshot:")) {
            return Optional.empty();
        }
        return readTagResource(snapshots, arn, parsed.resource().substring("cluster-snapshot:".length()),
                DocDbClusterSnapshot::getDbClusterSnapshotArn).map(DocDbClusterSnapshot::getDbClusterSnapshotArn);
    }

    /** Exact stored tags for IAM, without legacy-record migration or resource creation. */
    public Optional<Map<String, String>> storedResourceTags(String resourceArn) {
        if (!AwsArnUtils.isArnFor(resourceArn, "rds")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        if (!regionResolver.inRegionPartition(arn)
                || arn.resource().indexOf(':') < 0) {
            return Optional.empty();
        }
        return Optional.ofNullable(resolveTagTarget(resourceArn, true))
                .map(target -> new LinkedHashMap<>(target.tags()));
    }

    /** The DB instance {@code instanceArn} names, read by exact ARN without creating or migrating a record. */
    public Optional<DocDbInstance> storedInstance(String instanceArn) {
        return AwsArnUtils.isArnFor(instanceArn, "rds", "db")
                ? readTagResource(instances, instanceArn, AwsArnUtils.parse(instanceArn).resourceId(),
                        DocDbInstance::getDbInstanceArn)
                : Optional.empty();
    }

    /** Whether the stored cluster of {@code instance} is encrypted, as its instances are; false for one gone. */
    public boolean storageEncrypted(DocDbInstance instance) {
        String arn = instance.getDbInstanceArn();
        String clusterId = instance.getDbClusterIdentifier();
        String clusterArn = arn.substring(0, arn.lastIndexOf(":db:")) + ":cluster:" + clusterId;
        return readTagResource(clusters, clusterArn, clusterId, DocDbCluster::getDbClusterArn)
                .map(DocDbCluster::isStorageEncrypted).orElse(false);
    }

    private <T> Optional<T> readTagResource(StorageBackend<String, T> store, String resourceArn,
                                           String id, Function<T, String> identity) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        for (String candidate : List.of(key(arn.region(), id), id)) {
            Optional<T> found;
            if (store instanceof AccountAwareStorageBackend<T> aware) {
                found = aware.getForAccount(arn.accountId(), candidate)
                        .or(() -> aware.getLegacyForAccount(arn.accountId(), candidate));
            } else {
                found = store.get(candidate);
            }
            if (found.isPresent()) {
                return found.filter(value -> resourceArn.equals(identity.apply(value)));
            }
        }
        return Optional.empty();
    }

    public Map<String, String> listTagsForResource(String resourceName) {
        return Map.copyOf(resolveTagTarget(resourceName).tags());
    }

    public void addTagsToResource(String resourceName, Map<String, String> tags) {
        updateTags(resourceName, current -> current.putAll(tags));
    }

    public void removeTagsFromResource(String resourceName, Collection<String> tagKeys) {
        // A key that is not present is not an error on a live account; the ones that are get removed.
        updateTags(resourceName, current -> tagKeys.forEach(current::remove));
    }

    private void updateTags(String resourceName, Consumer<Map<String, String>> change) {
        // Resolve once to learn which record is meant, then do the read-modify-write under that
        // record's monitor and resolve again inside it: the record can be deleted in between, and
        // saving what the first read returned would put it back.
        String lockKey = resolveTagTarget(resourceName).lockKey();
        synchronized (lockFor(lockKey)) {
            TagTarget target = resolveTagTarget(resourceName);
            Map<String, String> updated = new LinkedHashMap<>(target.tags());
            change.accept(updated);
            target.save().accept(updated);
        }
    }

    private Object lockFor(String key) {
        return writeLocks.computeIfAbsent(key, k -> new Object());
    }

    /**
     * Resolves a tagging {@code ResourceName} to the DocumentDB record it names.
     *
     * <p>Only ARNs reach here: the router picks this service by looking the ARN's identifier up in
     * DocumentDB storage, so a bare name stays with RDS. The region and account are checked before
     * the identifier, as a live account checks them — storage is keyed by identifier alone, so an
     * ARN naming another region would otherwise resolve this caller's cluster.
     */
    private TagTarget resolveTagTarget(String resourceName) {
        return resolveTagTarget(resourceName, false);
    }

    private TagTarget resolveTagTarget(String resourceName, boolean storedOnly) {
        if (resourceName == null || resourceName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "ResourceName is required.", 400);
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceName);
        } catch (IllegalArgumentException malformed) {
            throw new AwsException("InvalidParameterValue", "Invalid resource name:  " + resourceName, 400);
        }
        if (!"rds".equals(arn.service())
                || !regionResolver.inRegionPartition(arn)
                || !storedOnly && (!regionResolver.getRegion().equals(arn.region())
                    || !Objects.equals(regionResolver.getAccountId(), arn.accountId()))) {
            // One message for both, which is what a live account answers.
            throw new AwsException("InvalidParameterValue",
                    "The specified resource name does not match an RDS resource in this region.", 400);
        }

        String resource = arn.resource();
        int separator = resource.indexOf(':');
        if (separator < 0) {
            throw new AwsException("InvalidParameterValue", "Invalid resource name:  " + resourceName, 400);
        }
        String type = resource.substring(0, separator);
        String id = resource.substring(separator + 1);

        // The record has to be the one this ARN names, not merely one of that identifier: records
        // are keyed by identifier alone, so an ARN whose region matches the caller but not the
        // stored record would otherwise be answered — and mutated — from another region's
        // resource. Reachable on the docdb credential scope, which dispatches here directly
        // rather than through the routing that matches the whole ARN.
        return switch (type) {
            case "cluster" -> {
                DocDbCluster cluster = readTagResource(clusters, resourceName, id, DocDbCluster::getDbClusterArn)
                        .orElseGet(() -> storedOnly ? null : getDbCluster(id));
                if (cluster == null) {
                    yield null;
                }
                requireArnNamesRecord(resourceName, cluster.getDbClusterArn(),
                        "DBClusterNotFoundFault", "DocDB cluster " + id + " not found.");
                yield new TagTarget("cluster:" + key(id), cluster.getTags(), updated -> {
                    cluster.setTags(updated);
                    clusters.put(key(id), cluster);
                });
            }
            case "db" -> {
                DocDbInstance instance = readTagResource(instances, resourceName, id, DocDbInstance::getDbInstanceArn)
                        .orElseGet(() -> storedOnly ? null : getDbInstance(id));
                if (instance == null) {
                    yield null;
                }
                requireArnNamesRecord(resourceName, instance.getDbInstanceArn(),
                        "DBInstanceNotFound", "DocDB instance " + id + " not found.");
                yield new TagTarget("instance:" + key(id), instance.getTags(), updated -> {
                    instance.setTags(updated);
                    instances.put(key(id), instance);
                });
            }
            case "cluster-snapshot" -> {
                if (!storedOnly) {
                    throw new AwsException("InvalidParameterValue",
                            "Tagging for resource type '" + type + "' is not yet implemented by Floci: " + resourceName, 400);
                }
                yield readTagResource(snapshots, resourceName, id, DocDbClusterSnapshot::getDbClusterSnapshotArn)
                        .map(snapshot -> new TagTarget("snapshot:" + key(arn.region(), id), snapshot.getTags(), updated -> {
                            snapshot.setTags(updated);
                            snapshots.put(key(arn.region(), id), snapshot);
                        })).orElse(null);
            }
            default -> {
                if (storedOnly) {
                    yield null;
                }
                throw new AwsException("InvalidParameterValue",
                        "Tagging for resource type '" + type + "' is not yet implemented by Floci: " + resourceName, 400);
            }
        };
    }
}

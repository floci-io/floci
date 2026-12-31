package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The RDS ARN namespace is shared by RDS and DocumentDB. */
@ApplicationScoped
public class RdsStoredResourceArns implements StoredResourceArns {
    private static final String DOCUMENT_ENGINE = "docdb";
    private static final String CLUSTER_MEMBERS = "DBClusterMembers.DBInstanceIdentifier";
    private static final String DB_INSTANCE = "db";

    private final RdsService rds;
    private final DocDbService documentDb;
    private final RdsExportTaskService exports;

    @Inject
    public RdsStoredResourceArns(RdsService rds, DocDbService documentDb, RdsExportTaskService exports) {
        this.rds = rds;
        this.documentDb = documentDb;
        this.exports = exports;
    }

    @Override
    public String namespace() {
        return "rds";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return rds.findStoredArn(type, names, region);
    }

    /**
     * As {@link #find}, and the DB instance a request names by its resource ID, the one member the table finds a DB
     * instance by (a point-in-time restore's {@code SourceDbiResourceId}, read where the request leaves its identifier
     * out), as RDS holds it for the caller; none for a resource ID it holds no instance of.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        if (DB_INSTANCE.equals(type)) {
            return names.size() == 1 ? rds.storedInstanceArnByResourceId(names.getFirst(), region) : Optional.empty();
        }
        return find(type, names, region);
    }

    /**
     * As {@link #recordedValues}, and for the DB instance found by its resource ID, what the one RDS holds of that ID
     * recorded: the live instance's description, or what the automated backup kept of it in the Region holds, the one
     * retained after its deletion even where a live instance of the same name holds its ARN now.
     */
    @Override
    public Map<String, List<String>> foundRecordedValues(String arn, String type, List<String> members,
                                                         List<String> names, String region,
                                                         Collection<String> recorded) {
        if (DB_INSTANCE.equals(type)) {
            return names.size() == 1 ? rds.storedRecordArnByResourceId(names.getFirst(), region)
                    .map(held -> recordedValues(held, recorded)).orElse(Map.of()) : Map.of();
        }
        return recordedValues(arn, recorded);
    }

    @Override
    public List<String> through(String member, String value, String region) {
        return "ExportTaskIdentifier".equals(member)
                ? exports.storedSourceArn(value, region).stream().toList() : List.of();
    }

    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        // The DB instances a cluster holds, as DeleteDBCluster's response describes it.
        List<String> held = members.contains(CLUSTER_MEMBERS) ? rds.storedClusterMembers(arn) : List.of();
        if (!held.isEmpty()) {
            return Map.of(CLUSTER_MEMBERS, held);
        }
        Map<String, List<String>> recorded = new LinkedHashMap<>();
        recordMembers(arn).forEach((member, value) -> {
            if (members.contains(member)) {
                recorded.put(member, value);
            }
        });
        return recorded;
    }

    /**
     * What DescribeDBInstances reports of the stored DB instance {@code arn} names, by member; or, of those members,
     * what the DB snapshot it names holds of the instance it was taken from (the Engine, Iops and AllocatedStorage
     * DescribeDBSnapshots reports, and its DBInstanceClass, which AWS's emulator keeps as "what a restore of this
     * snapshot provisions when the request names no class of its own"), or what the automated backup it names holds
     * of its instance, or of its live source where it is replicated, as a restore from it reads it
     * ({@link RdsService#storedBackupInstance}) (the Engine and AllocatedStorage DescribeDBInstanceAutomatedBackups
     * reports, and its
     * DBInstanceClass: the RDS user guide's retained automated backups "include your DB instance properties like
     * allocated storage and DB instance class"). A snapshot kept before Floci kept a snapshot's IOPS, on a storage type
     * carrying them, records Iops with no value: what it held is not known. Empty for none.
     */
    private Map<String, List<String>> recordMembers(String arn) {
        Map<String, List<String>> members = new LinkedHashMap<>();
        if (AwsArnUtils.isArnFor(arn, "rds", "snapshot")) {
            rds.storedSnapshot(arn).ifPresent(snapshot -> {
                put(members, "DBInstanceClass", snapshot.getDbInstanceClass());
                put(members, "Engine", RdsQueryHandler.snapshotEngine(snapshot));
                if (snapshot.getIops() != null) {
                    put(members, "Iops", String.valueOf(snapshot.getIops()));
                } else if (DbInstanceSettings.carriesIops(snapshot.getStorageType())) {
                    members.put("Iops", List.of());
                }
                put(members, "AllocatedStorage", String.valueOf(snapshot.getAllocatedStorage()));
            });
            return members;
        }
        if (AwsArnUtils.isArnFor(arn, "rds", "cluster-snapshot")) {
            rds.storedClusterSnapshot(arn).ifPresent(snapshot -> putClusterSnapshotMembers(members, snapshot));
            return members;
        }
        if (AwsArnUtils.isArnFor(arn, "rds", "auto-backup")) {
            rds.storedBackupInstance(arn).ifPresent(instance -> {
                put(members, "DBInstanceClass", instance.getDbInstanceClass());
                put(members, "Engine", RdsQueryHandler.instanceEngine(instance));
                put(members, "AllocatedStorage", String.valueOf(instance.getAllocatedStorage()));
            });
            return members;
        }
        if (!AwsArnUtils.isArnFor(arn, "rds", "db")) {
            return members;
        }
        Optional<DocDbInstance> document = documentDb.storedInstance(arn);
        if (document.isPresent()) {
            put(members, "DBInstanceClass", document.get().getDbInstanceClass());
            put(members, "Engine", DOCUMENT_ENGINE);
            put(members, "MultiAZ", "false");
            put(members, "StorageEncrypted", String.valueOf(documentDb.storageEncrypted(document.get())));
            return members;
        }
        rds.storedInstance(arn).ifPresent(instance -> putInstanceMembers(members, instance));
        return members;
    }

    /**
     * Puts in {@code members} what a DB cluster snapshot holds of a Multi-AZ DB cluster, as a DB instance restored from
     * it takes it ({@link RdsService#restoreDbInstanceFromDbClusterSnapshot}): the class of the cluster's instances,
     * which AWS's emulator keeps as "the class a DB instance restored from this snapshot is provisioned with when the
     * request names none", and the Engine and AllocatedStorage DescribeDBClusterSnapshots reports. The restore takes
     * no Provisioned IOPS from it, so on a storage type carrying them the instance's IOPS are not the snapshot's to
     * tell: Iops is recorded with no value.
     */
    private static void putClusterSnapshotMembers(Map<String, List<String>> members, DbClusterSnapshot snapshot) {
        put(members, "DBInstanceClass", snapshot.getDbClusterInstanceClass());
        put(members, "Engine", snapshot.getEngineIdentifier());
        if (DbInstanceSettings.carriesIops(snapshot.getStorageType())) {
            members.put("Iops", List.of());
        }
        put(members, "AllocatedStorage", String.valueOf(snapshot.getAllocatedStorage()));
    }

    /** Puts in {@code members} what DescribeDBInstances reports of {@code instance}, by member. */
    private static void putInstanceMembers(Map<String, List<String>> members, DbInstance instance) {
        put(members, "DBInstanceClass", instance.getDbInstanceClass());
        put(members, "Engine", RdsQueryHandler.instanceEngine(instance));
        put(members, "DBName", instance.getDbName());
        put(members, "MultiAZ", String.valueOf(instance.isMultiAz()));
        put(members, "Iops", RdsQueryHandler.iops(instance));
        put(members, "StorageEncrypted", String.valueOf(instance.isStorageEncrypted()));
        put(members, "AllocatedStorage", String.valueOf(instance.getAllocatedStorage()));
    }

    /** Puts {@code value} in {@code members} as what {@code member} records, unless it is none or blank. */
    private static void put(Map<String, List<String>> members, String member, String value) {
        if (value != null && !value.isBlank()) {
            members.put(member, List.of(value));
        }
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        // Match Query dispatch precedence, including an owner's empty tag set after untagging.
        return documentDb.storedResourceTags(arn)
                .orElseGet(() -> rds.storedTags(arn));
    }
}

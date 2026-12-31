package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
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
        recordMembers(arn).ifPresent(record -> record.forEach((member, value) -> {
            if (members.contains(member)) {
                recorded.put(member, value);
            }
        }));
        return recorded;
    }

    @Override
    public boolean held(String arn) {
        return recordMembers(arn).isPresent();
    }

    /**
     * What DescribeDBInstances reports of the stored DB instance {@code arn} names, by member; or, of those members,
     * what the DB snapshot it names holds of the instance it was taken from (the Engine, Iops and AllocatedStorage
     * DescribeDBSnapshots reports, and its DBInstanceClass and DBName, which AWS's emulator keeps as "what a restore of
     * this snapshot provisions when the request names no class of its own" and the database "the snapshot's data lives
     * in"), or what the automated backup it names holds of its instance, or of its live source where it is replicated,
     * as a restore from it reads it ({@link RdsService#storedBackupInstance}) (the Engine, AllocatedStorage and Iops
     * DescribeDBInstanceAutomatedBackups reports, its DBInstanceClass: the RDS user guide's retained automated backups
     * "include your DB instance properties like allocated storage and DB instance class", and the DBName of the
     * databases its data holds), or the DBClusterInstanceClass, AllocatedStorage, Iops, Engine and StorageEncrypted
     * DescribeDBClusters reports of the DB cluster it names (AWS's emulator's copy of a DB cluster keeps its fields of
     * those names, and its DB cluster has no field of a DB instance's DBInstanceClass, DBName or MultiAZ, so a DB
     * cluster records none of those), or the Source DescribeBlueGreenDeployments reports of the blue/green deployment
     * it names, the database whose kind decides what a switchover or a deletion of it needs beside its own action, as
     * the user guides list them. A DocumentDB instance, cluster or cluster snapshot, whose ARN is of the same
     * namespace, is recorded as DocumentDB describes it, first as {@link #storedTags} reads it: its engine and its
     * encryption, and an instance's class and its single Availability Zone; DocumentDB's DBCluster and
     * DBClusterSnapshot have no storage size, Provisioned IOPS or class of their own. Empty for none held.
     */
    private Optional<Map<String, List<String>>> recordMembers(String arn) {
        if (AwsArnUtils.isArnFor(arn, "rds", "snapshot")) {
            return rds.storedSnapshot(arn).map(snapshot -> {
                Map<String, List<String>> members = new LinkedHashMap<>();
                put(members, "DBInstanceClass", snapshot.getDbInstanceClass());
                put(members, "Engine", RdsQueryHandler.snapshotEngine(snapshot));
                if (snapshot.getIops() != null) {
                    put(members, "Iops", String.valueOf(snapshot.getIops()));
                }
                put(members, "AllocatedStorage", String.valueOf(snapshot.getAllocatedStorage()));
                put(members, "DBName", snapshot.getDbName());
                return members;
            });
        }
        if (AwsArnUtils.isArnFor(arn, "rds", "cluster-snapshot")) {
            return documentDb.storedClusterSnapshot(arn).map(snapshot -> documentMembers(snapshot.isStorageEncrypted()))
                    .or(() -> rds.storedClusterSnapshot(arn).map(RdsStoredResourceArns::clusterSnapshotMembers));
        }
        if (AwsArnUtils.isArnFor(arn, "rds", "auto-backup")) {
            return rds.storedBackupInstance(arn).map(instance -> {
                Map<String, List<String>> members = new LinkedHashMap<>();
                put(members, "DBInstanceClass", instance.getDbInstanceClass());
                put(members, "Engine", RdsQueryHandler.instanceEngine(instance));
                put(members, "AllocatedStorage", String.valueOf(instance.getAllocatedStorage()));
                put(members, "Iops", RdsQueryHandler.iops(instance));
                put(members, "DBName", instance.getDbName());
                return members;
            });
        }
        if (AwsArnUtils.isArnFor(arn, "rds", "deployment")) {
            return rds.storedBlueGreenDeployment(arn).map(deployment -> {
                Map<String, List<String>> members = new LinkedHashMap<>();
                put(members, "Source", deployment.getSource());
                return members;
            });
        }
        if (AwsArnUtils.isArnFor(arn, "rds", "cluster")) {
            return documentDb.storedCluster(arn).map(cluster -> documentMembers(cluster.isStorageEncrypted()))
                    .or(() -> rds.storedCluster(arn).map(cluster -> {
                        Map<String, List<String>> members = new LinkedHashMap<>();
                        put(members, "DBClusterInstanceClass", cluster.getDbClusterInstanceClass());
                        put(members, "AllocatedStorage", text(cluster.getAllocatedStorage()));
                        put(members, "Iops", text(cluster.getIops()));
                        put(members, "Engine", RdsQueryHandler.clusterEngine(cluster));
                        put(members, "StorageEncrypted", String.valueOf(cluster.isStorageEncrypted()));
                        return members;
                    }));
        }
        if (!AwsArnUtils.isArnFor(arn, "rds", "db")) {
            return Optional.empty();
        }
        Optional<DocDbInstance> document = documentDb.storedInstance(arn);
        if (document.isPresent()) {
            Map<String, List<String>> members = documentMembers(documentDb.storageEncrypted(document.get()));
            put(members, "DBInstanceClass", document.get().getDbInstanceClass());
            put(members, "MultiAZ", "false");
            return Optional.of(members);
        }
        return rds.storedInstance(arn).map(instance -> {
            Map<String, List<String>> members = new LinkedHashMap<>();
            putInstanceMembers(members, instance);
            return members;
        });
    }

    /** What DocumentDB describes of a resource of its own: its engine and whether it is encrypted, by member. */
    private static Map<String, List<String>> documentMembers(boolean encrypted) {
        Map<String, List<String>> members = new LinkedHashMap<>();
        put(members, "Engine", DOCUMENT_ENGINE);
        put(members, "StorageEncrypted", String.valueOf(encrypted));
        return members;
    }

    /**
     * What a DB cluster snapshot holds of a Multi-AZ DB cluster, by member, as a DB instance or a DB
     * cluster restored from it takes it ({@link RdsService#restoreDbInstanceFromDbClusterSnapshot}): the class of the
     * cluster's instances, which AWS's emulator keeps as "the class a DB instance restored from this snapshot is
     * provisioned with when the request names none", as the instance's DBInstanceClass and the cluster's
     * DBClusterInstanceClass, and the Engine and AllocatedStorage DescribeDBClusterSnapshots reports. It keeps no
     * Provisioned IOPS (DescribeDBClusterSnapshots reports none, and AWS's emulator says "A DB cluster snapshot records
     * no provisioned IOPS of its own"), so Iops is not recorded.
     */
    private static Map<String, List<String>> clusterSnapshotMembers(DbClusterSnapshot snapshot) {
        Map<String, List<String>> members = new LinkedHashMap<>();
        put(members, "DBInstanceClass", snapshot.getDbClusterInstanceClass());
        put(members, "DBClusterInstanceClass", snapshot.getDbClusterInstanceClass());
        put(members, "Engine", snapshot.getEngineIdentifier());
        put(members, "AllocatedStorage", String.valueOf(snapshot.getAllocatedStorage()));
        return members;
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

    /** {@code value} as text, none for none. */
    private static String text(Integer value) {
        return value == null ? null : String.valueOf(value);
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

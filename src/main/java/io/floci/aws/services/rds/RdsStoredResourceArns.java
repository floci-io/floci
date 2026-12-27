package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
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
        if ("snapshot".equals(type) && names.size() == 1) {
            return documentDb.findStoredSnapshotArn(names.getFirst(), region)
                    .or(() -> rds.findStoredArn(type, names, region));
        }
        return rds.findStoredArn(type, names, region);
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
        instanceMembers(arn).forEach((member, value) -> {
            if (members.contains(member) && value != null && !value.isBlank()) {
                recorded.put(member, List.of(value));
            }
        });
        return recorded;
    }

    /** What DescribeDBInstances reports of the stored DB instance {@code arn} names, by member; empty for none. */
    private Map<String, String> instanceMembers(String arn) {
        Map<String, String> members = new LinkedHashMap<>();
        if (!AwsArnUtils.isArnFor(arn, "rds", "db")) {
            return members;
        }
        Optional<DocDbInstance> document = documentDb.storedInstance(arn);
        if (document.isPresent()) {
            members.put("DBInstanceClass", document.get().getDbInstanceClass());
            members.put("Engine", DOCUMENT_ENGINE);
            members.put("MultiAZ", "false");
            members.put("StorageEncrypted", String.valueOf(documentDb.storageEncrypted(document.get())));
            return members;
        }
        rds.storedInstance(arn).ifPresent(instance -> {
            members.put("DBInstanceClass", instance.getDbInstanceClass());
            members.put("Engine", RdsQueryHandler.instanceEngine(instance));
            members.put("DBName", instance.getDbName());
            members.put("MultiAZ", String.valueOf(instance.isMultiAz()));
            members.put("Iops", RdsQueryHandler.iops(instance));
            members.put("StorageEncrypted", String.valueOf(instance.isStorageEncrypted()));
            members.put("AllocatedStorage", String.valueOf(instance.getAllocatedStorage()));
        });
        return members;
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        // Match Query dispatch precedence, including an owner's empty tag set after untagging.
        return documentDb.storedResourceTags(arn)
                .orElseGet(() -> rds.storedTags(arn));
    }
}

package io.floci.aws.services.docdb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.RdsFamilyQuerySupport;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbClusterSettings;
import io.floci.aws.services.docdb.model.DocDbClusterSnapshot;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.docdb.model.DocDbInstanceSettings;
import io.floci.core.xml.XmlBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@ApplicationScoped
public class DocDbQueryHandler {

    /** The botocore client DocumentDB's API is modeled as, which its responses are written by. */
    public static final String CLIENT = "docdb";

    private static final Logger LOG = Logger.getLogger(DocDbQueryHandler.class);

    private final DocDbService service;
    private final EmulatorConfig config;

    @Inject
    public DocDbQueryHandler(DocDbService service, EmulatorConfig config) {
        this.service = service;
        this.config = config;
    }

    public Response handle(String action, MultivaluedMap<String, String> params) {
        LOG.infov("DocDB action: {0}", action);
        try {
            return switch (action) {
                case "CreateDBCluster"    -> handleCreateDbCluster(params);
                case "DescribeDBClusters" -> handleDescribeDbClusters(params);
                case "DescribeDBClusterSnapshots" -> handleDescribeDbClusterSnapshots(params);
                case "CreateDBClusterSnapshot" -> handleCreateDbClusterSnapshot(params);
                case "DeleteDBClusterSnapshot" -> handleDeleteDbClusterSnapshot(params);
                case "RestoreDBClusterFromSnapshot" -> handleRestoreDbClusterFromSnapshot(params);
                case "RestoreDBClusterToPointInTime" -> handleRestoreDbClusterToPointInTime(params);
                case "DescribeGlobalClusters" -> handleDescribeGlobalClusters(params);
                case "DeleteDBCluster"    -> handleDeleteDbCluster(params);
                case "ModifyDBCluster"    -> handleModifyDbCluster(params);
                case "CreateDBInstance"   -> handleCreateDbInstance(params);
                case "DescribeDBInstances"-> handleDescribeDbInstances(params);
                case "DeleteDBInstance"   -> handleDeleteDbInstance(params);
                case "ModifyDBInstance"   -> handleModifyDbInstance(params);
                case "ListTagsForResource" -> handleListTagsForResource(params);
                case "AddTagsToResource"   -> handleAddTagsToResource(params);
                case "RemoveTagsFromResource" -> handleRemoveTagsFromResource(params);
                default -> AwsQueryResponse.error("UnsupportedOperation",
                        "Operation " + action + " is not supported by DocDB.", AwsNamespaces.RDS, 400);
            };
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        } catch (Exception e) {
            LOG.errorv(e, "Unexpected error in DocDB {0}", action);
            return AwsQueryResponse.error("InternalFailure",
                    "An internal error occurred while processing the request.",
                    AwsNamespaces.RDS, 500);
        }
    }

    // ── Clusters ──────────────────────────────────────────────────────────────

    private Response handleCreateDbCluster(MultivaluedMap<String, String> params) {
        String id = params.getFirst("DBClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        String engineVersion = params.getFirst("EngineVersion");
        String masterUsername = params.getFirst("MasterUsername");
        String masterPassword = params.getFirst("MasterUserPassword");
        boolean iamEnabled = "true".equalsIgnoreCase(params.getFirst("EnableIAMDatabaseAuthentication"));

        // Tags given at create are readable back on a live account; they go in with the record.
        DocDbCluster cluster = service.createDbCluster(id, engineVersion,
                masterUsername, masterPassword, iamEnabled, clusterSettings(params, true), parseTags(params));
        return Response.ok(AwsQueryResponse.envelope("CreateDBCluster", AwsNamespaces.RDS,
                clusterXml(cluster))).build();
    }

    private Response handleDescribeDbClusters(MultivaluedMap<String, String> params) {
        String identifier = params.getFirst("DBClusterIdentifier");
        String filterId = identifier;
        if (filterId == null || filterId.isBlank()) {
            filterId = extractFilterValue(params, "db-cluster-id");
        }

        // AWS parity: the DBClusterIdentifier parameter faults with
        // DBClusterNotFoundFault when no cluster matches, while the
        // db-cluster-id Filters form returns an empty list.
        if (identifier != null && !identifier.isBlank()) {
            service.getDbCluster(identifier); // throws DBClusterNotFoundFault if absent
        }

        Collection<DocDbCluster> result = service.listDbClusters(filterId);

        XmlBuilder xml = new XmlBuilder().start("DBClusters");
        for (DocDbCluster c : result) {
            xml.start("DBCluster").raw(clusterInnerXml(c)).end("DBCluster");
        }
        xml.end("DBClusters");
        return Response.ok(AwsQueryResponse.envelope("DescribeDBClusters", AwsNamespaces.RDS, xml.build())).build();
    }

    /**
     * The rows the list form of DescribeDBClusters would return, for the RDS-family listing that
     * {@code RdsQueryHandler} assembles: a live account lists DocumentDB clusters from the RDS
     * endpoint and the DocumentDB endpoint alike.
     */
    public List<String> clusterRowsXml(String filterId) {
        return service.listDbClusters(filterId).stream().map(this::clusterInnerXml).toList();
    }

    /**
     * The rows the list form of DescribeDBClusterSnapshots would return, for the RDS-family listing
     * {@code RdsQueryHandler} assembles: a live account lists DocumentDB cluster snapshots from the
     * RDS endpoint too.
     */
    public List<String> clusterSnapshotRowsXml(String clusterId, String snapshotType) {
        return service.describeDbClusterSnapshots(null, clusterId, snapshotType).stream()
                .map(this::snapshotInnerXml).toList();
    }

    public List<String> instanceRowsXml(String filterId) {
        return instanceRowsXml(filterId, List.of());
    }

    /** The instance rows of the clusters a {@code db-cluster-id} filter names; every row when it is empty. */
    public List<String> instanceRowsXml(String filterId, Collection<String> clusterIds) {
        return service.listDbInstances(filterId).stream()
                .filter(i -> RdsFamilyQuerySupport.inCluster(i.getDbClusterIdentifier(), i.getDbInstanceArn(), clusterIds))
                .map(this::instanceInnerXml)
                .toList();
    }

    private Response handleDescribeGlobalClusters(MultivaluedMap<String, String> params) {
        return RdsFamilyQuerySupport.handleDescribeGlobalClusters(LOG, params);
    }

    private Response handleDescribeDbClusterSnapshots(MultivaluedMap<String, String> params) {
        String clusterId = params.getFirst("DBClusterIdentifier");
        if (clusterId == null || clusterId.isBlank()) {
            clusterId = extractFilterValue(params, "db-cluster-id");
        }
        List<DocDbClusterSnapshot> found = service.describeDbClusterSnapshots(
                params.getFirst("DBClusterSnapshotIdentifier"), clusterId, params.getFirst("SnapshotType"));
        XmlBuilder xml = new XmlBuilder().start("DBClusterSnapshots");
        for (DocDbClusterSnapshot snapshot : found) {
            xml.start("DBClusterSnapshot").raw(snapshotInnerXml(snapshot)).end("DBClusterSnapshot");
        }
        xml.end("DBClusterSnapshots");
        return Response.ok(AwsQueryResponse.envelope("DescribeDBClusterSnapshots", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleCreateDbClusterSnapshot(MultivaluedMap<String, String> params) {
        DocDbClusterSnapshot snapshot = service.createDbClusterSnapshot(
                params.getFirst("DBClusterSnapshotIdentifier"), params.getFirst("DBClusterIdentifier"),
                parseTags(params));
        return Response.ok(AwsQueryResponse.envelope("CreateDBClusterSnapshot", AwsNamespaces.RDS,
                snapshotXml(snapshot))).build();
    }

    private Response handleDeleteDbClusterSnapshot(MultivaluedMap<String, String> params) {
        DocDbClusterSnapshot snapshot = service.deleteDbClusterSnapshot(params.getFirst("DBClusterSnapshotIdentifier"));
        return Response.ok(AwsQueryResponse.envelope("DeleteDBClusterSnapshot", AwsNamespaces.RDS,
                snapshotXml(snapshot))).build();
    }

    private Response handleRestoreDbClusterFromSnapshot(MultivaluedMap<String, String> params) {
        String id = params.getFirst("DBClusterIdentifier");
        String snapshotId = params.getFirst("SnapshotIdentifier");
        if (id == null || id.isBlank() || snapshotId == null || snapshotId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBClusterIdentifier and SnapshotIdentifier are required.", AwsNamespaces.RDS, 400);
        }
        DocDbCluster cluster = service.restoreDbClusterFromSnapshot(id, snapshotId,
                params.getFirst("EngineVersion"), clusterSettings(params, true), parseTags(params));
        return Response.ok(AwsQueryResponse.envelope("RestoreDBClusterFromSnapshot", AwsNamespaces.RDS,
                clusterXml(cluster))).build();
    }

    private Response handleRestoreDbClusterToPointInTime(MultivaluedMap<String, String> params) {
        String id = params.getFirst("DBClusterIdentifier");
        String sourceId = params.getFirst("SourceDBClusterIdentifier");
        if (id == null || id.isBlank() || sourceId == null || sourceId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBClusterIdentifier and SourceDBClusterIdentifier are required.", AwsNamespaces.RDS, 400);
        }
        // The same checks as RDS's restore; only the latest restorable time is modeled, so a
        // requested time is refused rather than silently answered with the source's current data.
        boolean restoreTimeGiven = params.getFirst("RestoreToTime") != null && !params.getFirst("RestoreToTime").isBlank();
        boolean latestRequested = Boolean.TRUE.equals(optionalBoolean(params.getFirst("UseLatestRestorableTime")));
        if (restoreTimeGiven && latestRequested) {
            return AwsQueryResponse.error("InvalidParameterCombination",
                    "RestoreToTime cannot be specified when UseLatestRestorableTime is true.", AwsNamespaces.RDS, 400);
        }
        if (!restoreTimeGiven && !latestRequested) {
            return AwsQueryResponse.error("InvalidParameterCombination",
                    "Specify either RestoreToTime or UseLatestRestorableTime.", AwsNamespaces.RDS, 400);
        }
        if (restoreTimeGiven) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "Floci restores DocumentDB clusters to the latest restorable time only; use UseLatestRestorableTime.",
                    AwsNamespaces.RDS, 400);
        }
        DocDbCluster cluster = service.restoreDbClusterToPointInTime(id, sourceId,
                clusterSettings(params, true), parseTags(params));
        return Response.ok(AwsQueryResponse.envelope("RestoreDBClusterToPointInTime", AwsNamespaces.RDS,
                clusterXml(cluster))).build();
    }

    /** A cluster snapshot as DescribeDBClusterSnapshots lists it. */
    public String snapshotXml(DocDbClusterSnapshot snapshot) {
        return new XmlBuilder().start("DBClusterSnapshot").raw(snapshotInnerXml(snapshot))
                .end("DBClusterSnapshot").build();
    }

    private String snapshotInnerXml(DocDbClusterSnapshot s) {
        XmlBuilder xml = new XmlBuilder()
                .elem("DBClusterSnapshotIdentifier", s.getDbClusterSnapshotIdentifier())
                .elem("DBClusterIdentifier", s.getDbClusterIdentifier())
                .elem("SnapshotCreateTime", s.getSnapshotCreateTime() != null ? s.getSnapshotCreateTime().toString() : "")
                .elem("Engine", "docdb")
                .elem("Status", s.getStatus())
                .elem("Port", s.getPort())
                .elem("ClusterCreateTime", s.getClusterCreateTime() != null ? s.getClusterCreateTime().toString() : "")
                .elem("MasterUsername", s.getMasterUsername())
                .elem("EngineVersion", s.getEngineVersion())
                .elem("SnapshotType", s.getSnapshotType())
                .elem("PercentProgress", 100)
                .elem("StorageEncrypted", s.isStorageEncrypted())
                .elem("DBClusterSnapshotArn", s.getDbClusterSnapshotArn());
        if (s.getKmsKeyId() != null && !s.getKmsKeyId().isBlank()) {
            xml.elem("KmsKeyId", s.getKmsKeyId());
        }
        return availabilityZonesXml(xml, service.availabilityZonesOf(s)).build();
    }

    private Response handleDeleteDbCluster(MultivaluedMap<String, String> params) {
        String id = params.getFirst("DBClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        DocDbCluster cluster = service.getDbCluster(id);
        service.deleteDbCluster(id);
        return Response.ok(AwsQueryResponse.envelope("DeleteDBCluster", AwsNamespaces.RDS,
                clusterXml(cluster))).build();
    }

    private Response handleModifyDbCluster(MultivaluedMap<String, String> params) {
        String id = params.getFirst("DBClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        String engineVersion = params.getFirst("EngineVersion");
        String iamStr = params.getFirst("EnableIAMDatabaseAuthentication");
        Boolean iamEnabled = iamStr != null ? Boolean.parseBoolean(iamStr) : null;

        DocDbCluster cluster = service.modifyDbCluster(id, engineVersion, iamEnabled, clusterSettings(params, false));
        return Response.ok(AwsQueryResponse.envelope("ModifyDBCluster", AwsNamespaces.RDS,
                clusterXml(cluster))).build();
    }

    // ── Instances ─────────────────────────────────────────────────────────────

    private Response handleCreateDbInstance(MultivaluedMap<String, String> params) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        String dbClusterIdentifier = params.getFirst("DBClusterIdentifier");
        if (dbClusterIdentifier == null || dbClusterIdentifier.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBClusterIdentifier is required for DocDB instances.", AwsNamespaces.RDS, 400);
        }
        String dbInstanceClass = params.getFirst("DBInstanceClass");
        String engineVersion = params.getFirst("EngineVersion");
        boolean iamEnabled = "true".equalsIgnoreCase(params.getFirst("EnableIAMDatabaseAuthentication"));

        DocDbInstance instance = service.createDbInstance(id, dbClusterIdentifier, dbInstanceClass, engineVersion,
                iamEnabled, params.getFirst("AvailabilityZone"), instanceSettings(params), parseTags(params));
        return Response.ok(AwsQueryResponse.envelope("CreateDBInstance", AwsNamespaces.RDS,
                instanceXml(instance))).build();
    }

    private Response handleDescribeDbInstances(MultivaluedMap<String, String> params) {
        String identifier = params.getFirst("DBInstanceIdentifier");
        String filterId = identifier;
        if (filterId == null || filterId.isBlank()) {
            filterId = extractFilterValue(params, "db-instance-id");
        }

        // AWS parity: the DBInstanceIdentifier parameter faults with
        // DBInstanceNotFound when no instance matches, while the
        // db-instance-id Filters form returns an empty list.
        if (identifier != null && !identifier.isBlank()) {
            service.getDbInstance(identifier); // throws DBInstanceNotFound if absent
        }

        Collection<DocDbInstance> result = service.listDbInstances(filterId);

        XmlBuilder xml = new XmlBuilder().start("DBInstances");
        for (DocDbInstance i : result) {
            xml.start("DBInstance").raw(instanceInnerXml(i)).end("DBInstance");
        }
        xml.end("DBInstances");
        return Response.ok(AwsQueryResponse.envelope("DescribeDBInstances", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleDeleteDbInstance(MultivaluedMap<String, String> params) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        DocDbInstance instance = service.getDbInstance(id);
        service.deleteDbInstance(id);
        return Response.ok(AwsQueryResponse.envelope("DeleteDBInstance", AwsNamespaces.RDS,
                instanceXml(instance))).build();
    }

    private Response handleModifyDbInstance(MultivaluedMap<String, String> params) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        String dbInstanceClass = params.getFirst("DBInstanceClass");
        String iamStr = params.getFirst("EnableIAMDatabaseAuthentication");
        Boolean iamEnabled = iamStr != null ? Boolean.parseBoolean(iamStr) : null;

        DocDbInstance instance = service.modifyDbInstance(id, dbInstanceClass, iamEnabled, instanceSettings(params));
        return Response.ok(AwsQueryResponse.envelope("ModifyDBInstance", AwsNamespaces.RDS,
                instanceXml(instance))).build();
    }

    /**
     * The cluster settings a request carries. DBSubnetGroupName, StorageEncrypted, KmsKeyId and
     * AvailabilityZones are fixed at create and not in the ModifyDBCluster shape, so a modify reads
     * the rest only. Port is not taken from the request: the port a cluster reports is the one it
     * is reachable on.
     */
    private static DocDbClusterSettings clusterSettings(MultivaluedMap<String, String> params, boolean create) {
        List<String> securityGroups = memberList(params, "VpcSecurityGroupIds.VpcSecurityGroupId.");
        return new DocDbClusterSettings(
                create ? params.getFirst("DBSubnetGroupName") : null,
                params.getFirst("DBClusterParameterGroupName"),
                securityGroups.isEmpty() ? null : securityGroups,
                create ? optionalBoolean(params.getFirst("StorageEncrypted")) : null,
                create ? params.getFirst("KmsKeyId") : null,
                optionalInt(params.getFirst("BackupRetentionPeriod")),
                params.getFirst("PreferredBackupWindow"),
                params.getFirst("PreferredMaintenanceWindow"),
                optionalBoolean(params.getFirst("DeletionProtection")),
                create ? availabilityZones(params) : null);
    }

    private static List<String> availabilityZones(MultivaluedMap<String, String> params) {
        List<String> zones = memberList(params, "AvailabilityZones.AvailabilityZone.");
        if (zones.isEmpty()) {
            zones = memberList(params, "AvailabilityZones.member.");
        }
        return zones.isEmpty() ? null : zones;
    }

    private static DocDbInstanceSettings instanceSettings(MultivaluedMap<String, String> params) {
        return new DocDbInstanceSettings(
                optionalBoolean(params.getFirst("AutoMinorVersionUpgrade")),
                params.getFirst("PreferredMaintenanceWindow"),
                optionalBoolean(params.getFirst("CopyTagsToSnapshot")),
                optionalInt(params.getFirst("PromotionTier")));
    }

    private static List<String> memberList(MultivaluedMap<String, String> params, String prefix) {
        List<String> values = new ArrayList<>();
        for (int i = 1; ; i++) {
            String value = params.getFirst(prefix + i);
            if (value == null) {
                break;
            }
            if (!value.isBlank()) {
                values.add(value);
            }
        }
        return values;
    }

    /** A live account reads any Query boolean that is not "false" as true. */
    private static Boolean optionalBoolean(String value) {
        return value == null ? null : !"false".equalsIgnoreCase(value.trim());
    }

    private static Integer optionalInt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", "Value " + value + " is not a valid integer.", 400);
        }
    }

    // ── XML builders ──────────────────────────────────────────────────────────

    /** A cluster as DescribeDBClusters lists it. */
    public String clusterXml(DocDbCluster c) {
        return new XmlBuilder().start("DBCluster").raw(clusterInnerXml(c)).end("DBCluster").build();
    }

    private String clusterInnerXml(DocDbCluster c) {
        XmlBuilder xml = new XmlBuilder()
                .elem("DBClusterIdentifier", c.getDbClusterIdentifier())
                .elem("Status", c.getStatus())
                .elem("Engine", "docdb")
                .elem("EngineVersion", c.getEngineVersion())
                .elem("Endpoint", c.getEndpoint())
                .elem("ReaderEndpoint", c.getReaderEndpoint())
                .elem("Port", c.getPort())
                .elem("MasterUsername", c.getMasterUsername())
                .elem("IAMDatabaseAuthenticationEnabled", c.isIamDatabaseAuthenticationEnabled())
                .elem("MultiAZ", false)
                .elem("StorageEncrypted", c.isStorageEncrypted())
                .elem("DBSubnetGroup", c.getDbSubnetGroupName() != null ? c.getDbSubnetGroupName() : "default")
                .elem("DBClusterParameterGroup", c.getDbClusterParameterGroupName() != null
                        ? c.getDbClusterParameterGroupName()
                        : "default." + DocDbService.parameterGroupFamily(c.getEngineVersion()))
                .elem("BackupRetentionPeriod", c.getBackupRetentionPeriod())
                .elem("PreferredBackupWindow", c.getPreferredBackupWindow() != null
                        ? c.getPreferredBackupWindow() : BackupWindows.DEFAULT_BACKUP_WINDOW)
                .elem("PreferredMaintenanceWindow", c.getPreferredMaintenanceWindow() != null
                        ? c.getPreferredMaintenanceWindow() : BackupWindows.DEFAULT_MAINTENANCE_WINDOW)
                .elem("DeletionProtection", c.isDeletionProtection())
                .elem("DbClusterResourceId", c.getDbClusterResourceId())
                .elem("DBClusterArn", c.getDbClusterArn());
        if (c.getKmsKeyId() != null && !c.getKmsKeyId().isBlank()) {
            xml.elem("KmsKeyId", c.getKmsKeyId());
        }
        xml.start("VpcSecurityGroups");
        for (String groupId : c.getVpcSecurityGroupIds()) {
            xml.start("VpcSecurityGroupMembership")
               .elem("VpcSecurityGroupId", groupId)
               .elem("Status", "active")
               .end("VpcSecurityGroupMembership");
        }
        xml.end("VpcSecurityGroups")
           .start("DBClusterMembers");
        if (c.getDbClusterMembers() != null) {
            for (String memberId : c.getDbClusterMembers()) {
                xml.start("member")
                   .elem("DBInstanceIdentifier", memberId)
                   .elem("IsClusterWriter", true)
                   .end("member");
            }
        }
        xml.end("DBClusterMembers");
        return availabilityZonesXml(xml, c.getAvailabilityZones()).build();
    }

    private static XmlBuilder availabilityZonesXml(XmlBuilder xml, List<String> zones) {
        xml.start("AvailabilityZones");
        zones.forEach(zone -> xml.elem("AvailabilityZone", zone));
        return xml.end("AvailabilityZones");
    }

    /** An instance as DescribeDBInstances lists it. */
    public String instanceXml(DocDbInstance i) {
        return new XmlBuilder().start("DBInstance").raw(instanceInnerXml(i)).end("DBInstance").build();
    }

    private String instanceInnerXml(DocDbInstance i) {
        return new XmlBuilder()
                .elem("DBInstanceIdentifier", i.getDbInstanceIdentifier())
                .elem("DBClusterIdentifier", i.getDbClusterIdentifier())
                .elem("DBInstanceClass", i.getDbInstanceClass())
                .elem("DBInstanceStatus", i.getStatus())
                .elem("Engine", "docdb")
                .elem("EngineVersion", i.getEngineVersion())
                .start("Endpoint")
                  .elem("Address", i.getEndpoint())
                  .elem("Port", i.getPort())
                .end("Endpoint")
                .elem("IAMDatabaseAuthenticationEnabled", i.isIamDatabaseAuthenticationEnabled())
                .elem("MultiAZ", false)
                .elem("StorageEncrypted", storageEncryptedOf(i))
                .elem("AvailabilityZone", i.getAvailabilityZone() != null
                        ? i.getAvailabilityZone() : AvailabilityZones.defaultForArn(i.getDbInstanceArn(), config))
                .elem("AutoMinorVersionUpgrade", i.isAutoMinorVersionUpgrade())
                .elem("PreferredMaintenanceWindow", i.getPreferredMaintenanceWindow() != null
                        ? i.getPreferredMaintenanceWindow() : BackupWindows.DEFAULT_MAINTENANCE_WINDOW)
                .elem("CopyTagsToSnapshot", i.isCopyTagsToSnapshot())
                .elem("PromotionTier", i.getPromotionTier())
                .elem("DbiResourceId", i.getDbiResourceId())
                .elem("DBInstanceArn", i.getDbInstanceArn())
                .build();
    }

    /** An instance's encryption is its cluster's; a member of a cluster that is gone reads unencrypted. */
    private boolean storageEncryptedOf(DocDbInstance i) {
        try {
            return service.getDbCluster(i.getDbClusterIdentifier()).isStorageEncrypted();
        } catch (AwsException e) {
            return false;
        }
    }

    private static String extractFilterValue(MultivaluedMap<String, String> params, String filterName) {
        for (int i = 1; ; i++) {
            String name = params.getFirst("Filters.Filter." + i + ".Name");
            if (name == null) {
                break;
            }
            if (filterName.equals(name)) {
                return params.getFirst("Filters.Filter." + i + ".Values.Value.1");
            }
        }
        return null;
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    private Response handleListTagsForResource(MultivaluedMap<String, String> params) {
        // Filters are accepted without validation: a live account rejects an unrecognised filter
        // name, but Floci carries no list of the names it accepts, and the tags of one named
        // resource are the same answer either way.
        Map<String, String> tags = service.listTagsForResource(params.getFirst("ResourceName"));
        XmlBuilder xml = new XmlBuilder().start("TagList");
        tags.forEach((key, value) -> xml.start("Tag")
                .elem("Key", key)
                .elem("Value", value == null ? "" : value)
                .end("Tag"));
        xml.end("TagList");
        return Response.ok(AwsQueryResponse.envelope("ListTagsForResource",
                AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleAddTagsToResource(MultivaluedMap<String, String> params) {
        service.addTagsToResource(params.getFirst("ResourceName"), parseTags(params));
        return Response.ok(AwsQueryResponse.envelope("AddTagsToResource", AwsNamespaces.RDS, "")).build();
    }

    private Response handleRemoveTagsFromResource(MultivaluedMap<String, String> params) {
        service.removeTagsFromResource(params.getFirst("ResourceName"), tagKeys(params));
        return Response.ok(AwsQueryResponse.envelope("RemoveTagsFromResource",
                AwsNamespaces.RDS, "")).build();
    }

    /** Every spelling the SDKs and the CLI use for a tag list, as RdsQueryHandler reads them. */
    private static Map<String, String> parseTags(MultivaluedMap<String, String> params) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (String prefix : List.of("Tags.member", "Tags.Tag", "Tag")) {
            for (int i = 1; ; i++) {
                String key = params.getFirst(prefix + "." + i + ".Key");
                if (key == null) {
                    break;
                }
                // A key given without a value is stored as an empty value, as AWS stores it —
                // a null would also break the immutable copy the read hands back.
                String value = params.getFirst(prefix + "." + i + ".Value");
                tags.put(key, value == null ? "" : value);
            }
        }
        return tags;
    }

    private static List<String> tagKeys(MultivaluedMap<String, String> params) {
        List<String> keys = new ArrayList<>();
        for (String prefix : List.of("TagKeys.member", "TagKeys.TagKey", "TagKeys")) {
            for (int i = 1; ; i++) {
                String key = params.getFirst(prefix + "." + i);
                if (key == null) {
                    break;
                }
                keys.add(key);
            }
        }
        return keys;
    }
}

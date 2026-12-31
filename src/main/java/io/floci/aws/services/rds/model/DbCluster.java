package io.floci.aws.services.rds.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public class DbCluster {

    private String dbClusterIdentifier;
    private DatabaseEngine engine;
    private String engineIdentifier;
    private String engineVersion;
    private String masterUsername;
    private String masterPassword;
    private String databaseName;
    private DbInstanceStatus status;
    private DbEndpoint endpoint;
    private DbEndpoint readerEndpoint;
    private boolean iamDatabaseAuthenticationEnabled;
    private boolean httpEndpointEnabled;
    private List<String> dbClusterMembers = new ArrayList<>();
    // The member that holds the writer role. Null on a cluster persisted before the role was
    // modelled, in which case the first member is the writer, as it always was reported.
    private String clusterWriterIdentifier;
    // Set while the cluster is the primary or a secondary of a global cluster.
    private String globalClusterIdentifier;
    private String parameterGroupName;
    private String dbSubnetGroupName;
    private String vpcId;
    private List<String> vpcSecurityGroupIds = new ArrayList<>();
    // Null until a request names them; the emitted XML then falls back to the defaults.
    private String preferredBackupWindow;
    private String preferredMaintenanceWindow;
    /** MonitoringInterval documents 0 as its default. */
    private int monitoringInterval;
    private String monitoringRoleArn;
    private boolean performanceInsightsManaged;
    private boolean performanceInsightsEnabled;
    private transient volatile Object telemetryRevision = new Object();
    private Integer performanceInsightsRetentionPeriod;
    // Null on a cluster stored before it was kept; the response then leaves it out.
    private String databaseInsightsMode;
    private String availabilityZone;
    // Empty on a cluster stored before the list was kept; the response then derives the default.
    private List<String> availabilityZones = new ArrayList<>();
    private boolean multiAz;
    private Map<String, String> subnetAvailabilityZones = new LinkedHashMap<>();
    private String dbClusterResourceId;
    private String dbClusterArn;
    private String masterUserSecretArn;
    private String masterUserSecretStatus;
    private String masterUserSecretKmsKeyId;
    private Instant createdAt;
    private int proxyPort;
    private Integer requestedPort;
    private Map<String, String> tags = new LinkedHashMap<>();
    private List<DbRoleAssociation> associatedRoles = new ArrayList<>();
    private String engineMode;
    private boolean storageEncrypted;
    private int backupRetentionPeriod = 1;
    private boolean deletionProtection;
    private boolean copyTagsToSnapshot;
    private List<String> enabledCloudwatchLogsExports = new ArrayList<>();
    private String kmsKeyId;
    // A Multi-AZ DB cluster's instances, as CreateDBCluster gives them: "The compute and memory capacity of each DB
    // instance in the Multi-AZ DB cluster", and the storage "to allocate to each DB instance". None for Aurora.
    private String dbClusterInstanceClass;
    private Integer allocatedStorage;
    private String storageType;
    private Integer iops;

    private String dockerVolumeName;
    private String volumeId;
    private String containerStorageResourceId;
    private boolean backendCleanupRequired;
    private boolean managedSecretCleanupRequired;
    // True only for a cluster recorded as never having had a backing container. containerId is
    // transient, so after a restart with no reachable daemon it reads null on a volume that may
    // still hold real data. The flag is opt-in so a record saved before it existed (field absent,
    // reads false) counts as unknown, never as empty.
    private boolean backendNeverStarted;

    // Aurora Serverless v2 scaling (ACUs). Null when the cluster is not Serverless v2.
    private Double serverlessV2MinCapacity;
    private Double serverlessV2MaxCapacity;
    private Integer serverlessV2SecondsUntilAutoPause;

    // Transient — not persisted
    private transient String containerId;
    private transient String containerHost;
    private transient int containerPort;

    public DbCluster() {}

    public DbCluster(String dbClusterIdentifier, DatabaseEngine engine, String engineVersion,
                     String masterUsername, String masterPassword, String databaseName,
                     DbInstanceStatus status, DbEndpoint endpoint, DbEndpoint readerEndpoint,
                     boolean iamDatabaseAuthenticationEnabled, List<String> dbClusterMembers,
                     String parameterGroupName, Instant createdAt, int proxyPort) {
        this.dbClusterIdentifier = dbClusterIdentifier;
        this.engine = engine;
        this.engineVersion = engineVersion;
        this.masterUsername = masterUsername;
        this.masterPassword = masterPassword;
        this.databaseName = databaseName;
        this.status = status;
        this.endpoint = endpoint;
        this.readerEndpoint = readerEndpoint;
        this.iamDatabaseAuthenticationEnabled = iamDatabaseAuthenticationEnabled;
        this.dbClusterMembers = dbClusterMembers != null ? new ArrayList<>(dbClusterMembers) : new ArrayList<>();
        this.parameterGroupName = parameterGroupName;
        this.createdAt = createdAt;
        this.proxyPort = proxyPort;
    }

    public String getDbClusterIdentifier() { return dbClusterIdentifier; }
    public void setDbClusterIdentifier(String dbClusterIdentifier) { this.dbClusterIdentifier = dbClusterIdentifier; }

    public DatabaseEngine getEngine() { return engine; }
    public void setEngine(DatabaseEngine engine) { this.engine = engine; }

    public String getEngineIdentifier() { return engineIdentifier; }
    public void setEngineIdentifier(String engineIdentifier) { this.engineIdentifier = engineIdentifier; }

    public String getEngineVersion() { return engineVersion; }
    public void setEngineVersion(String engineVersion) { this.engineVersion = engineVersion; }

    public String getMasterUsername() { return masterUsername; }
    public void setMasterUsername(String masterUsername) { this.masterUsername = masterUsername; }

    public String getMasterPassword() { return masterPassword; }
    public void setMasterPassword(String masterPassword) { this.masterPassword = masterPassword; }

    public String getDatabaseName() { return databaseName; }
    public void setDatabaseName(String databaseName) { this.databaseName = databaseName; }

    public DbInstanceStatus getStatus() { return status; }
    public void setStatus(DbInstanceStatus status) { this.status = status; }

    public DbEndpoint getEndpoint() { return endpoint; }
    public void setEndpoint(DbEndpoint endpoint) { this.endpoint = endpoint; }

    public DbEndpoint getReaderEndpoint() { return readerEndpoint; }
    public void setReaderEndpoint(DbEndpoint readerEndpoint) { this.readerEndpoint = readerEndpoint; }

    public boolean isIamDatabaseAuthenticationEnabled() { return iamDatabaseAuthenticationEnabled; }
    public void setIamDatabaseAuthenticationEnabled(boolean iamDatabaseAuthenticationEnabled) {
        this.iamDatabaseAuthenticationEnabled = iamDatabaseAuthenticationEnabled;
    }

    /** Whether the Data API endpoint is on; EnableHttpEndpoint and DisableHttpEndpoint set it. */
    public boolean isHttpEndpointEnabled() { return httpEndpointEnabled; }
    public void setHttpEndpointEnabled(boolean httpEndpointEnabled) { this.httpEndpointEnabled = httpEndpointEnabled; }

    public List<String> getDbClusterMembers() { return dbClusterMembers; }
    public void setDbClusterMembers(List<String> dbClusterMembers) { this.dbClusterMembers = dbClusterMembers; }

    public String getClusterWriterIdentifier() { return clusterWriterIdentifier; }
    public void setClusterWriterIdentifier(String clusterWriterIdentifier) { this.clusterWriterIdentifier = clusterWriterIdentifier; }

    /** The member DescribeDBClusters reports as the writer; null only when there are no members. */
    public String resolveWriterIdentifier() {
        if (clusterWriterIdentifier != null && dbClusterMembers.contains(clusterWriterIdentifier)) {
            return clusterWriterIdentifier;
        }
        return dbClusterMembers.isEmpty() ? null : dbClusterMembers.get(0);
    }

    public String getGlobalClusterIdentifier() { return globalClusterIdentifier; }
    public void setGlobalClusterIdentifier(String globalClusterIdentifier) { this.globalClusterIdentifier = globalClusterIdentifier; }

    public String getParameterGroupName() { return parameterGroupName; }
    public void setParameterGroupName(String parameterGroupName) { this.parameterGroupName = parameterGroupName; }

    public String getDbSubnetGroupName() { return dbSubnetGroupName; }
    public void setDbSubnetGroupName(String dbSubnetGroupName) { this.dbSubnetGroupName = dbSubnetGroupName; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public String getAvailabilityZone() { return availabilityZone; }
    public void setAvailabilityZone(String availabilityZone) { this.availabilityZone = availabilityZone; }

    public List<String> getAvailabilityZones() { return availabilityZones; }
    public void setAvailabilityZones(List<String> availabilityZones) {
        this.availabilityZones = availabilityZones != null ? new ArrayList<>(availabilityZones) : new ArrayList<>();
    }

    public boolean isMultiAz() { return multiAz; }
    public void setMultiAz(boolean multiAz) { this.multiAz = multiAz; }

    public List<String> getVpcSecurityGroupIds() { return vpcSecurityGroupIds; }
    public void setVpcSecurityGroupIds(List<String> vpcSecurityGroupIds) {
        this.vpcSecurityGroupIds = vpcSecurityGroupIds != null ? new ArrayList<>(vpcSecurityGroupIds) : new ArrayList<>();
    }

    public String getPreferredBackupWindow() { return preferredBackupWindow; }
    public void setPreferredBackupWindow(String preferredBackupWindow) { this.preferredBackupWindow = preferredBackupWindow; }

    public String getPreferredMaintenanceWindow() { return preferredMaintenanceWindow; }
    public void setPreferredMaintenanceWindow(String preferredMaintenanceWindow) {
        this.preferredMaintenanceWindow = preferredMaintenanceWindow;
    }

    public Map<String, String> getSubnetAvailabilityZones() { return subnetAvailabilityZones; }
    public void setSubnetAvailabilityZones(Map<String, String> subnetAvailabilityZones) {
        this.subnetAvailabilityZones = subnetAvailabilityZones != null
                ? new LinkedHashMap<>(subnetAvailabilityZones)
                : new LinkedHashMap<>();
    }

    public String getDbClusterResourceId() { return dbClusterResourceId; }
    public void setDbClusterResourceId(String dbClusterResourceId) { this.dbClusterResourceId = dbClusterResourceId; }

    public String getDbClusterArn() { return dbClusterArn; }
    public void setDbClusterArn(String dbClusterArn) { this.dbClusterArn = dbClusterArn; }

    public String getMasterUserSecretArn() { return masterUserSecretArn; }
    public void setMasterUserSecretArn(String masterUserSecretArn) { this.masterUserSecretArn = masterUserSecretArn; }

    public String getMasterUserSecretStatus() { return masterUserSecretStatus; }
    public void setMasterUserSecretStatus(String masterUserSecretStatus) { this.masterUserSecretStatus = masterUserSecretStatus; }

    public String getMasterUserSecretKmsKeyId() { return masterUserSecretKmsKeyId; }
    public void setMasterUserSecretKmsKeyId(String masterUserSecretKmsKeyId) {
        this.masterUserSecretKmsKeyId = masterUserSecretKmsKeyId;
    }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public int getProxyPort() { return proxyPort; }
    public void setProxyPort(int proxyPort) { this.proxyPort = proxyPort; }

    public Integer getRequestedPort() { return requestedPort; }
    public void setRequestedPort(Integer requestedPort) { this.requestedPort = requestedPort; }

    public List<DbRoleAssociation> getAssociatedRoles() { return associatedRoles; }
    public void setAssociatedRoles(List<DbRoleAssociation> associatedRoles) {
        this.associatedRoles = associatedRoles != null ? new ArrayList<>(associatedRoles) : new ArrayList<>();
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>(); }

    public String getEngineMode() { return engineMode; }
    public void setEngineMode(String engineMode) { this.engineMode = engineMode; }

    public boolean isStorageEncrypted() { return storageEncrypted; }
    public void setStorageEncrypted(boolean storageEncrypted) { this.storageEncrypted = storageEncrypted; }

    public int getBackupRetentionPeriod() { return backupRetentionPeriod; }
    public void setBackupRetentionPeriod(int backupRetentionPeriod) { this.backupRetentionPeriod = backupRetentionPeriod; }

    public boolean isDeletionProtection() { return deletionProtection; }
    public void setDeletionProtection(boolean deletionProtection) { this.deletionProtection = deletionProtection; }

    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }

    public String getDbClusterInstanceClass() { return dbClusterInstanceClass; }
    public void setDbClusterInstanceClass(String dbClusterInstanceClass) {
        this.dbClusterInstanceClass = dbClusterInstanceClass;
    }

    public Integer getAllocatedStorage() { return allocatedStorage; }
    public void setAllocatedStorage(Integer allocatedStorage) { this.allocatedStorage = allocatedStorage; }

    public String getStorageType() { return storageType; }
    public void setStorageType(String storageType) { this.storageType = storageType; }

    public Integer getIops() { return iops; }
    public void setIops(Integer iops) { this.iops = iops; }

    public String getDockerVolumeName() { return dockerVolumeName; }
    public void setDockerVolumeName(String dockerVolumeName) { this.dockerVolumeName = dockerVolumeName; }

    public String getVolumeId() { return volumeId; }
    public void setVolumeId(String volumeId) { this.volumeId = volumeId; }

    public String getContainerStorageResourceId() { return containerStorageResourceId; }
    public void setContainerStorageResourceId(String containerStorageResourceId) {
        this.containerStorageResourceId = containerStorageResourceId;
    }

    public boolean isBackendCleanupRequired() { return backendCleanupRequired; }
    public void setBackendCleanupRequired(boolean backendCleanupRequired) {
        this.backendCleanupRequired = backendCleanupRequired;
    }

    public boolean isBackendNeverStarted() { return backendNeverStarted; }
    public void setBackendNeverStarted(boolean backendNeverStarted) {
        this.backendNeverStarted = backendNeverStarted;
    }

    public boolean isManagedSecretCleanupRequired() { return managedSecretCleanupRequired; }
    public void setManagedSecretCleanupRequired(boolean managedSecretCleanupRequired) {
        this.managedSecretCleanupRequired = managedSecretCleanupRequired;
    }

    public String getContainerId() { return containerId; }
    public void setContainerId(String containerId) { this.containerId = containerId; }

    public String getContainerHost() { return containerHost; }
    public void setContainerHost(String containerHost) { this.containerHost = containerHost; }

    public int getContainerPort() { return containerPort; }
    public void setContainerPort(int containerPort) { this.containerPort = containerPort; }

    public Double getServerlessV2MinCapacity() { return serverlessV2MinCapacity; }
    public void setServerlessV2MinCapacity(Double serverlessV2MinCapacity) { this.serverlessV2MinCapacity = serverlessV2MinCapacity; }

    public Double getServerlessV2MaxCapacity() { return serverlessV2MaxCapacity; }
    public void setServerlessV2MaxCapacity(Double serverlessV2MaxCapacity) { this.serverlessV2MaxCapacity = serverlessV2MaxCapacity; }

    public Integer getServerlessV2SecondsUntilAutoPause() { return serverlessV2SecondsUntilAutoPause; }
    public void setServerlessV2SecondsUntilAutoPause(Integer serverlessV2SecondsUntilAutoPause) {
        this.serverlessV2SecondsUntilAutoPause = serverlessV2SecondsUntilAutoPause;
    }
    public boolean isCopyTagsToSnapshot() { return copyTagsToSnapshot; }
    public void setCopyTagsToSnapshot(boolean value) { copyTagsToSnapshot = value; }
    public List<String> getEnabledCloudwatchLogsExports() { return enabledCloudwatchLogsExports; }
    public void setEnabledCloudwatchLogsExports(List<String> value) {
        enabledCloudwatchLogsExports = value == null ? new ArrayList<>() : new ArrayList<>(value);
    }

    public int getMonitoringInterval() { return monitoringInterval; }
    public void setMonitoringInterval(int monitoringInterval) { this.monitoringInterval = monitoringInterval; }

    public String getMonitoringRoleArn() { return monitoringRoleArn; }
    public void setMonitoringRoleArn(String monitoringRoleArn) { this.monitoringRoleArn = monitoringRoleArn; }

    public boolean isPerformanceInsightsManaged() { return performanceInsightsManaged; }
    public void setPerformanceInsightsManaged(boolean managed) {
        if (performanceInsightsManaged != managed) {
            performanceInsightsManaged = managed;
            telemetryRevision = new Object();
        }
    }

    public boolean isPerformanceInsightsEnabled() { return performanceInsightsEnabled; }
    public void setPerformanceInsightsEnabled(boolean performanceInsightsEnabled) {
        if (this.performanceInsightsEnabled != performanceInsightsEnabled) {
            this.performanceInsightsEnabled = performanceInsightsEnabled;
            telemetryRevision = new Object();
        }
    }

    public Object telemetryRevision() { return telemetryRevision; }

    public Integer getPerformanceInsightsRetentionPeriod() { return performanceInsightsRetentionPeriod; }
    public void setPerformanceInsightsRetentionPeriod(Integer performanceInsightsRetentionPeriod) {
        this.performanceInsightsRetentionPeriod = performanceInsightsRetentionPeriod;
    }

    public String getDatabaseInsightsMode() { return databaseInsightsMode; }
    public void setDatabaseInsightsMode(String databaseInsightsMode) { this.databaseInsightsMode = databaseInsightsMode; }
}

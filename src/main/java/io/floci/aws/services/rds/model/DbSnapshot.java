package io.floci.aws.services.rds.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public class DbSnapshot {

    private String dbSnapshotIdentifier;
    private String dbSnapshotArn;
    private String snapshotType;
    private String sourceDbSnapshotIdentifier;
    private String dbInstanceIdentifier;
    private Instant snapshotCreateTime;
    private DatabaseEngine engine;
    private String engineVersion;
    private int allocatedStorage;
    private String storageType;
    private String status;
    private String masterUsername;
    private String masterPassword;
    private String availabilityZone;
    private String vpcId;
    private Instant instanceCreateTime;
    private int port;
    private boolean iamDatabaseAuthenticationEnabled;
    private String dbiResourceId;
    private String dbName;
    private String dbInstanceClass;
    private Integer iops;
    private String optionGroupName;
    private Boolean storageEncrypted;
    private String kmsKeyId;
    private Map<String, String> tags = new LinkedHashMap<>();
    /** Account IDs authorized to copy/restore this snapshot; the "restore" DBSnapshotAttribute. */
    private List<String> restoreAccountIds = new ArrayList<>();

    public DbSnapshot() {}

    public DbSnapshot(String dbSnapshotIdentifier, String dbInstanceIdentifier, Instant snapshotCreateTime,
                      DatabaseEngine engine, String engineVersion, int allocatedStorage, String status,
                      String masterUsername, String masterPassword, String availabilityZone, String vpcId, Instant instanceCreateTime,
                      int port, boolean iamDatabaseAuthenticationEnabled, String dbiResourceId, String dbInstanceClass) {
        this.dbSnapshotIdentifier = dbSnapshotIdentifier;
        this.dbInstanceIdentifier = dbInstanceIdentifier;
        this.snapshotCreateTime = snapshotCreateTime;
        this.engine = engine;
        this.engineVersion = engineVersion;
        this.allocatedStorage = allocatedStorage;
        this.status = status;
        this.masterUsername = masterUsername;
        this.masterPassword = masterPassword;
        this.availabilityZone = availabilityZone;
        this.vpcId = vpcId;
        this.instanceCreateTime = instanceCreateTime;
        this.port = port;
        this.iamDatabaseAuthenticationEnabled = iamDatabaseAuthenticationEnabled;
        this.dbiResourceId = dbiResourceId;
        this.dbInstanceClass = dbInstanceClass;
    }

    public String getDbSnapshotIdentifier() { return dbSnapshotIdentifier; }
    public void setDbSnapshotIdentifier(String dbSnapshotIdentifier) { this.dbSnapshotIdentifier = dbSnapshotIdentifier; }

    public String getDbSnapshotArn() { return dbSnapshotArn; }
    public void setDbSnapshotArn(String dbSnapshotArn) { this.dbSnapshotArn = dbSnapshotArn; }

    public String getSnapshotType() { return snapshotType; }
    public void setSnapshotType(String snapshotType) { this.snapshotType = snapshotType; }

    public String getSourceDbSnapshotIdentifier() { return sourceDbSnapshotIdentifier; }
    public void setSourceDbSnapshotIdentifier(String sourceDbSnapshotIdentifier) {
        this.sourceDbSnapshotIdentifier = sourceDbSnapshotIdentifier;
    }

    public String getDbInstanceIdentifier() { return dbInstanceIdentifier; }
    public void setDbInstanceIdentifier(String dbInstanceIdentifier) { this.dbInstanceIdentifier = dbInstanceIdentifier; }

    public Instant getSnapshotCreateTime() { return snapshotCreateTime; }
    public void setSnapshotCreateTime(Instant snapshotCreateTime) { this.snapshotCreateTime = snapshotCreateTime; }

    public DatabaseEngine getEngine() { return engine; }
    public void setEngine(DatabaseEngine engine) { this.engine = engine; }

    public String getEngineVersion() { return engineVersion; }
    public void setEngineVersion(String engineVersion) { this.engineVersion = engineVersion; }

    public String getStorageType() { return storageType != null ? storageType : DbInstance.DEFAULT_STORAGE_TYPE; }
    public void setStorageType(String storageType) { this.storageType = storageType; }

    public int getAllocatedStorage() { return allocatedStorage; }
    public void setAllocatedStorage(int allocatedStorage) { this.allocatedStorage = allocatedStorage; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getMasterUsername() { return masterUsername; }
    public void setMasterUsername(String masterUsername) { this.masterUsername = masterUsername; }

    public String getMasterPassword() { return masterPassword; }
    public void setMasterPassword(String masterPassword) { this.masterPassword = masterPassword; }

    public String getAvailabilityZone() { return availabilityZone; }
    public void setAvailabilityZone(String availabilityZone) { this.availabilityZone = availabilityZone; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public Instant getInstanceCreateTime() { return instanceCreateTime; }
    public void setInstanceCreateTime(Instant instanceCreateTime) { this.instanceCreateTime = instanceCreateTime; }

    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }

    public boolean isIamDatabaseAuthenticationEnabled() { return iamDatabaseAuthenticationEnabled; }
    public void setIamDatabaseAuthenticationEnabled(boolean iamDatabaseAuthenticationEnabled) { this.iamDatabaseAuthenticationEnabled = iamDatabaseAuthenticationEnabled; }

    public String getDbiResourceId() { return dbiResourceId; }
    public void setDbiResourceId(String dbiResourceId) { this.dbiResourceId = dbiResourceId; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    public List<String> getRestoreAccountIds() { return restoreAccountIds; }
    public void setRestoreAccountIds(List<String> restoreAccountIds) {
        this.restoreAccountIds = restoreAccountIds != null ? restoreAccountIds : new ArrayList<>();
    }

    public String getDbName() { return dbName; }
    public void setDbName(String dbName) { this.dbName = dbName; }
    
    public String getDbInstanceClass() { return dbInstanceClass; }
    public void setDbInstanceClass(String dbInstanceClass) { this.dbInstanceClass = dbInstanceClass; }

    /** The Provisioned IOPS of the DB instance when the snapshot was taken; null for an instance without them. */
    public Integer getIops() { return iops; }
    public void setIops(Integer iops) { this.iops = iops; }

    public String getOptionGroupName() { return optionGroupName; }
    public void setOptionGroupName(String optionGroupName) { this.optionGroupName = optionGroupName; }

    public boolean isStorageEncrypted() {
        if (storageEncrypted != null) {
            return storageEncrypted;
        }
        return kmsKeyId != null && !kmsKeyId.isBlank();
    }
    public void setStorageEncrypted(boolean storageEncrypted) { this.storageEncrypted = storageEncrypted; }

    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }
}

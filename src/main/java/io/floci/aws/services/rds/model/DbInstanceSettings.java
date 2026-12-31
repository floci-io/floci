package io.floci.aws.services.rds.model;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Objects;
import java.util.Set;


/**
 * The storage and backup settings of a DB instance as a request carries them: a null member is
 * one the request left out. On create that means the AWS default, on modify it means unchanged.
 */
@RegisterForReflection
public record DbInstanceSettings(Boolean storageEncrypted,
                                 String kmsKeyId,
                                 Integer backupRetentionPeriod,
                                 String preferredBackupWindow,
                                 String preferredMaintenanceWindow,
                                 Boolean copyTagsToSnapshot,
                                 Integer monitoringInterval,
                                 String monitoringRoleArn,
                                 Boolean performanceInsightsEnabled,
                                 Integer performanceInsightsRetentionPeriod,
                                 String engineLifecycleSupport,
                                 List<String> enabledCloudwatchLogsExports,
                                 LogExportChanges logExportChanges,
                                 Integer maxAllocatedStorage,
                                 String storageType,
                                 String caCertificateIdentifier,
                                 String licenseModel,
                                 Integer iops,
                                 Integer storageThroughput,
                                 String performanceInsightsKmsKeyId,
                                 String databaseInsightsMode) {
    public DbInstanceSettings(Boolean storageEncrypted, String kmsKeyId, Integer backupRetentionPeriod,
                              String preferredBackupWindow, String preferredMaintenanceWindow,
                              Boolean copyTagsToSnapshot, Integer monitoringInterval, String monitoringRoleArn,
                              Boolean performanceInsightsEnabled, Integer performanceInsightsRetentionPeriod,
                              String engineLifecycleSupport, List<String> enabledCloudwatchLogsExports,
                              LogExportChanges logExportChanges, Integer maxAllocatedStorage, String storageType,
                              String caCertificateIdentifier, String licenseModel, Integer iops,
                              Integer storageThroughput) {
        this(storageEncrypted, kmsKeyId, backupRetentionPeriod, preferredBackupWindow,
                preferredMaintenanceWindow, copyTagsToSnapshot, monitoringInterval, monitoringRoleArn,
                performanceInsightsEnabled, performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, storageType,
                caCertificateIdentifier, licenseModel, iops, storageThroughput, null, null);
    }

    public DbInstanceSettings(Boolean storageEncrypted, String kmsKeyId, Integer backupRetentionPeriod,
                              String preferredBackupWindow, String preferredMaintenanceWindow,
                              Boolean copyTagsToSnapshot, Integer monitoringInterval, String monitoringRoleArn,
                              Boolean performanceInsightsEnabled, Integer performanceInsightsRetentionPeriod,
                              String engineLifecycleSupport, List<String> enabledCloudwatchLogsExports,
                              LogExportChanges logExportChanges, Integer maxAllocatedStorage, String storageType,
                              String caCertificateIdentifier) {
        this(storageEncrypted, kmsKeyId, backupRetentionPeriod, preferredBackupWindow,
                preferredMaintenanceWindow, copyTagsToSnapshot, monitoringInterval, monitoringRoleArn,
                performanceInsightsEnabled, performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, storageType,
                caCertificateIdentifier, null, null, null);
    }

    public DbInstanceSettings(Boolean storageEncrypted, String kmsKeyId, Integer backupRetentionPeriod,
                              String preferredBackupWindow, String preferredMaintenanceWindow,
                              Boolean copyTagsToSnapshot, Integer monitoringInterval, String monitoringRoleArn,
                              Boolean performanceInsightsEnabled, Integer performanceInsightsRetentionPeriod,
                              String engineLifecycleSupport, List<String> enabledCloudwatchLogsExports,
                              LogExportChanges logExportChanges, Integer maxAllocatedStorage, String storageType) {
        this(storageEncrypted, kmsKeyId, backupRetentionPeriod, preferredBackupWindow,
                preferredMaintenanceWindow, copyTagsToSnapshot, monitoringInterval, monitoringRoleArn,
                performanceInsightsEnabled, performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, storageType, null);
    }


    public DbInstanceSettings(Boolean storageEncrypted, String kmsKeyId, Integer backupRetentionPeriod,
                              String preferredBackupWindow, String preferredMaintenanceWindow,
                              Boolean copyTagsToSnapshot, Integer monitoringInterval, String monitoringRoleArn,
                              Boolean performanceInsightsEnabled, Integer performanceInsightsRetentionPeriod,
                              String engineLifecycleSupport, List<String> enabledCloudwatchLogsExports,
                              LogExportChanges logExportChanges, Integer maxAllocatedStorage) {
        this(storageEncrypted, kmsKeyId, backupRetentionPeriod, preferredBackupWindow,
                preferredMaintenanceWindow, copyTagsToSnapshot, monitoringInterval, monitoringRoleArn,
                performanceInsightsEnabled, performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, null);
    }

    /** The settings a caller that touches none of the monitoring members gives. */
    public DbInstanceSettings(Boolean storageEncrypted,
                              String kmsKeyId,
                              Integer backupRetentionPeriod,
                              String preferredBackupWindow,
                              String preferredMaintenanceWindow,
                              Boolean copyTagsToSnapshot) {
        this(storageEncrypted, kmsKeyId, backupRetentionPeriod, preferredBackupWindow,
                preferredMaintenanceWindow, copyTagsToSnapshot, null, null, null, null, null,
                null, null, null);
    }

    /** MonitoringInterval documents these as its valid values. */
    private static final Set<Integer> MONITORING_INTERVALS = Set.of(0, 1, 5, 10, 15, 30, 60);

    public static final String ENGINE_LIFECYCLE_SUPPORT_ENABLED = "open-source-rds-extended-support";
    public static final String ENGINE_LIFECYCLE_SUPPORT_DISABLED =
            "open-source-rds-extended-support-disabled";

    /** Where AWS picks a random 30-minute window, Floci picks these. */
    public static final String DEFAULT_BACKUP_WINDOW = BackupWindows.DEFAULT_BACKUP_WINDOW;
    public static final String DEFAULT_MAINTENANCE_WINDOW = BackupWindows.DEFAULT_MAINTENANCE_WINDOW;

    public static DbInstanceSettings defaults() {
        return new DbInstanceSettings(null, null, null, null, null, null);
    }

    public static DbInstanceSettings unchanged() {
        return defaults();
    }

    /**
     * The per-parameter checks a live account applies, with its wording. The retention period is
     * not range-checked: AWS accepted 40 days on a postgres instance. Overlap between the windows
     * is checked by the service against the windows that will be in effect, since the counterpart
     * of a window given alone comes from the instance or from a default.
     */
    public void validate() {
        DbClusterMonitoringSettings.validateMode(databaseInsightsMode);
        if (kmsKeyId != null && !kmsKeyId.isBlank() && !Boolean.TRUE.equals(storageEncrypted)) {
            throw new AwsException("InvalidParameterCombination",
                    "You must enable StorageEncrypted when you specify KmsKeyId", 400);
        }
        if (preferredBackupWindow != null) {
            BackupWindows.parseBackupWindow(preferredBackupWindow);
        }
        if (preferredMaintenanceWindow != null) {
            BackupWindows.parseMaintenanceWindow(preferredMaintenanceWindow);
        }
        if (monitoringInterval != null && !MONITORING_INTERVALS.contains(monitoringInterval)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid monitoring interval: " + monitoringInterval
                            + ". Valid values are 0, 1, 5, 10, 15, 30, 60.", 400);
        }
        if (performanceInsightsRetentionPeriod != null
                && !validPerformanceInsightsRetention(performanceInsightsRetentionPeriod)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid Performance Insights retention period: "
                            + performanceInsightsRetentionPeriod
                            + ". Valid values are 7, 731, or a multiple of 31 up to 713.", 400);
        }
        if (engineLifecycleSupport != null
                && !ENGINE_LIFECYCLE_SUPPORT_ENABLED.equals(engineLifecycleSupport)
                && !ENGINE_LIFECYCLE_SUPPORT_DISABLED.equals(engineLifecycleSupport)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid engine lifecycle support: " + engineLifecycleSupport
                            + ". Valid values are " + ENGINE_LIFECYCLE_SUPPORT_ENABLED + ", "
                            + ENGINE_LIFECYCLE_SUPPORT_DISABLED + ".", 400);
        }
    }

    /**
     * The monitoring pair, as CreateDBInstance states it. An interval other than 0 needs a role and
     * a role needs an interval other than 0, judged on what this request carries.
     *
     * <p>Create only, deliberately. The two messages word the rule differently and the difference
     * is the whole point. CreateDBInstanceMessage says "you must supply a MonitoringRoleArn value"
     * and "you must set MonitoringInterval to a value other than 0". ModifyDBInstanceMessage drops
     * the "must" from both, and its MonitoringInterval adds "To disable collection of Enhanced
     * Monitoring metrics, specify 0" with no mention of clearing the role. Enforcing the pair on a
     * modify would refuse the documented way to turn monitoring off.
     */
    public static void validateMonitoringPairOnCreate(Integer interval, String roleArn) {
        int effectiveInterval = interval != null ? interval : 0;
        boolean roleGiven = roleArn != null && !roleArn.isBlank();
        if (effectiveInterval != 0 && !roleGiven) {
            throw new AwsException("InvalidParameterCombination",
                    "You must supply a MonitoringRoleArn value when MonitoringInterval is set to a "
                            + "value other than 0.", 400);
        }
        if (roleGiven && effectiveInterval == 0) {
            throw new AwsException("InvalidParameterCombination",
                    "You must set MonitoringInterval to a value other than 0 when MonitoringRoleArn "
                            + "is specified.", 400);
        }
    }

    /**
     * 7 days, 731 days, or month * 31 for a whole number of months from 1 to 23, which is what
     * the member documents. A period outside that set, 94 for instance, is an error on AWS.
     */
    private static boolean validPerformanceInsightsRetention(int days) {
        return days == 7 || days == 731 || (days % 31 == 0 && days / 31 >= 1 && days / 31 <= 23);
    }

    /** Whether a daily backup window and a weekly maintenance window share any minute. */
    public static boolean windowsOverlap(String backupWindow, String maintenanceWindow) {
        return BackupWindows.overlap(backupWindow, maintenanceWindow);
    }

    /**
     * A 30-minute maintenance window that starts the minute the given daily backup window ends,
     * so it is clear of it on every day — what AWS's random pick achieves when only the backup
     * window is given.
     */
    public static String maintenanceWindowAfter(String backupWindow) {
        return BackupWindows.maintenanceWindowAfter(backupWindow);
    }

    /** A 30-minute daily backup window starting the minute the given maintenance window ends. */
    public static String backupWindowAfter(String maintenanceWindow) {
        return BackupWindows.backupWindowAfter(maintenanceWindow);
    }

    public static AwsException overlappingWindows() {
        return BackupWindows.overlapping();
    }

    /** The same settings with the windows the service resolved, leaving every other member alone. */
    public DbInstanceSettings withWindows(String backupWindow, String maintenanceWindow) {
        return new DbInstanceSettings(storageEncrypted, kmsKeyId, backupRetentionPeriod,
                backupWindow, maintenanceWindow, copyTagsToSnapshot,
                monitoringInterval, monitoringRoleArn, performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, storageType,
                caCertificateIdentifier, licenseModel, iops, storageThroughput, performanceInsightsKmsKeyId, databaseInsightsMode);
    }

    public DbInstanceSettings withKmsKeyId(String resolvedKmsKeyId) {
        return new DbInstanceSettings(storageEncrypted, resolvedKmsKeyId, backupRetentionPeriod,
                preferredBackupWindow, preferredMaintenanceWindow, copyTagsToSnapshot,
                monitoringInterval, monitoringRoleArn, performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, storageType,
                caCertificateIdentifier, licenseModel, iops, storageThroughput, performanceInsightsKmsKeyId, databaseInsightsMode);
    }

    /** The same settings with the Performance Insights key the service resolved to a key ARN. */
    public DbInstanceSettings withPerformanceInsightsKmsKeyId(String resolvedKeyId) {
        return new DbInstanceSettings(storageEncrypted, kmsKeyId, backupRetentionPeriod,
                preferredBackupWindow, preferredMaintenanceWindow, copyTagsToSnapshot,
                monitoringInterval, monitoringRoleArn, performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, storageType,
                caCertificateIdentifier, licenseModel, iops, storageThroughput, resolvedKeyId, databaseInsightsMode);
    }

    public DbInstanceSettings withStorageType(String resolvedStorageType) {
        return new DbInstanceSettings(storageEncrypted, kmsKeyId, backupRetentionPeriod,
                preferredBackupWindow, preferredMaintenanceWindow, copyTagsToSnapshot,
                monitoringInterval, monitoringRoleArn, performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, resolvedStorageType,
                caCertificateIdentifier, licenseModel, iops, storageThroughput, performanceInsightsKmsKeyId, databaseInsightsMode);
    }

    /** The same settings with the Provisioned IOPS the service resolved. */
    public DbInstanceSettings withIops(Integer resolvedIops) {
        return new DbInstanceSettings(storageEncrypted, kmsKeyId, backupRetentionPeriod,
                preferredBackupWindow, preferredMaintenanceWindow, copyTagsToSnapshot,
                monitoringInterval, monitoringRoleArn, performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, storageType,
                caCertificateIdentifier, licenseModel, resolvedIops, storageThroughput, performanceInsightsKmsKeyId,
                databaseInsightsMode);
    }

    /** The same settings with the CA certificate the service resolved. */
    public DbInstanceSettings withCaCertificateIdentifier(String resolvedCaCertificateIdentifier) {
        return new DbInstanceSettings(storageEncrypted, kmsKeyId, backupRetentionPeriod,
                preferredBackupWindow, preferredMaintenanceWindow, copyTagsToSnapshot,
                monitoringInterval, monitoringRoleArn, performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, engineLifecycleSupport,
                enabledCloudwatchLogsExports, logExportChanges, maxAllocatedStorage, storageType,
                resolvedCaCertificateIdentifier, licenseModel, iops, storageThroughput, performanceInsightsKmsKeyId, databaseInsightsMode);
    }

    /** Create's documented default: "io1, if the Iops parameter is specified". */
    public DbInstanceSettings withIopsDefaultType() {
        return storageType == null && iops != null && iops != 0 ? withStorageType("io1") : this;
    }

    public void validateStorageType() {
        if (storageType != null && !Set.of("gp2", "gp3", "io1", "io2").contains(storageType)) {
            throw new AwsException("StorageTypeNotSupported",
                    "Floci supports the gp2, gp3, io1 and io2 storage types for DB instances.", 400);
        }
    }

    public void applyTo(DbInstance instance) {
        if (storageEncrypted != null) {
            instance.setStorageEncrypted(storageEncrypted);
        }
        if (kmsKeyId != null && !kmsKeyId.isBlank()) {
            instance.setKmsKeyId(kmsKeyId);
        }
        if (backupRetentionPeriod != null) {
            instance.setBackupRetentionPeriod(backupRetentionPeriod);
        }
        if (preferredBackupWindow != null && !preferredBackupWindow.isBlank()) {
            instance.setPreferredBackupWindow(preferredBackupWindow);
        }
        if (preferredMaintenanceWindow != null && !preferredMaintenanceWindow.isBlank()) {
            instance.setPreferredMaintenanceWindow(preferredMaintenanceWindow.toLowerCase());
        }
        if (copyTagsToSnapshot != null) {
            instance.setCopyTagsToSnapshot(copyTagsToSnapshot);
        }
        if (monitoringInterval != null) {
            instance.setMonitoringInterval(monitoringInterval);
        }
        if (monitoringRoleArn != null && !monitoringRoleArn.isBlank()) {
            instance.setMonitoringRoleArn(monitoringRoleArn);
        }
        if (databaseInsightsMode != null) {
            instance.setDatabaseInsightsMode(databaseInsightsMode);
        }
        if (performanceInsightsEnabled != null) {
            instance.setPerformanceInsightsEnabled(performanceInsightsEnabled);
        }
        if (performanceInsightsRetentionPeriod != null) {
            instance.setPerformanceInsightsRetentionPeriod(performanceInsightsRetentionPeriod);
        }
        if (performanceInsightsKmsKeyId != null && !performanceInsightsKmsKeyId.isBlank()) {
            instance.setPerformanceInsightsKmsKeyId(performanceInsightsKmsKeyId);
        }
        if (engineLifecycleSupport != null && !engineLifecycleSupport.isBlank()) {
            instance.setEngineLifecycleSupport(engineLifecycleSupport);
        }
        if (enabledCloudwatchLogsExports != null) {
            instance.setEnabledCloudwatchLogsExports(List.copyOf(enabledCloudwatchLogsExports));
        }
        // A modify sends deltas rather than a replacement, so they fold into the stored set.
        if (logExportChanges != null) {
            instance.setEnabledCloudwatchLogsExports(
                    logExportChanges.applyTo(instance.getEnabledCloudwatchLogsExports()));
        }
        String previousType = instance.getStorageType();
        if (storageType != null) {
            instance.setStorageType(storageType);
        }
        if (maxAllocatedStorage != null) {
            instance.setMaxAllocatedStorage(maxAllocatedStorage);
        }
        if (caCertificateIdentifier != null && !caCertificateIdentifier.isBlank()) {
            instance.setCaCertificateIdentifier(caCertificateIdentifier);
        }
        if (licenseModel != null && !licenseModel.isBlank()) {
            instance.setLicenseModel(licenseModel);
        }
        if (iops != null) {
            instance.setIops(iops);
        }
        if (storageThroughput != null) {
            instance.setStorageThroughput(storageThroughput);
        }
        // One normalisation after the merge: a stored value the resulting type doesn't carry is dropped, and an
        // Iops carried over from the other family (io <-> gp3) is dropped unless this request set one, so
        // Describe reports the baseline rather than a figure that belonged to the old type.
        String resolved = instance.getStorageType();
        if (!"gp3".equals(resolved)) {
            instance.setStorageThroughput(null);
        }
        if (iopsFamily(resolved) == null || (iops == null && !Objects.equals(iopsFamily(previousType), iopsFamily(resolved)))) {
            instance.setIops(null);
        }
    }

    /** Whether a volume of {@code type} carries Provisioned IOPS: io1, io2 and gp3. */
    public static boolean carriesIops(String type) {
        return iopsFamily(type) != null;
    }

    private static String iopsFamily(String type) {
        return "gp3".equals(type) ? "gp3" : "io1".equals(type) || "io2".equals(type) ? "io" : null;
    }

    /**
     * Refuses Iops or StorageThroughput on a storage type that doesn't carry it, as the Rust reference does
     * (InvalidParameterCombination). Rust checks on Modify only; Floci checks Create too. {@code currentType} is the instance's type on Modify, null on Create.
     */
    public void validateStorageMembers(String currentType) {
        String resolved = storageType != null ? storageType : currentType;
        if (resolved == null) {
            return;
        }
        // Iops=0 is how a modify says "back to standard storage", so it is no Iops at all
        if (iops != null && iops != 0 && iopsFamily(resolved) == null) {
            throw new AwsException("InvalidParameterCombination",
                    "Iops can't be specified for storage type " + resolved + ".", 400);
        }
        if (storageThroughput != null && !"gp3".equals(resolved)) {
            throw new AwsException("InvalidParameterCombination",
                    "StorageThroughput can't be specified for storage type " + resolved + ".", 400);
        }
    }
}

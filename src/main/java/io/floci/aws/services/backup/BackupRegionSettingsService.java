package io.floci.aws.services.backup;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.backup.model.RegionSettings;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * The AWS Backup settings of an account in a Region: which resource types Backup protects, and which it manages in
 * full. They are stored and answered; no backup consults them. An account that has changed nothing answers what AWS
 * answers such an account, every type on.
 */
@ApplicationScoped
public class BackupRegionSettingsService {

    private static final List<String> OPT_IN_TYPES = List.of("Aurora", "CloudFormation", "DSQL", "DocumentDB",
            "DynamoDB", "EBS", "EC2", "EFS", "EKS", "FSx", "Neptune", "RDS", "Redshift", "Redshift Serverless", "S3",
            "SAP HANA on Amazon EC2", "Storage Gateway", "Timestream", "VirtualMachine");
    /** Types only some accounts answer. AWS takes them, so they are taken here, and answered once set. */
    private static final List<String> EXTERNAL_TYPES = List.of("BackupExternal-MSSQL_DATABASE",
            "BackupExternal-NAS_FILESYSTEM", "BackupExternal-ORACLEDB_DATABASE", "BackupExternal-SERVER_FILESYSTEM",
            "BackupExternal-VMWARE_VM");
    private static final List<String> INCREMENTAL_TYPES = List.of("DynamoDB");
    private static final List<String> MANAGED_TYPES = List.of("DynamoDB", "EFS");

    private final StorageBackend<String, RegionSettings> store;
    private final Object lock = new Object();

    @Inject
    public BackupRegionSettingsService(StorageFactory storageFactory) {
        this.store = storageFactory.create("backup", "backup-region-settings.json", new TypeReference<>() {});
    }

    /** The settings in effect: AWS's defaults under what the account has changed, by type name. */
    public RegionSettings describe(String region) {
        RegionSettings changed = store.get(region).orElseGet(RegionSettings::new);
        RegionSettings effective = new RegionSettings();
        effective.setResourceTypeOptInPreference(over(OPT_IN_TYPES, changed.getResourceTypeOptInPreference()));
        effective.setResourceTypeManagementPreference(over(MANAGED_TYPES,
                changed.getResourceTypeManagementPreference()));
        effective.setResourceTypeOptInIncremental(changed.getResourceTypeOptInIncremental());
        return effective;
    }

    /** Changes the types sent and keeps every other type; a null map changes nothing. */
    public void update(Map<String, Boolean> optIn, Map<String, Boolean> management, Map<String, Boolean> incremental,
                       String region) {
        requireKnown(optIn, type -> OPT_IN_TYPES.contains(type) || EXTERNAL_TYPES.contains(type), "ERROR_41007",
                "Element present in resource type opt in preference has invalid values. Please use "
                        + "describeRegionSettings API to know the supported resource types");
        requireKnown(management, MANAGED_TYPES::contains, "ERROR_41014", "Management Preference contains resources "
                + "that does not have an option to be managed by AWS Backup.Please use describeRegionSettings API to "
                + "know the supported resource types");
        requireKnown(incremental, INCREMENTAL_TYPES::contains, "ERROR_41021", "Element present in incremental "
                + "preference has invalid values. Please check your incremental preference input value");
        synchronized (lock) {
            RegionSettings settings = describe(region);
            if (optIn != null) {
                settings.getResourceTypeOptInPreference().putAll(optIn);
            }
            if (management != null) {
                settings.getResourceTypeManagementPreference().putAll(management);
            }
            if (incremental != null && !incremental.isEmpty()) {
                settings.setResourceTypeOptInIncremental(new TreeMap<>(incremental));
            }
            store.put(region, settings);
        }
    }

    private static void requireKnown(Map<String, Boolean> sent, Predicate<String> known, String code,
                                     String message) {
        if (sent != null && !sent.keySet().stream().allMatch(known)) {
            throw BackupAuditException.withCode("InvalidParameterValueException", message, code);
        }
    }

    private static Map<String, Boolean> over(List<String> types, Map<String, Boolean> changed) {
        Map<String, Boolean> result = new TreeMap<>();
        types.forEach(type -> result.put(type, true));
        result.putAll(changed);
        return result;
    }
}

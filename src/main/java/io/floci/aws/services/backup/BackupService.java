package io.floci.aws.services.backup;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.backup.model.BackupJob;
import io.floci.aws.services.backup.model.BackupPlan;
import io.floci.aws.services.backup.model.BackupRule;
import io.floci.aws.services.backup.model.BackupSelection;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.backup.model.BackupVaultNotifications;
import io.floci.aws.services.backup.model.Lifecycle;
import io.floci.aws.services.backup.model.RecoveryPoint;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

@ApplicationScoped
@Startup
public class BackupService {

    private static final Logger LOG = Logger.getLogger(BackupService.class);

    /** What AWS answers GetSupportedResourceTypes with, and the types DescribeRegionSettings turns on by default. */
    static final List<String> SUPPORTED_RESOURCE_TYPES = List.of("Aurora", "CloudFormation", "DSQL", "DocumentDB",
            "DynamoDB", "EBS", "EC2", "EFS", "EKS", "FSx", "Neptune", "RDS", "Redshift", "Redshift Serverless", "S3",
            "SAP HANA on Amazon EC2", "Storage Gateway", "Timestream", "VirtualMachine");

    private final StorageBackend<String, BackupVault>     vaultStore;
    private final StorageBackend<String, BackupPlan>      planStore;
    private final StorageBackend<String, BackupSelection> selectionStore;
    private final AccountAwareStorageBackend<BackupJob> jobStore;
    private final StorageBackend<String, RecoveryPoint>   recoveryStore;
    private final StorageBackend<String, String>          accessPolicyStore;
    // The unique id an access policy keeps each role or user it names by, by the ARN it names it with, as IAM reads
    // them when the policy is saved, under the access policy's key.
    private final StorageBackend<String, Map<String, String>> accessPolicyPrincipalStore;
    private final StorageBackend<String, BackupVaultNotifications> notificationStore;

    private final RegionResolver regionResolver;
    private final SnsService snsService;
    // Keeps the principals an access policy names by unique id; none outside a running emulator.
    private IamService iamService;
    private final int jobCompletionDelaySeconds;
    private final ObjectMapper objectMapper;
    private final Clock vaultClock;

    // One monitor per account/resource key, so lookups, mutations, and deletion cannot
    // interleave for a given resource. Same shape as
    // SecretsManagerService#lockFor and KinesisService's append locks.
    private final ConcurrentHashMap<String, Object> vaultLocks = new ConcurrentHashMap<>();

    private Object lockFor(String vaultKey) {
        return vaultLocks.computeIfAbsent(vaultKey, k -> new Object());
    }

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "backup-job-scheduler");
        t.setDaemon(true);
        return t;
    });

    @Inject
    public BackupService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                         ObjectMapper objectMapper, SnsService snsService, IamService iamService) {
        this(storageFactory, config, regionResolver, objectMapper, snsService, Clock.systemUTC());
        this.iamService = iamService;
    }

    public BackupService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                         ObjectMapper objectMapper, SnsService snsService) {
        this(storageFactory, config, regionResolver, objectMapper, snsService, Clock.systemUTC());
    }

    BackupService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                  ObjectMapper objectMapper, SnsService snsService, Clock vaultClock) {
        this.vaultClock = vaultClock;
        this.vaultStore     = storageFactory.create("backup", "backup-vaults.json",     new TypeReference<>() {});
        this.planStore      = storageFactory.create("backup", "backup-plans.json",      new TypeReference<>() {});
        this.selectionStore = storageFactory.create("backup", "backup-selections.json", new TypeReference<>() {});
        this.jobStore       = storageFactory.create("backup", "backup-jobs.json",       new TypeReference<>() {});
        this.recoveryStore  = storageFactory.create("backup", "backup-recovery-points.json", new TypeReference<>() {});
        this.accessPolicyStore  = storageFactory.create("backup", "backup-vault-access-policies.json", new TypeReference<>() {});
        this.notificationStore  = storageFactory.create("backup", "backup-vault-notifications.json",   new TypeReference<>() {});
        this.accessPolicyPrincipalStore = storageFactory.create("backup", "backup-vault-access-policy-principals.json",
                new TypeReference<>() {});
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.snsService = snsService;
        this.jobCompletionDelaySeconds = config.services().backup().jobCompletionDelaySeconds();
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }

    @PostConstruct
    void resumeJobs() {
        for (AccountAwareStorageBackend.AccountEntry<BackupJob> entry : jobStore.scanAllAccountEntries(k -> true)) {
            BackupJob job = entry.value();
            if (!List.of("CREATED", "RUNNING", "ABORTING").contains(job.getState())) {
                continue;
            }
            String region = regionResolver.regionOf(job.getBackupVaultArn());
            if ("ABORTING".equals(job.getState())) {
                scheduler.execute(() -> RequestScopes.runAs(entry.accountId(), region, () -> abortJob(entry.key())));
            } else {
                scheduleJob(entry.key(), job, entry.accountId(), region);
            }
        }
    }

    private void scheduleJob(String jobId, BackupJob job, String accountId, String region) {
        long now = Instant.now().getEpochSecond();
        if ("CREATED".equals(job.getState()) && job.getStartBy() != null && job.getStartBy() < now) {
            scheduler.execute(() -> RequestScopes.runAs(accountId, region, () -> {
                synchronized (lockFor(jobLockKey(jobId))) {
                    jobStore.get(jobId).ifPresent(current -> {
                        if ("CREATED".equals(current.getState())) {
                            current.setState("EXPIRED");
                            current.setStatusMessage("The job did not start before its start window expired");
                            current.setCompletionDate(Instant.now().getEpochSecond());
                            jobStore.put(jobId, current);
                        }
                    });
                }
            }));
            return;
        }
        long completion = job.getExpectedCompletionDate() == null
                ? job.getCreationDate() + jobCompletionDelaySeconds : job.getExpectedCompletionDate();
        scheduler.schedule(() -> RequestScopes.runAs(accountId, region,
                () -> transitionJob(jobId, job.getBackupVaultName(), region)),
                Math.max(0, Math.min(job.getCreationDate() + 1, completion) - now), TimeUnit.SECONDS);
        scheduler.schedule(() -> RequestScopes.runAs(accountId, region,
                () -> completeJob(jobId, job.getBackupVaultName(), region)),
                Math.max(0, completion - now), TimeUnit.SECONDS);
    }

    private String jobLockKey(String jobId) {
        return "job:" + regionResolver.getAccountId() + ":" + jobId;
    }

    private String planLockKey(String planId) {
        return "plan:" + regionResolver.getAccountId() + ":" + planId;
    }

    // ── Vault ──────────────────────────────────────────────────────────────────

    public BackupVault createBackupVault(String vaultName, String encryptionKeyArn,
                                         String creatorRequestId, Map<String, String> tags,
                                         String region) {
        return createVault(new BackupVault(), vaultName, encryptionKeyArn, creatorRequestId, tags, region);
    }

    /**
     * CreateLogicallyAirGappedBackupVault. Both retention values are "Required: Yes" in the
     * reference, and MinRetentionDays carries "The minimum value accepted is 7 days." The vault
     * shares the standard vault namespace and ARN shape, so DescribeBackupVault, DeleteBackupVault
     * and the tag operations reach it unchanged; what distinguishes it is VaultType, which the
     * Terraform provider checks on every read. Creation is synchronous here, so the vault is
     * AVAILABLE at once rather than passing through CREATING.
     */
    public BackupVault createLogicallyAirGappedBackupVault(String vaultName, String encryptionKeyArn,
                                                           String creatorRequestId, Map<String, String> tags,
                                                           Long minRetentionDays, Long maxRetentionDays,
                                                           String region) {
        if (minRetentionDays == null) {
            throw new AwsException("MissingParameterValueException", "MinRetentionDays is required", 400);
        }
        if (maxRetentionDays == null) {
            throw new AwsException("MissingParameterValueException", "MaxRetentionDays is required", 400);
        }
        requireDayRange("MinRetentionDays", minRetentionDays, 7, null);
        requireDayRange("MaxRetentionDays", maxRetentionDays, minRetentionDays, null);
        BackupVault vault = new BackupVault();
        vault.setVaultType("LOGICALLY_AIR_GAPPED_BACKUP_VAULT");
        vault.setVaultState("AVAILABLE");
        // Retention is mandatory and fixed at creation, so the existing locked-vault enforcement
        // (backup-job lifecycle window, recovery-point deletion floor) applies to it as well.
        // createVault sets LockDate to the creation date: a compliance lock, never changeable.
        vault.setLocked(true);
        vault.setMinRetentionDays(minRetentionDays);
        vault.setMaxRetentionDays(maxRetentionDays);
        return createVault(vault, vaultName, encryptionKeyArn, creatorRequestId, tags, region);
    }

    private BackupVault createVault(BackupVault vault, String vaultName, String encryptionKeyArn,
                                    String creatorRequestId, Map<String, String> tags, String region) {
        String key = vaultKey(region, vaultName);
        // Check and write under one monitor. Unsynchronised, two creates of the same name can
        // both find the name free and both write, so AlreadyExistsException never fires and the
        // two vaults share a sub-resource key -- the second could then read configuration
        // applied to the first. AWS's CreateBackupVault is atomic for a name; this is what
        // makes it atomic here. Same per-key monitor pattern as SecretsManagerService#lockFor.
        //
        // No sub-resource sweep in here, deliberately. An earlier revision swept the two stores
        // at this point and that traded one race for a worse one: with two creates in flight the
        // later sweep could delete a configuration already applied against the earlier vault,
        // while both creates reported success. Deleting a configuration a caller had just
        // successfully applied is worse than the stale record the sweep was there to prevent.
        // Sub-resources are keyed per vault incarnation instead, so there is nothing to sweep.
        synchronized (lockFor(key)) {
            if (vaultStore.get(key).isPresent()) {
                throw new AwsException("AlreadyExistsException", "Backup vault already exists: " + vaultName, 400);
            }
            vault.setBackupVaultName(vaultName);
            vault.setBackupVaultArn(regionResolver.buildArn("backup", region, "backup-vault:" + vaultName));
            vault.setEncryptionKeyArn(encryptionKeyArn);
            long now = vaultClock.instant().getEpochSecond();
            vault.setCreationDate(now);
            // Only an air-gapped vault arrives here locked. AWS creates it with a compliance-mode
            // lock whose LockDate is the creation date, so the lock is immutable from the start;
            // a null LockDate would read as a governance lock that can still change.
            if (vault.isLocked()) {
                vault.setLockDate(now);
            }
            vault.setVaultId(UUID.randomUUID().toString());
            vault.setCreatorRequestId(creatorRequestId);
            vault.setNumberOfRecoveryPoints(0);
            vault.setTags(tags);
            vaultStore.put(key, vault);
            LOG.infov("Created backup vault {0} in {1}", vaultName, region);
            return vault;
        }
    }

    public BackupVault describeBackupVault(String vaultName, String region) {
        return vaultStore.get(vaultKey(region, vaultName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Backup vault not found: " + vaultName, 400));
    }

    public void deleteBackupVault(String vaultName, String region) {
        // Under the same monitor as createBackupVault: the three deletes below must not
        // interleave with a create of this name, or the name could be recreated mid-cleanup.
        synchronized (lockFor(vaultKey(region, vaultName))) {
            deleteBackupVaultLocked(vaultName, region);
        }
    }

    private void deleteBackupVaultLocked(String vaultName, String region) {
        BackupVault vault = describeBackupVault(vaultName, region);
        if (vault.getNumberOfRecoveryPoints() > 0) {
            throw new AwsException("InvalidRequestException",
                    "Non-empty backup vault cannot be deleted: " + vaultName, 400);
        }
        // No lock check here, deliberately. A lock protects the RECOVERY POINTS, not the
        // vault shell: AWS's guide says the vault "can be deleted if it is empty and does
        // not contain any recovery points", even under a compliance lock. The non-empty
        // check above is already the case AWS refuses, so an added lock check would only
        // ever fire where AWS succeeds -- and it would break CloudFormation stack teardown,
        // which deletes vaults through BackupVaultCfnProvisioner and tolerates only
        // not-found.
        // Drop the sub-resources with the vault. They are keyed by vault name, so
        // leaving them behind would silently graft an old policy or notification
        // configuration onto the next vault created with the same name.
        //
        // Dependents first, the vault record last. There is no transaction across three
        // stores, so whatever sits between the first delete and the last is observable, and
        // this order keeps the observable state a vault with no configuration rather than a
        // configuration with no vault. The sub-resource keys carry this vault's FlociVaultId,
        // so these two deletes cannot reach a configuration belonging to a later vault that
        // has taken the same name -- which is what made the previous order lose data.
        accessPolicyStore.delete(subResourceKey(region, vault));
        accessPolicyPrincipalStore.delete(subResourceKey(region, vault));
        notificationStore.delete(subResourceKey(region, vault));
        vaultStore.delete(vaultKey(region, vaultName));
    }

    public List<BackupVault> listBackupVaults(String region, String byVaultType) {
        String prefix = region + ":";
        // A standard vault leaves VaultType unset; AWS reports it as BACKUP_VAULT.
        return vaultStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(v -> byVaultType == null || byVaultType.equals(
                        v.getVaultType() == null ? "BACKUP_VAULT" : v.getVaultType()))
                .toList();
    }

    public PaginatedResult<BackupVault> listBackupVaults(String region, String byVaultType,
                                                        Integer maxResults, String nextToken) {
        String namespace = "backup:ListBackupVaults:" + regionResolver.getAccountId() + ":" + region + ":"
                + (byVaultType == null ? "all" : "type:" + byVaultType);
        return paginate(listBackupVaults(region, byVaultType), BackupVault::getBackupVaultName,
                maxResults, nextToken, namespace);
    }

    private static <T> PaginatedResult<T> paginate(List<T> items, Function<T, String> cursorOf,
                                                   Integer maxResults, String nextToken, String namespace) {
        int limit = Pagination.validatePageSize(maxResults, 1000, 1000, "InvalidParameterValueException");
        return Pagination.paginate(items, cursorOf, limit, nextToken, namespace,
                token -> new AwsException("InvalidParameterValueException", "Invalid nextToken.", 400));
    }

    private static void requireNotAirGapped(BackupVault vault, String action) {
        if (vault.getVaultType() != null) {
            throw new AwsException("InvalidRequestException",
                    "Backup vault lock configuration cannot be " + action
                            + " on a logically air-gapped vault: " + vault.getBackupVaultName(), 400);
        }
    }

    // ── Vault sub-resources: access policy, notifications, lock ────────────────
    //
    // Each of these first resolves the vault through describeBackupVault, so a call
    // naming a vault that does not exist reports that, rather than reporting the
    // sub-resource as merely unconfigured. The two are different answers to different
    // questions and AWS distinguishes them; collapsing them would tell a caller its
    // typo'd vault name was fine.

    /**
     * Every BackupVaultEvent value the PutBackupVaultNotifications reference lists,
     * including the ones AWS marks deprecated -- they are still accepted values, and
     * rejecting one would fail an apply AWS allows.
     *
     * <p>All 30 of them. An earlier revision carried 17, which is the failure mode this
     * whole validation has to avoid: a list that rejects is only as good as it is
     * complete, and a stale one turns a valid configuration into a 400.
     */
    /**
     * The ceiling the PutBackupVaultLockConfiguration reference documents for two of the three
     * day values: MaxRetentionDays, "The longest maximum retention period you can specify is
     * 36500 days", and ChangeableForDays, "The maximum value you can specify is 36,500 days".
     * MinRetentionDays has no documented maximum and is deliberately not bounded by it.
     */
    private static final long MAX_RETENTION_DAYS = 36500;

    private static final Set<String> BACKUP_VAULT_EVENTS = Set.of(
            "BACKUP_JOB_STARTED", "BACKUP_JOB_COMPLETED", "BACKUP_JOB_SUCCESSFUL",
            "BACKUP_JOB_FAILED", "BACKUP_JOB_EXPIRED",
            "RESTORE_JOB_STARTED", "RESTORE_JOB_COMPLETED", "RESTORE_JOB_SUCCESSFUL",
            "RESTORE_JOB_FAILED",
            "COPY_JOB_STARTED", "COPY_JOB_SUCCESSFUL", "COPY_JOB_FAILED",
            "RECOVERY_POINT_MODIFIED",
            "BACKUP_PLAN_CREATED", "BACKUP_PLAN_MODIFIED",
            "S3_BACKUP_OBJECT_FAILED", "S3_RESTORE_OBJECT_FAILED",
            "CONTINUOUS_BACKUP_INTERRUPTED",
            "RECOVERY_POINT_INDEX_COMPLETED", "RECOVERY_POINT_INDEX_DELETED",
            "RECOVERY_POINT_INDEXING_FAILED",
            "EKS_RESTORE_OBJECT_FAILED", "EKS_RESTORE_OBJECT_SKIPPED",
            "EKS_BACKUP_OBJECT_FAILED",
            "ACCESS_POINT_AVAILABLE", "ACCESS_POINT_CREATION_FAILED",
            "ACCESS_POINT_DELETED", "ACCESS_POINT_DELETION_FAILED",
            "ACCESS_POINT_EXPIRED", "ACCESS_POINT_DISASSOCIATED");

    /**
     * The reference documents {@code Policy} as "Required: No", so a request that omits it is
     * not an error and must not be refused here. What AWS stores in that case is not documented
     * and we have not measured it; clearing is the choice taken, because it leaves the vault
     * carrying exactly the policy the request carried rather than one the caller did not send,
     * and it keeps the end state readable through GetBackupVaultAccessPolicy. An empty string is
     * a different case: it is present and invalid, so it is still rejected.
     */
    public void putBackupVaultAccessPolicy(String vaultName, String region, String policy) {
        BackupVault vault = describeBackupVault(vaultName, region);
        if (policy == null) {
            accessPolicyStore.delete(subResourceKey(region, vault));
            accessPolicyPrincipalStore.delete(subResourceKey(region, vault));
            return;
        }
        if (policy.isBlank()) {
            throw new AwsException("InvalidParameterValueException",
                    "Policy must be a non-empty resource policy document", 400);
        }
        requireJsonObject(policy);
        accessPolicyStore.put(subResourceKey(region, vault), policy);
        Map<String, String> kept = iamService == null ? Map.of() : iamService.keptPolicyPrincipals(policy);
        if (kept.isEmpty()) {
            accessPolicyPrincipalStore.delete(subResourceKey(region, vault));
        } else {
            accessPolicyPrincipalStore.put(subResourceKey(region, vault), kept);
        }
    }

    /** Package-private for tests: the IAM that keeps the principals an access policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * {@code policy} as it is shown and decided, by the ids it keeps: a role or user deleted since by its unique id, as
     * the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    private String policyAsKept(String policy, Map<String, String> kept) {
        return iamService == null ? policy : iamService.resourcePolicyAsKept(policy, kept);
    }

    /**
     * A resource policy has to be a JSON object before anything else can be true of it.
     *
     * <p>Checking only for blankness accepted {@code not a policy}: PUT reported success and GET
     * returned the string back unchanged, so an unparseable policy looked applied. That is the
     * emulator being more permissive than AWS, which is the one direction that costs a user real
     * time -- the configuration passes locally and the deploy is where they find out.
     *
     * <p>Syntax only. Floci does not evaluate whether the document grants or denies anything, and
     * PutBackupVaultAccessPolicy does not list MalformedPolicyDocumentException among its errors,
     * so a bad document is reported as the invalid parameter value it is.
     */
    private void requireJsonObject(String policy) {
        try {
            if (!objectMapper.readTree(policy).isObject()) {
                throw new AwsException("InvalidParameterValueException",
                        "Policy must be a JSON object", 400);
            }
        } catch (JacksonException e) {
            throw new AwsException("InvalidParameterValueException",
                    "Policy is not a valid JSON document: " + e.getOriginalMessage(), 400);
        }
    }

    public String getBackupVaultAccessPolicy(String vaultName, String region) {
        BackupVault vault = describeBackupVault(vaultName, region);
        return accessPolicyStore.get(subResourceKey(region, vault))
                .map(policy -> policyAsKept(policy, accessPolicyPrincipalStore.get(subResourceKey(region, vault))
                        .orElse(null)))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No access policy found for backup vault: " + vaultName, 400));
    }

    /**
     * Deleting an access policy that is not set is a no-op, so Terraform destroying a
     * configuration twice does not fail the second time. That is Floci's choice and not a
     * measured AWS behaviour: the reference lists ResourceNotFoundException among this
     * operation's errors and does not say whether an unset policy raises it.
     */
    public void deleteBackupVaultAccessPolicy(String vaultName, String region) {
        BackupVault vault = describeBackupVault(vaultName, region);
        accessPolicyStore.delete(subResourceKey(region, vault));
        accessPolicyPrincipalStore.delete(subResourceKey(region, vault));
    }

    public void putBackupVaultNotifications(String vaultName, String region,
                                            String snsTopicArn, List<String> events) {
        BackupVault vault = describeBackupVault(vaultName, region);
        // Absent and present-but-empty are different faults. PutBackupVaultNotifications lists
        // MissingParameterValueException, "Indicates that a required parameter is missing", in
        // its Errors section, which names the absent case. The reference does not name the
        // present-but-unusable case, so it keeps InvalidParameterValueException.
        if (snsTopicArn == null) {
            throw new AwsException("MissingParameterValueException",
                    "SNSTopicArn is required", 400);
        }
        if (snsTopicArn.isBlank()) {
            throw new AwsException("InvalidParameterValueException",
                    "SNSTopicArn must not be empty", 400);
        }
        if (events == null) {
            throw new AwsException("MissingParameterValueException",
                    "BackupVaultEvents is required", 400);
        }
        if (events.isEmpty()) {
            throw new AwsException("InvalidParameterValueException",
                    "BackupVaultEvents must name at least one event", 400);
        }
        // Reject unknown events rather than storing them. An emulator that accepts a
        // misspelt event and reports it back unchanged lets a configuration that real
        // AWS refuses pass a local test, which is the failure mode this corpus exists
        // to catch.
        List<String> unknown = events.stream().filter(e -> !BACKUP_VAULT_EVENTS.contains(e)).toList();
        if (!unknown.isEmpty()) {
            throw new AwsException("InvalidParameterValueException",
                    "Invalid backup vault event(s): " + String.join(", ", unknown), 400);
        }
        notificationStore.put(subResourceKey(region, vault),
                new BackupVaultNotifications(snsTopicArn, events));
    }

    public BackupVaultNotifications getBackupVaultNotifications(String vaultName, String region) {
        BackupVault vault = describeBackupVault(vaultName, region);
        return notificationStore.get(subResourceKey(region, vault))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No notification configuration found for backup vault: " + vaultName, 400));
    }

    /** Idempotent, for the same reason as {@link #deleteBackupVaultAccessPolicy}. */
    public void deleteBackupVaultNotifications(String vaultName, String region) {
        BackupVault vault = describeBackupVault(vaultName, region);
        notificationStore.delete(subResourceKey(region, vault));
    }

    /**
     * Apply a Vault Lock.
     *
     * <p>AWS has two modes and {@code ChangeableForDays} is what selects them, in the
     * direction that reads backwards at first glance:
     *
     * <ul>
     *   <li><b>Absent → governance mode.</b> "If this parameter is not specified, you
     *       can delete Vault Lock from the vault using DeleteBackupVaultLockConfiguration
     *       or change the Vault Lock configuration using PutBackupVaultLockConfiguration
     *       at any time." No lock date is set and the lock never becomes immutable.</li>
     *   <li><b>Present → compliance mode.</b> The lock date is that many days out, and
     *       "before the lock date, you can delete Vault Lock ... On and after the lock
     *       date, the Vault Lock becomes immutable and cannot be changed or deleted."
     *       AWS enforces a 72-hour cooling-off period, hence the floor of 3.</li>
     * </ul>
     *
     * <p>An earlier revision of this method had the two the wrong way round, which made
     * AWS's freely removable governance lock permanent. Both quotations above are from
     * the PutBackupVaultLockConfiguration reference; the Vault Lock guide states the
     * mapping the same way ("If you wish to create a vault lock in governance mode, do
     * not include ChangeableForDays").
     */
    public BackupVault putBackupVaultLockConfiguration(String vaultName, String region,
                                                       Long minRetentionDays,
                                                       Long maxRetentionDays,
                                                       Long changeableForDays) {
        BackupVault vault = describeBackupVault(vaultName, region);
        requireNotAirGapped(vault, "changed");
        if (vault.isLocked() && !lockIsStillChangeable(vault)) {
            throw new AwsException("InvalidRequestException",
                    "Backup vault lock is immutable and cannot be changed: " + vaultName, 400);
        }
        // "The shortest minimum retention period you can specify is 1 day." The reference states
        // no maximum for this field, so it gets none here: inventing a bound risks refusing a
        // value real AWS accepts, which is the divergence this work exists to remove, not create.
        requireDayRange("MinRetentionDays", minRetentionDays, 1, null);
        requireDayRange("MaxRetentionDays", maxRetentionDays, 1, MAX_RETENTION_DAYS);
        if (minRetentionDays != null && maxRetentionDays != null && maxRetentionDays < minRetentionDays) {
            throw new AwsException("InvalidParameterValueException",
                    "MaxRetentionDays must be greater than or equal to MinRetentionDays", 400);
        }
        // "You must set ChangeableForDays to 3 or greater": below it a governance lock would be
        // effectively immutable on creation, which is what compliance mode is for.
        requireDayRange("ChangeableForDays", changeableForDays, 3, MAX_RETENTION_DAYS);
        vault.setLocked(true);
        vault.setMinRetentionDays(minRetentionDays);
        vault.setMaxRetentionDays(maxRetentionDays);
        vault.setLockDate(changeableForDays == null ? null
                : vaultClock.instant().plus(changeableForDays, ChronoUnit.DAYS).getEpochSecond());
        vaultStore.put(vaultKey(region, vaultName), vault);
        LOG.infov("Locked backup vault {0} in {1} ({2})", vaultName, region,
                changeableForDays == null
                        ? "governance mode, changeable at any time"
                        : "compliance mode, changeable for " + changeableForDays + " day(s)");
        return vault;
    }

    /**
     * Bound one Vault Lock day value. A null {@code ceiling} means the reference documents no
     * maximum for that field, and the value is only floored.
     *
     * <p>Where a ceiling is documented, two things go wrong without it, and the second is the
     * worse one. A value like 40,000 is accepted here and refused by AWS, which is the shape this
     * whole corpus exists to catch: a Terraform configuration that applies locally and fails for
     * real.
     *
     * <p>And {@code Long.MAX_VALUE} is a perfectly good long, so it survives the integral check in
     * the controller and reaches {@code Instant.plus}, which throws {@code ArithmeticException:
     * long overflow}. The only exception mapper in the tree handles {@link AwsException}, so that
     * escapes as an HTTP 500 rather than the documented 400. Bounding ChangeableForDays, the one
     * value that reaches {@code Instant.plus}, is what stops the overflow being reachable at all,
     * rather than catching it after the fact.
     */
    private static void requireDayRange(String field, Long value, long floor, Long ceiling) {
        if (value == null) {
            return;
        }
        if (value < floor || (ceiling != null && value > ceiling)) {
            throw new AwsException("InvalidParameterValueException",
                    ceiling == null
                            ? field + " must be " + floor + " or greater"
                            : field + " must be between " + floor + " and " + ceiling, 400);
        }
    }

    public void deleteBackupVaultLockConfiguration(String vaultName, String region) {
        BackupVault vault = describeBackupVault(vaultName, region);
        requireNotAirGapped(vault, "deleted");
        if (vault.isLocked() && !lockIsStillChangeable(vault)) {
            throw new AwsException("InvalidRequestException",
                    "Backup vault lock is immutable and cannot be deleted: " + vaultName, 400);
        }
        vault.setLocked(false);
        vault.setLockDate(null);
        vault.setMinRetentionDays(null);
        vault.setMaxRetentionDays(null);
        vaultStore.put(vaultKey(region, vaultName), vault);
    }

    /**
     * Refuse a backup whose retention the vault's lock does not permit.
     *
     * <p>This is the other half of what a Vault Lock does, and the half that acts at write time:
     * "Backup jobs will fail if the lifecycle policy of the backup plan is outside the vault lock's
     * retention period." MinRetentionDays and MaxRetentionDays bound {@code DeleteAfterDays}, so a
     * plan retaining for 7 days cannot write into a vault whose lock demands 30.
     *
     * <p>Until this existed, {@code getMaxRetentionDays} had no reader anywhere in the tree: the
     * ceiling was accepted, stored, and reported by DescribeBackupVault while bounding nothing. A
     * Terraform configuration pairing a lock with a shorter plan lifecycle therefore applied
     * cleanly here and failed its first backup on real AWS, which is precisely the divergence this
     * emulator exists to remove rather than introduce.
     *
     * <p><b>An absent lifecycle is checked against the MAXIMUM, not waved through.</b> The first
     * version of this returned early whenever DeleteAfterDays was missing, on the reasoning that
     * indefinite retention cannot exceed a maximum. That is backwards, and it left the ceiling
     * bypassable by simply omitting the member: retaining forever is the LARGEST retention there
     * is, so it exceeds every finite maximum, and the recovery point outlives the limit the lock
     * was created to impose. A minimum is the other way round -- indefinite satisfies any floor --
     * so an absent lifecycle is refused only when a maximum is set.
     *
     * <p>That last point is Floci's reading rather than a quotation. The reference states the
     * rule for a lifecycle that falls outside the window and does not spell out the absent case;
     * the reading is forced by what a maximum retention period means, and it errs toward refusing
     * a request rather than storing a recovery point the lock forbids.
     */
    private static void requireLifecycleWithinLock(BackupVault vault, Lifecycle lifecycle) {
        if (!vault.isLocked()) {
            return;
        }
        Long min = vault.getMinRetentionDays();
        Long max = vault.getMaxRetentionDays();
        Long deleteAfterDays = lifecycle == null ? null : lifecycle.getDeleteAfterDays();
        if (deleteAfterDays == null) {
            if (max != null) {
                throw new AwsException("InvalidParameterValueException",
                        "Lifecycle DeleteAfterDays is required for a vault locked with a maximum "
                                + "retention of " + max + " day(s): retaining indefinitely would "
                                + "exceed it", 400);
            }
            return;
        }
        long deleteAfter = deleteAfterDays;
        if (min != null && deleteAfter < min) {
            throw new AwsException("InvalidParameterValueException",
                    "Lifecycle DeleteAfterDays of " + deleteAfter + " is below the vault lock's "
                            + "minimum retention of " + min + " day(s)", 400);
        }
        if (max != null && deleteAfter > max) {
            throw new AwsException("InvalidParameterValueException",
                    "Lifecycle DeleteAfterDays of " + deleteAfter + " exceeds the vault lock's "
                            + "maximum retention of " + max + " day(s)", 400);
        }
    }

    /**
     * True while a lock can still be changed or removed.
     *
     * <p>A governance lock carries no LockDate and is always changeable. A compliance
     * lock is changeable only before its LockDate. Absent means governance, so a null
     * LockDate must answer TRUE here -- the inverse of this is the defect that made a
     * governance lock permanent.
     */
    private boolean lockIsStillChangeable(BackupVault vault) {
        Long lockDate = vault.getLockDate();
        return lockDate == null || vaultClock.instant().getEpochSecond() < lockDate;
    }

    // ── Plan ───────────────────────────────────────────────────────────────────

    public BackupPlan createBackupPlan(String planName, List<BackupRule> rules,
                                       String creatorRequestId, String region) {
        return createBackupPlan(planName, rules, creatorRequestId, Map.of(), region);
    }

    public BackupPlan createBackupPlan(String planName, List<BackupRule> rules,
                                       String creatorRequestId, Map<String, String> tags, String region) {
        String planId = UUID.randomUUID().toString();
        BackupPlan plan = new BackupPlan();
        plan.setBackupPlanId(planId);
        plan.setBackupPlanArn(regionResolver.buildArn("backup", region, "backup-plan:" + planId));
        plan.setBackupPlanName(planName);
        plan.setTags(tags);
        plan.setCreationDate(Instant.now().getEpochSecond());
        plan.setVersionId(shortId());
        assignRuleIds(rules);
        plan.setRules(rules);
        planStore.put(planId, plan);
        return plan;
    }

    public BackupPlan getBackupPlan(String planId) {
        return planStore.get(planId)
                .filter(plan -> plan.getDeletionDate() == null)
                .filter(plan -> regionResolver.inRequestRegion(plan.getBackupPlanArn()))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Backup plan not found: " + planId, 400));
    }

    public BackupPlan updateBackupPlan(String planId, String planName, List<BackupRule> rules) {
        synchronized (lockFor(planLockKey(planId))) {
            BackupPlan plan = getBackupPlan(planId);
            if (planName != null) {
                plan.setBackupPlanName(planName);
            }
            assignRuleIds(rules);
            plan.setRules(rules);
            plan.setVersionId(shortId());
            planStore.put(planId, plan);
            return plan;
        }
    }

    public BackupPlan deleteBackupPlan(String planId) {
        synchronized (lockFor(planLockKey(planId))) {
            BackupPlan plan = getBackupPlan(planId);
            long selectionCount = selectionStore.scan(k -> true).stream()
                    .filter(s -> planId.equals(s.getBackupPlanId()))
                    .count();
            if (selectionCount > 0) {
                throw new AwsException("InvalidRequestException",
                        "Backup plan has active selections and cannot be deleted", 400);
            }
            BackupPlan deleted = objectMapper.convertValue(plan, BackupPlan.class);
            deleted.setDeletionDate(Instant.now().getEpochSecond());
            planStore.put(planId, deleted);
            return deleted;
        }
    }

    public List<BackupPlan> listBackupPlans() {
        return planStore.scan(k -> true).stream()
                .filter(plan -> plan.getDeletionDate() == null)
                .filter(plan -> regionResolver.inRequestRegion(plan.getBackupPlanArn()))
                .toList();
    }

    public PaginatedResult<BackupPlan> listBackupPlans(String region, boolean includeDeleted,
                                                       Integer maxResults, String nextToken) {
        List<BackupPlan> plans = planStore.scan(k -> true).stream()
                .filter(plan -> region.equals(regionResolver.regionOf(plan.getBackupPlanArn())))
                .filter(plan -> includeDeleted || plan.getDeletionDate() == null)
                .toList();
        String namespace = "backup:ListBackupPlans:" + regionResolver.getAccountId() + ":" + region + ":" + includeDeleted;
        return paginate(plans, BackupPlan::getBackupPlanId, maxResults, nextToken, namespace);
    }

    // ── Selection ──────────────────────────────────────────────────────────────

    public BackupSelection createBackupSelection(String planId, String selectionName,
                                                  String iamRoleArn, List<String> resources,
                                                  List<String> notResources, String creatorRequestId) {
        synchronized (lockFor(planLockKey(planId))) {
            getBackupPlan(planId);
            String selectionId = UUID.randomUUID().toString();
            BackupSelection selection = new BackupSelection();
            selection.setSelectionId(selectionId);
            selection.setSelectionName(selectionName);
            selection.setBackupPlanId(planId);
            selection.setIamRoleArn(iamRoleArn);
            selection.setResources(resources);
            selection.setNotResources(notResources);
            selection.setCreationDate(Instant.now().getEpochSecond());
            selection.setCreatorRequestId(creatorRequestId);
            selectionStore.put(selectionId, selection);
            return selection;
        }
    }

    public BackupSelection getBackupSelection(String planId, String selectionId) {
        BackupSelection sel = selectionStore.get(selectionId)
                .filter(selection -> planInRequestRegion(selection.getBackupPlanId()))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Backup selection not found: " + selectionId, 400));
        if (!planId.equals(sel.getBackupPlanId())) {
            throw new AwsException("ResourceNotFoundException", "Backup selection not found in plan: " + planId, 400);
        }
        return sel;
    }

    public void deleteBackupSelection(String planId, String selectionId) {
        getBackupSelection(planId, selectionId);
        selectionStore.delete(selectionId);
    }

    public List<BackupSelection> listBackupSelections(String planId) {
        if (!planInRequestRegion(planId)) {
            return List.of();
        }
        return selectionStore.scan(k -> true).stream()
                .filter(s -> planId.equals(s.getBackupPlanId()))
                .toList();
    }

    /**
     * Whether plan {@code planId}, deleted or not, belongs to the request's Region. A selection carries only its plan's
     * id, so it is in the Region its plan's ARN names.
     */
    private boolean planInRequestRegion(String planId) {
        return planStore.get(planId)
                .filter(plan -> regionResolver.inRequestRegion(plan.getBackupPlanArn()))
                .isPresent();
    }

    // ── Job ────────────────────────────────────────────────────────────────────

    public BackupJob startBackupJob(String vaultName, String resourceArn, String iamRoleArn,
                                     Lifecycle lifecycle, String region) {
        BackupVault vault = describeBackupVault(vaultName, region);
        requireLifecycleWithinLock(vault, lifecycle);

        String jobId = UUID.randomUUID().toString();
        long now = Instant.now().getEpochSecond();

        BackupJob job = new BackupJob();
        job.setBackupJobId(jobId);
        job.setBackupVaultName(vaultName);
        job.setBackupVaultArn(vault.getBackupVaultArn());
        job.setVaultId(vault.getVaultId());
        job.setResourceArn(resourceArn);
        job.setResourceType(inferResourceType(resourceArn));
        job.setIamRoleArn(iamRoleArn);
        job.setState("CREATED");
        job.setPercentDone("0.0");
        job.setCreationDate(now);
        job.setExpectedCompletionDate(now + jobCompletionDelaySeconds);
        job.setStartBy(now + 3600L);
        String accountId = regionResolver.getAccountId();
        job.setAccountId(accountId);
        jobStore.put(jobId, job);
        scheduleJob(jobId, job, accountId, region);

        return job;
    }

    public BackupJob describeBackupJob(String jobId) {
        return jobStore.get(jobId)
                .filter(job -> regionResolver.inRequestRegion(job.getBackupVaultArn()))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Backup job not found: " + jobId, 400));
    }

    public void stopBackupJob(String jobId) {
        synchronized (lockFor(jobLockKey(jobId))) {
            BackupJob job = describeBackupJob(jobId);
            String state = job.getState();
            if (List.of("COMPLETED", "ABORTED", "FAILED", "EXPIRED", "PARTIAL").contains(state)) {
                throw new AwsException("InvalidRequestException",
                        "Job cannot be stopped in state: " + state, 400);
            }
            job.setState("ABORTING");
            job.setStatusMessage("Job stop requested");
            jobStore.put(jobId, job);
            String accountId = regionResolver.getAccountId();
            String region = regionResolver.regionOf(job.getBackupVaultArn());
            scheduler.schedule(() -> RequestScopes.runAs(accountId, region, () -> abortJob(jobId)), 1, TimeUnit.SECONDS);
        }
    }

    public List<BackupJob> listBackupJobs(String byVaultName, String byState,
                                           String byResourceArn, String byResourceType) {
        return jobStore.scan(k -> true).stream()
                .filter(j -> regionResolver.inRequestRegion(j.getBackupVaultArn()))
                .filter(j -> byVaultName == null || byVaultName.equals(j.getBackupVaultName()))
                .filter(j -> byState == null || byState.equals(j.getState()))
                .filter(j -> matchesResource(j.getResourceArn(), j.getResourceType(), byResourceArn, byResourceType))
                .toList();
    }

    public PaginatedResult<BackupJob> listBackupJobs(String byVaultName, String byState,
                                                     String byResourceArn, String byResourceType,
                                                     Instant createdAfter, Instant createdBefore,
                                                     Instant completeAfter, Instant completeBefore,
                                                     Integer maxResults, String nextToken) {
        List<BackupJob> jobs = listBackupJobs(byVaultName, byState, byResourceArn, byResourceType).stream()
                .filter(job -> withinRange(Instant.ofEpochSecond(job.getCreationDate()), createdAfter, createdBefore))
                .filter(job -> completesWithinRange(job, completeAfter, completeBefore))
                .toList();
        String namespace = "backup:ListBackupJobs:" + regionResolver.getAccountId() + ":"
                + regionResolver.getRegion() + ":"
                + (byVaultName == null ? "all" : byVaultName) + ":" + (byState == null ? "all" : byState)
                + ":" + filterScope(byResourceArn) + ":" + filterScope(byResourceType)
                + ":" + filterScope(createdAfter) + ":" + filterScope(createdBefore)
                + ":" + filterScope(completeAfter) + ":" + filterScope(completeBefore);
        return paginate(jobs, BackupJob::getBackupJobId, maxResults, nextToken, namespace);
    }

    /**
     * Whether a job's completion time falls inside the bounds the request asked for. A job that has
     * not finished carries no completion time, so a request bounded by completion leaves it out rather
     * than treating the absence as an instant.
     */
    private static boolean completesWithinRange(BackupJob job, Instant completeAfter, Instant completeBefore) {
        if (completeAfter == null && completeBefore == null) {
            return true;
        }
        return job.getCompletionDate() != null
                && withinRange(Instant.ofEpochSecond(job.getCompletionDate()), completeAfter, completeBefore);
    }

    /** Whether an instant falls inside a range whose bounds both include their own endpoint. */
    private static boolean withinRange(Instant value, Instant after, Instant before) {
        return (after == null || !value.isBefore(after)) && (before == null || !value.isAfter(before));
    }

    // ── Recovery Point ─────────────────────────────────────────────────────────

    public RecoveryPoint describeRecoveryPoint(String vaultName, String recoveryPointArn, String region) {
        describeBackupVault(vaultName, region);
        return recoveryStore.get(recoveryPointArn)
                .filter(rp -> vaultName.equals(rp.getBackupVaultName()))
                .filter(rp -> region.equals(regionResolver.regionOf(rp.getRecoveryPointArn())))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Recovery point not found: " + recoveryPointArn, 400));
    }

    public List<RecoveryPoint> listRecoveryPointsByBackupVault(String vaultName, String region) {
        describeBackupVault(vaultName, region);
        return recoveryStore.scan(k -> true).stream()
                .filter(rp -> vaultName.equals(rp.getBackupVaultName()))
                .filter(rp -> region.equals(regionResolver.regionOf(rp.getRecoveryPointArn())))
                .toList();
    }

    public PaginatedResult<RecoveryPoint> listRecoveryPointsByBackupVault(String vaultName, String region,
                                                                          String byResourceArn, String byResourceType,
                                                                          Integer maxResults, String nextToken) {
        List<RecoveryPoint> points = listRecoveryPointsByBackupVault(vaultName, region).stream()
                .filter(rp -> matchesResource(rp.getResourceArn(), rp.getResourceType(), byResourceArn, byResourceType))
                .toList();
        String namespace = "backup:ListRecoveryPointsByBackupVault:" + regionResolver.getAccountId() + ":" + region
                + ":" + vaultName + ":" + filterScope(byResourceArn) + ":" + filterScope(byResourceType);
        return paginate(points, RecoveryPoint::getRecoveryPointArn, maxResults, nextToken, namespace);
    }

    /**
     * Delete a recovery point, unless a Vault Lock still protects it.
     *
     * <p>This is what the lock is FOR. "Vault Lock ... prevents the deletion of recovery points
     * before their retention periods expire", and the minimum retention period is the floor: a
     * recovery point younger than MinRetentionDays cannot be deleted while the vault is locked.
     * Without this check the lock was decorative -- it governed only its own mutation, so
     * PutBackupVaultLockConfiguration succeeded, DescribeBackupVault reported Locked, and every
     * recovery point the lock was supposed to protect deleted exactly as before. An empty vault
     * then deletes too, so the whole protection came apart from the one operation it names.
     *
     * <p>Both lock modes enforce retention. Governance mode differs on real AWS in that a
     * principal holding {@code backup:DisableGovernanceRetention} can override it; Floci does not
     * model that permission, so governance mode enforces here as compliance mode does. That is
     * stricter than AWS for an unusually-privileged caller and identical for every other one,
     * which is the safer direction: a local test that deletes a protected recovery point and
     * passes would be describing AWS behaviour that needs a specific permission to reproduce.
     */
    public void deleteRecoveryPoint(String vaultName, String recoveryPointArn, String region) {
        synchronized (lockFor(vaultKey(region, vaultName))) {
            BackupVault vault = describeBackupVault(vaultName, region);
            RecoveryPoint rp = describeRecoveryPoint(vaultName, recoveryPointArn, region);
            if (vault.isLocked() && vault.getMinRetentionDays() != null) {
                long ageDays = ChronoUnit.DAYS.between(
                        Instant.ofEpochSecond(rp.getCreationDate()), Instant.now());
                if (ageDays < vault.getMinRetentionDays()) {
                    throw new AwsException("InvalidRequestException",
                            "Recovery point is protected by a vault lock until its minimum retention of "
                                    + vault.getMinRetentionDays() + " day(s) has elapsed: " + recoveryPointArn,
                            400);
                }
            }
            recoveryStore.delete(recoveryPointArn);
            decrementVaultCount(vaultName, region);
        }
    }

    // ── Tags ───────────────────────────────────────────────────────────────────

    public Map<String, String> listTags(String resourceArn) {
        return findTagsByArn(resourceArn);
    }

    public void tagResource(String resourceArn, Map<String, String> tags) {
        applyTags(resourceArn, tags);
    }

    /**
     * The tags Backup holds on the backup vault or the backup plan {@code resourceArn} names, which an
     * {@code aws:ResourceTag} condition reads; none for a resource it does not hold. Reads only.
     */
    Map<String, String> storedTags(String resourceArn) {
        try {
            return StoredResourceArns.withEmptyValues(findTagsByArn(resourceArn));
        } catch (AwsException expected) {
            // findTagsByArn refuses an ARN naming no vault or plan Backup holds, which has no stored tags.
            return Map.of();
        }
    }

    public void untagResource(String resourceArn, List<String> tagKeys) {
        removeTags(resourceArn, tagKeys);
    }

    // ── Supported resource types ───────────────────────────────────────────────

    public List<String> getSupportedResourceTypes() {
        return SUPPORTED_RESOURCE_TYPES;
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    private void transitionJob(String jobId, String vaultName, String region) {
        synchronized (lockFor(jobLockKey(jobId))) {
            jobStore.get(jobId).ifPresent(job -> {
                if ("CREATED".equals(job.getState())) {
                    job.setState("RUNNING");
                    job.setPercentDone("50.0");
                    jobStore.put(jobId, job);
                }
            });
        }
    }

    private void completeJob(String jobId, String vaultName, String region) {
        // Under the vault-name monitor, so the vault cannot be deleted or recreated between the
        // incarnation check and the recovery point landing in it.
        synchronized (lockFor(jobLockKey(jobId))) {
            synchronized (lockFor(vaultKey(region, vaultName))) {
                completeJobLocked(jobId, vaultName, region);
            }
        }
    }

    private void completeJobLocked(String jobId, String vaultName, String region) {
        jobStore.get(jobId).ifPresent(job -> {
            if ("RUNNING".equals(job.getState())) {
                long now = Instant.now().getEpochSecond();
                // The recovery point belongs to the vault the job started in, not to whatever
                // vault holds the name now. A vault deleted mid-job (allowed: it held no recovery
                // point yet) and recreated unlocked would otherwise receive a recovery point its
                // creator's lock was meant to protect, deletable inside that lock's retention.
                Optional<BackupVault> vault = vaultStore.get(vaultKey(region, vaultName));
                boolean sameVault = vault.filter(v -> v.getBackupVaultArn().equals(job.getBackupVaultArn())
                        && (job.getVaultId() != null ? job.getVaultId().equals(v.getVaultId())
                        : v.getCreationDate() <= job.getCreationDate())).isPresent();
                if (!sameVault) {
                    job.setState("FAILED");
                    job.setStatusMessage("Backup vault was deleted before the job completed: " + vaultName);
                    job.setCompletionDate(now);
                    jobStore.put(jobId, job);
                    return;
                }
                BackupVault currentVault = vault.orElseThrow();
                String notificationKey = subResourceKey(region, currentVault);
                String rpArn = job.getRecoveryPointArn() != null ? job.getRecoveryPointArn()
                        : regionResolver.buildArn("backup", region, "recovery-point:" + jobId);
                if (recoveryStore.get(rpArn).isEmpty()) {
                    RecoveryPoint rp = new RecoveryPoint();
                    rp.setRecoveryPointArn(rpArn);
                    rp.setBackupVaultName(vaultName);
                    rp.setBackupVaultArn(job.getBackupVaultArn());
                    rp.setResourceArn(job.getResourceArn());
                    rp.setResourceType(job.getResourceType());
                    rp.setIamRoleArn(job.getIamRoleArn());
                    rp.setStatus("COMPLETED");
                    rp.setCreationDate(job.getCreationDate());
                    rp.setCompletionDate(now);
                    rp.setBackupSizeInBytes(0L);
                    rp.setStorageClass("WARM");
                    rp.setEncrypted(false);
                    recoveryStore.put(rpArn, rp);
                    currentVault.setNumberOfRecoveryPoints(currentVault.getNumberOfRecoveryPoints() + 1);
                } else {
                    currentVault.setNumberOfRecoveryPoints((int) recoveryStore.scan(k -> true).stream()
                            .filter(point -> currentVault.getBackupVaultArn().equals(point.getBackupVaultArn())).count());
                }
                vaultStore.put(vaultKey(region, vaultName), currentVault);
                job.setState("COMPLETED");
                job.setPercentDone("100.0");
                job.setCompletionDate(now);
                job.setRecoveryPointArn(rpArn);
                job.setBackupSizeInBytes(0L);
                job.setBytesTransferred(0L);
                jobStore.put(jobId, job);
                LOG.infov("Backup job {0} completed, recovery point: {1}", jobId, rpArn);
                notifyJobCompleted(job, vaultName, region, notificationKey);
            }
        });
    }

    /**
     * Publishes BACKUP_JOB_COMPLETED to the vault's SNS topic, if the vault asked for it.
     * Runs after the job and recovery point are stored, and never fails the completion: AWS
     * does not undo a backup because its notification could not be delivered.
     *
     * <p>{@code notificationKey} is the sub-resource key of the vault the job started in. A vault
     * deleted mid-job takes its configuration with it, so the job publishes nothing rather than
     * reaching a later vault that took the same name.
     */
    private void notifyJobCompleted(BackupJob job, String vaultName, String region, String notificationKey) {
        try {
            notificationStore.get(notificationKey)
                    .filter(n -> n.getBackupVaultEvents() != null
                            && n.getBackupVaultEvents().contains("BACKUP_JOB_COMPLETED"))
                    .ifPresent(n -> snsService.publish(n.getSnsTopicArn(), null, null,
                            "An AWS Backup job was completed successfully. Recovery point ARN: "
                                    + job.getRecoveryPointArn() + ". Resource ARN : " + job.getResourceArn()
                                    + ". BackupJob ID : " + job.getBackupJobId(),
                            "Notification from AWS Backup",
                            // AWS's documented "Backup job completed" example; subscription
                            // filter policies match on these.
                            Map.of("EventType", new MessageAttributeValue("BACKUP_JOB", "String"),
                                    "State", new MessageAttributeValue("COMPLETED", "String"),
                                    "AccountId", new MessageAttributeValue(job.getAccountId(), "String"),
                                    "Id", new MessageAttributeValue(job.getBackupJobId(), "String"),
                                    "StartTime", new MessageAttributeValue(DateTimeFormatter.ISO_INSTANT
                                            .format(Instant.ofEpochSecond(job.getCreationDate())), "String")),
                            AwsArnUtils.regionOrDefault(n.getSnsTopicArn(), region)));
        } catch (Exception e) {
            LOG.warnv(e, "Failed to publish BACKUP_JOB_COMPLETED for job {0} in vault {1}",
                    job.getBackupJobId(), vaultName);
        }
    }

    private void abortJob(String jobId) {
        synchronized (lockFor(jobLockKey(jobId))) {
            jobStore.get(jobId).ifPresent(job -> {
                if ("ABORTING".equals(job.getState())) {
                    job.setState("ABORTED");
                    job.setCompletionDate(Instant.now().getEpochSecond());
                    jobStore.put(jobId, job);
                }
            });
        }
    }

    private void decrementVaultCount(String vaultName, String region) {
        vaultStore.get(vaultKey(region, vaultName)).ifPresent(vault -> {
            vault.setNumberOfRecoveryPoints(Math.max(0, vault.getNumberOfRecoveryPoints() - 1));
            vaultStore.put(vaultKey(region, vaultName), vault);
        });
    }

    private Map<String, String> findTagsByArn(String arn) {
        Optional<BackupVault> vault = vaultByArn(arn);
        if (vault.isPresent()) {
            return vault.get().getTags();
        }
        String planId = findPlanByArn(arn).getBackupPlanId();
        synchronized (lockFor(planLockKey(planId))) {
            return new HashMap<>(getBackupPlan(planId).getTags());
        }
    }

    /**
     * The access policy Backup holds on the vault {@code arn} names, read in the account and Region the ARN names,
     * whichever account asks; empty for another ARN, a vault Backup does not hold, or one with no policy.
     */
    public Optional<String> storedAccessPolicy(String arn) {
        return AwsArnUtils.resourceIfArnFor(arn, "backup")
                .filter(resource -> resource.startsWith("backup-vault:"))
                .flatMap(resource -> {
                    AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
                    String region = parsed.region();
                    return AccountAwareStorageBackend.readInAccount(vaultStore, parsed.accountId(),
                                    vaultKey(region, resource.substring("backup-vault:".length())))
                            .filter(vault -> arn.equals(vault.getBackupVaultArn()))
                            .flatMap(vault -> AccountAwareStorageBackend.readInAccount(accessPolicyStore,
                                    parsed.accountId(), subResourceKey(region, vault))
                                    .map(policy -> policyAsKept(policy, AccountAwareStorageBackend.readInAccount(
                                            accessPolicyPrincipalStore, parsed.accountId(),
                                            subResourceKey(region, vault)).orElse(null))));
                });
    }

    /** The vault {@code arn} names, when it is of the request's Region. */
    private Optional<BackupVault> vaultByArn(String arn) {
        if (!regionResolver.inRequestRegion(arn)) {
            return Optional.empty();
        }
        return vaultStore.scan(k -> true).stream()
                .filter(v -> arn.equals(v.getBackupVaultArn()))
                .findFirst();
    }

    private BackupPlan findPlanByArn(String arn) {
        return AwsArnUtils.resourceIfArnFor(arn, "backup")
                .filter(resource -> resource.startsWith("backup-plan:"))
                .map(resource -> resource.substring("backup-plan:".length()))
                .flatMap(planStore::get)
                .filter(plan -> arn.equals(plan.getBackupPlanArn()) && plan.getDeletionDate() == null
                        && regionResolver.inRequestRegion(arn))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Resource not found: " + arn, 400));
    }

    private void applyTags(String arn, Map<String, String> newTags) {
        Optional<BackupVault> vaultOpt = vaultByArn(arn);
        if (vaultOpt.isPresent()) {
            BackupVault vault = vaultOpt.get();
            vault.getTags().putAll(newTags);
            vaultStore.put(vaultKey(vault), vault);
            return;
        }
        String planId = findPlanByArn(arn).getBackupPlanId();
        synchronized (lockFor(planLockKey(planId))) {
            BackupPlan plan = getBackupPlan(planId);
            plan.getTags().putAll(newTags);
            planStore.put(planId, plan);
        }
    }

    private void removeTags(String arn, List<String> tagKeys) {
        Optional<BackupVault> vaultOpt = vaultByArn(arn);
        if (vaultOpt.isPresent()) {
            BackupVault vault = vaultOpt.get();
            tagKeys.forEach(vault.getTags()::remove);
            vaultStore.put(vaultKey(vault), vault);
            return;
        }
        String planId = findPlanByArn(arn).getBackupPlanId();
        synchronized (lockFor(planLockKey(planId))) {
            BackupPlan plan = getBackupPlan(planId);
            tagKeys.forEach(plan.getTags()::remove);
            planStore.put(planId, plan);
        }
    }

    private static void assignRuleIds(List<BackupRule> rules) {
        if (rules == null) {
            return;
        }
        for (BackupRule rule : rules) {
            if (rule.getRuleId() == null) {
                rule.setRuleId(UUID.randomUUID().toString());
            }
        }
    }

    private static boolean matchesResource(String resourceArn, String resourceType,
                                           String byResourceArn, String byResourceType) {
        return (byResourceArn == null || byResourceArn.equals(resourceArn))
                && (byResourceType == null || byResourceType.equals(resourceType));
    }

    /** A filter's share of a paging token namespace: an absent filter never equals a present one. */
    private static String filterScope(String filter) {
        return filter == null ? "-" : "+" + filter;
    }

    /** A time bound's share of the same namespace, which two bounds an hour apart must not share. */
    private static String filterScope(Instant bound) {
        return bound == null ? "-" : "+" + bound;
    }

    private static String inferResourceType(String resourceArn) {
        if (resourceArn == null) {
            return null;
        }
        if (resourceArn.contains(":s3:::")) {
            return "S3";
        }
        if (resourceArn.contains(":rds:")) {
            return "RDS";
        }
        if (resourceArn.contains(":dynamodb:")) {
            return "DynamoDB";
        }
        if (resourceArn.contains(":ec2:")) {
            return "EC2";
        }
        if (resourceArn.contains(":elasticfilesystem:")) {
            return "EFS";
        }
        return null;
    }

    private static String vaultKey(String region, String vaultName) {
        return region + ":" + vaultName;
    }

    /**
     * The key a vault's sub-resources are stored under: the vault key plus the vault's creation
     * date, so it identifies THIS vault rather than merely this NAME.
     *
     * <p>Keying by name alone is what made delete-and-recreate hazardous in both directions. A
     * record surviving a delete grafted an old policy onto the next vault to take the name, and
     * cleaning up by name could erase a live configuration belonging to a vault that had already
     * replaced the one being deleted. Sweeping stale records on create fixed the first and made
     * the second worse, because two creates racing the existence check would both sweep, and the
     * later sweep would delete a configuration applied against the earlier vault.
     *
     * <p>Including the vault's {@code FlociVaultId}, a random id minted at creation, removes the
     * shared key instead of policing it. A new vault cannot read, and cleanup for an old vault
     * cannot touch, a record belonging to a different incarnation of the name -- no sweep, and
     * no dependence on the order two stores are written in, and no dependence on the clock: a
     * vault deleted and recreated within the same second still gets a different key. Deleting a
     * vault still removes its own records, now because they are its own rather than because
     * nothing else has claimed them yet.
     */
    private static String subResourceKey(String region, BackupVault vault) {
        // Vaults stored before FlociVaultId existed keep their creation-date key, so their
        // stored policy and notification configuration are still found.
        String incarnation = vault.getVaultId() != null ? vault.getVaultId() : String.valueOf(vault.getCreationDate());
        return vaultKey(region, vault.getBackupVaultName()) + ":" + incarnation;
    }

    private static String vaultKey(BackupVault vault) {
        String region = AwsArnUtils.parse(vault.getBackupVaultArn()).region();
        return region + ":" + vault.getBackupVaultName();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}

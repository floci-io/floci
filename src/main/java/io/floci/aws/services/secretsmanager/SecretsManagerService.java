package io.floci.aws.services.secretsmanager;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.scheduler.SchedulerExpressionParser;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@ApplicationScoped
public class SecretsManagerService implements ResourceProvider, StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(SecretsManagerService.class);

    private static final String AWSCURRENT = "AWSCURRENT";
    private static final String AWSPREVIOUS = "AWSPREVIOUS";
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    /** The random characters Secrets Manager adds after a hyphen at the end of a secret's ARN. */
    private static final int RANDOM_SUFFIX_LENGTH = 6;
    private static final String AWS_MANAGED_KEY = "aws/secretsmanager";
    private static final Pattern SECRET_NAME_PATTERN = Pattern.compile("[a-zA-Z0-9/_+=.@-]+");
    private static final Pattern WORD_BOUNDARY = Pattern.compile(
            "[^\\p{Alnum}]+|(?<=\\p{Lower})(?=\\p{Upper})|(?<=\\p{Alpha})(?=\\p{Digit})");

    public static final String SCHEDULED_DELETION_ERROR_MESSAGE =
        "You can't perform this operation on the secret because it was marked for deletion.";

    private final StorageBackend<String, Secret> store;
    private final int defaultRecoveryWindowDays;
    private final RegionResolver regionResolver;
    private final LambdaService lambdaService;
    private final ObjectMapper objectMapper;
    private final KmsService kmsService;
    private final List<ManagedSecretRotator> managedSecretRotators;
    private final CrossAccountReplicator crossAccount;
    /** Keeps the principals a secret's resource policy names by unique id; none outside a running emulator. */
    private final IamService iamService;

    // Fixed threads with an unbounded queue: a burst of rotations is queued, not rejected,
    // because RotateSecret documents no overload error.
    static final int ROTATION_EXECUTOR_POOL_SIZE = Math.max(4, Runtime.getRuntime().availableProcessors());
    private final ExecutorService rotationExecutor =
            Executors.newFixedThreadPool(ROTATION_EXECUTOR_POOL_SIZE, new RotationThreadFactory());

    // Fixed stripes instead of one lock per ARN, which was never removed. Secrets that share a
    // stripe only contend; no lock is held while a rotation Lambda runs.
    private static final int ROTATION_LOCK_STRIPE_COUNT = 32;
    private final Object[] rotationLockStripes = newLockStripes(ROTATION_LOCK_STRIPE_COUNT);
    // Names outlive ARNs across deletion and recreation. Hold these after any ARN lock, never before it.
    private static final int NAME_LOCK_STRIPE_COUNT = 32;
    private final Object[] nameLockStripes = newLockStripes(NAME_LOCK_STRIPE_COUNT);
    // Entries exist only while a service owner changes backend credentials outside the stripe.
    private final Set<String> managedReleases = ConcurrentHashMap.newKeySet();
    private final Map<String, String> managedRotationTokens = new ConcurrentHashMap<>();

    private static Object[] newLockStripes(int count) {
        Object[] stripes = new Object[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    Object lockFor(String secretArn) {
        int index = Math.floorMod(secretArn.hashCode(), rotationLockStripes.length);
        return rotationLockStripes[index];
    }

    private Object nameLockFor(String accountId, String region, String name) {
        int index = Math.floorMod(Objects.hash(accountId, region, name), nameLockStripes.length);
        return nameLockStripes[index];
    }

    /** Names rotation threads for diagnostics. */
    private static final class RotationThreadFactory implements ThreadFactory {
        private final AtomicInteger nextId = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable runnable) {
            // Set explicitly: a new thread otherwise inherits these from whichever thread grows the
            // pool, and a daemon rotation thread could be cut off mid-rotation at JVM exit.
            Thread thread = new Thread(runnable, "secretsmanager-rotation-" + nextId.getAndIncrement());
            thread.setDaemon(false);
            thread.setPriority(Thread.NORM_PRIORITY);
            return thread;
        }
    }

    public SecretsManagerService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                                 LambdaService lambdaService, ObjectMapper objectMapper,
                                 KmsService kmsService, Instance<ManagedSecretRotator> managedSecretRotators,
                                 ReplicationAccess replicationAccess) {
        this(factory, config, regionResolver, lambdaService, objectMapper, kmsService, managedSecretRotators,
                replicationAccess, null);
    }

    @Inject
    public SecretsManagerService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                                 LambdaService lambdaService, ObjectMapper objectMapper,
                                 KmsService kmsService, Instance<ManagedSecretRotator> managedSecretRotators,
                                 ReplicationAccess replicationAccess, IamService iamService) {
        this(factory.create("secretsmanager", "secretsmanager-secrets.json",
                        new TypeReference<Map<String, Secret>>() {}),
                config.services().secretsmanager().defaultRecoveryWindowDays(),
                regionResolver, lambdaService, objectMapper, kmsService, managedSecretRotators.stream().toList(),
                replicationAccess, iamService);
    }

    public SecretsManagerService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                                 LambdaService lambdaService, ObjectMapper objectMapper,
                                 KmsService kmsService) {
        this(factory, config, regionResolver, lambdaService, objectMapper, kmsService, List.of());
    }

    private SecretsManagerService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                                  LambdaService lambdaService, ObjectMapper objectMapper,
                                  KmsService kmsService, List<ManagedSecretRotator> managedSecretRotators) {
        this(factory.create("secretsmanager", "secretsmanager-secrets.json",
                        new TypeReference<Map<String, Secret>>() {}),
                config.services().secretsmanager().defaultRecoveryWindowDays(),
                regionResolver, lambdaService, objectMapper, kmsService, managedSecretRotators);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays) {
        this(store, defaultRecoveryWindowDays, new RegionResolver("us-east-1", "000000000000"), null, // partition-literal: test-shaped constructor default
                JacksonConfig.jsonMapper(), null);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, LambdaService lambdaService, ObjectMapper objectMapper) {
        this(store, defaultRecoveryWindowDays, regionResolver, lambdaService, objectMapper, null);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, LambdaService lambdaService,
                          ObjectMapper objectMapper, KmsService kmsService) {
        this(store, defaultRecoveryWindowDays, regionResolver, lambdaService, objectMapper, kmsService, List.of());
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, LambdaService lambdaService,
                          ObjectMapper objectMapper, KmsService kmsService,
                          List<ManagedSecretRotator> managedSecretRotators) {
        this(store, defaultRecoveryWindowDays, regionResolver, lambdaService, objectMapper, kmsService,
                managedSecretRotators, null);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, LambdaService lambdaService,
                          ObjectMapper objectMapper, KmsService kmsService,
                          List<ManagedSecretRotator> managedSecretRotators, ReplicationAccess replicationAccess) {
        this(store, defaultRecoveryWindowDays, regionResolver, lambdaService, objectMapper, kmsService,
                managedSecretRotators, replicationAccess, null);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, LambdaService lambdaService,
                          ObjectMapper objectMapper, KmsService kmsService,
                          List<ManagedSecretRotator> managedSecretRotators, ReplicationAccess replicationAccess,
                          IamService iamService) {
        this.iamService = iamService;
        this.store = store;
        this.defaultRecoveryWindowDays = defaultRecoveryWindowDays;
        this.regionResolver = regionResolver;
        this.lambdaService = lambdaService;
        this.objectMapper = objectMapper;
        this.kmsService = kmsService;
        this.managedSecretRotators = List.copyOf(managedSecretRotators);
        this.crossAccount = new CrossAccountReplicator(this, kmsService, replicationAccess);
    }

    @PreDestroy
    void shutdown() {
        rotationExecutor.shutdown();
    }

    public Secret createSecret(String name, String secretString, String secretBinary,
                               String description, String kmsKeyId, List<Secret.Tag> tags, String region) {
        return createSecret(name, secretString, secretBinary, description, kmsKeyId, tags, null, null, region);
    }

    /**
     * Creates a secret, optionally owned by an AWS service such as {@code rds}. A service-owned
     * secret is rotated by that service rather than by a rotation Lambda, so callers cannot supply
     * one for it. Only other floci services set {@code owningService}; the wire API cannot.
     */
    public Secret createSecret(String name, String secretString, String secretBinary,
                               String description, String kmsKeyId, List<Secret.Tag> tags,
                               String owningService, String region) {
        return createSecret(name, secretString, secretBinary, description, kmsKeyId, tags,
                owningService, null, region);
    }

    /**
     * Creates a secret whose initial version carries {@code clientRequestToken} as its version id.
     * AWS documents that token as becoming the {@code VersionId} of the new version, which is what
     * makes CreateSecret idempotent and lets a caller address the version it just wrote without
     * a follow-up DescribeSecret. A {@code null} token falls back to a generated UUID, matching
     * what the SDKs do on the client side.
     */
    public Secret createSecret(String name, String secretString, String secretBinary,
                               String description, String kmsKeyId, List<Secret.Tag> tags,
                               String owningService, String clientRequestToken, String region) {
        return createSecret(name, secretString, secretBinary, description, kmsKeyId, tags, owningService,
                clientRequestToken, null, region);
    }

    /**
     * Creates the replica of {@code primaryArn}, a secret of another account, holding no value until that account
     * associates it. A replica "cannot use the AWS managed key", which no other account can use.
     */
    Secret createCrossAccountReplica(String name, String primaryArn, String kmsKeyId, List<Secret.Tag> tags,
                                     String clientRequestToken, String region) {
        Secret.CrossAccountPrimary primary =
                CrossAccountReplicator.pendingFrom(primaryArn, currentAccountId(), region,
                        regionResolver.partitionForRegion(region));
        if (isAwsManagedKey(kmsKeyId) || kmsService != null
                && kmsService.findKeyArnOfAccount(kmsKeyId, currentAccountId(), region)
                        .filter(kmsService::isAwsManagedKey).isPresent()) {
            throw new AwsException("InvalidParameterException",
                    "You must specify a customer managed KMS key for a cross-account replica secret.", 400);
        }
        return createSecret(name, null, null, null, kmsKeyId, tags, null, clientRequestToken, primary, region);
    }

    private String currentAccountId() {
        return store instanceof AccountAwareStorageBackend<Secret> aware
                ? aware.accountId() : regionResolver.getAccountId();
    }

    private Secret createSecret(String name, String secretString, String secretBinary,
                                String description, String kmsKeyId, List<Secret.Tag> tags,
                                String owningService, String clientRequestToken,
                                Secret.CrossAccountPrimary crossAccountPrimary, String region) {
        if (clientRequestToken != null
                && (clientRequestToken.length() < 32 || clientRequestToken.length() > 64)) {
            throw new AwsException("InvalidParameterException",
                    "ClientRequestToken must be between 32 and 64 characters long.", 400);
        }
        throwIfBothSecretValues(secretString, secretBinary);
        validateKmsKey(kmsKeyId, region);

        synchronized (nameLockFor(currentAccountId(), region, name)) {
            return createSecretLocked(name, secretString, secretBinary, description, kmsKeyId, tags,
                    owningService, clientRequestToken, crossAccountPrimary, region);
        }
    }

    private Secret createSecretLocked(String name, String secretString, String secretBinary,
                                      String description, String kmsKeyId, List<Secret.Tag> tags,
                                      String owningService, String clientRequestToken,
                                      Secret.CrossAccountPrimary crossAccountPrimary, String region) {
        String storageKey = regionKey(region, name);
        Secret existing = store.get(storageKey).orElse(null);

        if (existing != null) {
            // A name inside its recovery window is still taken: the secret is recoverable via
            // RestoreSecret, so reusing the name has to be refused rather than allowed to
            // overwrite it. Without this the create would replace the stored secret at the same
            // key AND clear its deletedDate, so the original value became unrecoverable and
            // RestoreSecret then reported "was not deleted" - silent data loss.
            throwIfPendingDeletion(existing);

            // ClientRequestToken makes CreateSecret idempotent: AWS ignores a repeat that names
            // the same version and carries the same value, so a client retrying after a dropped
            // response gets the original secret back rather than ResourceExistsException.
            SecretVersion tokenVersion = clientRequestToken != null && existing.getVersions() != null
                    ? existing.getVersions().get(clientRequestToken) : null;
            if (tokenVersion != null
                    && Objects.equals(tokenVersion.getSecretString(), secretString)
                    && Objects.equals(tokenVersion.getSecretBinary(), secretBinary)) {
                return existing;
            }

            throw new AwsException("ResourceExistsException",
                    "A secret with the name " + name + " already exists.", 400);
        }

        String arn = buildSecretArn(region, name);
        Instant now = Instant.now();

        // AWS creates the first version only when the request carries a value; a secret created
        // without one has no version until its first PutSecretValue.
        Map<String, SecretVersion> versions = new HashMap<>();
        String versionId = null;
        if (secretString != null || secretBinary != null) {
            versionId = clientRequestToken != null ? clientRequestToken : UUID.randomUUID().toString();
            SecretVersion version = new SecretVersion();
            version.setVersionId(versionId);
            version.setSecretString(secretString);
            version.setSecretBinary(secretBinary);
            version.setVersionStages(List.of(AWSCURRENT));
            version.setCreatedDate(now);
            versions.put(versionId, version);
        }

        Secret secret = new Secret();
        secret.setName(name);
        secret.setArn(arn);
        secret.setDescription(description);
        secret.setKmsKeyId(kmsKeyId);
        secret.setRotationEnabled(false);
        secret.setCreatedDate(now);
        secret.setLastChangedDate(now);
        secret.setTags(tags != null ? new ArrayList<>(tags) : new ArrayList<>());
        secret.setVersions(versions);
        secret.setCurrentVersionId(versionId);
        secret.setOwningService(owningService);
        secret.setCrossAccountPrimary(crossAccountPrimary);

        recordEncryptionKeys(secret);
        store.put(storageKey, secret);
        LOG.infov("Created secret: {0} in region {1}", name, region);
        return secret;
    }

    public SecretVersion getSecretValue(String secretId, String versionId, String versionStage, String region) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);

        SecretVersion version;
        if (versionId != null && !versionId.isEmpty()) {
            version = secret.getVersions().get(versionId);
            if (version == null) {
                throw new AwsException("ResourceNotFoundException",
                        "Secrets Manager can't find the specified secret version.", 400);
            }
            // When both selectors are supplied they must name the same version.
            if (versionStage != null && !versionStage.isEmpty()
                    && (version.getVersionStages() == null
                            || !version.getVersionStages().contains(versionStage))) {
                throw new AwsException("InvalidRequestException",
                        "You provided a VersionStage that is not associated to the provided VersionId.", 400);
            }
        } else {
            String stage = (versionStage != null && !versionStage.isEmpty()) ? versionStage : AWSCURRENT;
            version = findVersionByStage(secret, stage);
            if (version == null) {
                throw new AwsException("ResourceNotFoundException",
                        "Secrets Manager can't find the specified secret value for staging label: " + stage, 400);
            }
        }

        // AWS records the access as the UTC day, truncated to midnight.
        Instant accessedDay = Instant.now().truncatedTo(ChronoUnit.DAYS);
        version.setLastAccessedDate(accessedDay);
        secret.setLastAccessedDate(accessedDay);
        // Deliberately not persist(): reading a secret is not a change to replicate, and pushing
        // the primary out to every replica on each read would rebuild them constantly and
        // clobber each replica's own last-accessed bookkeeping.
        putSecret(region, secret);

        return version;
    }

    public SecretVersion putSecretValue(String secretId, String secretString,
                                        String secretBinary, String clientRequestToken, String region,
                                        List<String> versionStages) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);
        throwIfBothSecretValues(secretString, secretBinary);

        if (clientRequestToken != null && (clientRequestToken.length() < 32 || clientRequestToken.length() > 64)) {
            throw new AwsException("InvalidParameterException", "ClientRequestToken must be between 32 and 64 characters long.", 400);
        }

        synchronized (lockFor(secret.getArn())) {
            throwIfManagedRelease(secret.getArn());
            if (clientRequestToken != null && secret.getVersions() != null && secret.getVersions().containsKey(clientRequestToken)) {
                SecretVersion existingVersion = secret.getVersions().get(clientRequestToken);
                boolean isPendingPlaceholder = existingVersion.getSecretString() == null
                        && existingVersion.getSecretBinary() == null
                        && existingVersion.getVersionStages() != null
                        && existingVersion.getVersionStages().contains("AWSPENDING");
                if (!isPendingPlaceholder) {
                    if (!Objects.equals(existingVersion.getSecretString(), secretString) ||
                        !Objects.equals(existingVersion.getSecretBinary(), secretBinary)) {
                        throw new AwsException("ResourceExistsException",
                            "You can't use ClientRequestToken " + clientRequestToken
                                + " because that value is already in use for a version of secret " + secret.getArn(), 400);
                    }
                    return existingVersion;
                }
            }

            Instant now = Instant.now();
            String newVersionId = clientRequestToken != null ? clientRequestToken : UUID.randomUUID().toString();

            List<String> stages;
            if (versionStages != null) {
                if (versionStages.isEmpty() || versionStages.size() > 20) {
                    throw new AwsException("ValidationException", "Invalid length for parameter VersionStages", 400);
                }
                if (versionStages.stream()
                        .anyMatch(stage -> stage == null
                                || stage.isEmpty()
                                || stage.length() > 256)) {
                    throw new AwsException("ValidationException", "Member must have length less than or equal to 256, Member must have length greater than or equal to 1", 400);
                }
                stages = versionStages;
            } else {
                stages = List.of(AWSCURRENT);
            }

            SecretVersion previousCurrent = stages.contains(AWSCURRENT) ? findVersionByStage(secret, AWSCURRENT) : null;

            for (String stage : stages) {
                SecretVersion version = findVersionByStage(secret, stage);
                // A version carrying the id being written is replaced wholesale below, so moving
                // the stage off it first would only leave that stage briefly unassigned to a
                // reader, which is how a rotation loses track of its own AWSPENDING version.
                if (version == null || newVersionId.equals(version.getVersionId())) {
                    continue;
                }
                List<String> newStages = new ArrayList<>(version.getVersionStages());
                // if stage is AWSCURRENT, the previous AWSCURRENT will become
                // AWSPREVIOUS, and the previous AWSPREVIOUS will drop that stage
                // name
                if (stage.equals(AWSCURRENT)) {
                    SecretVersion previous = findVersionByStage(secret, AWSPREVIOUS);
                    if (previous != null) {
                        List<String> oldPrevious = new ArrayList<>(previous.getVersionStages());
                        oldPrevious.remove(AWSPREVIOUS);
                        previous.setVersionStages(oldPrevious);
                    }
                    newStages.add(AWSPREVIOUS);
                }
                newStages.remove(stage);

                version.setVersionStages(newStages);
            }

            if (previousCurrent != null) {
                for (SecretVersion version : secret.getVersions().values()) {
                    List<String> assignedStages = version.getVersionStages();
                    if (assignedStages == null || !assignedStages.contains(AWSPREVIOUS)) {
                        continue;
                    }
                    List<String> newStages = new ArrayList<>(assignedStages);
                    newStages.removeIf(AWSPREVIOUS::equals);
                    version.setVersionStages(newStages);
                }

                if (!stages.contains(AWSPREVIOUS)) {
                    List<String> newStages = new ArrayList<>(previousCurrent.getVersionStages());
                    newStages.add(AWSPREVIOUS);
                    previousCurrent.setVersionStages(newStages);
                }
            }

            SecretVersion newVersion = new SecretVersion();
            newVersion.setVersionId(newVersionId);
            newVersion.setSecretString(secretString);
            newVersion.setSecretBinary(secretBinary);
            newVersion.setVersionStages(stages);
            newVersion.setCreatedDate(now);

            secret.getVersions().put(newVersionId, newVersion);
            if (stages.contains(AWSCURRENT)) {
                secret.setCurrentVersionId(newVersionId);
            }
            secret.setLastChangedDate(now);

            persist(secret, region);
            LOG.infov("Put secret value for: {0}", secret.getName());
            return newVersion;
        }
    }

    public Secret updateSecret(String secretId, String description, String kmsKeyId, String region) {
        Secret secret = rewriteSecret(secretId, kmsKeyId, region, stored -> {
            if (description != null) {
                stored.setDescription(description);
            }
            if (kmsKeyId != null) {
                // AWS: "If you set this to an empty string, Secrets Manager uses the AWS managed key
                // aws/secretsmanager" - which DescribeSecret reports by omitting KmsKeyId entirely.
                stored.setKmsKeyId(kmsKeyId.isEmpty() ? null : kmsKeyId);
                // AWS re-encrypts the versions with a staging label under the new key, and leaves the others.
                if (stored.getVersions() != null) {
                    stored.getVersions().values().stream()
                            .filter(version -> version.getVersionStages() != null
                                    && !version.getVersionStages().isEmpty())
                            .forEach(version -> version.setEncryptionKeyArn(null));
                }
            }
        });
        LOG.infov("Updated secret metadata: {0}", secret.getName());
        return secret;
    }

    /**
     * Writes the description exactly as given, null included, which {@link #updateSecret} reads as
     * "keep". Only a CloudFormation update that drops the description calls it.
     */
    public Secret replaceSecretDescription(String secretId, String description, String region) {
        Secret secret = rewriteSecret(secretId, null, region, stored -> stored.setDescription(description));
        LOG.infov("Replaced secret description: {0}", secret.getName());
        return secret;
    }

    /**
     * Checks the secret and {@code kmsKeyId} (null for none), then under the secret's lock applies
     * {@code change} to it, stamps the change date and persists it.
     */
    private Secret rewriteSecret(String secretId, String kmsKeyId, String region, Consumer<Secret> change) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);

        validateKmsKey(kmsKeyId, region);

        synchronized (lockFor(secret.getArn())) {
            throwIfManagedRelease(secret.getArn());
            change.accept(secret);
            secret.setLastChangedDate(Instant.now());

            persist(secret, region);
            return secret;
        }
    }

    public Secret describeSecret(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);
        return secret;
    }

    @Override
    public String namespace() {
        return "secretsmanager";
    }

    /**
     * What IAM asks Secrets Manager of a request's resources: the ARN, random suffix included, of the caller's secret
     * a name or an ARN names, a partial one included ({@link #findArn}). Reads only.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "Secret".equals(type) && names.size() == 1
                ? findArn(regionResolver.getAccountId(), names.getFirst(), region) : Optional.empty();
    }

    /**
     * As {@link #find}, for a secret {@code account} holds rather than the caller's: the ARN, random suffix included,
     * of the secret a name or an ARN names there ({@link #findArn}). Reads only.
     */
    @Override
    public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
        return "Secret".equals(type) && names.size() == 1
                ? findArn(account, names.getFirst(), region) : Optional.empty();
    }

    /**
     * The secret an ARN names, a partial one included, as the operations read it ({@link #resolveSecret}): the
     * caller's, in the Region the ARN names ({@link #findArn}), else the one the account the ARN names holds under
     * that full ARN. Reads only.
     */
    @Override
    public Optional<String> resolveStoredArn(String arn) {
        AwsArnUtils.Arn parsed = parseOrNull(arn);
        if (parsed == null || secretNameOrNull(parsed) == null) {
            return Optional.empty();
        }
        return findArn(regionResolver.getAccountId(), arn, parsed.region())
                .or(() -> Optional.ofNullable(findByArnInAccount(arn, parsed)).map(Secret::getArn));
    }

    /**
     * The full ARN of the secret {@code secretId} names in the given account, or empty when there is
     * none, resolved in the order the operations resolve it: a name in {@code region}, or an ARN,
     * matched exactly before it is read as a partial ARN without the random suffix. An ARN that
     * matches neither way in this account is empty, and the caller authorizes the ARN as given, which
     * is the secret the operations then look for in the account the ARN names. IAM enforcement reads
     * it before the request runs: AWS authorizes a request against the secret's ARN, random suffix
     * included, however the request names the secret.
     */
    public Optional<String> findArn(String accountId, String secretId, String region) {
        if (!AwsArnUtils.looksLikeArn(secretId)) {
            return findArnByName(accountId, secretId, region);
        }
        AwsArnUtils.Arn arn = parseOrNull(secretId);
        String nameFromArn = secretNameOrNull(arn);
        if (nameFromArn == null) {
            return Optional.empty();
        }
        if (findByArnInAccount(accountId, secretId, arn) != null) {
            return Optional.of(secretId);
        }
        return findArnByName(accountId, nameFromArn, arn.region());
    }

    /** By the full ARN alone, read by its name without scanning: a create's prospective ARN names no stored secret. */
    @Override
    public boolean exists(String arn) {
        return storedByArn(arn).isPresent();
    }

    /**
     * The tags of the secret stored under the full ARN {@code arn}, in the account and Region it names; empty when
     * there is none ({@link #storedByArn}). It reads no value and leaves the secret's last-accessed date as it is.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        Secret secret = storedByArn(arn).orElse(null);
        if (secret == null || secret.getTags() == null) {
            return Map.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (Secret.Tag tag : secret.getTags()) {
            tags.put(tag.key(), tag.value() == null ? "" : tag.value());
        }
        return tags;
    }

    /**
     * The resource policy of the secret stored under the full ARN {@code arn}, in the account and Region it names,
     * whichever account asks, read as {@link #storedTags} reads its tags; empty when there is none, or the secret has
     * no policy.
     */
    public Optional<String> storedResourcePolicy(String arn) {
        return storedByArn(arn).filter(secret -> secret.getResourcePolicy() != null).map(this::resourcePolicyAsKept);
    }

    /**
     * The resource policy of {@code secret} as it is shown and decided, by the ids it keeps: a role or user deleted
     * since by its unique id, as the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    public String resourcePolicyAsKept(Secret secret) {
        return iamService == null ? secret.getResourcePolicy()
                : iamService.resourcePolicyAsKept(secret.getResourcePolicy(), secret.getResourcePolicyPrincipalIds());
    }

    /**
     * The policy Secrets Manager keeps itself on the secret stored under {@code arn} while it is a cross-account
     * replica, letting its primary's account replicate to it, beside {@link #storedResourcePolicy}.
     */
    Optional<String> storedManagedPolicy(String arn) {
        return storedByArn(arn).flatMap(SecretsManagerService::managedPolicy);
    }

    static Optional<String> managedPolicy(Secret secret) {
        return Optional.ofNullable(secret.getCrossAccountPrimary())
                .map(primary -> ReplicationAccess.replication().policy()
                        .of(AwsArnUtils.parse(primary.primarySecretArn())).toString());
    }

    /**
     * The key the current value of the secret stored under the full ARN {@code arn} is encrypted with, for its
     * {@code KmsKeyId}, read as {@link #storedTags} reads its tags: the ARN of the key it was written under, whatever
     * an alias naming it points at since, or the {@code KmsKeyId} as given for a value recording none. Empty for another
     * member, when there is no such secret, or for one under the AWS managed key, which DescribeSecret names no key of.
     * For {@code CrossAccountPrimary}, the ARN of the secret in another account a replica is of.
     */
    @Override
    public Optional<String> recorded(String arn, String member) {
        if ("CrossAccountPrimary".equals(member)) {
            return storedByArn(arn).map(Secret::getCrossAccountPrimary)
                    .map(Secret.CrossAccountPrimary::primarySecretArn);
        }
        if (!"KmsKeyId".equals(member)) {
            return Optional.empty();
        }
        return storedByArn(arn).filter(secret -> !isAwsManagedKey(secret.getKmsKeyId())).map(secret -> {
            SecretVersion current = findVersionByStage(secret, AWSCURRENT);
            return current == null || current.getEncryptionKeyArn() == null ? secret.getKmsKeyId()
                    : current.getEncryptionKeyArn();
        });
    }

    /**
     * Records on each version that has none the key the secret's {@code KmsKeyId} names now, as the key that encrypts
     * it: an alias pointed at another key later does not change what a value written before is encrypted with.
     */
    private void recordEncryptionKeys(Secret secret) {
        AwsArnUtils.Arn arn = parseOrNull(secret.getArn());
        if (kmsService == null || arn == null || secret.getVersions() == null
                || isAwsManagedKey(secret.getKmsKeyId())
                || secret.getVersions().values().stream().allMatch(each -> each.getEncryptionKeyArn() != null)) {
            return;
        }
        kmsService.findKeyArnOfAccount(secret.getKmsKeyId(), arn.accountId(), arn.region())
                .ifPresent(key -> secret.getVersions().values().stream()
                        .filter(version -> version.getEncryptionKeyArn() == null)
                        .forEach(version -> version.setEncryptionKeyArn(key)));
    }

    /** Whether a secret's {@code kmsKeyId} names the AWS managed key, as none does. */
    static boolean isAwsManagedKey(String kmsKeyId) {
        return kmsKeyId == null || kmsKeyId.isBlank() || AWS_MANAGED_KEY.equals(kmsKeyId)
                || ("alias/" + AWS_MANAGED_KEY).equals(kmsKeyId);
    }

    /**
     * The secret stored under the full ARN {@code arn}, in the account and Region it names. It is stored by the ARN's
     * name without the hyphen and random characters Secrets Manager adds, so this reads that one entry and matches it
     * on the whole ARN, never scanning the store.
     */
    Optional<Secret> storedByArn(String arn) {
        AwsArnUtils.Arn parsed = parseOrNull(arn);
        String name = secretNameOrNull(parsed);
        int named = name == null ? -1 : name.length() - RANDOM_SUFFIX_LENGTH - 1;
        if (named < 1 || name.charAt(named) != '-') {
            return Optional.empty();
        }
        return stored(parsed.accountId(), regionKey(parsed.region(), name.substring(0, named)))
                .filter(candidate -> arn.equals(candidate.getArn()));
    }

    /** The full ARN of the secret with this name in the given account and region, or empty when there is none. */
    Optional<String> findArnByName(String accountId, String name, String region) {
        return stored(accountId, regionKey(region, name)).map(Secret::getArn);
    }

    /** The secret the account holds under the storage key, a legacy entry included. */
    private Optional<Secret> stored(String accountId, String key) {
        return store instanceof AccountAwareStorageBackend<Secret> aware
                ? aware.getForAccount(accountId, key).or(() -> aware.getLegacyForAccount(accountId, key))
                : store.get(key);
    }

    /**
     * Marks the secret with this ARN as owned by an AWS service, so that it rotates the way a
     * service-managed secret does. Ownership is normally set when the owning service creates the
     * secret; this backfills secrets persisted before floci tracked it. A secret that is already
     * owned, or that no longer exists, is left as it is.
     *
     * <p>A backfill runs outside any request, so the account cannot come from the request context:
     * the secret's own ARN names the account whose store holds it, and that is the store this
     * addresses. Passing a name instead of an ARN would read the wrong account.
     */
    public void markOwnedByService(String secretArn, String owningService) {
        if (!AwsArnUtils.looksLikeArn(secretArn)) {
            return;
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(secretArn);
        } catch (IllegalArgumentException e) {
            LOG.debugv("Ignoring malformed secret ARN during ownership backfill: {0}", secretArn);
            return;
        }

        synchronized (lockFor(secretArn)) {
            Secret secret = findByArnInAccount(secretArn, arn);
            if (secret == null || secret.getOwningService() != null) {
                return;
            }
            secret.setOwningService(owningService);
            String key = regionKey(arn.region(), secret.getName());
            if (store instanceof AccountAwareStorageBackend<Secret> aware) {
                aware.putForAccount(arn.accountId(), key, secret);
            } else {
                store.put(key, secret);
            }
            LOG.infov("Marked secret {0} in account {1} as owned by {2}",
                    secret.getName(), arn.accountId(), owningService);
        }
    }

    /** Finds a secret by full ARN within the account and region that ARN names. */
    private Secret findByArnInAccount(String secretArn, AwsArnUtils.Arn arn) {
        return findByArnInAccount(arn.accountId(), secretArn, arn);
    }

    /** Finds a secret by full ARN within the given account and the region that ARN names. */
    private Secret findByArnInAccount(String accountId, String secretArn, AwsArnUtils.Arn arn) {
        Predicate<String> inRegion = key -> key.startsWith(arn.region() + "::");
        List<Secret> candidates = store instanceof AccountAwareStorageBackend<Secret> aware
                ? aware.scanForAccount(accountId, inRegion)
                : store.scan(inRegion);
        return candidates.stream()
                .filter(s -> secretArn.equals(s.getArn()))
                .findFirst()
                .orElse(null);
    }

    /**
     * Claims the single Secrets Manager target-attachment slot for a CloudFormation resource.
     *
     * @return {@code true} when this call created the claim, or {@code false} when the same
     *         resource already owned it.
     */
    public boolean claimTargetAttachment(String secretId, String attachmentOwner, String region) {
        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockFor(resolved.getArn())) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            throwIfPendingDeletion(secret);

            String existingOwner = secret.getTargetAttachmentOwner();
            if (existingOwner != null && !existingOwner.equals(attachmentOwner)) {
                throw new AwsException("ResourceExistsException",
                        "A target is already attached to secret " + secret.getArn() + ".", 400);
            }
            if (existingOwner != null) {
                return false;
            }

            secret.setTargetAttachmentOwner(attachmentOwner);
            persist(secret, region);
            return true;
        }
    }

    /**
     * Returns whether an attachment may mutate this secret. Unclaimed secrets remain manageable
     * so target attachments persisted before ownership tracking was introduced can still detach.
     */
    public boolean canManageTargetAttachment(String secretId, String attachmentOwner, String region) {
        Secret resolved;
        try {
            resolved = resolveSecret(secretId, region);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return true;
            }
            throw e;
        }

        synchronized (lockFor(resolved.getArn())) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            String existingOwner = secret.getTargetAttachmentOwner();
            return existingOwner == null
                    || attachmentOwner != null && attachmentOwner.equals(existingOwner);
        }
    }

    /** Releases a target-attachment claim only when it is still owned by the caller. */
    public void releaseTargetAttachment(String secretId, String attachmentOwner, String region) {
        if (attachmentOwner == null || attachmentOwner.isBlank()) {
            return;
        }

        Secret resolved;
        try {
            resolved = resolveSecret(secretId, region);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return;
            }
            throw e;
        }

        synchronized (lockFor(resolved.getArn())) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            if (!attachmentOwner.equals(secret.getTargetAttachmentOwner())) {
                return;
            }
            secret.setTargetAttachmentOwner(null);
            persist(secret, region);
        }
    }

    public List<Secret> listSecrets(String region) {
        return listSecrets(region, null, false);
    }

    public List<Secret> listSecrets(String region, List<Filter> filters) {
        return listSecrets(region, filters, false);
    }

    /**
     * Lists the region's secrets, by default hiding the ones inside their recovery window the way
     * AWS does. {@code includePlannedDeletion} surfaces those too, carrying their DeletedDate so a
     * caller can tell them apart.
     */
    public List<Secret> listSecrets(String region, List<Filter> filters, boolean includePlannedDeletion) {
        String prefix = region + "::";
        List<Secret> allSecrets = store.scan(key -> key.startsWith(prefix) && store.get(key)
                .map(s -> includePlannedDeletion || s.getDeletedDate() == null)
                .orElse(false));
        if (filters == null || filters.isEmpty()) {
            return allSecrets;
        }
        List<Secret> result = new ArrayList<>();
        for (Secret secret : allSecrets) {
            if (matchesFilters(secret, filters, region)) {
                result.add(secret);
            }
        }
        return result;
    }

    public List<BatchSecretValue> batchGetSecretValueByFilters(List<Filter> filters, String region) {
        List<BatchSecretValue> result = new ArrayList<>();
        List<Secret> allSecrets = listSecrets(region);
        for (Secret secret : allSecrets) {
            if (matchesFilters(secret, filters, region)) {
                SecretVersion version = findVersionByStage(secret, AWSCURRENT);
                if (version != null) {
                    result.add(new BatchSecretValue(
                            secret.getArn(),
                            secret.getName(),
                            version.getSecretString(),
                            version.getSecretBinary(),
                            version.getVersionId(),
                            version.getVersionStages(),
                            version.getCreatedDate()
                    ));
                }
            }
        }
        // Stable order (created date, then name) so offset-based pagination in the handler
        // never skips or duplicates entries across calls — same contract as ListSecrets.
        result.sort(Comparator.comparing(BatchSecretValue::createdDate,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(BatchSecretValue::name, Comparator.nullsLast(Comparator.naturalOrder())));
        return result;
    }

    private boolean matchesFilters(Secret secret, List<Filter> filters, String region) {
        if (filters == null || filters.isEmpty()) {
            return true;
        }
        for (Filter filter : filters) {
            if (!matchesFilter(secret, filter, region)) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesFilter(Secret secret, Filter filter, String region) {
        String key = filter.key();
        List<String> values = filter.values();
        if (values == null || values.isEmpty()) {
            return true;
        }

        for (String val : values) {
            if (matchesValue(secret, key, val, region)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesValue(Secret secret, String key, String filterVal, String region) {
        boolean negate = filterVal.startsWith("!");
        String targetVal = negate ? filterVal.substring(1) : filterVal;

        boolean matched = matchesTarget(secret, key, targetVal, region);
        return negate ? !matched : matched;
    }

    private boolean matchesTarget(Secret secret, String key, String targetVal, String region) {
        return switch (key) {
            case "name" -> secret.getName() != null && secret.getName().startsWith(targetVal);
            case "description" -> secret.getDescription() != null && secret.getDescription().toLowerCase().startsWith(targetVal.toLowerCase());
            case "tag-key" -> secret.getTags() != null && secret.getTags().stream().anyMatch(t -> t.key() != null && t.key().startsWith(targetVal));
            case "tag-value" -> secret.getTags() != null && secret.getTags().stream().anyMatch(t -> t.value() != null && t.value().startsWith(targetVal));
            // Floci does not model cross-region replication, so every secret's primary region
            // IS the region it lives in — comparing the request region is equivalent to a
            // per-secret attribute here (all match when the prefix fits, none otherwise).
            case "primary-region" -> region != null && region.startsWith(targetVal);
            case "owning-service" -> secret.getOwningService() != null
                    && secret.getOwningService().startsWith(targetVal);
            case "all" -> {
                List<String> words = splitWords(targetVal);
                if (words.isEmpty()) {
                    // A value with no words is a prefix of every name, as it was before word splitting.
                    yield secret.getName() != null;
                }
                yield matchesAnyWord(secret.getName(), words)
                        || matchesAnyWord(secret.getDescription(), words)
                        || (secret.getTags() != null && secret.getTags().stream()
                                .anyMatch(t -> matchesAnyWord(t.key(), words) || matchesAnyWord(t.value(), words)));
            }
            default -> false;
        };
    }

    private static List<String> splitWords(String text) {
        List<String> words = new ArrayList<>();
        for (String word : WORD_BOUNDARY.split(text)) {
            if (!word.isEmpty()) {
                words.add(word.toLowerCase());
            }
        }
        return words;
    }

    private static boolean matchesAnyWord(String attribute, List<String> filterWords) {
        if (attribute == null) {
            return false;
        }
        List<String> attributeWords = splitWords(attribute);
        for (String filterWord : filterWords) {
            for (String attributeWord : attributeWords) {
                if (attributeWord.startsWith(filterWord)) {
                    return true;
                }
            }
        }
        return false;
    }

    public record Filter(String key, List<String> values) {}

    /**
     * Reserves release under the secret monitor, then changes backend credentials without holding
     * a shared stripe. Replication and deletion refuse a reserved secret until the action finishes.
     * Returns false without running the action when replicas prevent deletion.
     */
    public boolean deleteManagedSecretAfter(String secretArn, String region, Runnable changeCredentials) {
        boolean secretExists = true;
        synchronized (lockFor(secretArn)) {
            throwIfManagedRelease(secretArn);
            Secret secret = null;
            try {
                secret = resolveSecret(secretArn, region);
            } catch (AwsException e) {
                if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                    throw e;
                }
                // An already removed secret does not prevent its owner from releasing management.
                secretExists = false;
            }
            if (secret != null) {
                throwIfReplica(secret);
                if (secret.getReplicationStatus() != null && !secret.getReplicationStatus().isEmpty()
                        || secret.getCrossAccountReplica() != null) {
                    return false;
                }
            }
            managedReleases.add(secretArn);
        }
        boolean credentialsChanged = false;
        try {
            changeCredentials.run();
            credentialsChanged = true;
            return true;
        } finally {
            synchronized (lockFor(secretArn)) {
                managedReleases.remove(secretArn);
                if (credentialsChanged && secretExists) {
                    deleteSecret(secretArn, null, true, region);
                }
            }
        }
    }

    /** Publishes a service-owned credential only after its backend accepts it, with rollback on publication failure. */
    public void rotateManagedSecretAfter(String secretArn, String owningService, String region,
                                          Supplier<String> changeCredentials, Runnable rollbackCredentials) {
        Secret secret;
        Map<String, SecretVersion> previousVersions = new HashMap<>();
        String previousCurrent;
        Instant previousChanged;
        Instant previousRotated;
        synchronized (lockFor(secretArn)) {
            secret = resolveSecret(secretArn, region);
            throwIfManagedRelease(secretArn);
            throwIfPendingDeletion(secret);
            throwIfReplica(secret);
            if (!owningService.equals(secret.getOwningService()) || managedRotationTokens.containsKey(secretArn)) {
                throw new AwsException("InvalidRequestException", "The managed secret cannot be rotated now.", 400);
            }
            secret.getVersions().forEach((id, version) -> previousVersions.put(id, copyVersion(version)));
            previousCurrent = secret.getCurrentVersionId();
            previousChanged = secret.getLastChangedDate();
            previousRotated = secret.getLastRotatedDate();
            managedReleases.add(secretArn);
        }
        boolean credentialsChanged = false;
        try {
            String value = changeCredentials.get();
            credentialsChanged = true;
            synchronized (lockFor(secretArn)) {
                putManagedRotationVersion(secret, UUID.randomUUID().toString(), previousCurrent, value);
                secret.setLastChangedDate(Instant.now());
                secret.setLastRotatedDate(Instant.now());
                persist(secret, region);
            }
        } catch (RuntimeException failure) {
            if (credentialsChanged) {
                try {
                    rollbackCredentials.run();
                } catch (RuntimeException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                synchronized (lockFor(secretArn)) {
                    secret.setVersions(previousVersions);
                    secret.setCurrentVersionId(previousCurrent);
                    secret.setLastChangedDate(previousChanged);
                    secret.setLastRotatedDate(previousRotated);
                    try {
                        persist(secret, region);
                    } catch (RuntimeException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
            }
            throw failure;
        } finally {
            synchronized (lockFor(secretArn)) {
                managedReleases.remove(secretArn);
            }
        }
    }

    private void throwIfManagedRelease(String secretArn) {
        if (managedReleases.contains(secretArn)) {
            throw new AwsException("InvalidRequestException",
                    "The secret's managed credentials are being released. Try again after the release completes.", 400);
        }
    }

    public Secret deleteSecret(String secretId, Integer recoveryWindowInDays, boolean forceDelete, String region) {
        // Parameters are checked before the secret is resolved, the way AWS orders it: an invalid
        // window is reported as such even when the secret does not exist.
        if (forceDelete && recoveryWindowInDays != null) {
            throw new AwsException("InvalidParameterException",
                    "You can't use ForceDeleteWithoutRecovery in conjunction with RecoveryWindowInDays.", 400);
        }
        // AWS accepts 7-30 only. Zero used to fall through to the force-delete branch below, which
        // silently turned "delete with no recovery window" into an unrecoverable delete; a negative
        // value produced a DeletionDate already in the past.
        if (recoveryWindowInDays != null && (recoveryWindowInDays < 7 || recoveryWindowInDays > 30)) {
            throw new AwsException("InvalidParameterException",
                    "The RecoveryWindowInDays value must be between 7 and 30 days, inclusive.", 400);
        }

        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockFor(resolved.getArn())) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            throwIfManagedRelease(secret.getArn());
            throwIfReplica(secret);
            // AWS: "You can't delete a primary secret that is replicated to other Regions. You must
            // first delete the replicas." Deleting it here would strand every replica with no primary
            // to sync from and no way to remove them.
            if (secret.getReplicationStatus() != null && !secret.getReplicationStatus().isEmpty()) {
                throw new AwsException("InvalidRequestException",
                        "You can't delete a secret that is replicated to other Regions. "
                                + "Remove the replicas with RemoveRegionsFromReplication first.", 400);
            }
            if (secret.getCrossAccountReplica() != null) {
                throw new AwsException("InvalidRequestException",
                        "You can't delete a secret that has a cross-account replica. "
                                + "Remove the replica with DisassociateCrossAccountReplica first.", 400);
            }
            String storageKey = regionKey(region, secret.getName());

            if (forceDelete) {
                store.delete(storageKey);
                LOG.infov("Force-deleted secret: {0}", secret.getName());
                secret.setDeletedDate(Instant.now());
                return secret;
            }

            // Guard placed AFTER the force-delete branch on purpose: force-deleting a secret that is
            // already inside its recovery window is a legitimate "skip the window, remove it now"
            // escape hatch, so only the scheduling path is refused. Re-scheduling an already-scheduled
            // secret silently moved its DeletionDate, which would quietly extend a window a caller
            // believed was already counting down.
            throwIfPendingDeletion(secret);

            int windowDays = (recoveryWindowInDays != null) ? recoveryWindowInDays : defaultRecoveryWindowDays;
            Instant deletedDate = Instant.now().plusSeconds((long) windowDays * 86400);
            secret.setDeletedDate(deletedDate);
            store.put(storageKey, secret);
            LOG.infov("Scheduled deletion of secret: {0} at {1}", secret.getName(), deletedDate);
            return secret;
        }
    }

    // ─── Multi-region replication ──────────────────────────────────────────────

    private static final String STATUS_IN_SYNC = "InSync";
    private static final String STATUS_FAILED = "Failed";

    /**
     * When the next rotation is due, given the rules and a starting point.
     *
     * <p>{@code ScheduleExpression} wins over {@code AutomaticallyAfterDays} because RotateSecret
     * refuses a rules object carrying both. Returns null when the rules schedule nothing, which is
     * how a rotation-enabled secret with no schedule stays manual-only.
     *
     * @throws AwsException if the expression is not a form AWS accepts
     */
    /** {@code Duration} is a whole number of hours, "3h" style, 2-3 characters long. */
    private static final Pattern DURATION_PATTERN = Pattern.compile("[0-9]{1,2}h");

    /**
     * Secrets Manager accepts a narrower {@code rate()} than EventBridge Scheduler does: hours or
     * days only, where the scheduler also takes minutes and weeks.
     */
    private static final Pattern ROTATION_RATE_PATTERN =
            Pattern.compile("^rate\\(\\s*\\d+\\s+(hours?|days?)\\s*\\)$",
                    Pattern.CASE_INSENSITIVE);

    /** AWS: "You can rotate a secret as often as every four hours." */
    private static final long MIN_ROTATION_INTERVAL_MILLIS = 4 * 3_600_000L;

    /** Enforces the documented bounds on a RotationRules structure. */
    public static void validateRotationRules(Secret.RotationRules rules) {
        if (rules == null) {
            return;
        }
        Integer days = rules.automaticallyAfterDays();
        if (days != null && (days < 1 || days > 1000)) {
            throw new AwsException("InvalidParameterException",
                    "AutomaticallyAfterDays must be between 1 and 1000.", 400);
        }
        String duration = rules.duration();
        if (duration != null && !DURATION_PATTERN.matcher(duration).matches()) {
            throw new AwsException("InvalidParameterException",
                    "Duration must be a number of hours, for example 3h.", 400);
        }
        String expression = rules.scheduleExpression();
        if (expression != null) {
            if (expression.isEmpty() || expression.length() > 256) {
                throw new AwsException("InvalidParameterException",
                        "ScheduleExpression must be between 1 and 256 characters.", 400);
            }
            validateScheduleExpression(expression);
        }
    }

    private static void validateScheduleExpression(String expression) {
        SchedulerExpressionParser.Kind kind;
        try {
            kind = SchedulerExpressionParser.classify(expression);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException",
                    "Invalid ScheduleExpression: " + e.getMessage(), 400);
        }
        if (kind == SchedulerExpressionParser.Kind.AT) {
            throw new AwsException("InvalidParameterException",
                    "Secrets Manager rotation supports only rate() and cron() expressions.", 400);
        }
        if (kind != SchedulerExpressionParser.Kind.RATE) {
            return;
        }
        if (!ROTATION_RATE_PATTERN.matcher(expression.trim()).matches()) {
            throw new AwsException("InvalidParameterException",
                    "Secrets Manager rate() expressions must be in hours or days, "
                            + "for example rate(12 hours) or rate(10 days).", 400);
        }
        if (SchedulerExpressionParser.parseRateMillis(expression) < MIN_ROTATION_INTERVAL_MILLIS) {
            throw new AwsException("InvalidParameterException",
                    "You can rotate a secret as often as every four hours, but no more frequently.", 400);
        }
    }

    public static Instant computeNextRotationDate(Secret.RotationRules rules, Instant from) {
        if (rules == null) {
            return null;
        }
        String expression = rules.scheduleExpression();
        if (expression != null && !expression.isBlank()) {
            try {
                return switch (SchedulerExpressionParser.classify(expression)) {
                    case RATE -> from.plusMillis(SchedulerExpressionParser.parseRateMillis(expression));
                    case CRON -> SchedulerExpressionParser.nextCronFire(expression, from, null);
                    // at() is an EventBridge Scheduler form; Secrets Manager accepts only
                    // rate() and cron(), so it is rejected rather than silently honoured.
                    case AT -> throw new IllegalArgumentException(
                            "Secrets Manager rotation supports only rate() and cron() expressions.");
                };
            } catch (IllegalArgumentException | IllegalStateException e) {
                throw new AwsException("InvalidParameterException",
                        "Invalid ScheduleExpression: " + e.getMessage(), 400);
            }
        }
        if (rules.automaticallyAfterDays() != null) {
            return from.plusSeconds((long) rules.automaticallyAfterDays() * 86400);
        }
        return null;
    }

    /** A secret paired with the region whose store holds it, for background sweeps. */
    public record RegionalSecret(String region, Secret secret) {
    }

    /**
     * Every stored secret with its region, across every account.
     *
     * <p>Used by {@link SecretRotationScheduler}, which runs on a background thread. That matters
     * for the account: {@code store.keys()} resolves the account from the in-flight request, and
     * a sweep has none, so it would silently see only the default account's secrets and never
     * rotate anyone else's. {@code scanAllAccountEntries} is the explicit-account form built for
     * exactly this.
     */
    public List<RegionalSecret> listAllSecrets() {
        List<RegionalSecret> all = new ArrayList<>();
        if (store instanceof AccountAwareStorageBackend<Secret> aware) {
            for (AccountAwareStorageBackend.AccountEntry<Secret> entry
                    : aware.scanAllAccountEntries(k -> k.contains("::"))) {
                String keyRegion = entry.key().substring(0, entry.key().indexOf("::"));
                all.add(new RegionalSecret(keyRegion, entry.value()));
            }
            return all;
        }
        for (String key : store.keys()) {
            int separator = key.indexOf("::");
            if (separator < 0) {
                continue;
            }
            String keyRegion = key.substring(0, separator);
            store.get(key).ifPresent(secret -> all.add(new RegionalSecret(keyRegion, secret)));
        }
        return all;
    }

    public boolean supportsManagedRotation(String secretArn, String region) {
        return managedSecretRotators.stream().anyMatch(rotator -> rotator.supports(secretArn, region));
    }

    /** A replication target: the region to copy into, and optionally the KMS key to record. */
    public record ReplicaRegion(String region, String kmsKeyId) {
    }

    /**
     * Copies the secret into each target region and records the outcome per region.
     *
     * <p>Real AWS replicates asynchronously and reports {@code InProgress} first; floci copies
     * synchronously, so a region is {@code InSync} by the time this returns. A region whose name
     * is already taken comes back {@code Failed} rather than throwing, because AWS reports
     * per-region outcomes and the other regions in the same call still succeed.
     */
    public Secret replicateSecretToRegions(String secretId, List<ReplicaRegion> targets,
                                           boolean forceOverwrite, String region) {
        if (targets == null || targets.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "AddReplicaRegions must contain at least one Region.", 400);
        }

        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockFor(resolved.getArn())) {
            Secret primary = resolveSecret(resolved.getArn(), region);
            throwIfManagedRelease(primary.getArn());
            throwIfPendingDeletion(primary);
            throwIfReplica(primary);
            List<Secret.ReplicaStatus> statuses = primary.getReplicationStatus() != null
                    ? new ArrayList<>(primary.getReplicationStatus()) : new ArrayList<>();

            for (ReplicaRegion target : targets) {
                if (target.region() == null || target.region().equals(region)) {
                    throw new AwsException("InvalidParameterException",
                            "You can't replicate a secret into its own Region.", 400);
                }
                statuses.removeIf(s -> s.region().equals(target.region()));
                statuses.add(replicateInto(primary, target, forceOverwrite, region));
            }

            primary.setReplicationStatus(statuses);
            primary.setLastChangedDate(Instant.now());
            putSecret(region, primary);
            return primary;
        }
    }

    /** Writes one replica, or reports why it could not be written. */
    private Secret.ReplicaStatus replicateInto(Secret primary, ReplicaRegion target,
                                               boolean forceOverwrite, String primaryRegionName) {
        String replicaKey = regionKey(target.region(), primary.getName());
        Secret existing = store.get(replicaKey).orElse(null);
        // An unrelated secret already holding the name is only replaced when the caller asks;
        // overwriting it silently would destroy a secret this call never mentioned.
        if (existing != null && !existing.isReplica() && !forceOverwrite) {
            return new Secret.ReplicaStatus(target.region(), target.kmsKeyId(), STATUS_FAILED,
                    "A secret with this name already exists in this region.", null);
        }

        putSecret(target.region(), buildReplica(primary, target, primaryRegionName));
        LOG.infov("Replicated secret {0} to region {1}", primary.getName(), target.region());
        return new Secret.ReplicaStatus(target.region(), target.kmsKeyId(), STATUS_IN_SYNC,
                "Replication succeeded.", null);
    }

    /**
     * Builds the replica copy. The ARN is the primary's with the region swapped, which is the
     * identity AWS gives a replica and what StopReplicationToReplica promises to return.
     */
    private Secret buildReplica(Secret primary, ReplicaRegion target, String primaryRegionName) {
        Secret replica = new Secret();
        replica.setName(primary.getName());
        replica.setArn(replicaArn(primary.getArn(), target.region()));
        replica.setDescription(primary.getDescription());
        replica.setKmsKeyId(target.kmsKeyId() != null ? target.kmsKeyId() : primary.getKmsKeyId());
        replica.setCreatedDate(primary.getCreatedDate());
        replica.setLastChangedDate(primary.getLastChangedDate());
        replica.setLastRotatedDate(primary.getLastRotatedDate());
        replica.setRotationEnabled(primary.isRotationEnabled());
        replica.setRotationConfigured(primary.isRotationConfigured());
        replica.setRotationLambdaArn(primary.getRotationLambdaArn());
        replica.setRotationRules(primary.getRotationRules());
        replica.setNextRotationDate(primary.getNextRotationDate());
        replica.setOwningService(primary.getOwningService());
        replica.setTags(primary.getTags() != null ? new ArrayList<>(primary.getTags()) : null);
        replica.setCurrentVersionId(primary.getCurrentVersionId());
        replica.setPrimaryRegion(primaryRegionName);

        Map<String, SecretVersion> versions = new HashMap<>();
        if (primary.getVersions() != null) {
            primary.getVersions().forEach((id, version) -> versions.put(id, copyVersion(version)));
        }
        replica.setVersions(versions);
        keepEncryptionKeys(replica);
        return replica;
    }

    /**
     * Gives each version of a replica being rebuilt the key the stored replica records for it, where that has the same
     * {@code KmsKeyId}, and none otherwise, never its primary's, which is a key of another Region: rewriting a replica
     * for a change to its primary does not encrypt its values again.
     */
    private void keepEncryptionKeys(Secret replica) {
        replica.getVersions().values().forEach(version -> version.setEncryptionKeyArn(null));
        Secret stored = storedByArn(replica.getArn()).orElse(null);
        if (stored == null || stored.getVersions() == null
                || !Objects.equals(stored.getKmsKeyId(), replica.getKmsKeyId())) {
            return;
        }
        replica.getVersions().forEach((id, version) -> {
            SecretVersion before = stored.getVersions().get(id);
            if (before != null) {
                version.setEncryptionKeyArn(before.getEncryptionKeyArn());
            }
        });
    }

    static SecretVersion copyVersion(SecretVersion source) {
        SecretVersion copy = new SecretVersion();
        copy.setVersionId(source.getVersionId());
        copy.setSecretString(source.getSecretString());
        copy.setSecretBinary(source.getSecretBinary());
        copy.setCreatedDate(source.getCreatedDate());
        copy.setEncryptionKeyArn(source.getEncryptionKeyArn());
        copy.setVersionStages(source.getVersionStages() != null
                ? new ArrayList<>(source.getVersionStages()) : null);
        return copy;
    }

    /** The primary ARN with only the region replaced, preserving the random name suffix. */
    private String replicaArn(String primaryArn, String replicaRegion) {
        AwsArnUtils.Arn parsed = parseOrNull(primaryArn);
        if (parsed == null) {
            return primaryArn;
        }
        return regionResolver.buildArn("secretsmanager", replicaRegion, parsed.resource());
    }

    /** Deletes the named replicas outright, as AWS does, and drops them from the primary. */
    public Secret removeRegionsFromReplication(String secretId, List<String> regionsToRemove, String region) {
        if (regionsToRemove == null || regionsToRemove.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "RemoveReplicaRegions must contain at least one Region.", 400);
        }

        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockFor(resolved.getArn())) {
            Secret primary = resolveSecret(resolved.getArn(), region);
            throwIfManagedRelease(primary.getArn());
            throwIfReplica(primary);
            List<Secret.ReplicaStatus> statuses = primary.getReplicationStatus() != null
                    ? new ArrayList<>(primary.getReplicationStatus()) : new ArrayList<>();

            for (String target : regionsToRemove) {
                Secret replica = store.get(regionKey(target, primary.getName())).orElse(null);
                // Only a replica of THIS secret is removed; an unrelated secret that happens to
                // share the name in that region is left alone.
                if (replica != null && region.equals(replica.getPrimaryRegion())) {
                    store.delete(regionKey(target, primary.getName()));
                    LOG.infov("Removed replica of {0} from region {1}", primary.getName(), target);
                }
                statuses.removeIf(s -> s.region().equals(target));
            }

            primary.setReplicationStatus(statuses);
            primary.setLastChangedDate(Instant.now());
            putSecret(region, primary);
            return primary;
        }
    }

    /**
     * Promotes the replica in {@code region} to a standalone primary, which is why this must be
     * called in the replica's own region rather than the primary's.
     */
    public Secret stopReplicationToReplica(String secretId, String region) {
        Secret replica = resolveSecret(secretId, region);
        if (replica.getCrossAccountPrimary() != null) {
            return crossAccount.stop(replica);
        }
        if (!replica.isReplica()) {
            throw new AwsException("InvalidRequestException",
                    "You must call StopReplicationToReplica from the Region of the replica "
                            + "you want to promote.", 400);
        }

        String primaryRegionName = replica.getPrimaryRegion();
        Secret primary = store.get(regionKey(primaryRegionName, replica.getName())).orElse(null);

        // The primary's monitor, not the replica's: persist() writes a primary's replica slots
        // while holding only the primary's lock, so guarding the promotion with the replica's own
        // ARN would leave the two paths writing the same slot under different monitors. Both
        // halves of the promotion run inside one critical section for the same reason: a sync
        // landing between them would write the replica back over the copy just promoted.
        synchronized (lockFor(primary != null ? primary.getArn() : replica.getArn())) {
            // A removal or promotion may have completed while this call waited. Never write the
            // pre-lock objects back over a deletion or over a newly independent secret.
            replica = resolveSecret(replica.getArn(), region);
            if (!replica.isReplica() || !primaryRegionName.equals(replica.getPrimaryRegion())) {
                throw new AwsException("InvalidRequestException",
                        "The secret is no longer a replica of the original primary.", 400);
            }
            if (primary != null) {
                primary = resolveSecret(primary.getArn(), primaryRegionName);
                throwIfManagedRelease(primary.getArn());
            }
            throwIfManagedRelease(replica.getArn());
            replica.setPrimaryRegion(null);
            replica.setLastChangedDate(Instant.now());
            putSecret(region, replica);

            // Detach from the old primary too, so it stops syncing over the promoted copy and can
            // itself be deleted once no replicas remain.
            if (primary != null && primary.getReplicationStatus() != null) {
                List<Secret.ReplicaStatus> statuses = new ArrayList<>(primary.getReplicationStatus());
                statuses.removeIf(s -> s.region().equals(region));
                primary.setReplicationStatus(statuses);
                putSecret(primaryRegionName, primary);
            }
        }

        LOG.infov("Promoted replica of {0} in region {1} to a standalone secret",
                replica.getName(), region);
        return replica;
    }

    /** Associates a replica in another account with a primary of the caller's, and copies the secret to it. */
    Secret associateCrossAccountReplica(CrossAccountReplicator.Association asked, String region) {
        return crossAccount.associate(asked, currentAccountId(), region);
    }

    /** Ends the replication of a primary to its replica in another account, from the primary's side. */
    Secret disassociateCrossAccountReplica(String secretId, String replicaArn, String region) {
        return crossAccount.disassociate(secretId, replicaArn, region);
    }

    /**
     * Persists a primary and pushes the change out to its replicas, so a replica never serves a
     * value the primary has moved past.
     */
    private void persist(Secret updated, String updatedRegion) {
        persistToRegions(updated, updatedRegion);
        crossAccount.propagate(updated);
    }

    /** As {@link #persist}, for a change a replica in another account does not take: its tags and policy are its own. */
    private void persistToRegions(Secret updated, String updatedRegion) {
        putSecret(updatedRegion, updated);

        List<Secret.ReplicaStatus> statuses = updated.getReplicationStatus();
        if (statuses == null || statuses.isEmpty() || updated.isReplica()) {
            return;
        }
        for (Secret.ReplicaStatus status : statuses) {
            if (!STATUS_IN_SYNC.equals(status.status())) {
                continue;
            }
            putSecret(status.region(),
                    buildReplica(updated, new ReplicaRegion(status.region(), status.kmsKeyId()), updatedRegion));
        }
    }

    /**
     * Writes a secret under the account its own ARN names rather than the ambient one.
     *
     * <p>In a request these are the same account, so this changes nothing there. On a background
     * thread they are not: the ambient account falls back to the default, so a plain
     * {@code store.put} would write a foreign account's secret into the default account's
     * namespace - a phantom copy, and the real secret left unrotated.
     */
    void putSecret(String region, Secret secret) {
        recordEncryptionKeys(secret);
        String key = regionKey(region, secret.getName());
        AwsArnUtils.Arn arn = parseOrNull(secret.getArn());
        if (arn != null && store instanceof AccountAwareStorageBackend<Secret> aware) {
            aware.putForAccount(arn.accountId(), key, secret);
        } else {
            store.put(key, secret);
        }
    }

    /** Refuses to replicate a secret to another account that is itself a replica, or on its way out. */
    void throwIfNotReplicable(Secret secret) {
        throwIfManagedRelease(secret.getArn());
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);
    }

    /** Refuses a change a replica takes from its primary only, whichever Region or account that is in. */
    private static void throwIfReplica(Secret secret) {
        throwIfRegionReplica(secret);
        if (secret.getCrossAccountPrimary() != null) {
            throw new AwsException("InvalidRequestException",
                    "You can't perform this operation on a cross-account replica secret. Make the change in the "
                            + "primary secret, or call StopReplicationToReplica first.", 400);
        }
    }

    /** A replica is read-only; AWS directs the caller to the primary's region instead. */
    private static void throwIfRegionReplica(Secret secret) {
        if (secret.isReplica()) {
            throw new AwsException("InvalidRequestException",
                    "You can't modify a replica secret. Make the change in the primary secret's "
                            + "Region " + secret.getPrimaryRegion() + ".", 400);
        }
    }

    /** Restores the exact service-owned secret, including its ARN and version labels, during rollback. */
    public void restoreManagedSecret(Secret snapshot, String region) {
        if (snapshot.getOwningService() == null) {
            throw new IllegalArgumentException("A managed secret snapshot must have an owning service");
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(snapshot.getArn());
        synchronized (lockFor(snapshot.getArn())) {
            synchronized (nameLockFor(arn.accountId(), region, snapshot.getName())) {
                throwIfManagedRelease(snapshot.getArn());
                String currentArn = findArnByName(arn.accountId(), snapshot.getName(), region).orElse(null);
                if (currentArn != null && !snapshot.getArn().equals(currentArn)) {
                    throw new AwsException("ResourceExistsException",
                            "Cannot restore managed secret " + snapshot.getArn()
                                    + " because another secret already uses the name " + snapshot.getName() + ".", 400);
                }
                persist(snapshot, region);
            }
        }
    }

    public Secret restoreSecret(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);
        String storageKey = regionKey(region, secret.getName());

        if (secret.getDeletedDate() == null) {
            throw new AwsException("InvalidRequestException",
                    "You can't perform this operation on the secret because it was not deleted.", 400);
        }

        secret.setDeletedDate(null);
        store.put(storageKey, secret);
        LOG.infov("Restored secret: {0}", secret.getName());
        return secret;
    }

    /**
     * Rotation started by Floci itself, such as the scheduled sweep, with no caller to authorize.
     */
    public Secret rotateSecret(String secretId, String clientRequestToken, String rotationLambdaArn, Secret.RotationRules rotationRules,
                               boolean rotateImmediately, String region) {
        return rotateSecret(secretId, clientRequestToken, rotationLambdaArn, rotationRules, rotateImmediately, region,
                functionArn -> { });
    }

    /**
     * @param authorizeInvoke called with the full ARN of the rotation function this call will
     *                        invoke, before the function is looked up or the secret changed, so the
     *                        caller can be refused {@code lambda:InvokeFunction} on exactly that
     *                        function
     */
    public Secret rotateSecret(String secretId, String clientRequestToken, String rotationLambdaArn, Secret.RotationRules rotationRules,
                               boolean rotateImmediately, String region, Consumer<String> authorizeInvoke) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);

        if (clientRequestToken != null && (clientRequestToken.length() < 32 || clientRequestToken.length() > 64)) {
            throw new AwsException("InvalidParameterException", "ClientRequestToken must be between 32 and 64 characters long.", 400);
        }

        if (rotationRules != null && rotationRules.automaticallyAfterDays() != null && rotationRules.scheduleExpression() != null) {
            throw new AwsException("InvalidParameterException",
                    "RotationRules can't include both AutomaticallyAfterDays and ScheduleExpression.", 400);
        }
        validateRotationRules(rotationRules);

        // A service-managed secret is rotated by its owning service, so it has no rotation Lambda:
        // AWS rejects one here, and does not require one to enable rotation.
        String secretArn = secret.getArn();
        boolean serviceManaged = secret.getOwningService() != null;
        ManagedSecretRotator managedRotator = serviceManaged ? managedSecretRotators.stream()
                .filter(candidate -> candidate.supports(secretArn, region))
                .findFirst()
                .orElse(null) : null;
        if (serviceManaged && rotationLambdaArn != null) {
            throw new AwsException("InvalidRequestException",
                    "Rotation Lambda ARN is not supported for a service-managed secret.", 400);
        }

        String finalLambdaArn = rotationLambdaArn != null ? rotationLambdaArn : secret.getRotationLambdaArn();
        if (!serviceManaged && finalLambdaArn == null) {
            throw new AwsException("InvalidRequestException",
                    "You tried to enable rotation on a secret that doesn't already have a Lambda function ARN configured and you didn't include such an ARN as a parameter in this call.", 400);
        }

        // One full ARN for the permission check, the lookup and the invoke, so all three reach the same
        // function: a name or partial ARN would otherwise be invoked in whatever account the rotation
        // thread resolves, which is not necessarily the one that was checked.
        String functionArn = serviceManaged ? null : rotationFunctionArn(finalLambdaArn, secret, region);
        if (!serviceManaged) {
            authorizeInvoke.accept(functionArn);
        }

        // A function that cannot be found is reported the way AWS reports it, AccessDeniedException with
        // HTTP 400; any other reference Lambda refuses is an invalid RotationLambdaARN. Either way the
        // secret is left as it was. The function is looked up where the rotation will invoke it: in the
        // ARN's account, and as the version or alias the ARN names.
        if (!serviceManaged && lambdaService != null) {
            try {
                lambdaService.getFunctionByArn(functionArn);
            } catch (AwsException e) {
                if (e.getHttpStatus() == 404) {
                    throw new AwsException("AccessDeniedException",
                            "Secrets Manager cannot invoke the specified Lambda function. Ensure that the function "
                                    + "policy grants access to the principal " + ServicePrincipals.of("secretsmanager")
                                    + ".", 400);
                }
                if (e.getHttpStatus() == 400) {
                    throw invalidRotationFunction(e.getMessage());
                }
                throw e;
            }
        }

        String managedToken = serviceManaged && rotateImmediately
                ? clientRequestToken != null && !clientRequestToken.isEmpty()
                ? clientRequestToken : UUID.randomUUID().toString() : null;

        if (managedToken != null && managedRotator != null) {
            synchronized (lockFor(secret.getArn())) {
                Secret latest = resolveSecret(secret.getArn(), region);
                SecretVersion existing = latest.getVersions() == null ? null : latest.getVersions().get(managedToken);
                if (existing != null) {
                    return latest;
                }
                String activeToken = managedRotationTokens.get(secret.getArn());
                if (activeToken != null) {
                    if (activeToken.equals(managedToken)) {
                        return latest;
                    }
                    throw new AwsException("InvalidRequestException",
                            "A previous rotation isn't complete. That rotation will be reattempted.", 400);
                }
                throwIfManagedRelease(secret.getArn());
                managedRotationTokens.put(secret.getArn(), managedToken);
            }
        }

        boolean managedReservationAcquired = false;
        boolean rotationPrepared = false;
        try {
            if (managedToken != null && managedRotator != null) {
                managedRotator.reserve(secret.getArn(), region);
                managedReservationAcquired = true;
            }
            synchronized (lockFor(secret.getArn())) {
                if (managedToken != null && managedRotator != null) {
                    secret = resolveSecret(secret.getArn(), region);
                    if (secret.getVersions() != null && secret.getVersions().containsKey(managedToken)) {
                        return secret;
                    }
                    managedReleases.add(secret.getArn());
                }
                SecretVersion pendingVersion = findVersionByStage(secret, "AWSPENDING");
                if (pendingVersion != null) {
                    SecretVersion currentVersion = findVersionByStage(secret, "AWSCURRENT");
                    if (currentVersion == null || !pendingVersion.getVersionId().equals(currentVersion.getVersionId())) {
                        throw new AwsException("InvalidRequestException",
                                "A previous rotation isn't complete. That rotation will be reattempted.", 400);
                    }
                }

                if (rotationLambdaArn != null) {
                    secret.setRotationLambdaArn(rotationLambdaArn);
                }
                if (rotationRules != null) {
                    secret.setRotationRules(rotationRules);
                }
                secret.setRotationEnabled(true);
                secret.setLastChangedDate(Instant.now());
                // Scheduled from now rather than from the rotation's completion on purpose: the
                // rotation itself runs asynchronously and may fail, and a schedule that only advanced
                // on success would leave the background sweep retrying it on every tick forever.
                secret.setNextRotationDate(computeNextRotationDate(secret.getRotationRules(), Instant.now()));
                persist(secret, region);
                rotationPrepared = true;
            }
        } finally {
            if (!rotationPrepared) {
                if (managedToken != null && managedRotator != null) {
                    clearManagedRotation(secret.getArn(), managedToken);
                }
                if (managedReservationAcquired) {
                    managedRotator.release(secret.getArn(), region);
                }
            }
        }

        if (serviceManaged) {
            if (managedRotator == null) {
                return secret;
            }
            if (!rotateImmediately) {
                LOG.infov("Enabled service-managed rotation for secret: {0}", secret.getName());
                return secret;
            }
            String arn = secret.getArn();
            try {
                rotationExecutor.submit(() -> executeManagedRotation(arn, managedToken, region, managedRotator));
            } catch (RuntimeException e) {
                clearManagedRotation(arn, managedToken);
                managedRotator.release(arn, region);
                throw e;
            }
            LOG.infov("Started service-managed rotation for secret: {0}", secret.getName());
            return secret;
        }

        String arn = secret.getArn();
        String finalToken = clientRequestToken != null && !clientRequestToken.isEmpty() ? clientRequestToken : UUID.randomUUID().toString();
        boolean isExistingVersion = secret.getVersions() != null && secret.getVersions().containsKey(finalToken);
        
        rotationExecutor.submit(() -> {
            try {
                executeRotationLifecycle(arn, finalToken, functionArn, rotateImmediately, isExistingVersion, region);
            } catch (Exception e) {
                LOG.errorv(e, "Rotation lifecycle failed for secret {0}", arn);
            }
        });

        LOG.infov("Started background rotation for secret: {0}", secret.getName());
        return secret;
    }

    private void executeManagedRotation(String secretArn, String token, String region,
                                        ManagedSecretRotator rotator) {
        AtomicReference<String> pendingValue = new AtomicReference<>();
        AtomicBoolean rollbackFailed = new AtomicBoolean();
        try {
            AtomicInteger committed = new AtomicInteger();
            rotator.rotate(secretArn, region, new ManagedSecretRotator.Rotation() {
                @Override
                public void commit(Supplier<String> changeBackend, Runnable rollbackBackend) {
                    try {
                        String newValue = changeBackend.get();
                        pendingValue.set(newValue);
                        synchronized (lockFor(secretArn)) {
                            Secret current = resolveSecret(secretArn, region);
                            putManagedRotationVersion(current, token, current.getCurrentVersionId(), newValue);
                            current.setLastRotatedDate(Instant.now());
                            current.setLastChangedDate(Instant.now());
                            persist(current, region);
                        }
                        committed.set(1);
                    } catch (RuntimeException e) {
                        try {
                            rollbackBackend.run();
                        } catch (RuntimeException rollbackError) {
                            rollbackError.addSuppressed(e);
                            rollbackFailed.set(true);
                            throw rollbackError;
                        }
                        throw e;
                    }
                }
            });
            if (committed.get() == 0) {
                throw new IllegalStateException("The managed secret rotator did not commit a new value");
            }
        } catch (Exception e) {
            LOG.errorv(e, "Managed rotation failed for secret {0}", secretArn);
            synchronized (lockFor(secretArn)) {
                Secret current = resolveSecret(secretArn, region);
                if (rollbackFailed.get() && pendingValue.get() != null) {
                    // Backend rollback failed after the backend password changed: keep AWSPENDING with the
                    // rotated value so the new credential is not lost while AWSCURRENT stays unchanged.
                    if (current.getVersions() == null) {
                        current.setVersions(new HashMap<>());
                    }
                    SecretVersion pending = current.getVersions().get(token);
                    if (pending == null) {
                        pending = new SecretVersion();
                        pending.setVersionId(token);
                        pending.setVersionStages(List.of("AWSPENDING"));
                        pending.setCreatedDate(Instant.now());
                        current.getVersions().put(token, pending);
                    }
                    pending.setSecretString(pendingValue.get());
                    persist(current, region);
                } else if (current.getVersions() != null) {
                    SecretVersion pending = current.getVersions().remove(token);
                    if (pending != null) {
                        persist(current, region);
                    }
                }
            }
        } finally {
            clearManagedRotation(secretArn, token);
            rotator.release(secretArn, region);
        }
    }

    private void clearManagedRotation(String secretArn, String token) {
        synchronized (lockFor(secretArn)) {
            if (managedRotationTokens.remove(secretArn, token)) {
                managedReleases.remove(secretArn);
            }
        }
    }

    private void putManagedRotationVersion(Secret secret, String token, String previousVersionId,
                                           String secretString) {
        if (secret.getVersions() == null) {
            secret.setVersions(new HashMap<>());
        }
        for (SecretVersion version : secret.getVersions().values()) {
            if (version.getVersionStages().contains(AWSPREVIOUS)) {
                List<String> stages = new ArrayList<>(version.getVersionStages());
                stages.remove(AWSPREVIOUS);
                version.setVersionStages(stages);
            }
        }
        if (previousVersionId != null) {
            SecretVersion previous = secret.getVersions().get(previousVersionId);
            if (previous != null) {
                List<String> stages = new ArrayList<>(previous.getVersionStages());
                stages.remove(AWSCURRENT);
                if (!stages.contains(AWSPREVIOUS)) {
                    stages.add(AWSPREVIOUS);
                }
                previous.setVersionStages(stages);
            }
        }
        SecretVersion rotated = new SecretVersion();
        rotated.setVersionId(token);
        rotated.setSecretString(secretString);
        rotated.setVersionStages(List.of(AWSCURRENT));
        rotated.setCreatedDate(Instant.now());
        secret.getVersions().put(token, rotated);
        secret.setCurrentVersionId(token);
    }

    /**
     * The full ARN of the rotation function {@code reference} names, in the secret's partition and
     * account unless the reference names its own. A reference Lambda cannot read is refused with
     * Secrets Manager's {@code InvalidParameterException}: Lambda's codes for it,
     * {@code InvalidParameterValueException} and {@code ValidationException}, are not among the
     * errors {@code RotateSecret} declares, so an SDK client could not type them.
     */
    private static String rotationFunctionArn(String reference, Secret secret, String region) {
        AwsArnUtils.Arn secretArn = AwsArnUtils.parse(secret.getArn());
        String functionArn;
        try {
            functionArn = LambdaArnUtils.functionArn(reference, secretArn.partition(), region, secretArn.accountId());
        } catch (AwsException e) {
            throw invalidRotationFunction(e.getMessage());
        }
        // Lambda refuses a function ARN from another Region; refusing it here keeps it with the other
        // bad references, ahead of the caller check.
        String functionRegion = AwsArnUtils.parse(functionArn).region();
        if (!region.equals(functionRegion)) {
            throw invalidRotationFunction(
                    "Region '" + functionRegion + "' in ARN does not match request region '" + region + "'");
        }
        return functionArn;
    }

    /**
     * RotateSecret's own error for a function reference Lambda refuses, keeping Lambda's reason: the
     * operation declares {@code InvalidParameterException} and none of Lambda's codes.
     */
    private static AwsException invalidRotationFunction(String reason) {
        return new AwsException("InvalidParameterException",
                "RotationLambdaARN is not a valid Lambda function reference: " + reason, 400);
    }

    /**
     * The outcome of {@link #cancelRotateSecret}: the secret with rotation turned off, plus the id
     * of the version a cancelled rotation left behind, or {@code null} when no rotation was in
     * flight.
     */
    public record CancelRotationResult(Secret secret, String pendingVersionId) {
    }

    /**
     * Turns automatic rotation off and reports the half-built version an in-flight rotation left
     * staged as AWSPENDING.
     *
     * <p>The staging labels are deliberately left alone, as AWS leaves them: rolling forward or
     * back is the caller's decision, made with UpdateSecretVersionStage. The returned version id
     * is the only handle on that version, and it matters - a stale AWSPENDING that is not also
     * AWSCURRENT makes every later {@link #rotateSecret} fail with "a previous rotation isn't
     * complete", so a caller that cannot find it can never rotate the secret again.
     *
     * <p>{@code RotationRules} and the Lambda ARN are kept so rotation can be switched back on
     * with a bare RotateSecret, which is what DescribeSecret's "previously had rotation turned on"
     * contract promises.
     */
    public CancelRotationResult cancelRotateSecret(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);

        synchronized (lockFor(secret.getArn())) {
            secret.setRotationEnabled(false);
            // The schedule goes with the rotation; leaving it set would keep the background sweep
            // firing a rotation the caller just turned off.
            secret.setNextRotationDate(null);
            secret.setLastChangedDate(Instant.now());
            persist(secret, region);

            // AWSPENDING sitting on the AWSCURRENT version is the signature of a rotation that
            // finished, not one that was interrupted, so there is nothing partial to report.
            SecretVersion pending = findVersionByStage(secret, "AWSPENDING");
            SecretVersion current = findVersionByStage(secret, AWSCURRENT);
            String pendingVersionId = pending != null
                    && (current == null || !pending.getVersionId().equals(current.getVersionId()))
                    ? pending.getVersionId() : null;

            LOG.infov("Cancelled rotation for secret: {0}", secret.getName());
            return new CancelRotationResult(secret, pendingVersionId);
        }
    }

    private void executeRotationLifecycle(String secretArn, String clientRequestToken, String lambdaArn, boolean rotateImmediately, boolean isExistingVersion, String region) {
        if (!rotateImmediately) {
            // AWS tests the configuration against an AWSPENDING version it creates and then removes.
            // Without a Lambda there is no test step, so there is nothing to stage.
            boolean staged = lambdaService != null && !isExistingVersion
                    && stagePendingVersion(secretArn, clientRequestToken, region);
            try {
                invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "testSecret", region);
            } finally {
                if (staged) {
                    removeUntouchedPlaceholder(secretArn, clientRequestToken, region);
                }
            }

            synchronized (lockFor(secretArn)) {
                // Only this rotation's own version, or the current one a finished rotation left
                // AWSPENDING on: a version another rotation or client staged keeps its stage.
                Secret refreshed = resolveSecret(secretArn, region);
                List<SecretVersion> retirable = new ArrayList<>();
                if (refreshed.getVersions() != null && refreshed.getVersions().containsKey(clientRequestToken)) {
                    retirable.add(refreshed.getVersions().get(clientRequestToken));
                }
                SecretVersion current = findVersionByStage(refreshed, AWSCURRENT);
                if (current != null) {
                    retirable.add(current);
                }
                boolean retired = false;
                for (SecretVersion version : retirable) {
                    if (version.getVersionStages() != null && version.getVersionStages().contains("AWSPENDING")) {
                        List<String> stages = new ArrayList<>(version.getVersionStages());
                        stages.remove("AWSPENDING");
                        version.setVersionStages(stages);
                        retired = true;
                    }
                }
                if (retired) {
                    persist(refreshed, region);
                }
            }
            return;
        }

        try {
            if (!isExistingVersion) {
                isExistingVersion = !stagePendingVersion(secretArn, clientRequestToken, region);
            }
            if (!isExistingVersion) {
                invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "createSecret", region);
                invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "setSecret", region);
            }
            invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "testSecret", region);
            invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "finishSecret", region);

            synchronized (lockFor(secretArn)) {
                Secret refreshed = resolveSecret(secretArn, region);
                refreshed.setLastRotatedDate(Instant.now());
                persist(refreshed, region);
            }
        } catch (Exception e) {
            LOG.errorv(e, "Error during rotation steps for secret {0}", secretArn);
            throw e;
        }
    }

    /**
     * Adds an empty AWSPENDING version under the rotation token, unless a version with that id
     * already exists. Returns whether it added one.
     */
    private boolean stagePendingVersion(String secretArn, String clientRequestToken, String region) {
        synchronized (lockFor(secretArn)) {
            Secret secret = resolveSecret(secretArn, region);
            if (secret.getVersions() != null && secret.getVersions().containsKey(clientRequestToken)) {
                return false;
            }
            SecretVersion pendingVersion = new SecretVersion();
            pendingVersion.setVersionId(clientRequestToken);
            pendingVersion.setVersionStages(List.of("AWSPENDING"));
            pendingVersion.setCreatedDate(Instant.now());
            if (secret.getVersions() == null) {
                secret.setVersions(new HashMap<>());
            }
            secret.getVersions().put(clientRequestToken, pendingVersion);
            persist(secret, region);
            return true;
        }
    }

    /** Removes the version {@link #stagePendingVersion} added, unless it has since gained a value or another stage. */
    private void removeUntouchedPlaceholder(String secretArn, String versionId, String region) {
        synchronized (lockFor(secretArn)) {
            Secret secret = resolveSecret(secretArn, region);
            SecretVersion version = secret.getVersions() == null ? null : secret.getVersions().get(versionId);
            if (version == null || version.getSecretString() != null || version.getSecretBinary() != null
                    || version.getVersionStages().stream().anyMatch(stage -> !"AWSPENDING".equals(stage))) {
                return;
            }
            secret.getVersions().remove(versionId);
            persist(secret, region);
        }
    }

    private void invokeRotationLambda(String secretArn, String clientRequestToken, String lambdaArn, String step, String region) {
        if (lambdaService == null) {
            LOG.warnv("LambdaService is not available; skipping rotation lambda invocation for step {0}", step);
            return;
        }
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("Step", step);
            payload.put("SecretId", secretArn);
            payload.put("ClientRequestToken", clientRequestToken);
            payload.put("RotationToken", clientRequestToken);

            String payloadStr = objectMapper.writeValueAsString(payload);

            InvokeResult result = lambdaService.invoke(region, lambdaArn, payloadStr.getBytes(StandardCharsets.UTF_8), InvocationType.RequestResponse);
            if (result.getFunctionError() != null) {
                throw new AwsException("InternalServiceError",
                        "Rotation lambda returned an error during " + step + ": " + result.getFunctionError(), 500);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to invoke rotation lambda for step " + step, e);
        }
    }

    public void tagResource(String secretId, List<Secret.Tag> tags, String region) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfRegionReplica(secret);

        List<Secret.Tag> existing = secret.getTags() != null ? new ArrayList<>(secret.getTags()) : new ArrayList<>();
        for (Secret.Tag newTag : tags) {
            existing.removeIf(t -> t.key().equals(newTag.key()));
            existing.add(newTag);
        }
        secret.setTags(existing);
        persistToRegions(secret, region);
    }

    public void untagResource(String secretId, List<String> tagKeys, String region) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfRegionReplica(secret);

        List<Secret.Tag> existing = secret.getTags() != null ? new ArrayList<>(secret.getTags()) : new ArrayList<>();
        existing.removeIf(t -> tagKeys.contains(t.key()));
        secret.setTags(existing);
        persistToRegions(secret, region);
    }

    public Secret putResourcePolicy(String secretId, String resourcePolicy, String region) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfRegionReplica(secret);
        secret.setResourcePolicy(resourcePolicy);
        secret.setResourcePolicyPrincipalIds(iamService == null ? null
                : iamService.keptPolicyPrincipals(resourcePolicy));
        persistToRegions(secret, region);
        LOG.infov("Put resource policy on secret: {0}", secret.getName());
        return secret;
    }

    // Real AWS rejects GetResourcePolicy on a secret in its recovery window the same way it
    // rejects the mutating ops; the terraform provider matches that InvalidRequestException's
    // "marked for deletion" message to treat the policy as gone, so the guard applies here too.
    public Secret getResourcePolicy(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        return secret;
    }

    public Secret deleteResourcePolicy(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfRegionReplica(secret);
        secret.setResourcePolicy(null);
        secret.setResourcePolicyPrincipalIds(null);
        persistToRegions(secret, region);
        LOG.infov("Deleted resource policy on secret: {0}", secret.getName());
        return secret;
    }

    public Map<String, List<String>> listSecretVersionIds(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);

        Map<String, List<String>> result = new HashMap<>();
        if (secret.getVersions() != null) {
            for (Map.Entry<String, SecretVersion> entry : secret.getVersions().entrySet()) {
                SecretVersion version = entry.getValue();
                if (version.getSecretString() == null && version.getSecretBinary() == null) {
                    continue;
                }
                result.put(entry.getKey(), version.getVersionStages());
            }
        }
        return result;
    }

    public BatchGetSecretValueResult batchGetSecretValue(List<String> secretIdList, String region) {
        return batchGetSecretValue(secretIdList, region, secret -> { });
    }

    /**
     * The secrets {@code secretIdList} names, each authorized by {@code authorizeEntry} once it resolves: a secret it
     * refuses goes to the result's errors under the id it was requested as, as any other secret that cannot be read.
     */
    public BatchGetSecretValueResult batchGetSecretValue(List<String> secretIdList, String region,
                                                         Consumer<Secret> authorizeEntry) {
        List<BatchSecretValue> secretValues = new ArrayList<>();
        List<BatchGetSecretValueError> errors = new ArrayList<>();

        if (secretIdList == null) {
            return BatchGetSecretValueResult.empty();
        }

        for (String secretId : secretIdList) {
            try {
                Secret secret = resolveSecret(secretId, region);
                authorizeEntry.accept(secret);
                if (secret.getDeletedDate() != null) {
                    errors.add(new BatchGetSecretValueError(secretId, "InvalidRequestException",
                            SCHEDULED_DELETION_ERROR_MESSAGE));
                    continue;
                }

                SecretVersion version = findVersionByStage(secret, AWSCURRENT);
                if (version == null) {
                    errors.add(new BatchGetSecretValueError(secretId, "ResourceNotFoundException",
                            "Secrets Manager can't find the specified secret value for staging label: " + AWSCURRENT));
                    continue;
                }

                secretValues.add(new BatchSecretValue(
                        secret.getArn(),
                        secret.getName(),
                        version.getSecretString(),
                        version.getSecretBinary(),
                        version.getVersionId(),
                        version.getVersionStages(),
                        version.getCreatedDate()
                ));
            } catch (AwsException e) {
                errors.add(new BatchGetSecretValueError(secretId, e.getErrorCode(), e.getMessage()));
            }
        }

        return new BatchGetSecretValueResult(secretValues, errors);
    }

    public Secret updateSecretVersionStage(String secretId, String moveToVersionId, String removeFromVersionId, String versionStage, String region) {

        if (secretId == null || secretId.isEmpty() || secretId.length() > 2048) {
            throw new AwsException("InvalidParameterException", "Parameter validation failed. Invalid SecretId.", 400);
        } else if (versionStage == null || versionStage.isEmpty() || versionStage.length() > 256) {
            throw new AwsException("InvalidParameterException", "Parameter validation failed. Invalid VersionStage.", 400);
        } else if (moveToVersionId != null && (moveToVersionId.length() < 32 || moveToVersionId.length() > 64)) {
            throw new AwsException("InvalidParameterException", "Parameter validation failed. Invalid MoveToVersionId.", 400);
        } else if (removeFromVersionId != null && (removeFromVersionId.length() < 32 || removeFromVersionId.length() > 64)) {
            throw new AwsException("InvalidParameterException", "Parameter validation failed. Invalid RemoveFromVersionId.", 400);
        }

        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);

        synchronized (lockFor(secret.getArn())) {
            SecretVersion versionByStage = findVersionByStage(secret, versionStage);
            String currentVersionId = versionByStage != null
                    ? versionByStage.getVersionId() : null;

            if (currentVersionId != null) {

                // If the label is attached and you either do not specify
                // this parameter, or the version ID does not match, then the
                // operation fails.
                if (removeFromVersionId == null) {
                    throw new AwsException("InvalidParameterException",
                            ("The parameter RemoveFromVersionId can't be empty. Staging label %s is currently attached to "
                                + "version %s, so you must explicitly reference that version in RemoveFromVersionId.")
                            .formatted(versionStage, currentVersionId), 400);
                } else if (!Objects.equals(currentVersionId, removeFromVersionId)) {
                    throw new AwsException("InvalidParameterException",
                            ("When you move staging label %s, if you specify RemoveFromVersionId, it must be set to the "
                                + "version that currently has the staging label %s.")
                            .formatted(versionStage, currentVersionId), 400);
                }
            }

            // Validate the destination before any staging label is changed.
            if (moveToVersionId != null && !secret.getVersions().containsKey(moveToVersionId)) {
                throw new AwsException("ResourceNotFoundException",
                        "Secrets Manager can't find the specified secret value for VersionId: %s.".formatted(moveToVersionId),
                        400);
            }

            if (currentVersionId != null) {
                List<String> mutableStages = new ArrayList<>(secret.getVersions()
                        .get(removeFromVersionId).getVersionStages());
                mutableStages.remove(versionStage);

                if (AWSCURRENT.equals(versionStage)) {
                    mutableStages.add(AWSPREVIOUS);

                    // remove AWSPREVIOUS tag from the previous SecretVersion
                    SecretVersion previous = findVersionByStage(secret, AWSPREVIOUS);
                    if (previous != null) {
                        List<String> mutablePrevStages =
                                new ArrayList<>(previous.getVersionStages());
                        mutablePrevStages.remove(AWSPREVIOUS);
                        previous.setVersionStages(mutablePrevStages);
                    }

                    // we will set currentVersionId further down
                }
                secret.getVersions().get(removeFromVersionId).setVersionStages(mutableStages);
            }

            if (moveToVersionId != null) {
                // we are adding versionStage to this ID
                List<String> mutableStages = new ArrayList<>(secret.getVersions().get(moveToVersionId).getVersionStages());
                mutableStages.add(versionStage);
                secret.getVersions().get(moveToVersionId).setVersionStages(mutableStages);
            
                if (AWSCURRENT.equals(versionStage)) {
                    secret.setCurrentVersionId(moveToVersionId);
                }
            }

            persist(secret, region);

            return secret;
        }
    }

    public record BatchSecretValue(
            String arn,
            String name,
            String secretString,
            String secretBinary,
            String versionId,
            List<String> versionStages,
            Instant createdDate
    ) {
    }

    public record BatchGetSecretValueError(
            String secretId,
            String errorCode,
            String message
    ) {
    }

    public record BatchGetSecretValueResult(
        List<BatchSecretValue> values,
        List<BatchGetSecretValueError> errors
    ) {
        public static BatchGetSecretValueResult empty() {
            return new BatchGetSecretValueResult(Collections.emptyList(), Collections.emptyList());
        }
    }

    /**
     * A secret found by {@link #resolveSecret} with {@code deletedDate} set is on the
     * recovery-window path (still in {@code store}, still restorable) - {@link
     * #deleteSecret} force-deletes by removing the entry from {@code store} outright, so a
     * fully, permanently gone secret never reaches this check; {@code resolveSecret} throws
     * ResourceNotFoundException for that case on its own. Real AWS's error for the
     * recoverable case is InvalidRequestException, matching what {@code batchGetSecretValue}
     * already does correctly - the other call sites threw ResourceNotFoundException instead.
     */
    /**
     * AWS accepts ASCII letters, numbers and {@code /_+=.@-} in a secret name, up to 512 chars.
     *
     * <p>Enforced at the wire layer rather than here on purpose. The service API is also floci's
     * internal one: RDS creates {@code rds!db-...} secrets, whose {@code !} the public constraint
     * forbids, and the ARN resolver deliberately supports names containing colons for secrets
     * persisted by earlier versions. Validating here would make those unrepresentable.
     */
    public static void validateSecretName(String name) {
        if (name == null || name.isEmpty() || name.length() > 512) {
            throw new AwsException("InvalidParameterException",
                    "Invalid name. Must be a minimum of 1 and a maximum of 512 characters.", 400);
        }
        if (!SECRET_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("InvalidParameterException",
                    "Invalid name. Must be a valid name containing alphanumeric characters, "
                            + "or any of the following: -/_+=.@", 400);
        }
    }

    /**
     * Checks that a caller-supplied KMS key exists and can actually encrypt.
     *
     * <p>Floci stores secret values in the clear - encrypting them with the emulator's own KMS
     * would protect nothing while making the store unreadable for debugging - so this validates
     * the key rather than using it. That covers the behaviour a caller can observe: AWS rejects a
     * key that is missing, disabled, or on its way out, and code under test should see the same
     * rejection here.
     *
     * <p>The AWS-managed {@code aws/secretsmanager} key is exempt: AWS creates it on demand, so
     * looking it up would fail on an emulator where nobody has created it.
     */
    private void validateKmsKey(String kmsKeyId, String region) {
        if (kmsService == null || isAwsManagedKey(kmsKeyId)) {
            return;
        }

        KmsKey key;
        try {
            key = kmsService.describeKey(kmsKeyId, region);
        } catch (AwsException e) {
            throw new AwsException("InvalidParameterException",
                    "You can't access the KMS key " + kmsKeyId + " in this Region.", 400);
        }
        if (key != null && (!key.isEnabled() || KmsService.isPendingDeletion(key))) {
            throw new AwsException("EncryptionFailure",
                    "Secrets Manager can't encrypt the protected secret text using the provided KMS key. "
                            + "Check that the KMS key is available, enabled, and not in an invalid state.", 400);
        }
    }

    /** AWS: "Either SecretString or SecretBinary must have a value, but not both." */
    private static void throwIfBothSecretValues(String secretString, String secretBinary) {
        if (secretString != null && secretBinary != null) {
            throw new AwsException("InvalidParameterException",
                    "You can't specify both SecretString and SecretBinary in the same request.", 400);
        }
    }

    /**
     * A secret another AWS service owns is managed through that service, so the public API refuses
     * to change it.
     *
     * <p>Applied at the wire layer, not here, for the same reason as {@link #validateSecretName}:
     * this service API is also floci's internal one, and the owning service has to keep managing
     * its own secret. RDS re-encrypts its managed master user secret in place on ModifyDBCluster
     * by calling {@link #updateSecret}; enforcing this here would break that.
     */
    public static void throwIfServiceManaged(Secret secret) {
        if (secret.getOwningService() != null) {
            throw new AwsException("InvalidRequestException",
                    "The secret is managed by another service, and you must use that service to update it.", 400);
        }
    }

    private void throwIfPendingDeletion(Secret secret) {
        if (secret.getDeletedDate() != null) {
            throw new AwsException("InvalidRequestException",
                    SCHEDULED_DELETION_ERROR_MESSAGE, 400);
        }
    }

    Secret resolveSecret(String secretId, String region) {
        if (AwsArnUtils.looksLikeArn(secretId)) {
            // 1. Exact full-ARN match
            List<Secret> found = store.scan(key -> {
                Secret s = store.get(key).orElse(null);
                return s != null && secretId.equals(s.getArn());
            });
            if (!found.isEmpty()) {
                return found.getFirst();
            }

            // 2. Partial-ARN fallback: extract region + name and do a name-based lookup.
            //    AWS supports ARNs without the trailing "-XXXXXX" random suffix.
            //    ARN format: arn:<partition>:secretsmanager:<region>:<account>:secret:<name>
            //    Parsed rather than matched against a literal prefix, because the ARN carries the
            //    region's own partition and a pinned "arn:aws:" refused a GovCloud or China
            //    secret its own ARN.
            AwsArnUtils.Arn parsedArn = parseOrNull(secretId);
            String nameFromArn = secretNameOrNull(parsedArn);
            if (nameFromArn != null) {
                Secret byName = store.get(regionKey(parsedArn.region(), nameFromArn)).orElse(null);
                if (byName != null) {
                    return byName;
                }
            }

            // 3. The scans above resolve the account from the in-flight request, so a background
            //    worker looking up a full ARN would miss a secret that is not in the default
            //    account. The ARN names its own account, so address that one directly.
            if (parsedArn != null) {
                Secret inOwningAccount = findByArnInAccount(secretId, parsedArn);
                if (inOwningAccount != null) {
                    return inOwningAccount;
                }
            }

            throw new AwsException("ResourceNotFoundException",
                    "Secrets Manager can't find the specified secret.", 400);
        }

        String storageKey = regionKey(region, secretId);
        return store.get(storageKey)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Secrets Manager can't find the specified secret.", 400));
    }

    private SecretVersion findVersionByStage(Secret secret, String stage) {
        if (secret.getVersions() == null) {
            return null;
        }
        for (SecretVersion v : secret.getVersions().values()) {
            if (v.getVersionStages() != null && v.getVersionStages().contains(stage)) {
                return v;
            }
        }
        return null;
    }

    private String buildSecretArn(String region, String name) {
        String suffix = randomSuffix();
        return regionResolver.buildArn("secretsmanager", region, "secret:" + name + "-" + suffix);
    }

    /** {@link AwsArnUtils#parse} result, or {@code null} when the value is not an ARN. */
    private static AwsArnUtils.Arn parseOrNull(String value) {
        try {
            return AwsArnUtils.parse(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The secret name a Secrets Manager secret ARN carries, taken off the parsed resource without a
     * second split because a name may itself contain colons, or {@code null} for any other ARN.
     */
    private static String secretNameOrNull(AwsArnUtils.Arn arn) {
        String secretResourcePrefix = "secret:";
        if (arn == null || !"secretsmanager".equals(arn.service())
                || !arn.resource().startsWith(secretResourcePrefix)) {
            return null;
        }
        return arn.resource().substring(secretResourcePrefix.length());
    }

    private static String regionKey(String region, String name) {
        return region + "::" + name;
    }

    private static String randomSuffix() {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        StringBuilder sb = new StringBuilder(RANDOM_SUFFIX_LENGTH);
        for (int i = 0; i < RANDOM_SUFFIX_LENGTH; i++) {
            sb.append(ALPHABET.charAt(rng.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Secret secret : store.scan(k -> true)) {
            String arn = secret.getArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            Map<String, String> tags = new LinkedHashMap<>();
            if (secret.getTags() != null) {
                for (Secret.Tag tag : secret.getTags()) {
                    tags.put(tag.key(), tag.value() != null ? tag.value() : "");
                }
            }
            resources.add(new ExplorerResource(
                    arn, "secretsmanager:secret", "secretsmanager",
                    parsed.region(), parsed.accountId(),
                    secret.getCreatedDate() != null ? secret.getCreatedDate() : Instant.now(),
                    tags));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("secretsmanager:secret", "secretsmanager", true));
    }
}

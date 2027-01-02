package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.ElapsedConditionKeys;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ParameterWindows;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.keytype.KmsKeyType;
import io.floci.aws.services.kms.keytype.KmsKeyTypes;
import io.floci.aws.services.kms.model.KmsAlias;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsImportParameters;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeyLastUse;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.kms.model.KmsKeyUsage;
import io.floci.aws.services.kms.model.KmsMessageType;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static io.floci.aws.services.kms.model.KmsMessageType.RAW;

@ApplicationScoped
public class KmsService implements ResourceProvider {

    private static final Logger LOG = Logger.getLogger(KmsService.class);

    private static final String AWS_KMS_ORIGIN = "AWS_KMS";
    private static final String AWS_KEY_MANAGER = "AWS";
    private static final String EXTERNAL_ORIGIN = "EXTERNAL";
    private static final String PENDING_IMPORT = "PendingImport";
    private static final String PENDING_DELETION = "PendingDeletion";
    private static final String PENDING_REPLICA_DELETION = "PendingReplicaDeletion";
    private static final String MULTI_REGION_PRIMARY = "PRIMARY";
    private static final String MULTI_REGION_REPLICA = "REPLICA";
    private static final String KEY_MATERIAL_EXPIRES = "KEY_MATERIAL_EXPIRES";
    private static final String KEY_MATERIAL_DOES_NOT_EXPIRE = "KEY_MATERIAL_DOES_NOT_EXPIRE";
    private static final Duration IMPORT_PARAMETERS_VALIDITY = Duration.ofHours(24);
    private static final Duration MAX_KEY_MATERIAL_VALIDITY = Duration.ofDays(365);
    private static final int IMPORT_TOKEN_BYTES = 32;

    private final StorageBackend<String, KmsKey> keyStore;
    private final StorageBackend<String, KmsAlias> aliasStore;
    private final StorageBackend<String, KmsGrant> grantStore;
    // Each key's last use, by the key's storage key; every tracked cryptographic operation writes one.
    private final StorageBackend<String, KmsKeyLastUse> usageStore;
    private final RegionResolver regionResolver;
    private final SecureRandom secureRandom;
    private final KmsKeyTypes keyTypes;
    private final Predicate<String> principalExists;
    /** Keeps the principals a key policy names by unique id; none outside a running emulator. */
    private final IamService iamService;
    // Guards the check-generate-put sequence in ensureBackingKeyMaterial so two concurrent
    // first uses of the same legacy key cannot each mint a different backing key.
    // Hold from resolving a stored key through publishing its changes. Rotation publishes a
    // copy, so a writer holding an older live storage value must never put that value back.
    // Replica registration uses the same lock so rotation cannot miss a new replica.
    private final StripedLocks backingKeyMaterialLocks = new StripedLocks(256);
    // Guards the scan-and-mint sequence in ensureAwsManagedKeys so two concurrent first reads of
    // a region's alias namespace cannot each mint a key for the same alias/aws/* name.
    private final Object awsManagedKeyLock = new Object();
    // Guards each alias write from reading the alias through storing it, so an UpdateAlias or DeleteAlias finds the
    // alias where its check found it when it writes, and CreateAlias finds no alias of the name.
    private final Object aliasWriteLock = new Object();

    @Inject
    public KmsService(StorageFactory storageFactory, RegionResolver regionResolver, IamService iamService) {
        this(storageFactory.create("kms", "kms-keys.json",
                        new TypeReference<>() {}),
                storageFactory.create("kms", "kms-aliases.json",
                        new TypeReference<>() {}),
                storageFactory.create("kms", "kms-grants.json",
                        new TypeReference<>() {}),
                usageStore(storageFactory),
                regionResolver, new SecureRandom(),
                arn -> iamService.matchHeldPrincipalArn(arn) == IamService.PrincipalArnMatch.EXACT, iamService);
    }

    public KmsService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory.create("kms", "kms-keys.json", new TypeReference<>() {}),
                storageFactory.create("kms", "kms-aliases.json", new TypeReference<>() {}),
                storageFactory.create("kms", "kms-grants.json", new TypeReference<>() {}),
                usageStore(storageFactory), regionResolver, new SecureRandom(), arn -> false);
    }

    KmsService(StorageBackend<String, KmsKey> keyStore,
               StorageBackend<String, KmsAlias> aliasStore,
               StorageBackend<String, KmsGrant> grantStore,
               StorageBackend<String, KmsKeyLastUse> usageStore,
               RegionResolver regionResolver) {
        this(keyStore, aliasStore, grantStore, usageStore, regionResolver, new SecureRandom());
    }

    KmsService(StorageBackend<String, KmsKey> keyStore,
               StorageBackend<String, KmsAlias> aliasStore,
               StorageBackend<String, KmsGrant> grantStore,
               StorageBackend<String, KmsKeyLastUse> usageStore,
               RegionResolver regionResolver,
               SecureRandom secureRandom) {
        this(keyStore, aliasStore, grantStore, usageStore, regionResolver, secureRandom, arn -> false);
    }

    KmsService(StorageBackend<String, KmsKey> keyStore,
               StorageBackend<String, KmsAlias> aliasStore,
               StorageBackend<String, KmsGrant> grantStore,
               StorageBackend<String, KmsKeyLastUse> usageStore,
               RegionResolver regionResolver, SecureRandom secureRandom, Predicate<String> principalExists) {
        this(keyStore, aliasStore, grantStore, usageStore, regionResolver, secureRandom, principalExists, null);
    }

    private KmsService(StorageBackend<String, KmsKey> keyStore,
                       StorageBackend<String, KmsAlias> aliasStore,
                       StorageBackend<String, KmsGrant> grantStore,
                       StorageBackend<String, KmsKeyLastUse> usageStore,
                       RegionResolver regionResolver, SecureRandom secureRandom, Predicate<String> principalExists,
                       IamService iamService) {
        this.iamService = iamService;
        this.keyStore = keyStore;
        this.aliasStore = aliasStore;
        this.grantStore = grantStore;
        this.usageStore = usageStore;
        this.regionResolver = regionResolver;
        this.secureRandom = secureRandom;
        this.keyTypes = new KmsKeyTypes(secureRandom);
        this.principalExists = principalExists;
    }

    /**
     * Each key's last use. Every tracked cryptographic operation writes one, so under persistent mode the store is
     * journaled.
     */
    private static StorageBackend<String, KmsKeyLastUse> usageStore(StorageFactory storageFactory) {
        return storageFactory.create("kms", "kms-key-usage.json", new TypeReference<>() {}, WriteProfile.APPEND_HEAVY);
    }

    public byte[] generateRandom(int numberOfBytes) {
        KmsRequestShapes.Range range = KmsRequestShapes.range("GenerateRandom", "NumberOfBytes");
        if (numberOfBytes < range.min()) {
            throw SmithyValidationErrors.validationException("Value '" + numberOfBytes
                    + "' at 'numberOfBytes' failed to satisfy constraint: Member must have value greater than or "
                    + "equal to " + range.min());
        }
        if (range.max() < numberOfBytes) {
            throw SmithyValidationErrors.validationException("Value '" + numberOfBytes
                    + "' at 'numberOfBytes' failed to satisfy constraint: Member must have value less than or equal to "
                    + range.max());
        }
        byte[] bytes = new byte[numberOfBytes];
        secureRandom.nextBytes(bytes);
        return bytes;
    }

    private String buildDefaultKeyPolicy() {
        return buildDefaultKeyPolicy(regionResolver.getAccountId());
    }

    private String buildDefaultKeyPolicy(String account) {
        return KmsRequestShapes.defaultKeyPolicy(regionResolver.getPartition(), account);
    }

    public KmsKey createKey(String description, String region) {
        return createKey(description, "ENCRYPT_DECRYPT", "SYMMETRIC_DEFAULT", null, Map.of(), region);
    }

    public KmsKey createKey(String description, String policy, Map<String, String> tags, String region) {
        return createKey(description, "ENCRYPT_DECRYPT", "SYMMETRIC_DEFAULT", policy, tags, region);
    }

    public KmsKey createKey(String description, String keyUsage, String keySpec, String policy, Map<String, String> tags, String region) {
        return createKey(description, keyUsage, keySpec, policy, tags, null, region);
    }

    public KmsKey createKey(String description, String keyUsage, String keySpec, String policy,
                            Map<String, String> tags, String origin, String region) {
        return createKey(description, keyUsage, keySpec, policy, tags, origin, false, region);
    }

    public KmsKey createKey(String description, String keyUsage, String keySpec, String policy,
                            Map<String, String> tags, String origin, boolean multiRegion, String region) {
        KmsPolicyPrincipals.requireExisting(policy, principalExists);
        String keyId = resolveKeyId(tags, multiRegion);
        if (keyStore.get(region + "::" + keyId).isPresent()) {
            throw new AwsException("AlreadyExistsException", "Key already exists", 400);
        }
        String arn = regionResolver.buildArn("kms", region, "key/" + keyId);

        KmsKeyUsage effectiveUsage = Optional.ofNullable(keyUsage)
                .map(KmsKeyUsage::fromString)
                .orElse(KmsKeyUsage.ENCRYPT_DECRYPT);
        KmsKeySpec effectiveSpec = Optional.ofNullable(keySpec)
                .map(KmsKeySpec::fromString)
                .orElse(KmsKeySpec.SYMMETRIC_DEFAULT);
        validateKeyUsageForSpec(effectiveUsage, effectiveSpec);

        KmsKey key = new KmsKey();
        key.setTrackingStartDate(key.getCreationDate());
        key.setKeyId(keyId);
        key.setArn(arn);
        key.setDescription(description == null ? "" : description);
        key.setKeyUsage(effectiveUsage);
        key.setKeySpec(effectiveSpec);
        setPolicy(key, policy != null ? policy : buildDefaultKeyPolicy());
        key.getTags().putAll(ReservedTags.stripReservedTags(tags));
        key.setOrigin(resolveOrigin(origin, effectiveSpec));
        key.setMultiRegion(multiRegion);
        if (multiRegion) {
            key.setMultiRegionKeyType(MULTI_REGION_PRIMARY);
            key.setMultiRegionPrimaryRegion(region);
        }

        if (EXTERNAL_ORIGIN.equals(key.getOrigin())) {
            key.setKeyState(PENDING_IMPORT);
            key.setEnabled(false);
        } else {
            generateKeyMaterial(key, region);
        }

        keyStore.put(region + "::" + keyId, key);
        LOG.infov("Created KMS key: {0} ({1}/{2}, origin {3}) in {4}",
                keyId, key.getKeyUsage(), key.getKeySpec(), key.getOrigin(), region);
        return key;
    }

    private String resolveKeyId(Map<String, String> tags, boolean multiRegion) {
        String overrideId = ReservedTags.extractOverrideKeyId(tags);
        if (overrideId == null) {
            String generatedId = UUID.randomUUID().toString();
            return multiRegion ? "mrk-" + generatedId.replace("-", "") : generatedId;
        }

        String normalized = overrideId.trim();
        if (normalized.isEmpty()) {
            throw new AwsException("TagException", "Override resource ID must not be blank.", 400);
        }
        if (normalized.length() > 256) {
            throw new AwsException("TagException", "Override resource ID must be 256 characters or fewer.", 400);
        }
        if (multiRegion && !normalized.startsWith("mrk-")) {
            throw new AwsException("TagException", "Multi-Region key IDs must start with 'mrk-'.", 400);
        }
        return normalized;
    }

    private void generateKeyMaterial(KmsKey key, String region) {
        try {
            keyTypes.of(key.getKeySpec()).generateKeyMaterial(key, region);
        } catch (GeneralSecurityException e) {
            throw new AwsException("InternalFailure", "Failed to generate key material: " + e.getMessage(), 500);
        }
    }

    /**
     * Self-healing for keys persisted before the AES-GCM envelope existed: their JSON has no
     * {@code backingKeys}/{@code currentBackingKeyId}, so the field defaults to an empty map on
     * load (existing {@code @JsonIgnoreProperties(ignoreUnknown = true)} already tolerates the
     * missing field). Material is generated lazily on first use and persisted immediately,
     * mirroring how {@link #expireImportedKeyMaterialIfDue} self-heals imported-key state.
     *
     * <p>The caller resolves the stored key and runs healing under the same lock used by
     * rotation and metadata writers. Re-reading before generating legacy material preserves
     * the current stored instance, so concurrent first uses cannot publish different backing
     * keys and invalidate each other's ciphertext.
     *
     * @return the key instance to use for this call: either {@code key} unchanged, or the
     *     re-read, healed instance that was just persisted.
     */
    private KmsKey ensureBackingKeyMaterial(KmsKey key, String region) {
        if (KmsKeySpec.SYMMETRIC_DEFAULT != key.getKeySpec() || KmsKeyUsage.ENCRYPT_DECRYPT != key.getKeyUsage()) {
            return key;
        }
        if (EXTERNAL_ORIGIN.equals(key.getOrigin())) {
            if (!hasBackingKeyMaterialSafely(key) && key.getPrivateKeyEncoded() != null) {
                synchronized (backingKeyMaterialLocks.lockFor(key.getKeyId())) {
                    if (!hasBackingKeyMaterial(key)) {
                        byte[] material = decodeBackingMaterial(key.getPrivateKeyEncoded());
                        String materialId = key.getKeyMaterialId() == null
                                ? keyMaterialId(key.getKeyId(), material) : key.getKeyMaterialId();
                        installImportedBackingKey(key, materialId, material);
                        keyStore.put(region + "::" + key.getKeyId(), key);
                    }
                }
            }
            return key;
        }
        if (hasBackingKeyMaterialSafely(key)) {
            return key;
        }
        synchronized (backingKeyMaterialLocks.lockFor(key.getKeyId())) {
            KmsKey current = keyStore.get(region + "::" + key.getKeyId()).orElse(key);
            if (hasBackingKeyMaterial(current)) {
                return current;
            }
            keyTypes.symmetric().addBackingKey(current);
            keyStore.put(region + "::" + current.getKeyId(), current);
            LOG.infov("Generated backing key material for legacy KMS key: {0} in {1}", current.getKeyId(), region);
            return current;
        }
    }

    private static boolean hasBackingKeyMaterial(KmsKey key) {
        return key.getCurrentBackingKeyId() != null && key.getBackingKeys() != null
                && key.getBackingKeys().containsKey(key.getCurrentBackingKeyId());
    }

    private boolean hasBackingKeyMaterialSafely(KmsKey key) {
        synchronized (backingKeyMaterialLocks.lockFor(key.getKeyId())) {
            return hasBackingKeyMaterial(key);
        }
    }

    public KmsKey getPublicKey(String keyId, String region) {
        KmsKey key = resolveKey(keyId, region);
        requireNotPendingDeletion(key);
        requireImportedKeyMaterial(key);
        KmsKeySpec spec = key.getKeySpec();
        if (KmsKeySpec.SYMMETRIC_DEFAULT == spec || isHmac(spec)) {
            throw new AwsException("UnsupportedOperationException", null, 400);
        }
        return key;
    }

    private static boolean isHmac(KmsKeySpec spec) {
        return spec != null && spec.getKeyType() == KmsKeySpec.KeyType.HMAC;
    }

    // AWS UpdateAlias only requires the current and new key to be "the same type (both
    // symmetric or both asymmetric or both HMAC)" - not an exact KeySpec match, so e.g.
    // RSA_2048 and ECC_NIST_P256 are compatible, but SYMMETRIC_DEFAULT and RSA_2048 are not.
    private static boolean sameKeyFamily(KmsKeySpec a, KmsKeySpec b) {
        return isHmac(a) == isHmac(b) && (a == KmsKeySpec.SYMMETRIC_DEFAULT) == (b == KmsKeySpec.SYMMETRIC_DEFAULT);
    }

    private static void validateKeyUsageForSpec(KmsKeyUsage keyUsage, KmsKeySpec spec) {
        if (!spec.allowedKeyUsages().contains(keyUsage)) {
            throw new AwsException("ValidationException",
                    "KeyUsage " + keyUsage + " is not compatible with KeySpec " + spec + ".", 400);
        }
    }

    public KmsKey describeKey(String keyId, String region) {
        return resolveKey(keyId, region);
    }

    public KmsKey replicateKey(String keyId, String description, String policy,
                               Map<String, String> tags, String replicaRegion, String primaryRegion) {
        KmsPolicyPrincipals.requireExisting(policy, principalExists);
        if (replicaRegion == null || replicaRegion.isBlank()) {
            throw new AwsException("ValidationException", "ReplicaRegion is required.", 400);
        }
        String storedKeyId = resolveStoredKeyId(keyId, primaryRegion);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey primary = resolveKey(keyId, storedKeyId, primaryRegion);
            if (!primary.isMultiRegion() || !MULTI_REGION_PRIMARY.equals(primary.getMultiRegionKeyType())) {
                throw notMultiRegion(primary, "primary");
            }
            requireEnabledWithMaterial(primary);
            if (!AwsRegions.partitionFor(primaryRegion).equals(AwsRegions.partitionFor(replicaRegion))) {
                throw new AwsException("UnsupportedOperationException",
                        "The replica region must be in the same AWS partition as the primary key.", 400);
            }

            String storageKey = replicaRegion + "::" + primary.getKeyId();
            if (keyStore.get(storageKey).isPresent()) {
                throw new AwsException("AlreadyExistsException",
                        "A replica for this multi-Region key already exists in " + replicaRegion + ".", 400);
            }

            KmsKey replica = new KmsKey();
            replica.setTrackingStartDate(replica.getCreationDate());
            replica.setKeyId(primary.getKeyId());
            replica.setArn(regionResolver.buildArn("kms", replicaRegion, "key/" + primary.getKeyId()));
            replica.setDescription(description == null ? "" : description);
            replica.setKeyUsage(primary.getKeyUsage());
            replica.setKeySpec(primary.getKeySpec());
            setPolicy(replica, policy == null ? buildDefaultKeyPolicy() : policy);
            replica.getTags().putAll(ReservedTags.stripReservedTags(tags));
            replica.setOrigin(primary.getOrigin());
            replica.setKeyRotationEnabled(primary.isKeyRotationEnabled());
            replica.setRotationPeriodInDays(primary.getRotationPeriodInDays());
            replica.setRotationEnabledDate(primary.getRotationEnabledDate());
            replica.setMultiRegion(true);
            replica.setMultiRegionKeyType(MULTI_REGION_REPLICA);
            replica.setMultiRegionPrimaryRegion(primaryRegion);
            replica.setKeyMaterialId(primary.getKeyMaterialId());
            if (EXTERNAL_ORIGIN.equals(primary.getOrigin())) {
                replica.setEnabled(false);
                replica.setKeyState(PENDING_IMPORT);
                replica.setBackingKeys(new HashMap<>());
            } else {
                replica.setEnabled(primary.isEnabled());
                replica.setKeyState(primary.getKeyState());
                replica.setPrivateKeyEncoded(primary.getPrivateKeyEncoded());
                replica.setPublicKeyEncoded(primary.getPublicKeyEncoded());
                replica.setBackingKeys(new HashMap<>(primary.getBackingKeys()));
                replica.setCurrentBackingKeyId(primary.getCurrentBackingKeyId());
                replica.setBackingKeyRotationDates(new HashMap<>(primary.getBackingKeyRotationDates()));
            }
            keyStore.put(storageKey, replica);

            LOG.infov("Replicated KMS key {0} from {1} to {2}", primary.getKeyId(), primaryRegion, replicaRegion);
            return replica;
        }
    }

    /**
     * Makes the replica in {@code newPrimaryRegion} the primary key, the primary one of its replicas, and every other
     * replica a replica of the new one, in one atomic write. The keys are never seen in AWS's transient Updating state.
     */
    public void updatePrimaryRegion(String keyId, String newPrimaryRegion, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey primary = resolveKey(keyId, storedKeyId, region);
            if (!MULTI_REGION_PRIMARY.equals(primary.getMultiRegionKeyType())) {
                throw notMultiRegion(primary, "primary");
            }
            requireEnabledWithMaterial(primary);
            KmsKey replica = resolveKey(storedKeyId, newPrimaryRegion);
            if (!MULTI_REGION_REPLICA.equals(replica.getMultiRegionKeyType())) {
                throw notMultiRegion(replica, "replica");
            }
            requireEnabledWithMaterial(replica);

            Map<String, KmsKey> updates = new LinkedHashMap<>();
            for (KmsKey related : listAllMultiRegionKeys(storedKeyId)) {
                KmsKey updated = new KmsKey(related);
                String relatedRegion = AwsArnUtils.parse(updated.getArn()).region();
                boolean becomesPrimary = newPrimaryRegion.equals(relatedRegion);
                updated.setMultiRegionKeyType(becomesPrimary ? MULTI_REGION_PRIMARY : MULTI_REGION_REPLICA);
                updated.setMultiRegionPrimaryRegion(newPrimaryRegion);
                if (becomesPrimary) {
                    updated.setOnDemandRotationCount(primary.getOnDemandRotationCount());
                }
                updates.put(relatedRegion + "::" + storedKeyId, updated);
            }
            keyStore.putAllAtomically(updates);
            LOG.infov("Moved the primary of KMS key {0} from {1} to {2}", storedKeyId, region, newPrimaryRegion);
        }
    }

    private static AwsException notMultiRegion(KmsKey key, String type) {
        return new AwsException("UnsupportedOperationException",
                key.getArn() + " is not a multi-Region " + type + " key.", 400);
    }

    private static void requireEnabledWithMaterial(KmsKey key) {
        requireNotPendingDeletion(key);
        requireImportedKeyMaterial(key);
        if (!key.isEnabled()) {
            throw new AwsException("DisabledException", key.getArn() + " is disabled.", 400);
        }
    }

    public List<KmsKey> listKeys(String region) {
        // Real AWS returns the AWS managed keys from ListKeys unconditionally. Without this, a
        // caller that filters on KeyManager (cloud-nuke reads ListKeys, then DescribeKey, then
        // skips anything that is not CUSTOMER) would see them or not depending on whether
        // something else had read the alias namespace earlier in the same process.
        ensureAwsManagedKeys(region);
        String prefix = region + "::";
        return keyStore.scan(k -> k.startsWith(prefix));
    }

    public List<KmsKey> listAllMultiRegionKeys(String keyId) {
        String suffix = "::" + keyId;
        return keyStore.scan(key -> key.endsWith(suffix)).stream()
                .filter(KmsKey::isMultiRegion)
                .toList();
    }

    /** GrantOperation enum from the KMS model (kms/2014-11-01/service-2.json). */
    private static final Set<String> GRANT_OPERATIONS = new LinkedHashSet<>(List.of(
            "Decrypt", "Encrypt", "GenerateDataKey", "GenerateDataKeyWithoutPlaintext",
            "ReEncryptFrom", "ReEncryptTo", "Sign", "Verify", "GetPublicKey", "CreateGrant",
            "RetireGrant", "DescribeKey", "GenerateDataKeyPair", "GenerateDataKeyPairWithoutPlaintext",
            "GenerateMac", "VerifyMac", "DeriveSharedSecret", "Encapsulate", "Decapsulate"));

    /** GrantNameType pattern/length from the KMS model (kms/2014-11-01/service-2.json). */
    private static final Pattern GRANT_NAME_PATTERN =
            Pattern.compile("^[a-zA-Z0-9:/_-]+$");

    /**
     * GrantConstraintSourceArnType pattern from the KMS model (kms/2014-11-01/service-2.json),
     * quoted verbatim in AWS's validation message; it already accepts every partition.
     */
    private static final Pattern GRANT_CONSTRAINT_SOURCE_ARN_PATTERN =
            Pattern.compile("^arn:aws[a-z0-9-]*:[a-z0-9-]+:[a-z0-9-]*:[0-9]{12}:.+$"); // partition-literal: model pattern quoted in AWS's message

    private static final Set<String> GRANT_CONSTRAINT_MEMBERS =
            Set.of("EncryptionContextSubset", "EncryptionContextEquals", "SourceArn");

    /** Validates a CreateGrant Constraints map against the modeled GrantConstraints shape. */
    private void validateGrantConstraints(Map<String, Object> constraints) {
        if (constraints == null) {
            return;
        }
        for (String member : constraints.keySet()) {
            if (!GRANT_CONSTRAINT_MEMBERS.contains(member)) {
                throw SmithyValidationErrors.validationException(
                        "Unknown parameter in 'constraints': \"" + member
                                + "\", must be one of: " + String.join(", ", GRANT_CONSTRAINT_MEMBERS));
            }
        }
        for (String encryptionContextMember : List.of("EncryptionContextSubset", "EncryptionContextEquals")) {
            Object value = constraints.get(encryptionContextMember);
            if (value == null) {
                continue;
            }
            if (!(value instanceof Map<?, ?> map)) {
                throw SmithyValidationErrors.validationException(
                        "Value at 'constraints." + encryptionContextMember
                                + "' failed to satisfy constraint: Member must be a map of string to string");
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof String)) {
                    throw SmithyValidationErrors.validationException(
                            "Value at 'constraints." + encryptionContextMember
                                    + "' failed to satisfy constraint: Member must be a map of string to string");
                }
            }
        }
        Object sourceArn = constraints.get("SourceArn");
        if (sourceArn != null) {
            if (!(sourceArn instanceof String sourceArnValue)
                    || sourceArnValue.length() < 20 || sourceArnValue.length() > 512
                    || !GRANT_CONSTRAINT_SOURCE_ARN_PATTERN.matcher(sourceArnValue).matches()) {
                throw SmithyValidationErrors.validationException(
                        "Value at 'constraints.sourceArn' failed to satisfy "
                                + "constraint: Member must satisfy regular expression pattern: "
                                + "^arn:aws[a-z0-9-]*:[a-z0-9-]+:[a-z0-9-]*:[0-9]{12}:.+$"); // partition-literal: model pattern quoted in AWS's message
            }
        }
    }

    public KmsGrant createGrant(String keyId, String granteePrincipal, List<String> operations, String region) {
        return createGrant(keyId, granteePrincipal, operations, null, null, null, region);
    }

    public KmsGrant createGrant(String keyId, String granteePrincipal, List<String> operations,
                                String retiringPrincipal, String region) {
        return createGrant(keyId, granteePrincipal, operations, retiringPrincipal, null, null, region);
    }

    public KmsGrant createGrant(String keyId, String granteePrincipal, List<String> operations,
                                String retiringPrincipal, String name, Map<String, Object> constraints,
                                String region) {
        return createGrant(keyId, granteePrincipal, operations, retiringPrincipal, name, constraints, region, false);
    }

    /**
     * As above; with {@code dryRun} the request passes every check the grant's creation makes, and is
     * then answered with DryRunOperationException, no grant created.
     */
    public KmsGrant createGrant(String keyId, String granteePrincipal, List<String> operations,
                                String retiringPrincipal, String name, Map<String, Object> constraints,
                                String region, boolean dryRun) {
        if (keyId == null || keyId.isBlank()) {
            throw new AwsException("ValidationException", "KeyId is required", 400);
        }
        if (granteePrincipal == null || granteePrincipal.isBlank()) {
            throw new AwsException("ValidationException", "GranteePrincipal is required", 400);
        }
        if (operations == null || operations.isEmpty()) {
            throw new AwsException("ValidationException", "Operations is required", 400);
        }
        for (String operation : operations) {
            if (!GRANT_OPERATIONS.contains(operation)) {
                throw SmithyValidationErrors.validationException(
                        "Value '" + operation + "' at 'operations' failed to satisfy "
                                + "constraint: Member must satisfy enum value set: ["
                                + String.join(", ", GRANT_OPERATIONS) + "]");
            }
        }
        if (name != null) {
            if (name.isEmpty()) {
                throw SmithyValidationErrors.validationException(
                        "Value '" + name + "' at 'name' failed to satisfy "
                                + "constraint: Member must have length greater than or equal to 1");
            }
            if (name.length() > 256) {
                throw SmithyValidationErrors.validationException(
                        "Value '" + name + "' at 'name' failed to satisfy "
                                + "constraint: Member must have length less than or equal to 256");
            }
            if (!GRANT_NAME_PATTERN.matcher(name).matches()) {
                throw SmithyValidationErrors.validationException(
                        "Value '" + name + "' at 'name' failed to satisfy "
                                + "constraint: Member must satisfy regular expression pattern: "
                                + "^[a-zA-Z0-9:/_-]+$");
            }
        }
        validateGrantConstraints(constraints);

        KmsKey key = resolveKey(keyId, region);
        // An AWS managed key's policy allows kms:CreateGrant only through the service that owns
        // it (a kms:ViaService condition), never to the account directly.
        requireCustomerManaged(key);
        requireNotPendingDeletion(key);
        if (dryRun) {
            throw dryRunOperation();
        }
        String grantId = UUID.randomUUID().toString();
        byte[] tokenBytes = new byte[32];
        secureRandom.nextBytes(tokenBytes);

        KmsGrant grant = new KmsGrant();
        grant.setGrantId(grantId);
        grant.setGrantToken(Base64Url.encode(tokenBytes));
        grant.setName(name);
        grant.setKeyId(key.getKeyId());
        grant.setKeyArn(key.getArn());
        grant.setGranteePrincipal(granteePrincipal);
        grant.setRetiringPrincipal(retiringPrincipal);
        grant.setOperations(new ArrayList<>(operations));
        grant.setConstraints(constraints == null ? null : new HashMap<>(constraints));

        grantStore.put(region + "::" + grantId, grant);
        LOG.infov("Created KMS grant: {0} for key {1} in {2}", grantId, key.getKeyId(), region);
        return grant;
    }

    /**
     * What KMS answers a dry run with once the request has passed every check the call makes:
     * DryRunOperationException, with the message KMS answers it with, HTTP 400 as every KMS
     * client error is; nothing changed and no result returned.
     */
    static AwsException dryRunOperation() {
        return new AwsException("DryRunOperationException",
                "The request would have succeeded, but the DryRun option is set.", 400);
    }

    private static final int DEFAULT_GRANT_LIMIT = 50;
    private static final int MAX_GRANT_LIMIT = 100;

    public Map<String, Object> listGrants(String keyId, String region, String marker, Integer limit,
                                           String grantIdFilter, String granteePrincipalFilter) {
        // Validate filter mutual exclusivity
        if (grantIdFilter != null && (grantIdFilter.length() > 128)) {
            throw new AwsException("ValidationException", "GrantId exceeds maximum length of 128", 400);
        }

        KmsKey key = resolveKey(keyId, region);
        String prefix = region + "::";

        // Collect and sort grants deterministically by grantId
        List<KmsGrant> sortedGrants = grantStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(grant -> key.getKeyId().equals(grant.getKeyId()))
                .filter(grant -> grantIdFilter == null || grantIdFilter.isBlank()
                        || grantIdFilter.equals(grant.getGrantId()))
                .filter(grant -> granteePrincipalFilter == null || granteePrincipalFilter.isBlank()
                        || granteePrincipalFilter.equals(grant.getGranteePrincipal()))
                .sorted(Comparator.comparing(KmsGrant::getGrantId))
                .toList();

        return paginateGrants(sortedGrants, marker, limit);
    }

    public Map<String, Object> listRetirableGrants(String retiringPrincipal, String region,
                                                    String marker, Integer limit) {
        if (retiringPrincipal == null || retiringPrincipal.isBlank()) {
            throw new AwsException("ValidationException", "RetiringPrincipal is required", 400);
        }

        String prefix = region + "::";

        List<KmsGrant> sortedGrants = grantStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(grant -> retiringPrincipal.equals(grant.getRetiringPrincipal()))
                .sorted(Comparator.comparing(KmsGrant::getGrantId))
                .toList();

        return paginateGrants(sortedGrants, marker, limit);
    }

    public void revokeGrant(String keyId, String grantId, String region) {
        revokeGrant(keyId, grantId, region, false);
    }

    /**
     * As above; with {@code dryRun} the key must exist, and the request is then answered with
     * DryRunOperationException before the grant is looked up, as AWS answers a dry run naming a grant id
     * that doesn't exist or that is another key's (measured); no grant is revoked.
     */
    public void revokeGrant(String keyId, String grantId, String region, boolean dryRun) {
        if (keyId == null || keyId.isBlank()) {
            throw new AwsException("ValidationException", "KeyId is required", 400);
        }
        if (grantId == null || grantId.isBlank()) {
            throw new AwsException("ValidationException", "GrantId is required", 400);
        }

        // Resolve the key to validate it exists
        resolveKey(keyId, region);
        if (dryRun) {
            throw dryRunOperation();
        }

        String storageKey = region + "::" + grantId;
        if (grantStore.get(storageKey).isEmpty()) {
            throw new AwsException("NotFoundException", "Grant not found: " + grantId, 400);
        }

        grantStore.delete(storageKey);
        LOG.infov("Revoked KMS grant: {0} for key {1} in {2}", grantId, keyId, region);
    }

    public void retireGrant(String grantToken, String keyId, String grantId, String region) {
        retireGrant(grantToken, keyId, grantId, region, false);
    }

    /**
     * As above; with {@code dryRun} the grant must be found as the retirement finds it, and the request is
     * then answered with DryRunOperationException, the grant kept.
     */
    public void retireGrant(String grantToken, String keyId, String grantId, String region, boolean dryRun) {
        boolean hasToken = grantToken != null && !grantToken.isBlank();
        boolean hasKeyAndGrant = keyId != null && !keyId.isBlank() && grantId != null && !grantId.isBlank();

        if (!hasToken && !hasKeyAndGrant) {
            throw new AwsException("ValidationException",
                    "Either GrantToken or both KeyId and GrantId must be provided", 400);
        }

        // Token-based retirement: scan all grants in the region for matching token. A token no grant of the region
        // has, whether KMS never gave it or gave it for a grant already retired or revoked, is refused as
        // InvalidGrantTokenException with no message member, as AWS refuses a token it never gave, a dry run
        // included (measured).
        if (hasToken) {
            KmsGrant found = findGrantByToken(grantToken, region)
                    .orElseThrow(() -> new AwsException("InvalidGrantTokenException", null, 400));

            // Cross-verify GrantId if provided
            if (grantId != null && !grantId.isBlank() && !grantId.equals(found.getGrantId())) {
                throw new AwsException("NotFoundException", "Grant not found", 400);
            }

            // Cross-verify KeyId if provided
            if (keyId != null && !keyId.isBlank()) {
                KmsKey key = resolveKey(keyId, region);
                if (!key.getKeyId().equals(found.getKeyId())) {
                    throw new AwsException("NotFoundException",
                            "Grant not found for the given key", 400);
                }
            }
            if (dryRun) {
                throw dryRunOperation();
            }

            grantStore.delete(region + "::" + found.getGrantId());
            LOG.infov("Retired KMS grant: {0} by token in {1}", found.getGrantId(), region);
            return;
        }

        // KeyId + GrantId retirement (administrative, distinct from RevokeGrant surface)
        resolveKey(keyId, region);
        String storageKey = region + "::" + grantId;
        if (grantStore.get(storageKey).isEmpty()) {
            throw new AwsException("NotFoundException", "Grant not found: " + grantId, 400);
        }
        if (dryRun) {
            throw dryRunOperation();
        }
        grantStore.delete(storageKey);
        LOG.infov("Retired KMS grant: {0} for key {1} in {2}", grantId, keyId, region);
    }

    private Map<String, Object> paginateGrants(List<KmsGrant> sortedGrants, String marker, Integer limit) {
        int effectiveLimit = limit != null ? Math.clamp(limit, 1, MAX_GRANT_LIMIT) : DEFAULT_GRANT_LIMIT;

        int startIndex = 0;
        if (marker != null && !marker.isBlank()) {
            String decodedMarker;
            try {
                decodedMarker = new String(Base64.getDecoder().decode(marker), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new AwsException("InvalidMarkerException",
                        "The request was rejected because the marker is not valid.", 400);
            }
            String lastGrantId = decodedMarker;
            boolean found = false;
            for (int i = 0; i < sortedGrants.size(); i++) {
                if (sortedGrants.get(i).getGrantId().equals(lastGrantId)) {
                    startIndex = i + 1;
                    found = true;
                    break;
                }
            }
            if (!found) {
                throw new AwsException("InvalidMarkerException",
                        "The request was rejected because the marker that specifies where pagination should next begin is not valid.", 400);
            }
        }

        int endIndex = Math.min(startIndex + effectiveLimit, sortedGrants.size());
        List<KmsGrant> page = sortedGrants.subList(startIndex, endIndex);
        boolean truncated = endIndex < sortedGrants.size();

        Map<String, Object> result = new HashMap<>();
        result.put("Grants", page.stream().map(this::grantToMap).toList());
        result.put("Truncated", truncated);
        if (truncated && !page.isEmpty()) {
            String lastGrantId = page.getLast().getGrantId();
            String nextMarker = Base64.getEncoder().encodeToString(lastGrantId.getBytes(StandardCharsets.UTF_8));
            result.put("NextMarker", nextMarker);
        }
        return result;
    }

    public record Page<T>(List<T> items, String nextMarker) {
        public boolean truncated() {
            return nextMarker != null;
        }
    }

    // These actions document smaller page sizes than the model's shared LimitType allows.
    static final int MAX_LIST_ALIASES_LIMIT = 100;
    private static final int MAX_LIST_RESOURCE_TAGS_LIMIT = 50;

    /** The largest Limit the model's range gives {@code operation}. */
    private static int largestLimit(String operation) {
        return Math.toIntExact(KmsRequestShapes.range(operation, "Limit").max());
    }

    public Page<KmsKey> listKeys(String region, String marker, Integer limit) {
        return page(listKeys(region), KmsKey::getKeyId,
                "ListKeys\n" + regionResolver.getAccountId() + "\n" + region, marker, limit, largestLimit("ListKeys"));
    }

    public Page<KmsAlias> listAliases(String keyId, String region, String marker, Integer limit) {
        // Resolve the filter once: an alias given as KeyId could be repointed between two lookups,
        // leaving a page of one key's aliases with a marker signed for another.
        String filter = keyId == null || keyId.isBlank() ? null : resolveKey(keyId, region).getKeyId();
        return page(listAliases(filter, region), KmsAlias::getAliasName,
                "ListAliases\n" + regionResolver.getAccountId() + "\n" + region + "\n" + (filter == null ? "" : filter),
                marker, limit, MAX_LIST_ALIASES_LIMIT);
    }

    /** Signs each listing's Marker, so only a marker this service issued is accepted. */
    private final SignedMarkers listMarkers = new SignedMarkers();

    /**
     * Pages {@code items} sorted by id. Marker is a signed cursor naming the id of the last item
     * returned; the next page starts at the first id sorting after it, so deleting that item
     * between pages does not break the listing (as upstream IAM pagination does). The cursor also
     * carries {@code context} (action, account, region and filter), so a marker is only accepted by the
     * listing that issued it. Any other marker is InvalidMarkerException. Limit is clamped to
     * [1..max]; without a Limit the whole remainder is returned, so callers that never page see
     * every entry.
     */
    <T> Page<T> page(List<T> items, Function<T, String> id, String context,
                     String marker, Integer limit, int max) {
        String scope = context + "\n";
        List<T> sorted = items.stream().sorted(Comparator.comparing(id)).toList();
        int startIndex = 0;
        if (marker != null) {
            // A blank marker was not issued here, so it is refused rather than restarting the listing.
            String cursor = listMarkers.cursorOf(marker.trim());
            if (cursor == null || !cursor.startsWith(scope)) {
                throw new AwsException("InvalidMarkerException",
                        "The request was rejected because the marker that specifies where pagination should next begin is not valid.", 400);
            }
            String anchor = cursor.substring(scope.length());
            while (startIndex < sorted.size() && id.apply(sorted.get(startIndex)).compareTo(anchor) <= 0) {
                startIndex++;
            }
        }
        int endIndex = limit == null ? sorted.size()
                : Math.min(startIndex + Math.clamp(limit, 1, max), sorted.size());
        List<T> pageItems = sorted.subList(startIndex, endIndex);
        String nextMarker = endIndex < sorted.size() ? listMarkers.issue(scope + id.apply(pageItems.getLast())) : null;
        return new Page<>(pageItems, nextMarker);
    }

    private Map<String, Object> grantToMap(KmsGrant grant) {
        Map<String, Object> result = new HashMap<>();
        result.put("GrantId", grant.getGrantId());
        result.put("KeyId", grant.getKeyArn());
        result.put("GranteePrincipal", grant.getGranteePrincipal());
        result.put("Operations", grant.getOperations());
        result.put("CreationDate", grant.getCreationDate());
        if (grant.getName() != null) {
            result.put("Name", grant.getName());
        }
        if (grant.getConstraints() != null) {
            result.put("Constraints", grant.getConstraints());
        }
        if (grant.getRetiringPrincipal() != null) {
            result.put("RetiringPrincipal", grant.getRetiringPrincipal());
        }
        return result;
    }

    /**
     * The waiting period a ScheduleKeyDeletion uses for the {@code days} it asks for: in the range the model gives and
     * of the days the API reference says KMS takes within it, and the days it says KMS reads when the request gives
     * none (null). A period a CloudFormation stack declares is refused the same way.
     */
    public static int pendingWindowInDays(Integer days) {
        ParameterWindows.Window window = KmsRequestShapes.window("ScheduleKeyDeletion", "PendingWindowInDays");
        if (days == null) {
            return Math.toIntExact(window.defaultValue());
        }
        KmsRequestShapes.range("ScheduleKeyDeletion", "PendingWindowInDays").require("pendingWindowInDays", days);
        if (days < window.min() || window.max() < days) {
            throw new AwsException("ValidationException",
                    "PendingWindowInDays must be between " + window.min() + " and " + window.max(), 400);
        }
        return days;
    }

    public void scheduleKeyDeletion(String keyId, int pendingWindowInDays, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            requireNotPendingDeletion(key);
            if (hasReplicas(key)) {
                key.setKeyState(PENDING_REPLICA_DELETION);
                key.setPendingDeletionWindowInDays(pendingWindowInDays);
            } else {
                key.setKeyState(PENDING_DELETION);
                key.setDeletionDate(Instant.now().plusSeconds((long) pendingWindowInDays * 86400).getEpochSecond());
            }
            keyStore.put(region + "::" + key.getKeyId(), key);
        }
    }

    private boolean hasReplicas(KmsKey key) {
        return MULTI_REGION_PRIMARY.equals(key.getMultiRegionKeyType())
                && listAllMultiRegionKeys(key.getKeyId()).stream()
                        .anyMatch(related -> MULTI_REGION_REPLICA.equals(related.getMultiRegionKeyType()));
    }

    /**
     * Leaves the key disabled until EnableKey. One whose material was never imported, or was deleted or expired while
     * it sat pending deletion, returns to PendingImport.
     */
    public void cancelKeyDeletion(String keyId, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            if (!isPendingDeletion(key)) {
                throw new AwsException("KMSInvalidStateException", key.getArn() + " is not pending deletion.", 400);
            }
            key.setKeyState(lacksImportedKeyMaterial(key) ? PENDING_IMPORT : "Disabled");
            key.setEnabled(false);
            key.setDeletionDate(0);
            key.setPendingDeletionWindowInDays(null);
            keyStore.put(region + "::" + key.getKeyId(), key);
        }
    }

    private static boolean lacksImportedKeyMaterial(KmsKey key) {
        return EXTERNAL_ORIGIN.equals(key.getOrigin()) && key.getPrivateKeyEncoded() == null;
    }

    public Map<String, Object> getKeyPolicy(String keyId, String region) {
        return getKeyPolicy(keyId, KmsRequestShapes.policyNames("GetKeyPolicy").defaultName(), region);
    }

    /**
     * The key policy {@code policyName} names on the key. A key holds the one policy a request giving no name reads,
     * the default; Floci shares no key through RAM, so no key has the other policy the model names, and asking for it
     * is answered as the developer guide says GetKeyPolicy answers a key with no such policy.
     */
    public Map<String, Object> getKeyPolicy(String keyId, String policyName, String region) {
        KmsKey key = resolveKey(keyId, region);
        if (!KmsRequestShapes.policyNames("GetKeyPolicy").defaultName().equals(policyName)) {
            throw new AwsException("NotFoundException", "No such policy exists", 400);
        }
        Map<String, Object> result = new HashMap<>();
        result.put("Policy", policyOf(key, regionResolver.getAccountId(), region));
        result.put("PolicyName", policyName);
        return result;
    }

    /**
     * The key policy of {@code key}, held in the account and Region given. An AWS managed key's is the one
     * {@link #awsManagedKeyPolicy} gives its reserved alias, whatever was stored for it before, since no caller can
     * change it.
     */
    private String policyOf(KmsKey key, String account, String region) {
        if (!AWS_KEY_MANAGER.equals(key.getKeyManager())) {
            return iamService == null ? key.getPolicy()
                    : iamService.resourcePolicyAsKept(key.getPolicy(), key.getPolicyPrincipalIds());
        }
        return AccountAwareStorageBackend.readAllInAccount(aliasStore, account,
                        storageKey -> storageKey.startsWith(region + "::" + AwsManagedKeys.RESERVED_ALIAS_PREFIX))
                .stream().filter(alias -> key.getKeyId().equals(alias.getTargetKeyId())).findFirst()
                .map(alias -> awsManagedKeyPolicy(alias.getAliasName(), account, region)).orElse(key.getPolicy());
    }

    /**
     * The key policy of the AWS managed key {@code aliasName} names in the account and Region: the default key policy,
     * and the statement the developer guide says is in the key policy of an AWS managed key
     * ({@link KmsRequestShapes#managedKeyPolicy}), letting every principal of the account use the key through the
     * service its alias names, where the guide's table gives that service a ViaService name: the service's endpoint in
     * the Region, as a request the service forwards names it.
     */
    String awsManagedKeyPolicy(String aliasName, String account, String region) {
        String policy = buildDefaultKeyPolicy(account);
        KmsRequestShapes.ManagedKeyPolicy managed = KmsRequestShapes.managedKeyPolicy();
        String named = aliasName.startsWith("alias/") ? aliasName.substring("alias/".length()) : aliasName;
        String service = named.startsWith(managed.aliasPrefix())
                ? managed.viaServices().get(named.substring(managed.aliasPrefix().length())) : null;
        if (service == null) {
            return policy;
        }
        String via = AwsPartitions.forRegionOrCommercial(region).regionalHostname(service, region);
        ObjectMapper json = JacksonConfig.jsonMapper();
        ObjectNode document = (ObjectNode) json.readTree(policy);
        document.withArray("Statement").add(json.readTree(json.writeValueAsString(managed.statement())
                .replace("${Account}", account).replace("${ViaService}", via)));
        return json.writeValueAsString(document);
    }

    /**
     * Sets the key policy of {@code key}, keeping each role or user it names by the unique id IAM holds it under as it
     * is saved, as the IAM User Guide says "the principal ID appears in resource-based policies" once one is deleted.
     */
    private void setPolicy(KmsKey key, String policy) {
        key.setPolicy(policy);
        key.setPolicyPrincipalIds(iamService == null ? null : iamService.keptPolicyPrincipals(policy));
    }

    public void putKeyPolicy(String keyId, String policy, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            KmsPolicyPrincipals.requireExisting(policy, principalExists);
            setPolicy(key, policy);
            keyStore.put(region + "::" + key.getKeyId(), key);
            LOG.infov("Updated key policy for KMS key: {0} in {1}", key.getKeyId(), region);
        }
    }

    /**
     * Lists the policy names attached to a key. KMS supports exactly one key policy, named
     * {@code default}, so the result can never be truncated: {@code Truncated} is always false and
     * {@code NextMarker} is omitted.
     *
     * <p>{@code Limit} and {@code Marker} are accepted at the wire and ignored: the handler simply
     * never reads them, which is exactly what moto's KMS does for this operation. A single policy
     * name fits inside any limit, so the values cannot change the response. Real AWS rejects an
     * out-of-range {@code Limit} server-side (the model bounds LimitType to [1..1000], but SDKs do
     * not fully enforce that client-side — botocore checks only the minimum); not re-validating it
     * here is deliberate leniency, consistent with the emulator's general posture.
     */
    public Map<String, Object> listKeyPolicies(String keyId, String region) {
        String policyName = (String) getKeyPolicy(keyId, region).get("PolicyName");

        Map<String, Object> result = new HashMap<>();
        result.put("PolicyNames", List.of(policyName));
        result.put("Truncated", false);
        return result;
    }

    public void updateKeyDescription(String keyId, String description, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            requireNotPendingDeletion(key);
            key.setDescription(description);
            keyStore.put(region + "::" + key.getKeyId(), key);
            LOG.infov("Updated description for KMS key: {0} in {1}", key.getKeyId(), region);
        }
    }

    // ──────────────────────────── Key Rotation ────────────────────────────

    public record KeyRotation(String keyId, String keyMaterialId, String keyMaterialState,
                              Long rotationDate, String importState, String expirationModel, Long validTo) {
        private String cursor() {
            return String.format(Locale.ROOT, "%019d:%s", rotationDate == null ? 0L : rotationDate, keyMaterialId);
        }
    }

    public Page<KeyRotation> listKeyRotations(String keyId, String includeKeyMaterial, String region,
                                             String marker, Integer limit) {
        String include = includeKeyMaterial == null ? "ROTATIONS_ONLY" : includeKeyMaterial;
        if (!Set.of("ROTATIONS_ONLY", "ALL_KEY_MATERIAL").contains(include)) {
            throw SmithyValidationErrors.validationException("Value '" + include
                    + "' at 'includeKeyMaterial' failed to satisfy constraint: Member must satisfy enum value set: "
                    + "[ALL_KEY_MATERIAL, ROTATIONS_ONLY]");
        }
        KmsRequestShapes.Range limits = KmsRequestShapes.range("ListKeyRotations", "Limit");
        if (limit != null && (limit < limits.min() || limit > limits.max())) {
            throw SmithyValidationErrors.validationException(
                    "Limit must be between " + limits.min() + " and " + limits.max() + ".");
        }
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            if (includeKeyMaterial != null) {
                validateRotationKeySpec(key);
            }
            List<KeyRotation> rotations = new ArrayList<>();
            boolean includeAll = "ALL_KEY_MATERIAL".equals(include);
            boolean external = EXTERNAL_ORIGIN.equals(key.getOrigin());
            if (key.getBackingKeys() != null) {
                for (Map.Entry<String, String> material : key.getBackingKeys().entrySet()) {
                    Long rotationDate = key.getBackingKeyRotationDates().get(material.getKey());
                    if (includeAll || rotationDate != null) {
                        String materialId = keyMaterialId(key.getKeyId(), decodeBackingMaterial(material.getValue()));
                        String state = material.getKey().equals(key.getCurrentBackingKeyId()) ? "CURRENT" : "NON_CURRENT";
                        rotations.add(new KeyRotation(key.getKeyId(), materialId, state, rotationDate,
                                external ? "IMPORTED" : null, external ? key.getExpirationModel() : null,
                                external && KEY_MATERIAL_EXPIRES.equals(key.getExpirationModel()) ? key.getValidTo() : null));
                    }
                }
            }
            if (includeAll && external && rotations.isEmpty() && key.getKeyMaterialId() != null) {
                rotations.add(new KeyRotation(key.getKeyId(), key.getKeyMaterialId(), "CURRENT", null,
                        "PENDING_IMPORT", null, null));
            }
            return page(rotations, KeyRotation::cursor,
                    "ListKeyRotations\n" + key.getArn() + "\n" + include, marker,
                    limit == null ? 100 : limit, largestLimit("ListKeyRotations"));
        }
    }

    /**
     * What GetKeyRotationStatus reports. The period and next rotation date (epoch milliseconds) are null while
     * automatic rotation is off, as AWS leaves both out of the response then.
     */
    public record KeyRotationStatus(String keyArn, boolean enabled, Integer rotationPeriodInDays,
                                    Long nextRotationDate) {
    }

    public KeyRotationStatus getKeyRotationStatus(String keyId, String region) {
        KmsKey key = resolveKey(keyId, region);
        if (KmsKeyUsage.ENCRYPT_DECRYPT != key.getKeyUsage()
                || KmsKeySpec.SYMMETRIC_DEFAULT != key.getKeySpec()
                || !key.isKeyRotationEnabled()) {
            return new KeyRotationStatus(key.getArn(), false, null, null);
        }
        // An AWS managed key, or a key stored before the period was recorded, rotates yearly from its creation.
        int period = key.getRotationPeriodInDays() == null
                ? DEFAULT_ROTATION_PERIOD_DAYS : key.getRotationPeriodInDays();
        return new KeyRotationStatus(key.getArn(), true, period,
                nextRotationDate(rotationAnchor(key), period, Instant.now()));
    }

    private static long rotationAnchor(KmsKey key) {
        return key.getRotationEnabledDate() > 0
                ? key.getRotationEnabledDate() : Instant.ofEpochSecond(key.getCreationDate()).toEpochMilli();
    }

    // The first whole period after the anchor that is still ahead, as AWS would have rotated at each one before it.
    static long nextRotationDate(long anchor, int periodInDays, Instant now) {
        long period = Duration.ofDays(periodInDays).toMillis();
        long elapsedPeriods = Math.max(0, now.toEpochMilli() - anchor) / period;
        return anchor + (elapsedPeriods + 1) * period;
    }

    /**
     * Refuses a period outside the range EnableKeyRotation takes; null, a request without one, is taken. A period a
     * CloudFormation stack declares is refused the same way.
     */
    public static void requireRotationPeriodInRange(Integer rotationPeriodInDays) {
        if (rotationPeriodInDays != null) {
            KmsRequestShapes.range("EnableKeyRotation", "RotationPeriodInDays")
                    .require("rotationPeriodInDays", rotationPeriodInDays);
        }
    }

    public void enableKeyRotation(String keyId, Integer rotationPeriodInDays, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            validateRotationOrigin(key);
            validateKeyIsUsableForCryptoOperations(key);
            validateRotationKeySpec(key);
            key.setRotationEnabledDate(key.isKeyRotationEnabled()
                    ? rotationAnchor(key) : Instant.now().toEpochMilli());
            key.setKeyRotationEnabled(true);
            key.setRotationPeriodInDays(rotationPeriodInDays == null
                    ? DEFAULT_ROTATION_PERIOD_DAYS : rotationPeriodInDays);
            saveRotationSettings(key, region);
            LOG.infov("Enabled key rotation for KMS key: {0} in {1}", key.getKeyId(), region);
        }
    }

    public void disableKeyRotation(String keyId, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            validateRotationOrigin(key);
            validateKeyIsUsableForCryptoOperations(key);
            key.setKeyRotationEnabled(false);
            key.setRotationPeriodInDays(null);
            key.setRotationEnabledDate(0);
            saveRotationSettings(key, region);
            LOG.infov("Disabled key rotation for KMS key: {0} in {1}", key.getKeyId(), region);
        }
    }

    public void enableKey(String keyId, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            requireNotPendingDeletion(key);
            requireImportedKeyMaterial(key);
            key.setEnabled(true);
            key.setKeyState("Enabled");
            keyStore.put(region + "::" + key.getKeyId(), key);
            LOG.infov("Enabled KMS key: {0} in {1}", key.getKeyId(), region);
        }
    }

    public void disableKey(String keyId, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            requireNotPendingDeletion(key);
            requireImportedKeyMaterial(key);
            key.setEnabled(false);
            key.setKeyState("Disabled");
            keyStore.put(region + "::" + key.getKeyId(), key);
            LOG.infov("Disabled KMS key: {0} in {1}", key.getKeyId(), region);
        }
    }

    /** The rotation period of a key whose rotation is enabled without one. */
    public static final int DEFAULT_ROTATION_PERIOD_DAYS = 365;

    public String rotateKeyOnDemand(String keyId, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            validateKeyIsUsableForCryptoOperations(key);
            if (MULTI_REGION_REPLICA.equals(key.getMultiRegionKeyType())) {
                throw new AwsException("UnsupportedOperationException",
                        "On-demand rotation is only supported for the multi-Region primary key.", 400);
            }
            validateRotationKeySpec(key);
            if (EXTERNAL_ORIGIN.equals(key.getOrigin())) {
                throw new AwsException("KMSInvalidStateException",
                        "No available key material pending rotation for the key: " + key.getArn() + ".", 400);
            }
            if (key.getOnDemandRotationCount() >= KmsRequestShapes.quota("RotateKeyOnDemand").value()) {
                throw new AwsException("LimitExceededException",
                        "On-demand rotation quota for KMS key " + key.getKeyId() + " is exceeded.", 400);
            }
            KmsKey rotated = new KmsKey(key);
            rotated.setOnDemandRotationCount(rotated.getOnDemandRotationCount() + 1);
            // AWS keeps prior backing keys after rotation so ciphertext encrypted under them keeps
            // decrypting.
            keyTypes.symmetric().addBackingKey(rotated);
            rotated.getBackingKeyRotationDates().put(rotated.getCurrentBackingKeyId(), Instant.now().toEpochMilli());
            saveWithReplicas(rotated, region, replica -> {
                replica.setBackingKeys(new HashMap<>(rotated.getBackingKeys()));
                replica.setCurrentBackingKeyId(rotated.getCurrentBackingKeyId());
                replica.setBackingKeyRotationDates(new HashMap<>(rotated.getBackingKeyRotationDates()));
            });
            return rotated.getKeyId();
        }
    }

    // Automatic rotation is set on a multi-Region primary and applies to its replicas, so they report the same status.
    private void saveRotationSettings(KmsKey key, String region) {
        saveWithReplicas(key, region, replica -> {
            replica.setKeyRotationEnabled(key.isKeyRotationEnabled());
            replica.setRotationPeriodInDays(key.getRotationPeriodInDays());
            replica.setRotationEnabledDate(key.getRotationEnabledDate());
        });
    }

    /**
     * Stores {@code key}. When it is a multi-Region primary, also stores a copy of each of its replicas with
     * {@code copyToReplica} applied, in the same atomic write.
     */
    private void saveWithReplicas(KmsKey key, String region, Consumer<KmsKey> copyToReplica) {
        if (!MULTI_REGION_PRIMARY.equals(key.getMultiRegionKeyType())) {
            keyStore.put(region + "::" + key.getKeyId(), key);
            return;
        }
        Map<String, KmsKey> updates = new LinkedHashMap<>();
        updates.put(region + "::" + key.getKeyId(), key);
        for (KmsKey candidate : listAllMultiRegionKeys(key.getKeyId())) {
            if (!MULTI_REGION_REPLICA.equals(candidate.getMultiRegionKeyType())) {
                continue;
            }
            KmsKey replica = new KmsKey(candidate);
            copyToReplica.accept(replica);
            updates.put(AwsArnUtils.parse(replica.getArn()).region() + "::" + replica.getKeyId(), replica);
        }
        keyStore.putAllAtomically(updates);
    }

    private static void validateRotationOrigin(KmsKey key) {
        if (EXTERNAL_ORIGIN.equals(key.getOrigin())) {
            throw invalidOrigin(key);
        }
    }

    private static void validateRotationKeySpec(KmsKey key) {
        if (KmsKeyUsage.ENCRYPT_DECRYPT != key.getKeyUsage()
                || KmsKeySpec.SYMMETRIC_DEFAULT != key.getKeySpec()) {
            throw new AwsException("UnsupportedOperationException", null, 400);
        }
    }

    /** The wrapping parameters GetParametersForImport hands back to the caller. */
    public record ImportParameters(String keyArn, String publicKeyEncoded, String importToken,
                                   long parametersValidTo) {
    }

    public ImportParameters getParametersForImport(String keyId, String wrappingAlgorithm,
                                                   String wrappingKeySpec, String region) {
        String keyArn;
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireExternalOrigin(key);
            requireNotPendingDeletion(key);
            KmsKeyImport.validateWrappingAlgorithm(key.getKeySpec(), wrappingAlgorithm, wrappingKeySpec);
            keyArn = key.getArn();
        }

        KmsKeyImport.WrappingKeyPair wrappingKeyPair = generateImportWrappingKeyPair(wrappingKeySpec);
        KmsImportParameters parameters = new KmsImportParameters();
        parameters.setWrappingPrivateKeyEncoded(wrappingKeyPair.privateKeyEncoded());
        parameters.setWrappingAlgorithm(wrappingAlgorithm);
        parameters.setImportToken(newImportToken());
        parameters.setParametersValidTo(Instant.now().plus(IMPORT_PARAMETERS_VALIDITY).getEpochSecond());
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyArn, storedKeyId, region);
            requireExternalOrigin(key);
            requireNotPendingDeletion(key);
            KmsKeyImport.validateWrappingAlgorithm(key.getKeySpec(), wrappingAlgorithm, wrappingKeySpec);
            key.setImportParameters(parameters);
            keyStore.put(region + "::" + key.getKeyId(), key);

            LOG.infov("Issued import parameters for KMS key {0} in {1} ({2}/{3})",
                    key.getKeyId(), region, wrappingAlgorithm, wrappingKeySpec);
            return new ImportParameters(key.getArn(), wrappingKeyPair.publicKeyEncoded(),
                    parameters.getImportToken(), parameters.getParametersValidTo());
        }
    }

    KmsKeyImport.WrappingKeyPair generateImportWrappingKeyPair(String wrappingKeySpec) {
        return KmsKeyImport.generateWrappingKeyPair(wrappingKeySpec);
    }

    /**
     * Unwraps and installs key material, which takes the key from PendingImport to Enabled. The
     * import token stays valid until it expires, so concurrent imports of the same material all
     * succeed; a different material is refused by {@code requireSameMaterialAsFirstImport}, not by
     * the token. Unlike AWS, a later GetParametersForImport still replaces the earlier token.
     */
    public KmsKey importKeyMaterial(String keyId, String importToken, byte[] encryptedKeyMaterial,
                                    String expirationModel, Long validTo, String importType, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireExternalOrigin(key);
            requireNotPendingDeletion(key);
            validateImportType(importType, key);

            KmsImportParameters parameters = requireCurrentImportToken(key);
            if (!parameters.getImportToken().equals(importToken)) {
                throw new AwsException("InvalidImportTokenException",
                        "The import token is invalid or was not issued for this KMS key.", 400);
            }
            String effectiveExpirationModel = resolveExpirationModel(expirationModel, validTo);

            byte[] material = KmsKeyImport.unwrap(parameters.getWrappingPrivateKeyEncoded(),
                    parameters.getWrappingAlgorithm(), encryptedKeyMaterial);
            String keyMaterialId = keyMaterialId(key.getKeyId(), material);
            requireSameMaterialAsFirstImport(key, keyMaterialId);

            KmsKeyType keyType = keyTypes.of(key.getKeySpec());
            keyType.importKeyMaterial(key, material);

            if (KmsKeySpec.SYMMETRIC_DEFAULT == key.getKeySpec()) {
                installImportedBackingKey(key, keyMaterialId, material);
            }
            key.setKeyMaterialId(keyMaterialId);
            key.setExpirationModel(effectiveExpirationModel);
            key.setValidTo(KEY_MATERIAL_EXPIRES.equals(effectiveExpirationModel) ? validTo : 0L);
            // A key that already had material keeps its state: a re-import does not re-enable a disabled key.
            if (PENDING_IMPORT.equals(key.getKeyState())) {
                key.setKeyState("Enabled");
                key.setEnabled(true);
            }
            keyStore.put(region + "::" + key.getKeyId(), key);

            LOG.infov("Imported key material into KMS key {0} in {1} ({2})",
                    key.getKeyId(), region, effectiveExpirationModel);
            return key;
        }
    }

    /**
     * Makes the imported material the backing key of the ciphertext envelope. Its id is the
     * {@code keyMaterialId}, which is derived from the material itself, so re-importing the same
     * material after a delete or expiry reinstates the id that earlier ciphertext names.
     */
    private void installImportedBackingKey(KmsKey key, String keyMaterialId, byte[] material) {
        synchronized (backingKeyMaterialLocks.lockFor(key.getKeyId())) {
            Map<String, String> backingKeys = new HashMap<>();
            backingKeys.put(keyMaterialId, Base64.getEncoder().encodeToString(material));
            key.setBackingKeys(backingKeys);
            key.setCurrentBackingKeyId(keyMaterialId);
        }
    }

    /**
     * Deleting material from a key that is already pending deletion leaves the key state alone,
     * as it does on AWS: PendingDeletion outranks the PendingImport this would otherwise set.
     */
    public KmsKey deleteImportedKeyMaterial(String keyId, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireExternalOrigin(key);
            clearImportedKeyMaterial(key);
            keyStore.put(region + "::" + key.getKeyId(), key);
            LOG.infov("Deleted imported key material for KMS key {0} in {1}", key.getKeyId(), region);
            return key;
        }
    }

    /**
     * Real KMS deletes expired imported key material on its own schedule. With no scheduler here
     * the check runs on the next read of the key instead, which is not observable from outside:
     * nothing can reach a key without going through this path first.
     */
    private KmsKey expireImportedKeyMaterialIfDue(KmsKey key, String region) {
        boolean expires = EXTERNAL_ORIGIN.equals(key.getOrigin())
                && KEY_MATERIAL_EXPIRES.equals(key.getExpirationModel())
                && key.getValidTo() > 0;
        boolean holdsMaterial = !PENDING_IMPORT.equals(key.getKeyState())
                && !isPendingDeletion(key);
        if (!expires || !holdsMaterial || key.getValidTo() > Instant.now().getEpochSecond()) {
            return key;
        }
        clearImportedKeyMaterial(key);
        keyStore.put(region + "::" + key.getKeyId(), key);
        LOG.infov("Imported key material for KMS key {0} in {1} expired; key is back in PendingImport",
                key.getKeyId(), region);
        return key;
    }

    /**
     * Drops the material but keeps {@code keyMaterialId}: KMS still refuses different material on
     * a later re-import, so what the key was originally given has to outlive the material itself.
     */
    private void clearImportedKeyMaterial(KmsKey key) {
        synchronized (backingKeyMaterialLocks.lockFor(key.getKeyId())) {
            key.setPrivateKeyEncoded(null);
            key.setBackingKeys(new HashMap<>());
            key.setCurrentBackingKeyId(null);
            key.setExpirationModel(null);
            key.setValidTo(0);
            key.setImportParameters(null);
            if (isPendingDeletion(key)) {
                return;
            }
            key.setEnabled(false);
            key.setKeyState(PENDING_IMPORT);
        }
    }

    private String newImportToken() {
        byte[] token = new byte[IMPORT_TOKEN_BYTES];
        SECURE_RANDOM.nextBytes(token);
        return Base64.getEncoder().encodeToString(token);
    }

    private static KmsImportParameters requireCurrentImportToken(KmsKey key) {
        KmsImportParameters parameters = key.getImportParameters();
        if (parameters == null) {
            throw new AwsException("InvalidImportTokenException",
                    "No import parameters are outstanding for this KMS key. "
                            + "Call GetParametersForImport first.", 400);
        }
        if (parameters.getParametersValidTo() < Instant.now().getEpochSecond()) {
            throw new AwsException("ExpiredImportTokenException",
                    "The import token has expired. Call GetParametersForImport for new parameters.", 400);
        }
        return parameters;
    }

    private static String resolveExpirationModel(String expirationModel, Long validTo) {
        String effective = (expirationModel == null || expirationModel.isBlank())
                ? KEY_MATERIAL_EXPIRES : expirationModel;
        switch (effective) {
            case KEY_MATERIAL_EXPIRES -> {
                if (validTo == null) {
                    throw new AwsException("ValidationException",
                            "ValidTo is required when ExpirationModel is KEY_MATERIAL_EXPIRES.", 400);
                }
                validateValidTo(validTo);
            }
            case KEY_MATERIAL_DOES_NOT_EXPIRE -> {
                if (validTo != null) {
                    throw new AwsException("ValidationException",
                            "ValidTo must not be set when ExpirationModel is "
                                    + "KEY_MATERIAL_DOES_NOT_EXPIRE.", 400);
                }
            }
            default -> throw SmithyValidationErrors.validationException(
                    "Value '" + expirationModel + "' at 'expirationModel' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: "
                            + "[KEY_MATERIAL_EXPIRES, KEY_MATERIAL_DOES_NOT_EXPIRE]");
        }
        return effective;
    }

    private static void validateValidTo(long validTo) {
        long now = Instant.now().getEpochSecond();
        if (validTo <= now) {
            throw new AwsException("ValidationException",
                    "ValidTo must be a future date and time.", 400);
        }
        if (validTo > now + MAX_KEY_MATERIAL_VALIDITY.toSeconds()) {
            throw new AwsException("ValidationException",
                    "ValidTo must be no more than 365 days from the request date.", 400);
        }
    }

    /**
     * Multi-material rotation, where a symmetric key holds several imported materials at once, is
     * not emulated. NEW_KEY_MATERIAL on a key that already has material is refused outright rather
     * than reported as material that fails to match.
     */
    private static void validateImportType(String importType, KmsKey key) {
        if (importType == null || importType.isBlank()) {
            return;
        }
        switch (importType) {
            case "NEW_KEY_MATERIAL" -> {
                if (key.getKeyMaterialId() != null) {
                    throw new AwsException("UnsupportedOperationException",
                            "Importing additional key material into a KMS key that already has key material "
                                    + "is not supported. Reimport the existing key material instead.", 400);
                }
            }
            case "EXISTING_KEY_MATERIAL" -> {
                if (key.getKeyMaterialId() == null) {
                    throw new AwsException("IncorrectKeyMaterialException",
                            "No key material has ever been imported into this KMS key, so there is no "
                                    + "existing key material to reimport.", 400);
                }
            }
            default -> throw SmithyValidationErrors.validationException(
                    "Value '" + importType + "' at 'importType' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: "
                            + "[NEW_KEY_MATERIAL, EXISTING_KEY_MATERIAL]");
        }
    }

    private static void requireSameMaterialAsFirstImport(KmsKey key, String keyMaterialId) {
        if (key.getKeyMaterialId() != null && !key.getKeyMaterialId().equals(keyMaterialId)) {
            throw new AwsException("IncorrectKeyMaterialException",
                    "The key material does not match the key material that was previously imported "
                            + "into this KMS key.", 400);
        }
    }

    /**
     * KMS derives a key material id from the KMS key id and the material itself. Deriving it the
     * same way identifies imported material without keeping a second copy of it: a re-import only
     * has to prove it carries the same bytes, never to have them read back.
     */
    private static String keyMaterialId(String keyId, byte[] material) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(keyId.getBytes(StandardCharsets.UTF_8));
            digest.update(material);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AwsException("InternalFailure", "SHA-256 unavailable", 500);
        }
    }

    private static String resolveOrigin(String origin, KmsKeySpec spec) {
        String effective = (origin == null || origin.isBlank()) ? AWS_KMS_ORIGIN : origin;
        return switch (effective) {
            case AWS_KMS_ORIGIN -> effective;
            case EXTERNAL_ORIGIN -> requireImportableSpec(spec);
            case "AWS_CLOUDHSM", "EXTERNAL_KEY_STORE" -> throw new AwsException("UnsupportedOperationException",
                    "Origin " + effective + " is not supported.", 400);
            default -> throw SmithyValidationErrors.validationException(
                    "Value '" + origin + "' at 'origin' failed to satisfy "
                            + "constraint: Member must satisfy enum value set: "
                            + "[AWS_KMS, EXTERNAL, AWS_CLOUDHSM, EXTERNAL_KEY_STORE]");
        };
    }

    /**
     * Allows imports for symmetric, HMAC, RSA and ECC key specs. Other key specs are not supported.
     */
    private static String requireImportableSpec(KmsKeySpec spec) {
        if (spec != KmsKeySpec.SYMMETRIC_DEFAULT
                && spec.getKeyType() != KmsKeySpec.KeyType.HMAC
                && spec.getKeyType() != KmsKeySpec.KeyType.RSA
                && spec.getKeyType() != KmsKeySpec.KeyType.ECC) {

            throw new AwsException("UnsupportedOperationException",
                    "Origin EXTERNAL is only supported for SYMMETRIC_DEFAULT, HMAC, RSA and ECC key specs, not "
                            + spec + ".", 400);
        }
        return EXTERNAL_ORIGIN;
    }

    private static void requireExternalOrigin(KmsKey key) {
        if (!EXTERNAL_ORIGIN.equals(key.getOrigin())) {
            throw invalidOrigin(key);
        }
    }

    private static AwsException invalidOrigin(KmsKey key) {
        return new AwsException("UnsupportedOperationException",
                key.getArn() + " origin is " + key.getOrigin() + " which is not valid for this operation.", 400);
    }

    /** Whether the key's deletion is scheduled, which for a multi-Region primary may still wait on its replicas. */
    public static boolean isPendingDeletion(KmsKey key) {
        return PENDING_DELETION.equals(key.getKeyState()) || PENDING_REPLICA_DELETION.equals(key.getKeyState());
    }

    private static void requireNotPendingDeletion(KmsKey key) {
        if (isPendingDeletion(key)) {
            throw new AwsException("KMSInvalidStateException", key.getArn()
                    + (PENDING_DELETION.equals(key.getKeyState()) ? " is pending deletion."
                            : " is pending replica deletion."), 400);
        }
    }

    private static void requireImportedKeyMaterial(KmsKey key) {
        if (PENDING_IMPORT.equals(key.getKeyState())) {
            throw new AwsException("KMSInvalidStateException", key.getArn() + " is pending import.", 400);
        }
    }

    // ──────────────────────── AWS Managed Keys ───────────────────────

    /**
     * Materializes this region's AWS managed keys, the per-service keys every account has under
     * the reserved {@code alias/aws/*} aliases.
     *
     * <p>Nothing creates these: AWS ships them, and a module that leaves a service's encryption at
     * its default resolves one through a data source. Without them a lookup that succeeds against
     * any real account fails here, which is what makes their absence expensive: no template
     * declares them, so no dependency analysis reports them missing.
     *
     * <p>They are minted on first read of a region's key or alias namespace rather than at
     * startup, which keeps an unused region free and mirrors AWS, where the key for a service
     * appears once the account first uses that service. The entry points are the three reads of
     * those namespaces: {@link #listKeys}, {@link #listAliases(String, String)} and
     * {@link #resolveKey} for an identifier naming a reserved alias. The keys are written to the
     * key store rather than held beside it as the IAM managed policy catalog is, because unlike a
     * policy document a key carries per-account state: an id, an ARN and backing key material
     * that ciphertext is bound to. A few dozen keys of state is a different proposition from a
     * megabyte of policy documents.
     *
     * <p>An entry is skipped only when its alias is present <em>and</em> the key that alias
     * targets is present. Gating on the alias alone is not enough, because the two live in
     * different files and {@code PersistentStorage} quarantines an unreadable one and starts that
     * store empty on its own: a lost key store would leave every alias dangling for the life of
     * the instance, with {@code DescribeKey alias/aws/s3} reporting NotFoundException while
     * {@code ListAliases} still advertised it. The catalog is checked into the repository, so this
     * is the one part of a damaged store that can rebuild itself, and it does. This follows
     * {@link #ensureBackingKeyMaterial}, which self-heals a key persisted before the backing-key
     * envelope existed the same way.
     *
     * <p>Both stores are written once, as a batch, rather than per entry: {@code PersistentStorage}
     * serialises its whole map on every {@code put}, so per-entry writes cost two file rewrites per
     * catalog entry, on the first read of every region, while holding this lock. The aliases are
     * written before the keys deliberately, for the case of a crash between the two batches: it
     * then leaves aliases whose target is missing, which the gate above repairs on the next read,
     * where the other order would leave keys with no alias that sit in ListKeys forever. The order
     * does not cover {@code kms-aliases.json} alone being lost; for that, a surviving AWS managed
     * key no reserved alias targets is re-aliased by description rather than minted again. A
     * reserved alias whose target is a customer key (one created before the namespace was
     * reserved) counts as missing and is re-pointed.
     */
    private void ensureAwsManagedKeys(String region) {
        ensureAwsManagedKeys(regionResolver.getAccountId(), region);
    }

    /**
     * As {@link #ensureAwsManagedKeys(String)}, in {@code account}, the caller's or another's: every account has its
     * AWS managed keys, so the key another account's resource is encrypted under, or the one a browser POST's form
     * credential's account writes under, is there to be read whether a request of that account read it before or
     * not. Nothing is minted for another account in a store that keeps no accounts apart, which holds the caller's
     * alone.
     */
    private void ensureAwsManagedKeys(String account, String region) {
        StorageBackend<String, KmsKey> keys = inAccount(keyStore, account);
        StorageBackend<String, KmsAlias> aliases = inAccount(aliasStore, account);
        if (keys == null || aliases == null) {
            return;
        }
        synchronized (awsManagedKeyLock) {
            Map<String, KmsKey> newKeys = new LinkedHashMap<>();
            Map<String, KmsAlias> newAliases = new LinkedHashMap<>();
            Map<String, KmsKey> orphans = null;
            for (AwsManagedKeys.AwsManagedKeyDef def : AwsManagedKeys.KEYS) {
                String aliasStorageKey = region + "::" + def.aliasName();
                if (resolvesToAnAwsManagedKey(keys, aliases.get(aliasStorageKey), region)) {
                    continue;
                }
                if (orphans == null) {
                    orphans = unaliasedAwsManagedKeysByDescription(keys, aliases, region);
                }
                KmsKey orphan = orphans.remove(def.description());
                if (orphan != null) {
                    newAliases.put(aliasStorageKey, new KmsAlias(def.aliasName(),
                            regionResolver.buildArn("kms", region, account, def.aliasName()), orphan.getKeyId()));
                    continue;
                }
                String keyId = UUID.randomUUID().toString();
                KmsKey key = new KmsKey();
                key.setTrackingStartDate(key.getCreationDate());
                key.setKeyId(keyId);
                key.setArn(regionResolver.buildArn("kms", region, account, "key/" + keyId));
                key.setDescription(def.description());
                key.setKeyManager(AWS_KEY_MANAGER);
                key.setPolicy(awsManagedKeyPolicy(def.aliasName(), account, region));
                // AWS rotates its own keys yearly and the customer cannot turn that off, so
                // GetKeyRotationStatus reports true for every AWS managed key.
                key.setKeyRotationEnabled(true);
                generateKeyMaterial(key, region);
                newKeys.put(region + "::" + keyId, key);
                newAliases.put(aliasStorageKey, new KmsAlias(def.aliasName(),
                        regionResolver.buildArn("kms", region, account, def.aliasName()), keyId));
            }
            if (newAliases.isEmpty()) {
                return;
            }
            aliases.putAll(newAliases);
            newAliases.values().forEach(alias -> KmsAliasReads.forget(account, region, alias.getAliasName()));
            keys.putAll(newKeys);
            LOG.debugv("Minted {0} AWS managed keys in {1} of {2}", newKeys.size(), region, account);
        }
    }

    /**
     * {@code store} as {@code account} holds it: the store itself for the caller's, else its view of that account;
     * null for another account in a store that keeps no accounts apart, which holds the caller's alone.
     */
    private <V> StorageBackend<String, V> inAccount(StorageBackend<String, V> store, String account) {
        if (holdsAlone(account)) {
            return store;
        }
        return store instanceof AccountAwareStorageBackend<V> accounts ? accounts.in(account) : null;
    }

    /**
     * Whether a reserved alias already points at an AWS managed key. Presence of the target alone
     * is not enough: before {@code alias/aws/*} was reserved a customer could create
     * {@code alias/aws/s3} on their own key, and a store persisted then would otherwise keep that
     * customer key behind a reserved alias, where the AWS managed key guards do not apply.
     */
    private boolean resolvesToAnAwsManagedKey(StorageBackend<String, KmsKey> keys, Optional<KmsAlias> alias,
                                              String region) {
        return alias.filter(a -> a.getTargetKeyId() != null)
                .flatMap(a -> keys.get(region + "::" + a.getTargetKeyId()))
                .map(k -> AWS_KEY_MANAGER.equals(k.getKeyManager()))
                .orElse(false);
    }

    /**
     * AWS managed keys no reserved alias targets, keyed by description. They are what a lost
     * {@code kms-aliases.json} leaves behind; re-aliasing them instead of minting keeps ciphertext
     * bound to them decryptable through the alias and keeps ListKeys free of duplicates. The
     * catalog's descriptions are unique per service, which is what makes them usable as the key.
     */
    private Map<String, KmsKey> unaliasedAwsManagedKeysByDescription(StorageBackend<String, KmsKey> keys,
                                                                     StorageBackend<String, KmsAlias> aliases,
                                                                     String region) {
        String prefix = region + "::";
        Set<String> aliased = new HashSet<>();
        for (KmsAlias a : aliases.scan(k -> k.startsWith(prefix + AwsManagedKeys.RESERVED_ALIAS_PREFIX))) {
            aliased.add(a.getTargetKeyId());
        }
        Map<String, KmsKey> byDescription = new HashMap<>();
        for (KmsKey k : keys.scan(key -> key.startsWith(prefix))) {
            if (AWS_KEY_MANAGER.equals(k.getKeyManager()) && !aliased.contains(k.getKeyId())) {
                byDescription.putIfAbsent(k.getDescription(), k);
            }
        }
        return byDescription;
    }

    /**
     * The alias {@code keyIdOrArn} names: an alias name, or the name in a KMS ARN whose resource is an alias, which
     * follows the ARN's fifth ':' and may itself contain ':'. Empty for anything else, a key id, a key ARN, another
     * service's ARN, or an id that only carries ":alias/", each of which KMS reads as a key it finds or does not.
     */
    static Optional<String> aliasName(String keyIdOrArn) {
        if (keyIdOrArn == null) {
            return Optional.empty();
        }
        if (keyIdOrArn.startsWith("alias/")) {
            return Optional.of(keyIdOrArn);
        }
        if (AwsArnUtils.isArnFor(keyIdOrArn, "kms")) {
            String resource = AwsArnUtils.parse(keyIdOrArn).resource();
            return resource.startsWith("alias/") ? Optional.of(resource) : Optional.empty();
        }
        return Optional.empty();
    }

    /**
     * Refuses an operation that only a key's owner may perform when the key is AWS managed.
     *
     * <p>AWS states it plainly: you cannot manage an AWS managed key. You cannot rotate it,
     * change its key policy, edit its description, enable or disable it, tag it, or schedule it
     * for deletion. Cryptographic operations are unaffected, which is the entire point of the
     * key existing. The single error code here is a deliberate simplification: the customer is
     * not a principal the key's policy grants these actions to, so access denied is the honest
     * answer for all of them, even though AWS distinguishes some as unsupported operations.
     */
    private static void requireCustomerManaged(KmsKey key) {
        if (AWS_KEY_MANAGER.equals(key.getKeyManager())) {
            throw new ManagedKeyRefusal("resource " + key.getArn() + " because it is an AWS managed key.");
        }
    }

    private static void requireUnreservedAlias(String aliasName) {
        if (AwsManagedKeys.isReservedAlias(aliasName)) {
            throw new ManagedKeyRefusal("alias " + aliasName + " because the " + AwsManagedKeys.RESERVED_ALIAS_PREFIX
                    + " namespace is reserved for AWS managed keys.");
        }
    }

    /**
     * An operation refused because the key it manages is AWS managed, or because its alias is in the namespace reserved
     * for AWS managed keys ({@link #requireCustomerManaged}). The answer names the action the request was checked as,
     * which the caller serving it gives ({@link #of}): KMS's handler the action of the operation it dispatched, a
     * stack's the one the schema of its resource type lists for the handler.
     */
    public static final class ManagedKeyRefusal extends RuntimeException {

        private final String refused;

        ManagedKeyRefusal(String refused) {
            super(refused);
            this.refused = refused;
        }

        /** The answer to a request checked as {@code action} that was refused this way. */
        public AwsException of(String action) {
            return new AwsException("AccessDeniedException",
                    "User is not authorized to perform " + action + " on " + refused, 400);
        }
    }

    // ──────────────────────────── Aliases ────────────────────────────

    /**
     * Associates {@code aliasName} with the key {@code targetKeyId} names. A name without the {@code alias/} prefix is
     * refused with ValidationException and one in the reserved {@code alias/aws/} namespace with
     * NotAuthorizedException, as AWS answers each, its message fixed, naming nothing of the request. botocore's model
     * says the name "must begin with alias/ followed by a name", so the bare prefix is refused as a name without it.
     */
    public void createAlias(String aliasName, String targetKeyId, String region) {
        if (!aliasName.startsWith("alias/") || aliasName.length() == "alias/".length()) {
            throw new AwsException("ValidationException", "Alias must start with the prefix \"alias/\". Please see "
                    + "https://docs.aws.amazon.com/kms/latest/developerguide/kms-alias.html", 400);
        }
        if (AwsManagedKeys.isReservedAlias(aliasName)) {
            // AWS reserves the whole alias/aws/ namespace for its own keys and rejects the name
            // outright, so a module that tries to claim one fails here exactly as it would there.
            throw new AwsException("NotAuthorizedException",
                    "The alias name for a customer managed CMK cannot begin with "
                            + AwsManagedKeys.RESERVED_ALIAS_PREFIX + ".", 400);
        }
        KmsKey key = resolveKey(targetKeyId, region); // Validate key exists and normalize to plain key ID
        // AWS managed keys already carry the only alias they may have, the reserved one, and
        // CreateAlias cannot give them a second. Letting it through would be the same class of
        // error as seeding a key AWS does not have: the call succeeds here and fails there.
        // AccessDeniedException rather than a CreateAlias-specific code, because the refusal is an
        // authorization outcome (the key's policy grants the account nothing) and CreateAlias
        // publishes no error for this case.
        requireCustomerManaged(key);
        requireNotPendingDeletion(key);

        String aliasArn = regionResolver.buildArn("kms", region, aliasName);
        KmsAlias alias = new KmsAlias(aliasName, aliasArn, key.getKeyId());
        String storageKey = region + "::" + aliasName;
        synchronized (aliasWriteLock) {
            if (aliasStore.get(storageKey).isPresent()) {
                throw new AwsException("AlreadyExistsException",
                        "An alias with the name " + aliasArn + " already exists", 400);
            }
            requireAliasQuota("CreateAlias", key, region);
            aliasStore.put(storageKey, alias);
        }
        forgetAliasRead(region, aliasName);
        LOG.infov("Created KMS alias: {0} -> {1}", aliasName, key.getKeyId());
    }

    public void updateAlias(String aliasName, String targetKeyId, String region) {
        requireUnreservedAlias(aliasName);
        String storageKey = region + "::" + aliasName;
        KmsKey newKey;
        synchronized (aliasWriteLock) {
            KmsAlias existing = checkedAlias(aliasName, region);

            KmsKey currentKey = resolveKey(existing.getTargetKeyId(), region);
            newKey = resolveKey(targetKeyId, region); // Validate key exists and normalize to plain key ID

            // Same reason as CreateAlias: repointing a customer alias at an AWS managed key would
            // succeed here and fail against AWS.
            requireCustomerManaged(newKey);
            requireNotPendingDeletion(newKey);
            if (currentKey.getKeyUsage() != newKey.getKeyUsage()
                    || !sameKeyFamily(currentKey.getKeySpec(), newKey.getKeySpec())) {
                throw new AwsException("ValidationException",
                        "The replacement KMS key must have the same key usage and key type "
                                + "(symmetric, asymmetric, or HMAC) as the alias's current target key.",
                        400);
            }

            if (!newKey.getKeyId().equals(existing.getTargetKeyId())) {
                requireAliasQuota("UpdateAlias", newKey, region);
            }
            existing.setTargetKeyId(newKey.getKeyId());
            aliasStore.put(storageKey, existing);
        }
        forgetAliasRead(region, aliasName);
        LOG.infov("Updated KMS alias: {0} -> {1}", aliasName, newKey.getKeyId());
    }

    /**
     * Refuses giving {@code key} one more alias where it already has as many as the resource quota {@code operation}
     * meets allows ({@link KmsRequestShapes#quota}, the developer guide's "Aliases per KMS key", which "you might
     * encounter [...] when you create or update an alias"), with the LimitExceededException botocore's model gives the
     * operation and the API reference's description of it. Only a customer managed key takes an alias here, so every
     * alias it holds is one its account created, which the quota counts. Called under {@code aliasWriteLock}, so two
     * requests cannot both take the key's last place.
     */
    private void requireAliasQuota(String operation, KmsKey key, String region) {
        String prefix = region + "::";
        long held = aliasStore.scan(stored -> stored.startsWith(prefix)).stream()
                .filter(alias -> key.getKeyId().equals(alias.getTargetKeyId()))
                .count();
        if (held >= KmsRequestShapes.quota(operation).value()) {
            throw quotaExceeded();
        }
    }

    /** The LimitExceededException, worded as the API reference describes it, of a request a resource quota refuses. */
    static AwsException quotaExceeded() {
        return new AwsException("LimitExceededException", "The request was rejected because a length constraint or "
                + "quota was exceeded. For more information, see Quotas in the AWS Key Management Service Developer "
                + "Guide.", 400);
    }

    public void deleteAlias(String aliasName, String region) {
        requireUnreservedAlias(aliasName);
        synchronized (aliasWriteLock) {
            checkedAlias(aliasName, region);
            aliasStore.delete(region + "::" + aliasName);
        }
        forgetAliasRead(region, aliasName);
    }

    /**
     * The caller's alias {@code aliasName}, which has to point where the request's check found it pointing
     * ({@link KmsAliasReads}): NotFoundException when the alias was missing then, or another request has moved or
     * deleted it since, as the AWS KMS developer guide says a change not yet visible throughout AWS KMS can cause
     * ("You might get unexpected errors, such as a NotFoundException"). An UpdateAlias or DeleteAlias so never takes
     * the alias off a key it was not checked on. Called holding {@link #aliasWriteLock}.
     */
    private KmsAlias checkedAlias(String aliasName, String region) {
        Optional<KmsAlias> stored = aliasStore.get(region + "::" + aliasName);
        Optional<String> checked = KmsAliasReads.target(regionResolver.getAccountId(), region, aliasName,
                () -> stored.map(KmsAlias::getTargetKeyId));
        return stored.filter(alias -> checked.filter(alias.getTargetKeyId()::equals).isPresent())
                .orElseThrow(() -> aliasNotFound(aliasName, region));
    }

    public List<KmsAlias> listAliases(String region) {
        return listAliases(null, region);
    }

    public List<KmsAlias> listAliases(String keyId, String region) {
        ensureAwsManagedKeys(region);
        String prefix = region + "::";
        List<KmsAlias> all = aliasStore.scan(k -> k.startsWith(prefix));
        if (keyId == null || keyId.isBlank()) {
            return all;
        }
        KmsKey key = resolveKey(keyId, region);
        return all.stream()
                .filter(a -> key.getKeyId().equals(a.getTargetKeyId()))
                .toList();
    }

    // ──────────────────────────── Crypto Ops (Mocks) ────────────────────────────

    // v3 envelope (current): magic "KMS3" + version byte + length-prefixed keyId +
    // length-prefixed backingKeyId + 12-byte GCM IV + AES-256-GCM(ciphertext || 16-byte tag).
    // AAD = every byte up to and including the IV, plus the EncryptionContext fingerprint, so
    // decrypting with the wrong key, the wrong backing key version, or the wrong context, and
    // any bit flip anywhere in the blob, all fail the GCM tag check the same way.
    //
    // v2 blob (legacy, decrypt-only): kms:v2:<keyId>:<nonceHex>:<contextFingerprintHex>:
    // <base64(plaintext)>. This never provided real encryption: the "nonce" and context
    // fingerprint were not bound to anything, so the payload was recoverable plaintext and any
    // ciphertext with a syntactically valid shape "decrypted". Kept read-only so blobs persisted
    // before this fix keep decrypting; Encrypt never produces this format again.
    //
    // v1 blob (legacy, decrypt-only): kms:<keyId>:<base64(plaintext)>. No nonce, no context
    // binding at all. Decrypts only when the caller supplies an empty/null context.
    private static final byte[] ENVELOPE_MAGIC_V3 = {0x4B, 0x4D, 0x53, 0x33}; // "KMS3"
    private static final byte ENVELOPE_VERSION_V3 = 1;
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int AES_KEY_BYTES = KmsKeySpec.SYMMETRIC_DEFAULT.materialByteLength();
    private static final String BLOB_PREFIX_V2 = "kms:v2:";
    private static final String BLOB_PREFIX_V1 = "kms:";
    static final int MAX_PLAINTEXT_BYTES = 4096;
    static final int MAX_CIPHERTEXT_BYTES = 6144;
    /** PublicKeyType's maximum length in the KMS model. */
    static final int MAX_PUBLIC_KEY_BYTES = 8192;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /** Encrypts for another service, recording the use as {@link #encrypt(String, byte[], Map, String)} does. */
    public byte[] encrypt(String keyId, byte[] plaintext, String region) {
        return encrypt(keyId, plaintext, Map.of(), region);
    }

    /**
     * Encrypts for another service using the key on its caller's behalf (SSM's SecureString, Glue's connection
     * password), recording the use as the key's last one, as KMS records each successful cryptographic operation,
     * whoever calls it. The handler records the operations its own requests perform, a dry run none.
     */
    public byte[] encrypt(String keyId, byte[] plaintext, Map<String, String> encryptionContext, String region) {
        EncryptResult result = encrypt(keyId, plaintext, encryptionContext, null, region);
        recordUse("Encrypt", result.keyArn());
        return result.ciphertext();
    }

    public EncryptResult encrypt(String keyId, byte[] plaintext, Map<String, String> encryptionContext,
                                 String encryptionAlgorithm, String region) {
        return encrypt(keyId, plaintext, encryptionContext, encryptionAlgorithm, region, "Encrypt");
    }

    private EncryptResult encrypt(String keyId, byte[] plaintext, Map<String, String> encryptionContext,
                                  String encryptionAlgorithm, String region, String operation) {
        KmsKeySpec.Algorithm algorithm = resolveEncryptionAlgorithm(encryptionAlgorithm);
        validateBlobLength("plaintext", plaintext, MAX_PLAINTEXT_BYTES);
        KmsKey kmsKey = resolveKey(keyId, region);
        validateKeyUsage(kmsKey, KmsKeyUsage.ENCRYPT_DECRYPT, operation);
        validateKeyIsUsableForCryptoOperations(kmsKey);
        validateAlgorithmForSpec(algorithm, kmsKey.getKeySpec());

        if (algorithm != KmsKeySpec.Algorithm.SYMMETRIC_DEFAULT) {
            rejectEncryptionContextForAsymmetricKey(encryptionContext);
            byte[] ciphertext = keyTypes.of(kmsKey.getKeySpec()).encrypt(kmsKey, algorithm, plaintext);
            return new EncryptResult(ciphertext, kmsKey.getArn(), algorithm.getAlgName());
        }

        byte[] envelope = encryptEnvelope(kmsKey, plaintext, encryptionContext);
        return new EncryptResult(envelope, kmsKey.getArn(), algorithm.getAlgName());
    }

    /** Decrypts for another service, recording the use as {@link #decrypt(byte[], Map, String)} does. */
    public byte[] decrypt(byte[] ciphertext, String region) {
        return decrypt(ciphertext, Map.of(), region);
    }

    /**
     * Decrypts for another service using the key on its caller's behalf (a Glue crawler's connection password),
     * recording the use as the last one of the key the ciphertext was encrypted under, as
     * {@link #encrypt(String, byte[], Map, String)} does.
     */
    public byte[] decrypt(byte[] ciphertext, Map<String, String> encryptionContext, String region) {
        if (isEnvelopeV3(ciphertext)) {
            EnvelopeV3 envelope = parseEnvelopeV3(ciphertext);
            KmsKey key = resolveEnvelopeKey(envelope.keyId(), region);
            byte[] plaintext = decryptEnvelopeV3(envelope, key, encryptionContext);
            recordUse("Decrypt", key.getArn());
            return plaintext;
        }
        ParsedBlob parsed = parseBlob(ciphertext);
        if (!parsed.contextFingerprint.equals(contextFingerprint(encryptionContext))) {
            throw new AwsException("InvalidCiphertextException", null, 400);
        }
        byte[] plaintext = decodePayload(parsed);
        recordUse("Decrypt", decryptToKeyArn(ciphertext, region));
        return plaintext;
    }

    public String decryptToKeyArn(byte[] ciphertext, String region) {
        try {
            String keyId = isEnvelopeV3(ciphertext) ? parseEnvelopeV3(ciphertext).keyId() : parseBlob(ciphertext).keyId;
            return resolveKey(keyId, region).getArn();
        } catch (AwsException e) {
            return null;
        }
    }

    /**
     * Single-pass decrypt + source-key-ARN resolution. {@link #decrypt} and
     * {@link #decryptToKeyArn} remain independent primitives — neither delegates here.
     */
    public DecryptResult decryptAndResolveKey(
            byte[] ciphertext,
            Map<String, String> encryptionContext,
            String region,
            String requestKeyId
    ) {
        return decryptAndResolveKey(ciphertext, encryptionContext, region, requestKeyId, null);
    }

    public DecryptResult decryptAndResolveKey(
            byte[] ciphertext,
            Map<String, String> encryptionContext,
            String region,
            String requestKeyId,
            String encryptionAlgorithm
    ) {
        KmsKeySpec.Algorithm algorithm = resolveEncryptionAlgorithm(encryptionAlgorithm);
        if (algorithm != KmsKeySpec.Algorithm.SYMMETRIC_DEFAULT) {
            // Raw asymmetric ciphertext carries no key metadata, so real KMS requires KeyId.
            if (requestKeyId == null || requestKeyId.isBlank()) {
                throw new AwsException("ValidationException", "KeyId must not be null", 400);
            }
            KmsKey requestKey = resolveKey(requestKeyId, region);
            validateKeyUsage(requestKey, KmsKeyUsage.ENCRYPT_DECRYPT, "Decrypt");
            validateKeyIsUsableForCryptoOperations(requestKey);
            validateAlgorithmForSpec(algorithm, requestKey.getKeySpec());
            rejectEncryptionContextForAsymmetricKey(encryptionContext);
            byte[] plaintext = keyTypes.of(requestKey.getKeySpec()).decrypt(requestKey, algorithm, ciphertext);
            return new DecryptResult(plaintext, requestKey.getArn(), algorithm.getAlgName());
        }

        if (isEnvelopeV3(ciphertext)) {
            EnvelopeV3 envelope = parseEnvelopeV3(ciphertext);
            KmsKey key = resolveEnvelopeKey(envelope.keyId(), region);
            // A key whose imported material was deleted or expired no longer holds the backing
            // key this blob names; answer with the key's state, as AWS does, not "invalid ciphertext".
            requireImportedKeyMaterial(key);
            byte[] plaintext = decryptEnvelopeV3(envelope, key, encryptionContext);

            if (requestKeyId != null && !requestKeyId.isBlank()) {
                KmsKey requestKey = resolveKey(requestKeyId, region);
                if (!requestKey.getKeyId().equals(key.getKeyId())) {
                    throw new AwsException(
                            "IncorrectKeyException",
                            "The key ID in the request does not identify a CMK that can perform this operation.",
                            400
                    );
                }
                validateKeyIsUsableForCryptoOperations(requestKey);
                return new DecryptResult(plaintext, requestKey.getArn(), algorithm.getAlgName());
            }

            validateKeyIsUsableForCryptoOperations(key);
            return new DecryptResult(plaintext, key.getArn(), algorithm.getAlgName());
        }

        // With the defaulted SYMMETRIC_DEFAULT algorithm, real KMS parses the ciphertext
        // before it compares the algorithm with the named key's spec: Decrypt of a raw RSA
        // ciphertext with an RSA KeyId but no EncryptionAlgorithm answers
        // InvalidCiphertextException, not InvalidKeyUsageException (measured in us-east-1).
        ParsedBlob parsed = parseBlob(ciphertext);
        if (!parsed.contextFingerprint.equals(contextFingerprint(encryptionContext))) {
            throw new AwsException("InvalidCiphertextException", null, 400);
        }
        byte[] plaintext = decodePayload(parsed);

        if (requestKeyId != null && !requestKeyId.isBlank()) {
            KmsKey requestKey = resolveKey(requestKeyId, region);
            if (!requestKey.getKeyId().equals(parsed.keyId)) {
                throw new AwsException(
                        "IncorrectKeyException",
                        "The key ID in the request does not identify a CMK that can perform this operation.",
                        400
                );
            }
            validateKeyIsUsableForCryptoOperations(requestKey);

            return new DecryptResult(plaintext, requestKey.getArn(), algorithm.getAlgName());
        }

        KmsKey key;
        try {
            key = resolveKey(parsed.keyId, region);
        } catch (AwsException e) {
            key = null;
        }
        if (key == null) {
            return new DecryptResult(plaintext, null, algorithm.getAlgName());
        }
        validateKeyIsUsableForCryptoOperations(key);
        return new DecryptResult(plaintext, key.getArn(), algorithm.getAlgName());
    }

    public record EncryptResult(byte[] ciphertext, String keyArn, String encryptionAlgorithm) {}

    public record DecryptResult(byte[] plaintext, String keyArn, String encryptionAlgorithm) {}

    public record GenerateMacResult(byte[] mac, String keyArn) {}

    /** A data key pair: PKCS#8 private key, its ciphertext under the KMS key, and the X.509 public key. */
    public record DataKeyPair(byte[] privateKeyPlaintext, byte[] privateKeyCiphertextBlob, byte[] publicKey,
                              String keyArn, String keyPairSpec) {}

    public record VerifyMacResult(String keyArn) {}

    /** A shared secret, with the ARN and the origin of the key it was derived with. */
    record SharedSecret(byte[] secret, String keyArn, String keyOrigin) {}

    /** A new shared secret with its encapsulated form, and the ARN of the key whose public half encapsulated it. */
    record EncapsulatedSecret(byte[] secret, byte[] ciphertext, String keyArn) {}

    /** A signature, and the ARN of the key that made it. */
    public record SignResult(byte[] signature, String keyArn) {}

    /** The ARN of the key that verified a signature. */
    public record VerifyResult(String keyArn) {}

    /**
     * A parsed v3 envelope. {@code aadHeader} is every byte of the blob up to and including the
     * IV (magic, version, keyId, backingKeyId, IV): the whole header is authenticated, not just
     * checked for equality, so a tampered key id or backing key id fails the GCM tag check
     * instead of silently decrypting under the wrong material.
     */
    private record EnvelopeV3(String keyId, String backingKeyId, byte[] aadHeader, byte[] iv, byte[] ciphertextAndTag) {}

    private static boolean isEnvelopeV3(byte[] ciphertext) {
        if (ciphertext == null || ciphertext.length < ENVELOPE_MAGIC_V3.length) {
            return false;
        }
        for (int i = 0; i < ENVELOPE_MAGIC_V3.length; i++) {
            if (ciphertext[i] != ENVELOPE_MAGIC_V3[i]) {
                return false;
            }
        }
        return true;
    }

    /** Any malformed header (bad length prefixes, truncation, unknown version) is a bad ciphertext, never a server fault. */
    private static EnvelopeV3 parseEnvelopeV3(byte[] blob) {
        try {
            ByteBuffer buffer = ByteBuffer.wrap(blob);
            byte[] magic = new byte[ENVELOPE_MAGIC_V3.length];
            buffer.get(magic);
            byte version = buffer.get();
            if (version != ENVELOPE_VERSION_V3) {
                throw new AwsException("InvalidCiphertextException", null, 400);
            }
            byte[] keyIdBytes = new byte[buffer.getShort() & 0xFFFF];
            buffer.get(keyIdBytes);
            byte[] backingKeyIdBytes = new byte[buffer.getShort() & 0xFFFF];
            buffer.get(backingKeyIdBytes);
            int headerLength = buffer.position();
            byte[] iv = new byte[GCM_IV_BYTES];
            buffer.get(iv);
            byte[] ciphertextAndTag = new byte[buffer.remaining()];
            buffer.get(ciphertextAndTag);
            if (ciphertextAndTag.length == 0) {
                throw new AwsException("InvalidCiphertextException", null, 400);
            }
            byte[] aadHeader = Arrays.copyOfRange(blob, 0, headerLength + GCM_IV_BYTES);
            return new EnvelopeV3(new String(keyIdBytes, StandardCharsets.UTF_8),
                    new String(backingKeyIdBytes, StandardCharsets.UTF_8), aadHeader, iv, ciphertextAndTag);
        } catch (AwsException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new AwsException("InvalidCiphertextException", null, 400);
        }
    }

    private static byte[] buildEnvelopeHeaderAndIv(String keyId, String backingKeyId, byte[] iv) {
        byte[] keyIdBytes = keyId.getBytes(StandardCharsets.UTF_8);
        byte[] backingKeyIdBytes = backingKeyId.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(ENVELOPE_MAGIC_V3.length + 1
                + 2 + keyIdBytes.length + 2 + backingKeyIdBytes.length + iv.length);
        buffer.put(ENVELOPE_MAGIC_V3);
        buffer.put(ENVELOPE_VERSION_V3);
        buffer.putShort((short) keyIdBytes.length);
        buffer.put(keyIdBytes);
        buffer.putShort((short) backingKeyIdBytes.length);
        buffer.put(backingKeyIdBytes);
        buffer.put(iv);
        return buffer.array();
    }

    /**
     * Builds a v3 envelope: AES-256-GCM under the key's current backing key, with the header
     * (key id + backing key id + IV) and the EncryptionContext fingerprint as AAD.
     */
    private byte[] encryptEnvelope(KmsKey key, byte[] plaintext, Map<String, String> encryptionContext) {
        String backingKeyId;
        byte[] dek;
        synchronized (backingKeyMaterialLocks.lockFor(key.getKeyId())) {
            backingKeyId = key.getCurrentBackingKeyId();
            String materialB64 = key.getBackingKeys() == null ? null : key.getBackingKeys().get(backingKeyId);
            if (materialB64 == null) {
                throw new AwsException("KMSInvalidStateException",
                        "The specified KMS key has no backing key material.", 400);
            }
            dek = decodeBackingMaterial(materialB64);
        }
        byte[] iv = new byte[GCM_IV_BYTES];
        SECURE_RANDOM.nextBytes(iv);
        byte[] headerAndIv = buildEnvelopeHeaderAndIv(key.getKeyId(), backingKeyId, iv);
        try {
            Cipher cipher = aesGcmCipher(Cipher.ENCRYPT_MODE, dek, iv,
                    headerAndIv, contextFingerprint(encryptionContext).getBytes(StandardCharsets.UTF_8));
            byte[] ciphertextAndTag = cipher.doFinal(plaintext);
            byte[] blob = new byte[headerAndIv.length + ciphertextAndTag.length];
            System.arraycopy(headerAndIv, 0, blob, 0, headerAndIv.length);
            System.arraycopy(ciphertextAndTag, 0, blob, headerAndIv.length, ciphertextAndTag.length);
            return blob;
        } catch (GeneralSecurityException e) {
            throw new AwsException("InternalFailure", "Failed to encrypt: " + e.getMessage(), 500);
        }
    }

    /**
     * Resolves the key named in a v3 envelope header. A lookup failure here can only mean the
     * header was tampered with (this codebase never deletes keys from the store), so it is
     * reported the same way as any other broken envelope: InvalidCiphertextException, never a
     * NotFoundException that would tell an attacker their tampering hit a real key id or not.
     */
    private KmsKey resolveEnvelopeKey(String keyId, String region) {
        try {
            return resolveKey(keyId, region);
        } catch (AwsException e) {
            throw new AwsException("InvalidCiphertextException", null, 400);
        }
    }

    /**
     * Decrypts a v3 envelope's ciphertext under the given key's backing key material. Does not
     * check the key's enabled/pending-deletion state: callers decide whether and when to run
     * {@link #validateKeyIsUsableForCryptoOperations}, matching the legacy behavior where
     * {@link #decrypt} never checked key state but {@link #decryptAndResolveKey} always did.
     */
    private byte[] decryptEnvelopeV3(EnvelopeV3 envelope, KmsKey key, Map<String, String> encryptionContext) {
        String materialB64;
        synchronized (backingKeyMaterialLocks.lockFor(key.getKeyId())) {
            materialB64 = key.getBackingKeys() == null ? null : key.getBackingKeys().get(envelope.backingKeyId());
        }
        if (materialB64 == null) {
            throw new AwsException("InvalidCiphertextException", null, 400);
        }
        byte[] dek = decodeBackingMaterial(materialB64);
        try {
            Cipher cipher = aesGcmCipher(Cipher.DECRYPT_MODE, dek, envelope.iv(),
                    envelope.aadHeader(), contextFingerprint(encryptionContext).getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(envelope.ciphertextAndTag());
        } catch (GeneralSecurityException e) {
            throw new AwsException("InvalidCiphertextException", null, 400);
        }
    }

    static Cipher aesGcmCipher(int mode, byte[] key, byte[] iv, byte[]... aad)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        for (byte[] part : aad) {
            cipher.updateAAD(part);
        }
        return cipher;
    }

    private static byte[] decodeBackingMaterial(String materialB64) {
        try {
            byte[] material = Base64.getDecoder().decode(materialB64);
            if (material.length != AES_KEY_BYTES) {
                throw new IllegalArgumentException("invalid AES backing key length");
            }
            return material;
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidCiphertextException", null, 400);
        }
    }

    private record ParsedBlob(String keyId, String nonce, String contextFingerprint, String payload) {}

    private static ParsedBlob parseBlob(byte[] ciphertext) {
        String data = new String(ciphertext, StandardCharsets.UTF_8);
        if (data.startsWith(BLOB_PREFIX_V2)) {
            // v2: keyId, nonce, contextFingerprint, payload
            String[] parts = data.substring(BLOB_PREFIX_V2.length()).split(":", 4);
            if (parts.length < 4) {
                throw new AwsException("InvalidCiphertextException", null, 400);
            }
            return new ParsedBlob(parts[0], parts[1], parts[2], parts[3]);
        }
        if (data.startsWith(BLOB_PREFIX_V1)) {
            // Legacy v1: kms:<keyId>:<base64>. No nonce, no context binding.
            // Decrypts only when caller supplies empty/null context (fingerprint "").
            String[] parts = data.substring(BLOB_PREFIX_V1.length()).split(":", 2);
            if (parts.length == 2) {
                return new ParsedBlob(parts[0], "", "", parts[1]);
            }
        }
        throw new AwsException("InvalidCiphertextException", null, 400);
    }

    /** A blob whose payload is not valid base64 is a bad ciphertext, not a server fault. */
    private static byte[] decodePayload(ParsedBlob parsed) {
        try {
            return Base64.getDecoder().decode(parsed.payload);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidCiphertextException", null, 400);
        }
    }

    /**
     * Stable fingerprint of an EncryptionContext map. AWS treats EncryptionContext as a
     * case-sensitive exact match, so we hash a length-prefixed serialization of the sorted
     * (key, value) pairs. Returns "" for null / empty, so omitted-context and empty-map
     * ciphertexts are interchangeable (matches AWS).
     */
    private static String contextFingerprint(Map<String, String> ctx) {
        if (ctx == null || ctx.isEmpty()) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            new TreeMap<>(ctx).forEach((k, v) -> {
                byte[] kb = k.getBytes(StandardCharsets.UTF_8);
                byte[] vb = (v == null ? "" : v).getBytes(StandardCharsets.UTF_8);
                md.update(ByteBuffer.allocate(4).putInt(kb.length).array());
                md.update(kb);
                md.update(ByteBuffer.allocate(4).putInt(vb.length).array());
                md.update(vb);
            });
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AwsException("InternalFailure", "SHA-256 unavailable", 500);
        }
    }

    /**
     * Resolves the wire EncryptionAlgorithm value. Real KMS models the enum as
     * [RSAES_OAEP_SHA_1, RSAES_OAEP_SHA_256, SM2PKE, SYMMETRIC_DEFAULT]. A null or blank
     * value falls back to the SYMMETRIC_DEFAULT default.
     */
    private static KmsKeySpec.Algorithm resolveEncryptionAlgorithm(String encryptionAlgorithm) {
        String name = (encryptionAlgorithm == null || encryptionAlgorithm.isBlank())
                ? "SYMMETRIC_DEFAULT" : encryptionAlgorithm;
        return switch (name) {
            case "SYMMETRIC_DEFAULT" -> KmsKeySpec.Algorithm.SYMMETRIC_DEFAULT;
            case "RSAES_OAEP_SHA_1" -> KmsKeySpec.Algorithm.RSAES_OAEP_SHA_1;
            case "RSAES_OAEP_SHA_256" -> KmsKeySpec.Algorithm.RSAES_OAEP_SHA_256;
            case "SM2PKE" -> throw new AwsException("UnsupportedOperationException",
                    "SM2PKE is not supported.", 400);
            default -> throw SmithyValidationErrors.validationException(
                    "Value '" + name + "' at 'encryptionAlgorithm' failed to satisfy "
                            + "constraint: Member must satisfy enum value set: "
                            + "[RSAES_OAEP_SHA_1, RSAES_OAEP_SHA_256, SM2PKE, SYMMETRIC_DEFAULT]");
        };
    }

    private static void validateKeyUsage(KmsKey key, KmsKeyUsage keyUsage, String operation) {
        if (keyUsage != key.getKeyUsage()) {
            throw new AwsException("InvalidKeyUsageException",
                    key.getArn() + " key usage is " + key.getKeyUsage() + " which is not valid for "
                            + operation + ".", 400);
        }
    }

    private static void validateAlgorithmForSpec(KmsKeySpec.Algorithm algorithm, KmsKeySpec spec) {
        if (!spec.getAlgorithm().contains(algorithm)) {
            throw new AwsException("InvalidKeyUsageException",
                    "Algorithm " + algorithm.getAlgName() + " is incompatible with key spec " + spec.name() + ".", 400);
        }
    }

    static void validateBlobLength(String member, byte[] value, int max) {
        int length = value == null ? 0 : value.length;
        if (length < 1) {
            throw SmithyValidationErrors.validationException("Value at '" + member
                    + "' failed to satisfy constraint: Member must have length greater than or equal to 1");
        }
        if (max < length) {
            throw SmithyValidationErrors.validationException("Value at '" + member
                    + "' failed to satisfy constraint: Member must have length less than or equal to " + max);
        }
    }

    private static void rejectEncryptionContextForAsymmetricKey(Map<String, String> encryptionContext) {
        if (encryptionContext != null && !encryptionContext.isEmpty()) {
            throw new AwsException("ValidationException",
                    "EncryptionContext is not supported when encrypting/decrypting with asymmetric CMKs.", 400);
        }
    }

    private static final List<String> SIGNING_ALGORITHMS = List.of(
            "RSASSA_PSS_SHA_256", "RSASSA_PSS_SHA_384", "RSASSA_PSS_SHA_512",
            "RSASSA_PKCS1_V1_5_SHA_256", "RSASSA_PKCS1_V1_5_SHA_384", "RSASSA_PKCS1_V1_5_SHA_512",
            "ECDSA_SHA_256", "ECDSA_SHA_384", "ECDSA_SHA_512", "ED25519_SHA_512", "ED25519_PH_SHA_512",
            "SM2DSA", "ML_DSA_SHAKE_256");

    private static final List<String> KEY_AGREEMENT_ALGORITHMS =
            KmsRequestShapes.enumValues("DeriveSharedSecret", "KeyAgreementAlgorithm");
    private static final List<String> ENCAPSULATION_ALGORITHMS =
            KmsRequestShapes.enumValues("Encapsulate", "EncapsulationAlgorithm");
    private static final List<String> MAC_ALGORITHMS =
            List.of("HMAC_SHA_384", "HMAC_SHA_256", "HMAC_SHA_224", "HMAC_SHA_512");

    private static final Map<KmsKeySpec.Algorithm, Integer> DIGEST_BYTES = Map.of(
            KmsKeySpec.Algorithm.RSASSA_PSS_SHA_256, 32,
            KmsKeySpec.Algorithm.RSASSA_PKCS1_V1_5_SHA_256, 32,
            KmsKeySpec.Algorithm.ECDSA_SHA_256, 32,
            KmsKeySpec.Algorithm.RSASSA_PSS_SHA_384, 48,
            KmsKeySpec.Algorithm.RSASSA_PKCS1_V1_5_SHA_384, 48,
            KmsKeySpec.Algorithm.ECDSA_SHA_384, 48,
            KmsKeySpec.Algorithm.RSASSA_PSS_SHA_512, 64,
            KmsKeySpec.Algorithm.RSASSA_PKCS1_V1_5_SHA_512, 64,
            KmsKeySpec.Algorithm.ECDSA_SHA_512, 64,
            KmsKeySpec.Algorithm.ED25519_PH_SHA_512, 64);

    public byte[] sign(String keyId, byte[] message, String algorithm, String region) {
        return sign(keyId, message, algorithm, RAW, region);
    }

    public byte[] sign(String keyId, byte[] message, String algorithm, KmsMessageType messageType, String region) {
        return signAndResolveKey(keyId, message, algorithm, messageType, region).signature();
    }

    public SignResult signAndResolveKey(String keyId, byte[] message, String algorithm, KmsMessageType messageType,
                                        String region) {
        KmsKeySpec.Algorithm signingAlgorithm = resolveSigningAlgorithm(algorithm);
        KmsKey kmsKey = resolveKey(keyId, region);
        validateKeyUsage(kmsKey, KmsKeyUsage.SIGN_VERIFY, "Sign");
        validateKeyIsUsableForCryptoOperations(kmsKey);
        validateAlgorithmForSpec(signingAlgorithm, kmsKey.getKeySpec());
        validateDigestLength(signingAlgorithm, messageType, message);
        try {
            return new SignResult(keyTypes.of(kmsKey.getKeySpec()).sign(kmsKey, message, signingAlgorithm, messageType),
                    kmsKey.getArn());
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InternalFailure", "Failed to sign message: " + e.getMessage(), 500);
        }
    }

    private static void validateDigestLength(KmsKeySpec.Algorithm algorithm, KmsMessageType messageType,
                                             byte[] message) {
        Integer expected = DIGEST_BYTES.get(algorithm);
        if (messageType == KmsMessageType.DIGEST && expected != null && expected != message.length) {
            throw new AwsException("ValidationException",
                    "Digest is invalid length for algorithm " + algorithm.getAlgName() + ".", 400);
        }
    }

    private static KmsKeySpec.Algorithm resolveSigningAlgorithm(String algorithm) {
        if (!"SYMMETRIC_DEFAULT".equals(algorithm)) {
            validateEnumMember("signingAlgorithm", algorithm, SIGNING_ALGORITHMS);
        }
        return KmsKeySpec.Algorithm.valueOf(algorithm);
    }

    static void validateEnumMember(String member, String value, List<String> allowed) {
        if (value == null) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull(member));
        }
        if (!allowed.contains(value)) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + value + "' at '" + member + "' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: ["
                            + String.join(", ", allowed) + "]");
        }
    }

    public void verify(String keyId, byte[] message, byte[] signature, String algorithm, String region) {
        verify(keyId, message, signature, algorithm, RAW, region);
    }

    public void verify(String keyId, byte[] message, byte[] signature, String algorithm, KmsMessageType messageType, String region) {
        verifyAndResolveKey(keyId, message, signature, algorithm, messageType, region);
    }

    public VerifyResult verifyAndResolveKey(String keyId, byte[] message, byte[] signature, String algorithm,
                                            KmsMessageType messageType, String region) {
        KmsKeySpec.Algorithm signingAlgorithm = resolveSigningAlgorithm(algorithm);
        KmsKey kmsKey = resolveKey(keyId, region);
        validateKeyUsage(kmsKey, KmsKeyUsage.SIGN_VERIFY, "Verify");
        validateKeyIsUsableForCryptoOperations(kmsKey);
        validateAlgorithmForSpec(signingAlgorithm, kmsKey.getKeySpec());
        validateDigestLength(signingAlgorithm, messageType, message);
        boolean valid;
        try {
            valid = keyTypes.of(kmsKey.getKeySpec()).verify(kmsKey, message, signature, signingAlgorithm, messageType);
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InternalFailure", "Failed to verify signature: " + e.getMessage(), 500);
        }
        if (!valid) {
            throw new AwsException("KMSInvalidSignatureException", null, 400);
        }
        return new VerifyResult(kmsKey.getArn());
    }

    public byte[] generateMac(String keyId, byte[] message, String algorithm, String region) {
        KmsKey kmsKey = validateMacOperationKey(keyId, algorithm, "GenerateMac", region);
        return generateMac(kmsKey, message, algorithm);
    }

    public GenerateMacResult generateMacAndResolveKey(String keyId, byte[] message, String algorithm, String region) {
        KmsKey kmsKey = validateMacOperationKey(keyId, algorithm, "GenerateMac", region);
        return new GenerateMacResult(generateMac(kmsKey, message, algorithm), kmsKey.getArn());
    }

    private byte[] generateMac(KmsKey kmsKey, byte[] message, String algorithm) {
        validateBlobLength("message", message, MAX_PLAINTEXT_BYTES);

        try {
            return keyTypes.of(kmsKey.getKeySpec()).generateMac(kmsKey, message, algorithm);
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InternalFailure", "Failed to generate MAC: " + e.getMessage(), 500);
        }
    }

    public void verifyMac(String keyId, byte[] message, byte[] mac, String algorithm, String region) {
        validateBlobLength("mac", mac, MAX_CIPHERTEXT_BYTES);
        KmsKey kmsKey = validateMacOperationKey(keyId, algorithm, "VerifyMac", region);
        verifyMac(kmsKey, message, mac, algorithm);
    }

    public VerifyMacResult verifyMacAndResolveKey(String keyId, byte[] message, byte[] mac, String algorithm, String region) {
        validateBlobLength("mac", mac, MAX_CIPHERTEXT_BYTES);
        KmsKey kmsKey = validateMacOperationKey(keyId, algorithm, "VerifyMac", region);
        verifyMac(kmsKey, message, mac, algorithm);
        return new VerifyMacResult(kmsKey.getArn());
    }

    private void verifyMac(KmsKey kmsKey, byte[] message, byte[] mac, String algorithm) {
        byte[] expected = generateMac(kmsKey, message, algorithm);
        if (!MessageDigest.isEqual(expected, mac)) {
            throw new AwsException("KMSInvalidMacException", null, 400);
        }
    }

    /**
     * The raw secret the key {@code keyId} names, of KEY_AGREEMENT usage, shares with the holder of
     * {@code peerPublicKey}, a DER-encoded public key on the same curve.
     */
    SharedSecret deriveSharedSecret(String keyId, String algorithm, byte[] peerPublicKey, String region) {
        validateEnumMember("keyAgreementAlgorithm", algorithm, KEY_AGREEMENT_ALGORITHMS);
        KmsKey kmsKey = resolveKey(keyId, region);
        validateKeyUsage(kmsKey, KmsKeyUsage.KEY_AGREEMENT, "DeriveSharedSecret");
        validateKeyIsUsableForCryptoOperations(kmsKey);
        try {
            return new SharedSecret(keyTypes.of(kmsKey.getKeySpec()).deriveSharedSecret(kmsKey, peerPublicKey),
                    kmsKey.getArn(), kmsKey.getOrigin());
        } catch (GeneralSecurityException e) {
            LOG.debugv(e, "Could not derive a shared secret with key {0}", kmsKey.getKeyId());
            throw new AwsException("ValidationException", "PublicKey must be a DER-encoded X.509 public key on the "
                    + "same elliptic curve as the KMS key, " + kmsKey.getKeySpec() + ".", 400);
        }
    }

    /** A new shared secret, encapsulated with the public key of the ML-KEM key {@code keyId} names. */
    EncapsulatedSecret encapsulate(String keyId, String algorithm, String region) {
        KmsKey kmsKey = encapsulationKey(keyId, algorithm, "Encapsulate", region);
        try {
            KmsKeyType.Encapsulated result = keyTypes.of(kmsKey.getKeySpec()).encapsulate(kmsKey);
            return new EncapsulatedSecret(result.secret(), result.ciphertext(), kmsKey.getArn());
        } catch (IOException e) {
            throw new AwsException("InternalFailure", "Failed to encapsulate: " + e.getMessage(), 500);
        }
    }

    /** The shared secret {@code ciphertext} holds, recovered with the ML-KEM key {@code keyId} names. */
    SharedSecret decapsulate(String keyId, String algorithm, byte[] ciphertext, String region) {
        KmsKey kmsKey = encapsulationKey(keyId, algorithm, "Decapsulate", region);
        try {
            return new SharedSecret(keyTypes.of(kmsKey.getKeySpec()).decapsulate(kmsKey, ciphertext),
                    kmsKey.getArn(), kmsKey.getOrigin());
        } catch (IOException e) {
            throw new AwsException("InternalFailure", "Failed to decapsulate: " + e.getMessage(), 500);
        }
    }

    private KmsKey encapsulationKey(String keyId, String algorithm, String operation, String region) {
        validateEnumMember("encapsulationAlgorithm", algorithm, ENCAPSULATION_ALGORITHMS);
        KmsKey kmsKey = resolveKey(keyId, region);
        validateKeyUsage(kmsKey, KmsKeyUsage.ENCAPSULATE_DECAPSULATE, operation);
        validateKeyIsUsableForCryptoOperations(kmsKey);
        return kmsKey;
    }

    private KmsKey validateMacOperationKey(String keyId, String algorithm, String operation, String region) {
        validateEnumMember("macAlgorithm", algorithm, MAC_ALGORITHMS);
        KmsKey kmsKey = resolveKey(keyId, region);
        validateKeyUsage(kmsKey, KmsKeyUsage.GENERATE_VERIFY_MAC, operation);
        validateKeyIsUsableForCryptoOperations(kmsKey);
        validateAlgorithmForSpec(KmsKeySpec.Algorithm.valueOf(algorithm), kmsKey.getKeySpec());
        return kmsKey;
    }


    /** Generates a data key for another service, recording the use as the overload with a context does. */
    public Map<String, Object> generateDataKey(String keyId, String keySpec, Integer numberOfBytes, String region) {
        return generateDataKey(keyId, keySpec, numberOfBytes, Map.of(), region);
    }

    /**
     * Generates a data key for another service using the key on its caller's behalf (Cognito's custom sender codes),
     * recording the use as {@link #encrypt(String, byte[], Map, String)} does.
     */
    public Map<String, Object> generateDataKey(String keyId, String keySpec, Integer numberOfBytes,
                                               Map<String, String> encryptionContext, String region) {
        Map<String, Object> dataKey = generateDataKey(keyId, keySpec, numberOfBytes, encryptionContext, region,
                "GenerateDataKey");
        recordUse("GenerateDataKey", (String) dataKey.get("KeyId"));
        return dataKey;
    }

    Map<String, Object> generateDataKeyWithoutPlaintext(String keyId, String keySpec, Integer numberOfBytes,
                                                        Map<String, String> encryptionContext, String region) {
        Map<String, Object> dataKey = generateDataKey(keyId, keySpec, numberOfBytes, encryptionContext, region,
                "GenerateDataKeyWithoutPlaintext");
        dataKey.remove("Plaintext");
        return dataKey;
    }

    /** What a data key request needs of its key: one for encryption, enabled and symmetric. */
    private static void requireDataKeyUsable(KmsKey key, String operation) {
        validateKeyUsage(key, KmsKeyUsage.ENCRYPT_DECRYPT, operation);
        validateKeyIsUsableForCryptoOperations(key);
        if (KmsKeySpec.SYMMETRIC_DEFAULT != key.getKeySpec()) {
            throw new AwsException("InvalidKeyUsageException",
                    "You cannot generate a data key with an asymmetric CMK", 400);
        }
    }

    /**
     * Why KMS refuses a {@code GenerateDataKey} request another service makes on the key {@code keyIdOrArn} names, for
     * the key itself whoever asks: none held under the name, or one that is not a symmetric encryption key or not
     * enabled, as {@link #generateDataKey} refuses it. Empty for a key such a request may be made on. Nothing is
     * generated or recorded. A key id or alias name is read in the account and Region given, an ARN in its own.
     */
    public Optional<KeyRefusal> dataKeyRefusal(String keyIdOrArn, String accountId, String region) {
        String account = accountId;
        String inRegion = region;
        if (AwsArnUtils.isArnFor(keyIdOrArn, "kms")) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(keyIdOrArn);
            account = arn.accountId();
            inRegion = arn.region();
        }
        String keyRegion = inRegion;
        return RequestScopes.callAs(account, () -> {
            KmsKey key;
            try {
                key = resolveKey(keyIdOrArn, keyRegion);
            } catch (AwsException e) {
                return Optional.of(new KeyRefusal(null, e));
            }
            try {
                requireDataKeyUsable(key, "GenerateDataKey");
                return Optional.<KeyRefusal>empty();
            } catch (AwsException e) {
                return Optional.of(new KeyRefusal("Enabled".equals(key.getKeyState()) ? null : key.getKeyState(), e));
            }
        });
    }

    /**
     * Why KMS refuses a request for the key it names ({@link #dataKeyRefusal}).
     *
     * @param keyState the state of a key that is not enabled, such as {@code Disabled} or {@code PendingDeletion};
     *                 null for an enabled key, refused for its kind, and for a key KMS holds nothing under
     * @param error    what KMS answers the request with
     */
    public record KeyRefusal(String keyState, AwsException error) {
    }

    /**
     * A data key for the handler's {@code operation}, whose use the handler records unless the request is a dry run.
     */
    Map<String, Object> generateDataKey(String keyId, String keySpec, Integer numberOfBytes,
                                        Map<String, String> encryptionContext, String region, String operation) {
        KmsKey key = resolveKey(keyId, region);
        if ((keySpec == null) == (numberOfBytes == null)) {
            throw new AwsException("ValidationException", "Please specify either number of bytes or key spec.", 400);
        }
        requireDataKeyUsable(key, operation);
        int len = keySpec == null ? numberOfBytes : "AES_128".equals(keySpec) ? 16 : 32;

        byte[] plaintext = new byte[len];
        secureRandom.nextBytes(plaintext);

        EncryptResult encrypted = encrypt(keyId, plaintext, encryptionContext, null, region, operation);

        Map<String, Object> result = new HashMap<>();
        result.put("Plaintext", plaintext);
        result.put("CiphertextBlob", encrypted.ciphertext());
        result.put("KeyId", encrypted.keyArn());
        return result;
    }

    public DataKeyPair generateDataKeyPair(String keyId, String keyPairSpec, Map<String, String> encryptionContext,
                                           String region) {
        return generateDataKeyPair(keyId, keyPairSpec, encryptionContext, region, "GenerateDataKeyPair");
    }

    DataKeyPair generateDataKeyPairWithoutPlaintext(String keyId, String keyPairSpec,
                                                    Map<String, String> encryptionContext, String region) {
        DataKeyPair pair = generateDataKeyPair(keyId, keyPairSpec, encryptionContext, region,
                "GenerateDataKeyPairWithoutPlaintext");
        return new DataKeyPair(null, pair.privateKeyCiphertextBlob(), pair.publicKey(), pair.keyArn(),
                pair.keyPairSpec());
    }

    // The pair is generated with the same code that creates asymmetric KMS keys of that spec, but is
    // never stored: only its private key, encrypted under the symmetric KMS key, leaves this method.
    private DataKeyPair generateDataKeyPair(String keyId, String keyPairSpec, Map<String, String> encryptionContext,
                                            String region, String operation) {
        KmsKey key = resolveKey(keyId, region);
        validateKeyUsage(key, KmsKeyUsage.ENCRYPT_DECRYPT, operation);
        validateKeyIsUsableForCryptoOperations(key);
        if (KmsKeySpec.SYMMETRIC_DEFAULT != key.getKeySpec()) {
            throw new AwsException("InvalidKeyUsageException", "You cannot generate a data key pair with an asymmetric CMK", 400);
        }

        KmsKey pair = new KmsKey();
        pair.setKeySpec(KmsKeySpec.valueOf(keyPairSpec));
        generateKeyMaterial(pair, region);
        byte[] privateKey = Base64.getDecoder().decode(pair.getPrivateKeyEncoded());
        byte[] publicKey = Base64.getDecoder().decode(pair.getPublicKeyEncoded());

        EncryptResult encrypted = encrypt(keyId, privateKey, encryptionContext, null, region, operation);
        return new DataKeyPair(privateKey, encrypted.ciphertext(), publicKey, encrypted.keyArn(), keyPairSpec);
    }

    // ──────────────────────────── Tags ────────────────────────────

    public Page<Map.Entry<String, String>> listResourceTags(String keyId, String region, String marker, Integer limit) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            // Detach the entries while holding the same lock as TagResource and UntagResource.
            List<Map.Entry<String, String>> tags = key.getTags().entrySet().stream().map(Map.Entry::copyOf).toList();
            return page(tags, Map.Entry::getKey, "ListResourceTags\n" + key.getArn(), marker,
                    limit == null ? MAX_LIST_RESOURCE_TAGS_LIMIT : limit, MAX_LIST_RESOURCE_TAGS_LIMIT);
        }
    }

    public void tagResource(String keyId, Map<String, String> tags, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            requireNotPendingDeletion(key);
            ReservedTags.rejectReservedTagsOnUpdate(tags);
            key.getTags().putAll(tags);
            keyStore.put(region + "::" + key.getKeyId(), key);
        }
    }

    public void untagResource(String keyId, List<String> tagKeys, String region) {
        String storedKeyId = resolveStoredKeyId(keyId, region);
        synchronized (backingKeyMaterialLocks.lockFor(storedKeyId)) {
            KmsKey key = resolveKey(keyId, storedKeyId, region);
            requireCustomerManaged(key);
            requireNotPendingDeletion(key);
            tagKeys.forEach(key.getTags()::remove);
            keyStore.put(region + "::" + key.getKeyId(), key);
        }
    }

    // ──────────────────────────── Helpers ────────────────────────────

    private KmsKey resolveKey(String keyIdOrArn, String region) {
        return resolveKey(keyIdOrArn, resolveStoredKeyId(keyIdOrArn, region), region);
    }

    private KmsKey resolveKey(String keyIdOrArn, String keyId, String region) {
        synchronized (backingKeyMaterialLocks.lockFor(keyId)) {
            KmsKey key = keyStore.get(region + "::" + keyId)
                    .orElseThrow(() -> keyNotFound(keyIdOrArn, keyId, region));
            key = expireImportedKeyMaterialIfDue(key, region);
            key = ensureBackingKeyMaterial(key, region);
            return key;
        }
    }

    /**
     * The stored ARN of the key a request names by its id, an alias name, an alias ARN or a key
     * ARN, or empty when the account holds no such key in the region. The enforcement filter reads
     * this rather than {@link #resolveKey}: an operation naming no key the account holds answers
     * its own {@code NotFoundException} whether a policy allows it or not, so the check keeps its
     * permissive fallback instead of refusing the request before the handler can.
     */
    public Optional<String> findKeyArn(String keyIdOrArn, String region) {
        if (keyIdOrArn == null || keyIdOrArn.isBlank()) {
            return Optional.empty();
        }
        try {
            return keyStore.get(region + "::" + resolveStoredKeyId(keyIdOrArn, region))
                    .map(KmsKey::getArn)
                    .filter(arn -> !arn.isBlank());
        } catch (AwsException e) {
            return Optional.empty();
        }
    }

    /**
     * The stored ARN of the key {@code keyIdOrArn} names in {@code accountId}'s {@code region}, whoever is calling: a
     * key id or an alias name resolved in that account, or a key or alias ARN read in the account and Region it names.
     * The enforcement filter reads this for a key another service's resource records, which may be another account's
     * (a shared snapshot's). A reserved {@code alias/aws/<service>} names AWS's managed key of that service in the
     * account, the caller's or another's, which every account has whether anything read it before or not. Empty when
     * that account holds no such key.
     */
    public Optional<String> findKeyArnOfAccount(String keyIdOrArn, String accountId, String region) {
        if (keyIdOrArn == null || keyIdOrArn.isBlank() || accountId == null || region == null) {
            return Optional.empty();
        }
        String account = accountId;
        String inRegion = region;
        String id = keyIdOrArn;
        if (AwsArnUtils.isArnFor(keyIdOrArn, "kms")) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(keyIdOrArn);
            account = arn.accountId();
            inRegion = arn.region();
            id = arn.resource();
        }
        if (id.startsWith("alias/")) {
            if (AwsManagedKeys.isReservedAlias(id)) {
                // AWS's own key under alias/aws/<service> is in every account, read or not, as listKeys finds it.
                ensureAwsManagedKeys(account, inRegion);
            }
            String owner = account;
            String aliasStorageKey = inRegion + "::" + id;
            Optional<String> target = KmsAliasReads.target(account, inRegion, id,
                    () -> ofAccount(aliasStore, owner, aliasStorageKey).map(KmsAlias::getTargetKeyId));
            if (target.isEmpty()) {
                return Optional.empty();
            }
            id = target.get();
        } else if (id.startsWith("key/")) {
            id = id.substring("key/".length());
        } else if (AwsArnUtils.isArnFor(keyIdOrArn, "kms")) {
            // A KMS ARN of neither an alias nor a key names no key, as the operation reads it.
            return Optional.empty();
        }
        return ofAccount(keyStore, account, inRegion + "::" + id).map(KmsKey::getArn).filter(arn -> !arn.isBlank());
    }

    /**
     * Whether the key {@code keyArn} names, read in the account and Region of the ARN, is one AWS manages
     * ({@code KeyManager} {@code AWS}).
     */
    public boolean isAwsManagedKey(String keyArn) {
        return keyAt(keyArn).map(key -> AWS_KEY_MANAGER.equals(key.getKeyManager())).orElse(false);
    }

    /**
     * Whether the key {@code keyArn} names is the AWS managed key of {@code service}: one AWS manages that the alias the
     * KMS developer guide reserves for the service's key ({@code alias/aws/<service>}) names in the key's account and
     * Region.
     */
    public boolean isAwsManagedKeyOf(String keyArn, String service) {
        if (!isAwsManagedKey(keyArn)) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(keyArn);
        String alias = "alias/" + KmsRequestShapes.managedKeyPolicy().aliasPrefix() + service;
        return findKeyArnOfAccount(alias, arn.accountId(), arn.region()).filter(keyArn::equals).isPresent();
    }

    /**
     * Whether the key {@code keyArn} names, read in the account and Region of the ARN, is one KMS uses for a
     * cryptographic request: enabled, neither disabled nor pending deletion, which KMS refuses one with.
     */
    public boolean isEnabledKey(String keyArn) {
        return keyAt(keyArn).map(key -> "Enabled".equals(key.getKeyState())).orElse(false);
    }

    /** The error a cryptographic operation on the key {@code keyArn} fails with for its state; empty for none. */
    public Optional<AwsException> unusableError(String keyArn) {
        return keyAt(keyArn).flatMap(key -> {
            try {
                validateKeyIsUsableForCryptoOperations(key);
                return Optional.empty();
            } catch (AwsException refused) {
                return Optional.of(refused);
            }
        });
    }

    /**
     * Records a successful use of the key {@code keyArn} by {@code operation}, a KMS request of its own, such as one
     * another service makes on the caller's behalf, as {@link #recordUses} records one, with its own request ID.
     */
    public void recordUse(String operation, String keyArn) {
        recordUses(operation, Collections.singletonList(keyArn), AwsRequestIds.mint());
    }

    /**
     * Records a successful use of each key {@code keyArns} names, skipping a null one, by {@code operation} as its last
     * one, at the present time, where the request condition key table gives the operation's use as one the key's
     * record holds ({@link ElapsedConditionKeys#recordedResources}), in the account and Region of the ARN. Each use
     * carries {@code requestId}, the ID of the one KMS request that made them all, and the ID of the request's
     * CloudTrail event in the key owner's account, one event for every key of an account, as botocore says of
     * ReEncrypt's two keys: "Usage information is recorded for both keys independently, each with the CloudTrail event
     * ID from the respective key owner's account". The use is a value of its own, apart from the key, which the next
     * use replaces whole: a policy check reading it meanwhile reads the last use before or after this one, never this
     * one's operation with another one's date, and a later use already recorded is kept.
     */
    public void recordUses(String operation, List<String> keyArns, String requestId) {
        if (ElapsedConditionKeys.recordedResources("kms:" + operation).isEmpty()) {
            return;
        }
        Map<String, String> eventIds = new HashMap<>();
        for (String keyArn : keyArns) {
            if (keyArn != null) {
                recordUse(operation, keyArn, requestId, eventIds);
            }
        }
    }

    private void recordUse(String operation, String keyArn, String requestId, Map<String, String> eventIds) {
        Optional<KmsKey> key = keyAt(keyArn);
        if (key.isEmpty()) {
            LOG.warnv("No KMS key {0} to record its use by {1} on", keyArn, operation);
            return;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(keyArn);
        String eventId = eventIds.computeIfAbsent(arn.accountId(), account -> UUID.randomUUID().toString());
        String storageKey = arn.region() + "::" + key.get().getKeyId();
        synchronized (backingKeyMaterialLocks.lockFor(key.get().getKeyId())) {
            long now = Instant.now().toEpochMilli();
            if (ofAccount(usageStore, arn.accountId(), storageKey).map(KmsKeyLastUse::getDate).orElse(0L) <= now) {
                AccountAwareStorageBackend.putInAccount(usageStore, arn.accountId(), storageKey,
                        new KmsKeyLastUse(operation, now, requestId, eventId));
            }
        }
    }

    /**
     * The records botocore gives the key {@code keyArn} names, read in the account and Region of the ARN, by member as
     * botocore names it in each, as DescribeKey and GetKeyLastUsage give them. Its {@code KeyMetadata}'s properties:
     * its {@code KeySpec}, {@code KeyUsage}, {@code Origin}, {@code KeyManager} and {@code MultiRegion}, and for a
     * multi-Region key its
     * {@code MultiRegionConfiguration.MultiRegionKeyType}. And GetKeyLastUsage's record, its dates as ISO-8601
     * instants: its creation date, the date tracking started, which botocore gives as that date "or the date the KMS
     * key was created, whichever is later", and its last use, where it was used since. Empty when that account holds
     * no such key, or for an alias.
     */
    public Map<String, String> keyRecord(String keyArn) {
        return keyAt(keyArn).map(key -> keyRecord(key, AwsArnUtils.parse(keyArn))).orElse(Map.of());
    }

    /**
     * {@link #keyRecord}, each member's value a list of one, with what ListAliases answers for the key: the name of
     * each alias associated with it, in the account and Region of the ARN, in its {@code Aliases.AliasName}, left out
     * where it has none. All read from the one key the ARN names, so no member is of another version of it.
     */
    public Map<String, List<String>> keyRecordValues(String keyArn) {
        Optional<KmsKey> found = keyAt(keyArn);
        if (found.isEmpty()) {
            return Map.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(keyArn);
        Map<String, List<String>> record = new LinkedHashMap<>();
        keyRecord(found.get(), arn).forEach((member, value) -> record.put(member, List.of(value)));
        List<String> aliases = aliasNames(found.get(), arn);
        if (!aliases.isEmpty()) {
            record.put("Aliases.AliasName", aliases);
        }
        return record;
    }

    /** The name of each alias in the account and Region of {@code arn} pointing at {@code key}, sorted. */
    private List<String> aliasNames(KmsKey key, AwsArnUtils.Arn arn) {
        String prefix = arn.region() + "::";
        return allOfAccount(aliasStore, arn.accountId(), k -> k.startsWith(prefix)).stream()
                .filter(alias -> key.getKeyId().equals(alias.getTargetKeyId()))
                .map(KmsAlias::getAliasName).sorted().toList();
    }

    private Map<String, String> keyRecord(KmsKey key, AwsArnUtils.Arn arn) {
        Map<String, String> record = new LinkedHashMap<>();
        record.put("KeySpec", key.getKeySpec().name());
        record.put("KeyUsage", key.getKeyUsage().name());
        record.put("Origin", key.getOrigin());
        record.put("KeyManager", key.getKeyManager());
        record.put("MultiRegion", String.valueOf(key.isMultiRegion()));
        if (key.isMultiRegion()) {
            record.put("MultiRegionConfiguration.MultiRegionKeyType", key.getMultiRegionKeyType());
        }
        KeyLastUsage usage = lastUsage(key, arn);
        record.put("KeyCreationDate", Instant.ofEpochSecond(usage.creationDate()).toString());
        record.put("TrackingStartDate", Instant.ofEpochSecond(usage.trackingStartDate()).toString());
        if (usage.lastUse() != null) {
            record.put("KeyLastUsage.Operation", usage.lastUse().getOperation());
            record.put("KeyLastUsage.Timestamp", Instant.ofEpochMilli(usage.lastUse().getDate()).toString());
        }
        return record;
    }

    /**
     * What GetKeyLastUsage answers for the key {@code keyId} names in the caller's account and {@code region}, by its
     * key ID or key ARN ({@link #lastUsage}).
     */
    public KeyLastUsage getKeyLastUsage(String keyId, String region) {
        KmsKey key = resolveKey(keyId, region);
        return lastUsage(key, AwsArnUtils.parse(key.getArn()));
    }

    /**
     * The use of {@code key}, stored under {@code arn}'s account and Region, as GetKeyLastUsage gives it: its creation
     * date, the date tracking started, which botocore gives as that date "or the date the KMS key was created,
     * whichever is later", both in epoch seconds, and its last use, where it was used since.
     */
    private KeyLastUsage lastUsage(KmsKey key, AwsArnUtils.Arn arn) {
        return new KeyLastUsage(key.getKeyId(), key.getCreationDate(),
                Math.max(trackingStart(key, arn), key.getCreationDate()),
                ofAccount(usageStore, arn.accountId(), arn.region() + "::" + key.getKeyId()).orElse(null));
    }

    /**
     * GetKeyLastUsage's answer for a key: its key ID, its creation date and the date tracking started in epoch
     * seconds, and its last use, null where it was not used since tracking started.
     */
    public record KeyLastUsage(String keyId, long creationDate, long trackingStartDate, KmsKeyLastUse lastUse) {}

    /**
     * When KMS began recording the use of {@code key}, in epoch seconds: its creation for a key made since, and for a
     * key stored before, the first time its record is read, or its last use where one was recorded before then, so
     * that a use it reports is never one from before its tracking started. It is stored with the key so that it holds
     * across restarts.
     */
    private long trackingStart(KmsKey key, AwsArnUtils.Arn arn) {
        if (key.getTrackingStartDate() > 0) {
            return key.getTrackingStartDate();
        }
        String storageKey = arn.region() + "::" + key.getKeyId();
        synchronized (backingKeyMaterialLocks.lockFor(key.getKeyId())) {
            KmsKey current = ofAccount(keyStore, arn.accountId(), storageKey).orElse(key);
            if (current.getTrackingStartDate() > 0) {
                return current.getTrackingStartDate();
            }
            long start = Instant.now().getEpochSecond();
            Optional<KmsKeyLastUse> used = ofAccount(usageStore, arn.accountId(), storageKey);
            if (used.isPresent()) {
                start = Math.min(start, Math.floorDiv(used.get().getDate(), 1000L));
            }
            KmsKey stamped = new KmsKey(current);
            stamped.setTrackingStartDate(start);
            AccountAwareStorageBackend.putInRecordAccount(keyStore, arn.accountId(), storageKey, stamped);
            return stamped.getTrackingStartDate();
        }
    }

    /** The key a key ARN names, read in the account and Region of the ARN, whoever is calling. */
    private Optional<KmsKey> keyAt(String keyArn) {
        if (!AwsArnUtils.isArnFor(keyArn, "kms")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(keyArn);
        return arn.resource().startsWith("key/")
                ? ofAccount(keyStore, arn.accountId(), arn.region() + "::" + arn.resource().substring("key/".length()))
                : Optional.empty();
    }

    /**
     * The tags of the key {@code keyArn} names, read in the account and Region of the ARN, whoever is calling; none
     * when that account holds no such key, or for an alias.
     */
    public Map<String, String> findKeyTags(String keyArn) {
        return keyAt(keyArn).map(KmsKey::getTags).filter(Objects::nonNull)
                .<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    /**
     * The key policy of the key {@code keyArn} names, read in the account and Region of the ARN, whoever is calling,
     * which IAM evaluates as the key's resource policy; empty when that account holds no such key, or for an alias.
     */
    public Optional<String> findKeyPolicy(String keyArn) {
        return keyAt(keyArn).map(key -> {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(keyArn);
            return policyOf(key, arn.accountId(), arn.region());
        }).filter(policy -> policy != null && !policy.isBlank());
    }

    /**
     * What {@code accountId} stores under {@code key}, an entry written before accounts were kept apart included; a
     * store that keeps no accounts apart holds the caller's alone.
     */
    private <V> Optional<V> ofAccount(StorageBackend<String, V> store, String accountId, String key) {
        if (store instanceof AccountAwareStorageBackend<V> accounts) {
            return accounts.getForAccount(accountId, key).or(() -> accounts.getLegacyForAccount(accountId, key));
        }
        return holdsAlone(accountId) ? store.get(key) : Optional.empty();
    }

    /** As {@link #ofAccount}, every entry {@code accountId} stores under a key {@code keyFilter} accepts. */
    private <V> List<V> allOfAccount(StorageBackend<String, V> store, String accountId, Predicate<String> keyFilter) {
        if (store instanceof AccountAwareStorageBackend<V>) {
            return AccountAwareStorageBackend.readAllInAccount(store, accountId, keyFilter);
        }
        return holdsAlone(accountId) ? store.scan(keyFilter) : List.of();
    }

    /** Whether {@code accountId} is the caller's, whose entries alone a store keeping no accounts apart holds. */
    private boolean holdsAlone(String accountId) {
        return accountId.equals(regionResolver.getAccountId());
    }

    /**
     * The stored ARN of the key the grant a retirement or a revocation acts on belongs to: the
     * grant its {@code GrantToken} names when the request carries one, and otherwise the grant
     * its {@code GrantId} names, or empty when the account holds no such grant in the region.
     * The enforcement filter reads this rather than {@link #retireGrant} and
     * {@link #revokeGrant}: a request naming no grant the account holds answers its own error
     * ({@code InvalidGrantTokenException} for a token, {@code NotFoundException} for an id) whether a
     * policy allows it or not, so the check keeps its
     * permissive fallback instead of refusing the request before the handler can. The token wins
     * over the id exactly as {@link #retireGrant} resolves the grant it deletes.
     */
    public Optional<String> findGrantKeyArn(String grantToken, String grantId, String region) {
        return findNamedGrant(grantToken, grantId, region)
                .map(KmsGrant::getKeyArn)
                .filter(arn -> !arn.isBlank());
    }

    /**
     * The grant a retirement or a revocation names, found as {@link #findGrantKeyArn} finds it: by its
     * {@code GrantToken} when the request carries one, and otherwise by its {@code GrantId}; empty when the account
     * holds no such grant in the region.
     */
    public Optional<KmsGrant> findNamedGrant(String grantToken, String grantId, String region) {
        if (grantToken != null && !grantToken.isBlank()) {
            return findGrantByToken(grantToken, region);
        }
        if (grantId == null || grantId.isBlank()) {
            return Optional.empty();
        }
        return grantStore.get(region + "::" + grantId);
    }

    /**
     * The grants on the key {@code keyArn} names, read in the account and Region of the ARN, whoever is calling, which
     * IAM evaluates beside the key's policy; none when that account holds no such key, or for an alias.
     */
    public List<KmsGrant> findKeyGrants(String keyArn) {
        Optional<KmsKey> key = keyAt(keyArn);
        if (key.isEmpty()) {
            return List.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(keyArn);
        String prefix = arn.region() + "::";
        return AccountAwareStorageBackend.readAllInAccount(grantStore, arn.accountId(), k -> k.startsWith(prefix))
                .stream()
                .filter(grant -> key.get().getKeyId().equals(grant.getKeyId()))
                .toList();
    }

    /** The grant a token names in a region, from the same scan the token-based retirement uses. */
    private Optional<KmsGrant> findGrantByToken(String grantToken, String region) {
        String prefix = region + "::";
        return grantStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(grant -> grantToken.equals(grant.getGrantToken()))
                .findFirst();
    }

    /** Drops the request's read of the caller's alias {@code aliasName}, which it has just written. */
    private void forgetAliasRead(String region, String aliasName) {
        KmsAliasReads.forget(regionResolver.getAccountId(), region, aliasName);
    }

    /**
     * The stored key id a request's identifier names, resolving an alias name or an alias ARN to
     * the key it points at and a key ARN to the id after its {@code key/}, and refusing an ARN from
     * another region as the crypto paths refuse it.
     */
    private String resolveStoredKeyId(String keyIdOrArn, String region) {
        Optional<String> aliasName = aliasName(keyIdOrArn);
        if (aliasName.filter(AwsManagedKeys::isReservedAlias).isPresent()) {
            ensureAwsManagedKeys(region);
        }
        if (AwsArnUtils.isArnFor(keyIdOrArn, "kms")) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(keyIdOrArn);
            if (!region.equals(arn.region())) {
                throw new AwsException("NotFoundException", "Invalid arn " + arn.region(), 400);
            }
            // KMS serves the caller's own keys only, so another account's key is never usable here;
            // without this the store would answer with the caller's own key or alias of that name.
            if (!arn.accountId().equals(regionResolver.getAccountId())) {
                throw new AwsException("NotFoundException", arn.resource().startsWith("alias/")
                        ? "Alias " + keyIdOrArn + " is not found."
                        : "Key '" + keyIdOrArn + "' does not exist", 400);
            }
        }
        if (aliasName.isPresent()) {
            String name = aliasName.get();
            return KmsAliasReads.target(regionResolver.getAccountId(), region, name,
                    () -> aliasStore.get(region + "::" + name).map(KmsAlias::getTargetKeyId))
                    .orElseThrow(() -> aliasNotFound(name, region));
        }
        if (AwsArnUtils.isArnFor(keyIdOrArn, "kms")) {
            // A key ARN names the id after "key/" and nothing more. Reading "key/x/<id>" as <id> would serve a key
            // the policy check, which reads the ARN as written, finds no key for, so a Deny on the key never fired.
            // A KMS ARN of neither an alias nor a key names nothing, though its resource may spell an override id.
            String resource = AwsArnUtils.parse(keyIdOrArn).resource();
            if (!resource.startsWith("key/")) {
                throw invalidKeyId(keyIdOrArn);
            }
            return resource.substring("key/".length());
        }
        return keyIdOrArn;
    }

    /**
     * Refuses an alias in a key member of {@code operation}'s request that takes none, {@code member} giving each
     * member's value, null where the request has none: with InvalidArnException where the model gives the operation
     * one, and as a key ID naming no key where it gives NotFoundException alone ({@link KmsRequestShapes}). A request
     * a CloudFormation stack makes is refused the same way.
     */
    public static void refuseAliases(String operation, Function<String, String> member) {
        if (aliasIn(KmsRequestShapes.aliasRefused(operation), member).isPresent()) {
            throw new AwsException("InvalidArnException", "Key Aliases are not supported for this operation.", 400);
        }
        Optional<String> namesNoKey = aliasIn(KmsRequestShapes.aliasNamesNoKey(operation), member);
        if (namesNoKey.isPresent()) {
            throw invalidKeyId(namesNoKey.get());
        }
    }

    /** The first value of {@code members} that names an alias, as {@code member} gives each. */
    private static Optional<String> aliasIn(List<String> members, Function<String, String> member) {
        return members.stream().map(member).filter(value -> aliasName(value).isPresent()).findFirst();
    }

    /**
     * The NotFoundException KMS answers an identifier naming no key with, "Invalid keyId" and the value quoted, or for
     * a KMS ARN its resource: a KMS ARN of neither a key nor an alias ({@link #resolveStoredKeyId}), and an alias in a
     * member that takes none where the operation gives no InvalidArnException ({@link #refuseAliases}).
     */
    private static AwsException invalidKeyId(String keyIdOrArn) {
        return new AwsException("NotFoundException", "Invalid keyId " + (AwsArnUtils.isArnFor(keyIdOrArn, "kms")
                ? AwsArnUtils.parse(keyIdOrArn).resource() : "'" + keyIdOrArn + "'"), 400);
    }

    private AwsException aliasNotFound(String aliasName, String region) {
        return aliasNotFound(regionResolver.buildArn("kms", region, aliasName));
    }

    private static AwsException aliasNotFound(String aliasArn) {
        return new AwsException("NotFoundException", "Alias " + aliasArn + " is not found.", 400);
    }

    /** The NotFoundException for {@code keyIdOrArn}, which names no key KMS holds in the account and Region. */
    static AwsException missingKeyError(String keyIdOrArn, String accountId, String region) {
        boolean whole = AwsArnUtils.isArnFor(keyIdOrArn, "kms");
        String resource = whole ? AwsArnUtils.parse(keyIdOrArn).resource() : keyIdOrArn;
        if (resource.startsWith("alias/")) {
            return aliasNotFound(whole ? keyIdOrArn
                    : AwsArnUtils.Arn.of("kms", region, accountId, resource).toString());
        }
        String keyId = whole && resource.startsWith("key/") ? resource.substring("key/".length()) : resource;
        return noSuchKey(keyIdOrArn, keyId,
                whole ? keyIdOrArn : AwsArnUtils.Arn.of("kms", region, accountId, "key/" + keyId).toString());
    }

    private static final Pattern KEY_ID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|mrk-[0-9a-fA-F]{32}");

    private AwsException keyNotFound(String keyIdOrArn, String keyId, String region) {
        return noSuchKey(keyIdOrArn, keyId, regionResolver.buildArn("kms", region, "key/" + keyId));
    }

    private static AwsException noSuchKey(String keyIdOrArn, String keyId, String keyArn) {
        if (!KEY_ID_PATTERN.matcher(keyId).matches()) {
            String shown = AwsArnUtils.isArnFor(keyIdOrArn, "kms") ? keyId : "'" + keyId + "'";
            return new AwsException("NotFoundException", "Invalid keyId " + shown, 400);
        }
        return new AwsException("NotFoundException", "Key '" + keyArn + "' does not exist", 400);
    }

    private static void validateKeyIsUsableForCryptoOperations(KmsKey key) {
        requireNotPendingDeletion(key);
        requireImportedKeyMaterial(key);
        if (!key.isEnabled()) {
            throw new AwsException(
                    "DisabledException",
                    key.getArn() + " is disabled.",
                    400
            );
        }
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (KmsKey key : keyStore.scan(k -> true)) {
            String arn = key.getArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "kms:key", "kms",
                    parsed.region(), parsed.accountId(),
                    key.getCreationDate() > 0 ? Instant.ofEpochSecond(key.getCreationDate()) : Instant.now(),
                    key.getTags() != null ? key.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("kms:key", "kms", true));
    }
}

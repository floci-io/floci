package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.Map;

/**
 * Region-scoped EBS account-level encryption defaults: whether new volumes are
 * encrypted by default and which KMS key is used when no key is specified.
 *
 * <p>LZA's SecurityStack {@code Custom::EnableEbsEncryptionByDefault} Lambda
 * calls EnableEbsEncryptionByDefault + ModifyEbsDefaultKmsKeyId on create and
 * DisableEbsEncryptionByDefault on delete; the module runner additionally reads
 * the state back with the Get variants, which fail hard on a missing KmsKeyId,
 * so the default key falls back to the AWS-managed {@code alias/aws/ebs}.</p>
 */
@ApplicationScoped
public class Ec2EbsEncryptionService {

    private static final Logger LOG = Logger.getLogger(Ec2EbsEncryptionService.class);

    /** The AWS-managed EBS key every account starts with. */
    static final String AWS_MANAGED_KEY_ALIAS = "alias/aws/ebs";

    /** The defaults every account starts with: new volumes are not encrypted by default, and take the AWS key. */
    static final EbsDefaults STARTING_DEFAULTS = new EbsDefaults(false, AWS_MANAGED_KEY_ALIAS);

    private static final String ENABLED_SUFFIX = "enabled";
    private static final String KMS_KEY_SUFFIX = "kmsKeyId";

    // key(region, setting) -> value
    private final StorageBackend<String, String> settings;
    // Looked up when a volume is created, so KMS and EC2 never wait on each other to start; null in the tests' one.
    private final Instance<KmsService> kmsServices;

    @Inject
    public Ec2EbsEncryptionService(StorageFactory storageFactory,
                                   Instance<KmsService> kmsServices) {
        this(storageFactory.create("ec2", "ec2-ebs-encryption.json", new TypeReference<Map<String, String>>() {}),
                kmsServices);
    }

    // Package-private for hermetic tests (pass an in-memory StorageBackend directly).
    Ec2EbsEncryptionService(StorageBackend<String, String> settings) {
        this(settings, null);
    }

    private Ec2EbsEncryptionService(StorageBackend<String, String> settings,
                                    Instance<KmsService> kmsServices) {
        this.settings = settings;
        this.kmsServices = kmsServices;
    }

    /**
     * The ARN of the key {@code kmsKeyId} names in {@code region} (a key ID, key ARN, alias name or alias ARN, the
     * AWS-managed {@code alias/aws/ebs} included, which KMS makes on first use), as an encrypted volume reports its key
     * on AWS (measured, 12-2026); {@code kmsKeyId} itself when KMS doesn't know the key. Read only for a volume being
     * made, so a request that makes none leaves KMS as it was.
     */
    String volumeKeyArn(String kmsKeyId, String region) {
        if (kmsKeyId == null || kmsServices == null || !kmsServices.isResolvable()) {
            return kmsKeyId;
        }
        return kmsServices.get().findKeyArn(kmsKeyId, region).orElse(kmsKeyId);
    }

    public boolean getEbsEncryptionByDefault(String region) {
        return encryptedByDefault(settings.get(key(region, ENABLED_SUFFIX)).orElse(null));
    }

    public boolean enableEbsEncryptionByDefault(String region) {
        settings.put(key(region, ENABLED_SUFFIX), "true");
        LOG.infov("Enabled EBS encryption by default in {0}", region);
        return true;
    }

    public boolean disableEbsEncryptionByDefault(String region) {
        settings.put(key(region, ENABLED_SUFFIX), "false");
        LOG.infov("Disabled EBS encryption by default in {0}", region);
        return false;
    }

    public String getEbsDefaultKmsKeyId(String region) {
        return defaultKmsKeyId(settings.get(key(region, KMS_KEY_SUFFIX)).orElse(null));
    }

    /**
     * {@link #getEbsEncryptionByDefault} and {@link #getEbsDefaultKmsKeyId} of {@code accountId}, read without moving a
     * setting stored before accounts, for a check of what a request will make before it makes it.
     */
    EbsDefaults heldEbsDefaults(String accountId, String region) {
        return new EbsDefaults(
                encryptedByDefault(AccountAwareStorageBackend.readInAccount(settings, accountId,
                        key(region, ENABLED_SUFFIX)).orElse(null)),
                defaultKmsKeyId(AccountAwareStorageBackend.readInAccount(settings, accountId,
                        key(region, KMS_KEY_SUFFIX)).orElse(null)));
    }

    /** Whether the stored setting, null for none, encrypts new volumes by default. */
    private static boolean encryptedByDefault(String stored) {
        return stored == null ? STARTING_DEFAULTS.encryptedByDefault() : Boolean.parseBoolean(stored);
    }

    /** The key the stored setting, null for none, encrypts a volume naming none with. */
    private static String defaultKmsKeyId(String stored) {
        return stored == null ? STARTING_DEFAULTS.kmsKeyId() : stored;
    }

    /** Whether a Region encrypts new volumes by default, and the key it encrypts one naming none with. */
    record EbsDefaults(boolean encryptedByDefault, String kmsKeyId) {
    }

    public String modifyEbsDefaultKmsKeyId(String region, String kmsKeyId) {
        return modifyEbsDefaultKmsKeyId(region, kmsKeyId, false);
    }

    /**
     * As above; with {@code dryRun} the request must name a key, and is then answered with
     * DryRunOperation, the default key unchanged.
     */
    public String modifyEbsDefaultKmsKeyId(String region, String kmsKeyId, boolean dryRun) {
        if (kmsKeyId == null || kmsKeyId.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter KmsKeyId", 400);
        }
        if (dryRun) {
            throw Ec2Service.dryRunOperation();
        }
        settings.put(key(region, KMS_KEY_SUFFIX), kmsKeyId);
        LOG.infov("EBS default KMS key in {0} set to {1}", region, kmsKeyId);
        return kmsKeyId;
    }

    public String resetEbsDefaultKmsKeyId(String region) {
        settings.delete(key(region, KMS_KEY_SUFFIX));
        LOG.infov("EBS default KMS key in {0} reset to {1}", region, AWS_MANAGED_KEY_ALIAS);
        return AWS_MANAGED_KEY_ALIAS;
    }

    private static String key(String region, String setting) {
        return region + "|" + setting;
    }
}

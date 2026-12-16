package io.floci.aws.testing;

import io.floci.aws.services.kms.KmsService;

/** Customer managed keys a {@code @QuarkusTest} makes through the KMS service, in the default account. */
public final class KmsTestKeys {

    private static final String REGION = "us-east-1";

    private KmsTestKeys() {
    }

    /**
     * A key in us-east-1 that {@code alias} names. The end of the test drops the alias and schedules the key's
     * deletion.
     *
     * @return the key's ARN
     */
    public static String aliasedKey(KmsService kms, PartitionCleanup cleanup, String alias) {
        String key = kms.createKey("test key", REGION).getArn();
        cleanup.register(() -> kms.scheduleKeyDeletion(key, 7, REGION));
        kms.createAlias(alias, key, REGION);
        cleanup.register(() -> kms.deleteAlias(alias, REGION));
        return key;
    }
}

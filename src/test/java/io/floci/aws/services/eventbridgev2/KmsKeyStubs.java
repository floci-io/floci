package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;

import static org.mockito.Mockito.when;

/** Stubs a mocked KMS service for the key checks of event buses and webhook sources. */
final class KmsKeyStubs {
    static final String KEY_ARN = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    static final String KEY_NOT_FOUND = "KMS_KEY_NOT_FOUND: The event bus's KMS key does not exist.";
    private static final String REGION = "us-east-1";

    private final KmsService kms;

    KmsKeyStubs(KmsService kms) {
        this.kms = kms;
    }

    void customerKey(String identifier) {
        stubKey(identifier, KEY_ARN, false);
    }

    void stubKey(String identifier, String keyArn, boolean awsManaged) {
        KmsKey key = new KmsKey();
        key.setArn(keyArn);
        when(kms.describeKey(identifier, REGION)).thenReturn(key);
        when(kms.isAwsManagedKey(keyArn)).thenReturn(awsManaged);
    }

    void missingKey(String identifier) {
        when(kms.describeKey(identifier, REGION)).thenThrow(
                new AwsException("NotFoundException", "Alias is not found.", 400));
    }
}

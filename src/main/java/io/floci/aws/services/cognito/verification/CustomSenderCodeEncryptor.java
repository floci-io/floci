package io.floci.aws.services.cognito.verification;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EncryptionSdkMessages;
import io.floci.aws.services.kms.KmsService;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

/**
 * Encrypts the secrets Cognito hands to a custom sender Lambda trigger the way Cognito does: as an
 * AWS Encryption SDK message under the pool's KMS key, with the encryption context
 * {@code {"userpool-id": <pool id>}}, so a function decrypts it with the Encryption SDK's KMS
 * keyring or master key provider exactly as it would on AWS.
 *
 * <p>The message uses the SDK's default suite for a non-committing client, the one Cognito's
 * ciphertexts carry: format version 1, algorithm suite {@code 0x0378} (AES-256-GCM under a key
 * derived with HKDF-SHA384, signed with ECDSA P-384), one {@code aws-kms} encrypted data key from
 * {@code GenerateDataKey}, and the secret in a single final frame ({@link EncryptionSdkMessages}).
 */
public final class CustomSenderCodeEncryptor {

    public static final String USER_POOL_ID_CONTEXT_KEY = "userpool-id";

    private final KmsService kms;
    private final SecureRandom random = new SecureRandom();

    public CustomSenderCodeEncryptor(KmsService kms) {
        this.kms = kms;
    }

    /** Whether {@code kmsKeyId} names a key KMS has, which Cognito checks when it creates its grant. */
    public boolean keyExists(String kmsKeyId, String region) {
        try {
            kms.describeKey(kmsKeyId, region);
            return true;
        } catch (AwsException e) {
            if ("NotFoundException".equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    /** Returns the base64 Encryption SDK message that carries {@code secret}, as the event's {@code code}. */
    public String encrypt(String kmsKeyId, String userPoolId, String secret, String region) {
        EncryptionSdkMessages.Writer writer = EncryptionSdkMessages.writer(
                EncryptionSdkMessages.Suite.AES_256_GCM_HKDF_SHA384_ECDSA_P384,
                Map.of(USER_POOL_ID_CONTEXT_KEY, userPoolId), random);
        Map<String, Object> dataKey = kms.generateDataKey(kmsKeyId, "AES_256", null, writer.encryptionContext(),
                region);
        byte[] plaintextDataKey = (byte[]) dataKey.get("Plaintext");
        try {
            return Base64.getEncoder().encodeToString(writer.write((String) dataKey.get("KeyId"),
                    (byte[]) dataKey.get("CiphertextBlob"), plaintextDataKey,
                    secret.getBytes(StandardCharsets.UTF_8)));
        } finally {
            Arrays.fill(plaintextDataKey, (byte) 0);
        }
    }
}

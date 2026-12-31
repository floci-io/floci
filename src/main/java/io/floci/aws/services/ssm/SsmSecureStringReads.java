package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterHistory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;

/**
 * Decrypts the SecureString values a Parameter Store read returns as Parameter Store does, by asking AWS KMS as the
 * caller. The AWS KMS developer guide: "When you use WithDecryption, Parameter Store calls the AWS KMS Decrypt
 * operation on your behalf", and "To decrypt either type of SecureString parameter value, the user needs kms:Decrypt
 * permission".
 * Which reads ask KMS for what, when, and the encryption context they send come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); only the key and the parameter are Parameter Store's to name.
 */
@ApplicationScoped
public class SsmSecureStringReads {

    private static final String SECURE_STRING = "SecureString";
    /** The status the Systems Manager user guide gives Parameter Store's refusals relayed from KMS. */
    private static final int REFUSAL_STATUS = 400;

    private final IamEnforcementFilter iamEnforcementFilter;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final KmsService kms;
    private final RegionResolver regionResolver;

    @Inject
    public SsmSecureStringReads(IamEnforcementFilter iamEnforcementFilter, RoleResourceAccessAuthorizer roleAccess,
                                KmsService kms, RegionResolver regionResolver) {
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.roleAccess = roleAccess;
        this.kms = kms;
        this.regionResolver = regionResolver;
    }

    /**
     * A SecureString value a read returns: of the parameter {@code parameterArn}, whose key is {@code keyId}, holding
     * {@code value}, stored encrypted as {@code ciphertext}, in base64, or with none where KMS could not encrypt it.
     */
    record Stored(String parameterArn, String keyId, String value, String ciphertext) {

        /** {@code parameter}'s value; empty for one that is no SecureString, or a Secrets Manager reference's. */
        static Optional<Stored> of(Parameter parameter) {
            if (!SECURE_STRING.equals(parameter.getType())
                    || parameter.getName().startsWith(SsmService.SECRET_REFERENCE_PREFIX)) {
                return Optional.empty();
            }
            return Optional.of(new Stored(parameter.getArn(), SsmService.keyIdOf(parameter),
                    parameter.getValue(), parameter.getEncryptedValue()));
        }

        /** The value of {@code version}, a version of the parameter {@code parameterArn}; empty as {@link #of}. */
        static Optional<Stored> of(ParameterHistory version, String parameterArn) {
            if (!SECURE_STRING.equals(version.getType())) {
                return Optional.empty();
            }
            return Optional.of(new Stored(parameterArn, SsmService.keyIdOf(version.getType(), version.getKeyId()),
                    version.getValue(), version.getEncryptedValue()));
        }
    }

    /**
     * {@code stored}'s plaintext, which {@code caller}, the signer of the request or the role an integration calls as,
     * reads with {@code operation}'s request {@code request}. The caller is checked first, for the requests the
     * generated table gives the read, on the key the value is encrypted under, as AWS KMS reads it from the ciphertext,
     * against its policies and the key's, with {@code kms:ViaService} naming Parameter Store's endpoint and the
     * encryption context Parameter Store sends. The value is then decrypted through KMS, which records the key's use.
     *
     * @throws AwsException {@code AccessDeniedException} with KMS's message where the caller's policies or the key's
     *         refuse a request the read has Parameter Store make: the Systems Manager user guide gives Parameter
     *         Store's refusal of a caller lacking "kms:Decrypt for a SecureString" as {@code AccessDeniedException} and
     *         says "Parameter Store also returns this error with status 400"; {@code InvalidKeyId} with KMS's message
     *         where KMS refuses the key itself, as the AWS KMS developer guide gives it: "When this occurs, Parameter
     *         Store returns an InvalidKeyId exception with a detailed error message from AWS KMS"
     */
    String plaintext(String operation, JsonNode request, SsmCaller caller, Stored stored, String region) {
        String key = key(stored, region);
        authorize(operation, request, caller, stored, key, region);
        AwsException refused = keyRefusal(stored, key, region);
        if (refused != null) {
            throw refused;
        }
        return decrypted(stored, region);
    }

    /**
     * The key {@code stored}'s value is encrypted under, as AWS KMS reads it from the ciphertext's metadata: the key
     * ARN the ciphertext names, else, for a value stored without one or one naming a key KMS no longer holds, the
     * parameter's own key.
     */
    private String key(Stored stored, String region) {
        if (stored.ciphertext() != null) {
            String named = kms.decryptToKeyArn(Base64.getDecoder().decode(stored.ciphertext()), region);
            if (named != null) {
                return named;
            }
        }
        return stored.keyId();
    }

    private void authorize(String operation, JsonNode request, SsmCaller caller, Stored stored, String key,
                           String region) {
        if (caller.nobody() || !iamEnforcementFilter.enforces()) {
            return;
        }
        for (IamAuthorizedActions.Forwarded use : IamAuthorizedActions.forwarded("ssm:" + operation)) {
            if (!use.madeFor(request)) {
                continue;
            }
            JsonNode kmsRequest = use.context() == null ? null : use.context().request(stored.parameterArn());
            Optional<String> refused = caller.roleArn() == null
                    ? iamEnforcementFilter.forwardedRefusal(caller.authorization(), use, key, null, region, kmsRequest)
                    : roleAccess.forwardedRefusal(caller.roleArn(), use, key,
                            AwsArnUtils.parse(stored.parameterArn()).accountId(), region, kmsRequest);
            refused.ifPresent(refusal -> {
                throw new AwsException("AccessDeniedException", refusal, REFUSAL_STATUS);
            });
        }
    }

    /**
     * Why KMS refuses to decrypt {@code stored}'s value under {@code key} for the key itself, as {@code InvalidKeyId};
     * null for none. A value stored without a ciphertext under a key KMS holds nothing under, as PutParameter keeps one
     * KMS could not encrypt, is refused nothing: KMS took no part in storing it, so it is read as stored.
     */
    private AwsException keyRefusal(Stored stored, String key, String region) {
        return kms.dataKeyRefusal(key, regionResolver.getAccountId(), region)
                .filter(refusal -> stored.ciphertext() != null
                        || !"NotFoundException".equals(refusal.error().getErrorCode()))
                .map(refusal -> new AwsException("InvalidKeyId", refusal.error().getMessage(), REFUSAL_STATUS))
                .orElse(null);
    }

    /** {@code stored}'s value as KMS decrypts its ciphertext; the value itself where it was stored without one. */
    private String decrypted(Stored stored, String region) {
        if (stored.ciphertext() == null) {
            return stored.value();
        }
        byte[] plaintext = kms.decrypt(Base64.getDecoder().decode(stored.ciphertext()),
                SsmService.encryptionContext(stored.parameterArn()), region);
        return new String(plaintext, StandardCharsets.UTF_8);
    }

}

package io.floci.aws.services.kms.model;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

@RegisterForReflection
public enum KmsKeySpec {

    SYMMETRIC_DEFAULT(KeyType.SYMMETRIC, List.of(Algorithm.SYMMETRIC_DEFAULT)),
    RSA_2048(KeyType.RSA, getRsaAlgos()),
    RSA_3072(KeyType.RSA, getRsaAlgos()),
    RSA_4096(KeyType.RSA, getRsaAlgos()),

    ECC_NIST_P256(KeyType.ECC, Algorithm.ECDSA_SHA_256,"secp256r1"),
    ECC_NIST_P384(KeyType.ECC, Algorithm.ECDSA_SHA_384,"secp384r1"),
    ECC_NIST_P521(KeyType.ECC, Algorithm.ECDSA_SHA_512, "secp521r1"),
    ECC_NIST_EDWARDS25519(KeyType.ED25519, List.of(Algorithm.ED25519_SHA_512, Algorithm.ED25519_PH_SHA_512)),
    ECC_SECG_P256K1(KeyType.ECC, Algorithm.ECDSA_SHA_256,"secp256k1"),

    HMAC_224(KeyType.HMAC, Algorithm.HMAC_SHA_224),
    HMAC_256(KeyType.HMAC, Algorithm.HMAC_SHA_256),
    HMAC_384(KeyType.HMAC, Algorithm.HMAC_SHA_384),
    HMAC_512(KeyType.HMAC, Algorithm.HMAC_SHA_512),

    SM2(KeyType.SM2, Algorithm.SM2DSA),

    ML_DSA_44(KeyType.ML_DSA, Algorithm.ML_DSA_SHAKE_256),
    ML_DSA_65(KeyType.ML_DSA, Algorithm.ML_DSA_SHAKE_256),
    ML_DSA_87(KeyType.ML_DSA, Algorithm.ML_DSA_SHAKE_256),

    ML_KEM_512(KeyType.ML_KEM, Algorithm.ML_KEM),
    ML_KEM_768(KeyType.ML_KEM, Algorithm.ML_KEM),
    ML_KEM_1024(KeyType.ML_KEM, Algorithm.ML_KEM);

    KmsKeySpec(KeyType keyType, Algorithm algorithm) {
        this.keyType = keyType;
        this.algorithm = List.of(algorithm);
        this.curveName = null;
    }

    KmsKeySpec(KeyType keyType, Algorithm algorithm, String curveName) {
        this.keyType = keyType;
        this.algorithm = List.of(algorithm);
        this.curveName = curveName;
    }

    KmsKeySpec(KeyType keyType, List<Algorithm> algorithm) {
        this.keyType = keyType;
        this.algorithm = algorithm;
        this.curveName = null;
    }
    KmsKeySpec(KeyType keyType, List<Algorithm> algorithm, String curveName) {
        this.keyType = keyType;
        this.algorithm = algorithm;
        this.curveName = curveName;
    }

    private final KeyType keyType;
    private final List<Algorithm> algorithm;
    private final String curveName;

    public static KmsKeySpec fromString(String keySpec) {
        try {
            return KmsKeySpec.valueOf(keySpec);
        } catch (IllegalArgumentException _) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + keySpec + "' at 'KeySpec' failed to satisfy constraint");
        }
    }

    public KeyType getKeyType() {
        return keyType;
    }

    public List<Algorithm> getAlgorithm() {
        return algorithm;
    }

    public String curveName() {
        return curveName;
    }

    /**
     * The KeyUsage values AWS KMS accepts for this key spec at CreateKey.
     *
     * <p>Source: CreateKey API reference, KeyUsage parameter. NIST-standard ECC
     * pairs allow SIGN_VERIFY or KEY_AGREEMENT; ECC_SECG_P256K1 and Edwards25519
     * are signing only; RSA allows ENCRYPT_DECRYPT or SIGN_VERIFY; symmetric is
     * ENCRYPT_DECRYPT only; HMAC is GENERATE_VERIFY_MAC only; ML-KEM is
     * ENCAPSULATE_DECAPSULATE only.
     */
    public Set<KmsKeyUsage> allowedKeyUsages() {
        return switch (keyType) {
            case SYMMETRIC -> EnumSet.of(KmsKeyUsage.ENCRYPT_DECRYPT);
            case HMAC -> EnumSet.of(KmsKeyUsage.GENERATE_VERIFY_MAC);
            case RSA -> EnumSet.of(KmsKeyUsage.ENCRYPT_DECRYPT, KmsKeyUsage.SIGN_VERIFY);
            case ED25519, ML_DSA -> EnumSet.of(KmsKeyUsage.SIGN_VERIFY);
            case ML_KEM -> EnumSet.of(KmsKeyUsage.ENCAPSULATE_DECAPSULATE);
            case SM2 -> EnumSet.of(KmsKeyUsage.ENCRYPT_DECRYPT, KmsKeyUsage.SIGN_VERIFY, KmsKeyUsage.KEY_AGREEMENT);
            case ECC -> this == ECC_SECG_P256K1
                    ? EnumSet.of(KmsKeyUsage.SIGN_VERIFY)
                    : EnumSet.of(KmsKeyUsage.SIGN_VERIFY, KmsKeyUsage.KEY_AGREEMENT);
        };
    }

    /**
     * Length in bytes of the raw key material for the specs whose material is a byte string:
     * SYMMETRIC_DEFAULT and the HMAC family. Asymmetric specs carry a DER-encoded key pair with
     * no single length, so they have none.
     */
    public int materialByteLength() {
        return switch (this) {
            case SYMMETRIC_DEFAULT -> 32;
            case HMAC_224 -> 28;
            case HMAC_256 -> 32;
            case HMAC_384 -> 48;
            case HMAC_512 -> 64;
            default -> throw new AwsException("InvalidCustomerMasterKeySpecException",
                    "Key spec " + this + " has no fixed key material length.", 400);
        };
    }

    public enum KeyType {
        RSA, ECC, ED25519, SYMMETRIC, HMAC, ML_DSA, ML_KEM, SM2
    }

    private static List<Algorithm> getRsaAlgos() {
        return List.of(Algorithm.RSASSA_PKCS1_V1_5_SHA_256, Algorithm.RSASSA_PKCS1_V1_5_SHA_384, Algorithm.RSASSA_PKCS1_V1_5_SHA_512,
                Algorithm.RSASSA_PSS_SHA_256, Algorithm.RSASSA_PSS_SHA_384, Algorithm.RSASSA_PSS_SHA_512,
                Algorithm.RSAES_OAEP_SHA_1, Algorithm.RSAES_OAEP_SHA_256);
    }

    public enum Algorithm  {
        SYMMETRIC_DEFAULT("SYMMETRIC_DEFAULT", "", KmsKeyUsage.ENCRYPT_DECRYPT),
        RSASSA_PSS_SHA_256("RSASSA_PSS_SHA_256","SHA256withRSA/PSS", KmsKeyUsage.SIGN_VERIFY),
        RSASSA_PSS_SHA_384("RSASSA_PSS_SHA_384","SHA384withRSA/PSS", KmsKeyUsage.SIGN_VERIFY),
        RSASSA_PSS_SHA_512("RSASSA_PSS_SHA_512", "SHA512withRSA/PSS", KmsKeyUsage.SIGN_VERIFY),
        RSASSA_PKCS1_V1_5_SHA_256("RSASSA_PKCS1_V1_5_SHA_256","SHA256withRSA", KmsKeyUsage.SIGN_VERIFY),
        RSASSA_PKCS1_V1_5_SHA_384("RSASSA_PKCS1_V1_5_SHA_384", "SHA384withRSA", KmsKeyUsage.SIGN_VERIFY),
        RSASSA_PKCS1_V1_5_SHA_512("RSASSA_PKCS1_V1_5_SHA_512", "SHA512withRSA", KmsKeyUsage.SIGN_VERIFY),
        RSAES_OAEP_SHA_1("RSAES_OAEP_SHA_1", "", KmsKeyUsage.ENCRYPT_DECRYPT),
        RSAES_OAEP_SHA_256("RSAES_OAEP_SHA_256", "", KmsKeyUsage.ENCRYPT_DECRYPT),
        ECDSA_SHA_256("ECDSA_SHA_256", "SHA256withECDSA", KmsKeyUsage.SIGN_VERIFY),
        ECDSA_SHA_384("ECDSA_SHA_384","SHA384withECDSA", KmsKeyUsage.SIGN_VERIFY),
        ECDSA_SHA_512("ECDSA_SHA_512", "SHA512withECDSA", KmsKeyUsage.SIGN_VERIFY),
        ED25519_SHA_512("ED25519_SHA_512","Ed25519", KmsKeyUsage.SIGN_VERIFY),
        ED25519_PH_SHA_512("ED25519_PH_SHA_512", "Ed25519", KmsKeyUsage.SIGN_VERIFY),
        SM2DSA("SM2DSA","", KmsKeyUsage.SIGN_VERIFY),
        ML_DSA_SHAKE_256("ML_DSA_SHAKE_256", "ML-DSA", KmsKeyUsage.SIGN_VERIFY),
        ML_KEM("ML_KEM", "ML-KEM", KmsKeyUsage.ENCAPSULATE_DECAPSULATE),
        HMAC_SHA_224("HMAC_SHA_224",""),
        HMAC_SHA_256("HMAC_SHA_256",""),
        HMAC_SHA_384("HMAC_SHA_384",""),
        HMAC_SHA_512("HMAC_SHA_512","");
        private final String algName;
        private final String javaName;
        private KmsKeyUsage keyUsage;
        Algorithm(String algName, String javaName) {
            this.algName = algName;
            this.javaName = javaName;
        }

        Algorithm(String algName, String javaName, KmsKeyUsage keyUsage) {
            this.algName = algName;
            this.javaName = javaName;
            this.keyUsage = keyUsage;
        }

        public String getAlgName() {
            return algName;
        }

        public String getJavaName() {
            return javaName;
        }

        public KmsKeyUsage getKeyUsage() {
            return keyUsage;
        }

        public static List<Algorithm> getAll() {
            return new ArrayList<>(EnumSet.allOf(Algorithm.class));
        }
    }
}

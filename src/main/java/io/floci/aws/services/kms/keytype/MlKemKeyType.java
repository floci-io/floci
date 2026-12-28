package io.floci.aws.services.kms.keytype;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.SecretWithEncapsulation;
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator;
import org.bouncycastle.crypto.kems.MLKEMExtractor;
import org.bouncycastle.crypto.kems.MLKEMGenerator;
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters;
import org.bouncycastle.crypto.params.MLKEMParameters;
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.crypto.util.PrivateKeyInfoFactory;
import org.bouncycastle.crypto.util.PublicKeyFactory;
import org.bouncycastle.crypto.util.SubjectPublicKeyInfoFactory;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * ML-KEM (FIPS 203). BouncyCastle rather than the JDK, whose ML-KEM private keys hold the expanded key, where AWS KMS
 * gives the private key of an ML-KEM data key pair in seed format.
 */
final class MlKemKeyType implements KmsKeyType {

    private final SecureRandom random;

    MlKemKeyType(SecureRandom random) {
        this.random = random;
    }

    @Override
    public void generateKeyMaterial(KmsKey key, String region) throws GeneralSecurityException {
        KmsKeySpec spec = key.getKeySpec();
        if (AsymmetricKeys.isChinaRegion(region)) {
            throw AsymmetricKeys.notInRegion(spec);
        }
        MLKEMKeyPairGenerator generator = new MLKEMKeyPairGenerator();
        generator.init(new MLKEMKeyGenerationParameters(random, parameters(spec)));
        AsymmetricCipherKeyPair pair = generator.generateKeyPair();
        MLKEMPrivateKeyParameters seed = ((MLKEMPrivateKeyParameters) pair.getPrivate())
                .withPreferredFormat(MLKEMPrivateKeyParameters.SEED_ONLY);
        try {
            AsymmetricKeys.store(key, PrivateKeyInfoFactory.createPrivateKeyInfo(seed).getEncoded(),
                    SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(pair.getPublic()).getEncoded());
        } catch (IOException e) {
            throw new GeneralSecurityException("Could not encode the " + spec + " key pair", e);
        }
    }

    @Override
    public Encapsulated encapsulate(KmsKey key) throws IOException {
        SecretWithEncapsulation result = new MLKEMGenerator(random).generateEncapsulated(
                PublicKeyFactory.createKey(Base64.getDecoder().decode(key.getPublicKeyEncoded())));
        return new Encapsulated(result.getSecret(), result.getEncapsulation());
    }

    /**
     * A ciphertext of the right length always gives a secret: one this key's public half did not make gives a
     * pseudo-random one, the implicit rejection FIPS 203 asks for.
     */
    @Override
    public byte[] decapsulate(KmsKey key, byte[] ciphertext) throws IOException {
        MLKEMExtractor extractor = new MLKEMExtractor((MLKEMPrivateKeyParameters) PrivateKeyFactory.createKey(
                Base64.getDecoder().decode(key.getPrivateKeyEncoded())));
        if (ciphertext.length != extractor.getEncapsulationLength()) {
            throw new AwsException("InvalidCiphertextException", null, 400);
        }
        return extractor.extractSecret(ciphertext);
    }

    private static MLKEMParameters parameters(KmsKeySpec spec) {
        return switch (spec) {
            case ML_KEM_512 -> MLKEMParameters.ml_kem_512;
            case ML_KEM_768 -> MLKEMParameters.ml_kem_768;
            case ML_KEM_1024 -> MLKEMParameters.ml_kem_1024;
            default -> throw new IllegalStateException(spec + " is not an ML-KEM key spec");
        };
    }
}

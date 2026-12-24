package io.floci.aws.services.kms.keytype;

import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.kms.model.KmsMessageType;

import javax.crypto.KeyAgreement;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;

final class EccNistKeyType implements KmsKeyType {

    @Override
    public void generateKeyMaterial(KmsKey key, String region) throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(key.getKeySpec().curveName()));
        AsymmetricKeys.store(key, generator.generateKeyPair());
    }

    @Override
    public void importKeyMaterial(KmsKey key, byte[] material) {
        BcEcKeys.importPrivateKey(key, material, key.getKeySpec().curveName());
    }

    @Override
    public byte[] sign(KmsKey key, byte[] message, KmsKeySpec.Algorithm algorithm, KmsMessageType messageType)
            throws GeneralSecurityException {
        PrivateKey privateKey = AsymmetricKeys.privateKey(key, "EC");
        return AsymmetricKeys.sign(privateKey, jcaAlgorithm(algorithm, messageType), message);
    }

    @Override
    public boolean verify(KmsKey key, byte[] message, byte[] signature, KmsKeySpec.Algorithm algorithm,
                          KmsMessageType messageType) throws GeneralSecurityException {
        PublicKey publicKey = AsymmetricKeys.publicKey(key, "EC");
        return AsymmetricKeys.verify(publicKey, jcaAlgorithm(algorithm, messageType), message, signature);
    }

    @Override
    public byte[] deriveSharedSecret(KmsKey key, byte[] peerPublicKey) throws GeneralSecurityException {
        ECPublicKey peer = (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(
                new X509EncodedKeySpec(peerPublicKey));
        ECPublicKey own = (ECPublicKey) AsymmetricKeys.publicKey(key, "EC");
        if (!peer.getParams().getCurve().equals(own.getParams().getCurve())) {
            throw new InvalidKeyException("The public key is not on the curve of " + key.getKeySpec());
        }
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(AsymmetricKeys.privateKey(key, "EC"));
        // The provider refuses a public key that is no point of the curve.
        agreement.doPhase(peer, true);
        return agreement.generateSecret();
    }

    private static String jcaAlgorithm(KmsKeySpec.Algorithm algorithm, KmsMessageType messageType) {
        return switch (messageType) {
            case DIGEST -> "NONEwithECDSA";
            case RAW -> algorithm.getJavaName();
        };
    }
}

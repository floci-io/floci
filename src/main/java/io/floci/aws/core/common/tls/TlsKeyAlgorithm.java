package io.floci.aws.core.common.tls;

/**
 * Key type and size of a generated key pair: RSA by modulus size, EC by named curve.
 */
public enum TlsKeyAlgorithm {
    RSA_1024("RSA", 1024, null),
    RSA_2048("RSA", 2048, null),
    RSA_3072("RSA", 3072, null),
    RSA_4096("RSA", 4096, null),
    EC_prime256v1("EC", 256, "secp256r1"),
    EC_secp384r1("EC", 384, "secp384r1"),
    EC_secp521r1("EC", 521, "secp521r1");

    private final String algorithm;
    private final int keySize;
    private final String curveName;

    TlsKeyAlgorithm(String algorithm, int keySize, String curveName) {
        this.algorithm = algorithm;
        this.keySize = keySize;
        this.curveName = curveName;
    }

    /** The JCA key algorithm: {@code RSA} or {@code EC}. */
    public String getAlgorithm() {
        return algorithm;
    }

    /** RSA modulus size, or the EC curve's field size, in bits. */
    public int getKeySize() {
        return keySize;
    }

    /** The JCA name of the EC curve, or null for RSA. */
    public String getCurveName() {
        return curveName;
    }
}

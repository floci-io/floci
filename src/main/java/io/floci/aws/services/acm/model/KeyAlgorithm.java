package io.floci.aws.services.acm.model;

import com.fasterxml.jackson.annotation.JsonValue;
import io.floci.aws.core.common.tls.TlsKeyAlgorithm;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.jboss.logging.Logger;

/**
 * Key algorithm for certificate key pair generation, by its ACM name. Each constant is one of
 * the {@link TlsKeyAlgorithm}s the shared certificate generator produces.
 *
 * @see <a href="https://docs.aws.amazon.com/acm/latest/APIReference/API_RequestCertificate.html">AWS ACM RequestCertificate</a>
 */
@RegisterForReflection
public enum KeyAlgorithm {
    RSA_1024("RSA-1024", TlsKeyAlgorithm.RSA_1024),
    RSA_2048("RSA-2048", TlsKeyAlgorithm.RSA_2048),
    RSA_3072("RSA-3072", TlsKeyAlgorithm.RSA_3072),
    RSA_4096("RSA-4096", TlsKeyAlgorithm.RSA_4096),
    EC_prime256v1("EC-prime256v1", TlsKeyAlgorithm.EC_prime256v1),
    EC_secp384r1("EC-secp384r1", TlsKeyAlgorithm.EC_secp384r1),
    EC_secp521r1("EC-secp521r1", TlsKeyAlgorithm.EC_secp521r1);

    private static final Logger LOG = Logger.getLogger(KeyAlgorithm.class);

    private final String awsName;
    private final TlsKeyAlgorithm core;

    KeyAlgorithm(String awsName, TlsKeyAlgorithm core) {
        this.awsName = awsName;
        this.core = core;
    }

    @JsonValue
    public String getAwsName() {
        return awsName;
    }

    public String getAlgorithm() {
        return core.getAlgorithm();
    }

    public int getKeySize() {
        return core.getKeySize();
    }

    public String getCurveName() {
        return core.getCurveName();
    }

    /** The key algorithm the shared certificate generator knows this one as. */
    public TlsKeyAlgorithm toCore() {
        return core;
    }

    /** The ACM key algorithm for a shared one. */
    public static KeyAlgorithm fromCore(TlsKeyAlgorithm keyAlgorithm) {
        for (KeyAlgorithm alg : values()) {
            if (alg.core == keyAlgorithm) {
                return alg;
            }
        }
        throw new IllegalArgumentException("No ACM key algorithm for " + keyAlgorithm);
    }

    public static KeyAlgorithm fromAwsName(String name) {
        if (name == null) return RSA_2048;
        // Normalize both directions: RSA_2048 ↔ RSA-2048
        String dashNormalized = name.replace("_", "-");
        String underscoreNormalized = name.replace("-", "_");
        for (KeyAlgorithm alg : values()) {
            // Match against awsName (dash format: "RSA-2048", "EC-prime256v1")
            if (alg.awsName.equalsIgnoreCase(name) || alg.awsName.equalsIgnoreCase(dashNormalized)) {
                return alg;
            }
            // Match against enum name (underscore format: "RSA_2048", "EC_prime256v1")
            if (alg.name().equalsIgnoreCase(name) || alg.name().equalsIgnoreCase(underscoreNormalized)) {
                return alg;
            }
        }
        LOG.warnv("Unknown key algorithm ''{0}'', defaulting to RSA_2048", name);
        return RSA_2048;
    }
}

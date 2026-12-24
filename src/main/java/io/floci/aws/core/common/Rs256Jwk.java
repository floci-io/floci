package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;

/** Decodes an RSA JWK only when its declared purpose permits RS256 verification. */
public final class Rs256Jwk {

    private Rs256Jwk() {
    }

    /** Returns null for an unusable JWK. Key selection and issuer trust belong to the caller. */
    public static RSAPublicKey verificationKey(JsonNode jwk) {
        if (!"RSA".equals(JsonNodes.asText(jwk.path("kty"), "")) || !signsRs256(jwk)) {
            return null;
        }
        String n = JsonNodes.asText(jwk.path("n"), null);
        String e = JsonNodes.asText(jwk.path("e"), null);
        if (n == null || e == null) {
            return null;
        }
        try {
            Base64.Decoder decoder = Base64.getUrlDecoder();
            return PublicKeys.rsa(new BigInteger(1, decoder.decode(n)), new BigInteger(1, decoder.decode(e)));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean signsRs256(JsonNode jwk) {
        JsonNode use = jwk.path("use");
        JsonNode operations = jwk.path("key_ops");
        JsonNode alg = jwk.path("alg");
        return (undeclared(use) || "sig".equals(JsonNodes.asText(use, null)))
                && (undeclared(operations) || (operations.isArray() && operations.valueStream()
                        .anyMatch(operation -> "verify".equals(JsonNodes.asText(operation, null)))))
                && (undeclared(alg) || "RS256".equals(JsonNodes.asText(alg, null)));
    }

    private static boolean undeclared(JsonNode member) {
        return member.isMissingNode() || member.isNull();
    }
}

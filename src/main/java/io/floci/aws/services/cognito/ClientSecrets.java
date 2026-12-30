package io.floci.aws.services.cognito;

import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.model.UserPoolClientSecret;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

/**
 * The secrets of an app client, and whether a request proves that it knows one. A client has two while its secret is
 * being changed and is served with either. Deleting one leaves the other, so a client that lost the secret it was
 * created with still has one.
 */
final class ClientSecrets {

    private static final String HMAC = "HmacSHA256";

    private ClientSecrets() {
    }

    /** Whether requests of {@code client} have to prove its secret. */
    static boolean has(UserPoolClient client) {
        return !of(client).isEmpty();
    }

    /** Whether {@code presented} is a secret of {@code client}. */
    static boolean matches(UserPoolClient client, String presented) {
        return isOneOf(of(client), presented);
    }

    /** Whether {@code secretHash} was made for {@code username} with a secret of {@code client}. */
    static boolean matchesHash(UserPoolClient client, String secretHash, String username) {
        String message = username + client.getClientId();
        return isOneOf(of(client).stream().map(secret -> hash(secret, message)).toList(), secretHash);
    }

    private static List<String> of(UserPoolClient client) {
        return Stream.concat(Stream.ofNullable(client.getClientSecret()),
                        client.getUserPoolClientSecrets().stream().map(UserPoolClientSecret::getClientSecretValue))
                .filter(secret -> secret != null && !secret.isBlank()).distinct().toList();
    }

    private static boolean isOneOf(List<String> expected, String presented) {
        if (presented == null) {
            return false;
        }
        byte[] given = presented.getBytes(StandardCharsets.UTF_8);
        boolean found = false;
        for (String value : expected) {
            found |= MessageDigest.isEqual(value.getBytes(StandardCharsets.UTF_8), given);
        }
        return found;
    }

    private static String hash(String secret, String message) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC));
            return Base64.getEncoder().encodeToString(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot compute a SECRET_HASH", e);
        }
    }
}

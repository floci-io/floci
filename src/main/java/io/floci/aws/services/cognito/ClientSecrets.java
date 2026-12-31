package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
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

    /**
     * Refuses a request without a secret hash where {@code client} has a secret, and one with a hash where it has none.
     */
    static void checkHashSent(UserPoolClient client, String secretHash) {
        if (!has(client)) {
            if (secretHash != null) {
                throw new AwsException("InvalidParameterException", "App client " + client.getClientId()
                        + " is not configured for secret but secret hash was received", 400);
            }
        } else if (secretHash == null || secretHash.isBlank()) {
            throw new AwsException("NotAuthorizedException", "Client " + client.getClientId()
                    + " is configured with secret but SECRET_HASH was not received", 400);
        }
    }

    /**
     * Refuses a request for {@code username} whose {@code secretHash} was not made with a secret of {@code client}. For
     * a client without a secret it refuses any.
     */
    static void requireHash(UserPoolClient client, String secretHash, String username) {
        checkHashSent(client, secretHash);
        List<String> secrets = of(client);
        if (secrets.isEmpty()) {
            return;
        }
        String message = username + client.getClientId();
        if (!isOneOf(secrets.stream().map(secret -> hash(secret, message)).toList(), secretHash)) {
            throw new AwsException("NotAuthorizedException",
                    "Unable to verify secret hash for client " + client.getClientId(), 400);
        }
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

package io.floci.aws.services.eks;

import jakarta.enterprise.context.ApplicationScoped;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The tokens EKS Auto Mode's EBS CSI controller ({@link EksAutoModeBlockStorageDriver}) takes the cluster role's
 * credentials with from the EKS Pod Identity address, as AWS's controller acts as the cluster role.
 *
 * <p>One token per cluster, minted each time Floci starts the controller and held in memory only, so it is never in
 * a cluster's stored record or an API response: a Floci restart starts the controller again with a new one.
 */
@ApplicationScoped
public class EksBlockStorageCredentials {

    /** The cluster a token was minted for. */
    record ClusterRef(String accountId, String region, String name) {
    }

    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<ClusterRef, String> tokens = new ConcurrentHashMap<>();

    /** A new token for {@code cluster}, replacing the one it had. */
    String mint(ClusterRef cluster) {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tokens.put(cluster, token);
        return token;
    }

    /** Forgets {@code cluster}'s token, as when its block storage is turned off or it is deleted; true when it had one. */
    boolean revoke(ClusterRef cluster) {
        return tokens.remove(cluster) != null;
    }

    /** The cluster {@code token} was minted for, if it is still that cluster's token. */
    Optional<ClusterRef> clusterFor(String token) {
        if (token == null || token.isEmpty()) {
            return Optional.empty();
        }
        byte[] given = token.getBytes(StandardCharsets.UTF_8);
        for (Map.Entry<ClusterRef, String> entry : tokens.entrySet()) {
            if (MessageDigest.isEqual(given, entry.getValue().getBytes(StandardCharsets.UTF_8))) {
                return Optional.of(entry.getKey());
            }
        }
        return Optional.empty();
    }
}

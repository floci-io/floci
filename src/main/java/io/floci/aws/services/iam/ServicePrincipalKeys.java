package io.floci.aws.services.iam;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.security.SecureRandom;
import java.util.Optional;

/**
 * Access keys that stand for an AWS service acting on behalf of one of its resources, for a process outside Floci that
 * makes the calls AWS's service makes, such as the Alertmanager of an Amazon Managed Service for Prometheus workspace
 * publishing to an SNS topic. AWS makes those calls as the service principal: no IAM principal signs them, so no
 * identity policy applies, and the target's resource policy decides, under the conditions the guides tell owners to
 * write against the confused deputy problem, {@code aws:SourceArn} and {@code aws:SourceAccount}. A request signed with
 * one of these keys is decided that way ({@code IamEnforcementFilter}), runs in the source's account, and is verified
 * with the key's secret as any other key is.
 *
 * <p>A service issuing keys keeps them as a bean extending this class, over a store of its own beside its resources,
 * so that its storage mode is theirs; IAM finds a key through every such bean. A key is stored in its source's
 * account, as the resource it stands for is, so a process handed one keeps signing with it for as long as the resource
 * lasts, across restarts of Floci, and loses it with the resource: when the resource is deleted ({@link #revoke}), or
 * with every stored resource on a reset.
 */
public class ServicePrincipalKeys {

    /** A long-term key's prefix: the key carries no session token, which a temporary key's prefix would demand. */
    private static final String ACCESS_KEY_PREFIX = "AKIA";
    private static final String UPPER_ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String SECRET_CHARACTERS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    private final SecureRandom random = new SecureRandom();
    /** Each key under its access key ID, in its source's account; {@link #issue} and {@link #revoke} hold this. */
    private final StorageBackend<String, Key> keys;

    /**
     * A key standing for {@code service}'s principal acting for the resource {@code sourceArn} of
     * {@code sourceAccount}.
     *
     * @param service the calling service as its principal names it, such as {@code aps} for {@code aps.amazonaws.com}
     */
    @RegisterForReflection
    public record Key(String accessKeyId, String secretAccessKey, String service, String sourceArn,
                      String sourceAccount) {

        @Override
        public String toString() {
            return "Key[accessKeyId=" + accessKeyId + ", service=" + service + ", sourceArn=" + sourceArn + "]";
        }
    }

    /** Keys held in memory only, for a service built by hand. */
    public ServicePrincipalKeys() {
        this(new InMemoryStorage<>());
    }

    /** Keys kept in {@code keys}, the issuing service's store. */
    public ServicePrincipalKeys(StorageBackend<String, Key> keys) {
        this.keys = keys;
    }

    /**
     * The key standing for {@code service} acting for {@code sourceArn}, the one issued before while it is not revoked,
     * so a process handed it again keeps signing with the same key.
     */
    public synchronized Key issue(String service, String sourceArn, String sourceAccount) {
        Optional<Key> issued = AccountAwareStorageBackend.scanInAccount(keys, sourceAccount, accessKeyId -> true)
                .stream()
                .filter(key -> key.service().equals(service) && key.sourceArn().equals(sourceArn))
                .findFirst();
        if (issued.isPresent()) {
            return issued.get();
        }
        Key key = new Key(ACCESS_KEY_PREFIX + random(UPPER_ALPHANUMERIC, 16),
                random(SECRET_CHARACTERS, 40), service, sourceArn, sourceAccount);
        AccountAwareStorageBackend.putInAccount(keys, sourceAccount, key.accessKeyId(), key);
        return key;
    }

    /** The key {@code accessKeyId} names, in any account, none for a key not issued here or revoked since. */
    public Optional<Key> find(String accessKeyId) {
        if (accessKeyId == null || !accessKeyId.startsWith(ACCESS_KEY_PREFIX)) {
            return Optional.empty();
        }
        if (keys instanceof AccountAwareStorageBackend<Key> aware) {
            return aware.findAnyAccount(accessKeyId);
        }
        return keys.get(accessKeyId);
    }

    /** Revokes every service's key for {@code sourceArn} of {@code sourceAccount}, as when the resource is deleted. */
    public synchronized void revoke(String sourceArn, String sourceAccount) {
        for (Key key : AccountAwareStorageBackend.scanInAccount(keys, sourceAccount, accessKeyId -> true)) {
            if (key.sourceArn().equals(sourceArn)) {
                AccountAwareStorageBackend.deleteInAccount(keys, sourceAccount, key.accessKeyId());
            }
        }
    }

    private String random(String characters, int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(characters.charAt(random.nextInt(characters.length())));
        }
        return value.toString();
    }
}

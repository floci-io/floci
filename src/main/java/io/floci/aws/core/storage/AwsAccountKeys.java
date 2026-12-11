package io.floci.aws.core.storage;

import io.floci.core.storage.ScopeKeyCodec;

import java.util.Optional;

/**
 * AWS account keys: {@code <account>/<key>}, where an account is 12 ASCII digits. A stored key without that prefix was
 * written before multi-account support and belongs to the default account; a {@code get} that misses a key moves such
 * an entry into the request's account, unless the key itself starts with an account prefix (it is then only ever read
 * in the caller's own namespace).
 */
public final class AwsAccountKeys implements ScopeKeyCodec {

    public static final AwsAccountKeys INSTANCE = new AwsAccountKeys();

    private AwsAccountKeys() {
    }

    @Override
    public String prefix(String account) {
        return account + "/";
    }

    @Override
    public Optional<String> scopeOf(String storedKey) {
        return hasAccountPrefix(storedKey) ? Optional.of(storedKey.substring(0, 12)) : Optional.empty();
    }

    @Override
    public boolean migratesOnRead(String key) {
        return !hasAccountPrefix(key);
    }

    @Override
    public boolean legacyInDefaultScope() {
        return true;
    }

    /** Whether {@code key} starts with a 12-digit account id and a slash, as account-scoped keys do. */
    public static boolean hasAccountPrefix(String key) {
        if (key.length() < 13 || key.charAt(12) != '/') {
            return false;
        }
        for (int i = 0; i < 12; i++) {
            char character = key.charAt(i);
            if (character < '0' || character > '9') {
                return false;
            }
        }
        return true;
    }
}

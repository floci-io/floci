package io.floci.aws.core.storage;

import io.floci.core.storage.ScopeKeyCodec;

import java.util.Objects;
import java.util.Optional;

/** Region framing used only inside a versioned regional dataset, never to classify legacy keys. */
public final class VersionedRegionKeys implements ScopeKeyCodec {

    public static final VersionedRegionKeys INSTANCE = new VersionedRegionKeys();

    private VersionedRegionKeys() { }

    @Override
    public String prefix(String region) {
        Objects.requireNonNull(region, "region");
        if (region.isEmpty()) {
            throw new IllegalArgumentException("A regional storage scope must not be empty");
        }
        return region.length() + ":" + region + "/";
    }

    @Override
    public Optional<String> scopeOf(String storedKey) {
        if (storedKey == null) {
            return Optional.empty();
        }
        int colon = storedKey.indexOf(':');
        if (colon < 1 || colon > 10 || storedKey.charAt(0) == '0') {
            return Optional.empty();
        }
        long length = 0;
        for (int i = 0; i < colon; i++) {
            char digit = storedKey.charAt(i);
            if (digit < '0' || digit > '9') {
                return Optional.empty();
            }
            length = length * 10 + digit - '0';
        }
        long separator = colon + 1L + length;
        if (length < 1 || separator >= storedKey.length() || storedKey.charAt((int) separator) != '/') {
            return Optional.empty();
        }
        return Optional.of(storedKey.substring(colon + 1, (int) separator));
    }

    public String requireScope(String storedKey) {
        return scopeOf(storedKey).orElseThrow(() ->
                new IllegalStateException("Invalid key in a versioned regional dataset: " + storedKey));
    }
}

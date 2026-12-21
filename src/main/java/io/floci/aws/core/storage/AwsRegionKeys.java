package io.floci.aws.core.storage;

import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.ScopeKeyCodec;

import java.util.Optional;

/**
 * AWS Region keys inside an account: {@code <region>/<key>}. A stored key starts with a Region when the label before
 * its first slash is one {@link RegionResolver#isKnownRegion} admits; any other key is regionless.
 */
public final class AwsRegionKeys implements ScopeKeyCodec {

    public static final AwsRegionKeys INSTANCE = new AwsRegionKeys();

    private AwsRegionKeys() {
    }

    @Override
    public String prefix(String region) {
        return region + "/";
    }

    @Override
    public Optional<String> scopeOf(String storedKey) {
        int slash = storedKey.indexOf('/');
        return slash > 0 && RegionResolver.isKnownRegion(storedKey.substring(0, slash))
                ? Optional.of(storedKey.substring(0, slash)) : Optional.empty();
    }
}

package com.floci.test;

import software.amazon.awssdk.regions.Region;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Skips a test that needs a second region when the fixture partition has only one (aws-eusc). */
final class PeerRegions {

    private PeerRegions() {
    }

    /** {@link TestFixtures#otherRegionInPartition()}, or aborts the calling test when there is none. */
    static Region require() {
        Region other = TestFixtures.otherRegionInPartition().orElse(null);
        assumeTrue(other != null, () -> "no second region in partition " + TestFixtures.partition());
        return other;
    }
}

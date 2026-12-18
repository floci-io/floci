package io.floci.aws.core.common.docker;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertSame;

@QuarkusTest
class CoreNetworkResolverIntegrationTest {

    @Inject
    CurrentContainerNetworkResolver membershipSource;

    // Core and AWS resolvers share a simple name; qualify the shared type.
    @Inject
    io.floci.core.docker.CurrentContainerNetworkResolver sharedResolver;

    @Test
    void sharedAndAwsInjectionPointsUseTheSameMembershipSource() {
        assertSame(membershipSource, sharedResolver);
    }
}

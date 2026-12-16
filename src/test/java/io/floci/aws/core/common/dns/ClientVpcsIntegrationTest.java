package io.floci.aws.core.common.dns;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Off a request, on a thread with no request context, the caller is in no VPC rather than an error. */
@QuarkusTest
class ClientVpcsIntegrationTest {

    @Inject
    ClientVpcs clientVpcs;

    @Test
    void offARequestTheCallerHasNoVpc() {
        assertEquals(Optional.empty(), CompletableFuture.supplyAsync(clientVpcs::ofCurrentRequest).join());
    }
}

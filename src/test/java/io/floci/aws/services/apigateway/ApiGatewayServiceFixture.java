package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.testing.InMemoryStorageFactory;

import static org.mockito.Mockito.mock;

/** Builds a real {@link ApiGatewayService} over in-memory stores, for unit tests in any package. */
public final class ApiGatewayServiceFixture {

    private ApiGatewayServiceFixture() {
    }

    public static ApiGatewayService service(InMemoryStorageFactory storageFactory) {
        return new ApiGatewayService(storageFactory, mock(EmulatorConfig.class), mock(TlsCertificateManager.class));
    }
}

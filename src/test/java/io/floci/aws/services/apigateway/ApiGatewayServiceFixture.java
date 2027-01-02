package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.function.Executable;

import static org.mockito.Mockito.mock;

/** Builds a real {@link ApiGatewayService} over in-memory stores, for unit tests in any package. */
public final class ApiGatewayServiceFixture {

    private ApiGatewayServiceFixture() {
    }

    public static ApiGatewayService service(InMemoryStorageFactory storageFactory) {
        return new ApiGatewayService(storageFactory, mock(EmulatorConfig.class), mock(TlsCertificateManager.class));
    }

    /** Asserts that {@code create} is refused as CreateStage of either API Gateway version refuses a taken name. */
    public static void assertStageExists(Executable create) {
        AwsRefusals.assertRefused("ConflictException", 409, "Stage already exists", create);
    }
}

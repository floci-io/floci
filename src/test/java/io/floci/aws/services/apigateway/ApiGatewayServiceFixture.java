package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.function.Executable;

import java.util.Map;

import static org.mockito.Mockito.mock;

/** Builds a real {@link ApiGatewayService} over in-memory stores, for unit tests in any package. */
public final class ApiGatewayServiceFixture {

    private ApiGatewayServiceFixture() {
    }

    public static ApiGatewayService service(InMemoryStorageFactory storageFactory) {
        return new ApiGatewayService(storageFactory, mock(EmulatorConfig.class), mock(TlsCertificateManager.class));
    }

    /** Makes a deployment of the API, which a stage needs, and returns its id. */
    public static String deploy(ApiGatewayService apis, String region, String apiId) {
        return apis.createDeployment(region, apiId, Map.of()).id();
    }

    /** Asserts that {@code call} is refused as CreateStage and UpdateStage refuse a deployment the API does not have. */
    public static void assertNoSuchDeployment(Executable call) {
        AwsRefusals.assertRefused("BadRequestException", "Deployment id does not exist", call);
    }

    /** Asserts that {@code create} is refused as CreateStage of either API Gateway version refuses a taken name. */
    public static void assertStageExists(Executable create) {
        AwsRefusals.assertRefused("ConflictException", 409, "Stage already exists", create);
    }
}

package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Nested;

/** The tests of the service and of its request handler, with the {@code v2} engine. */
class DynamoDbBlockEngineServiceTest {

    @Nested
    class Service extends DynamoDbServiceTest {
        @Override
        DynamoDbService newService() {
            return newBlockEngineService();
        }
    }

    @Nested
    class JsonHandler extends NativeDynamoDbJsonHandlerTest {
        @Override
        DynamoDbService newService() {
            return newBlockEngineService();
        }
    }

    private static DynamoDbService newBlockEngineService() {
        return new DynamoDbService(DynamoDbNativeEngine.V2, new InMemoryStorage<>(), null,
                new RegionResolver("us-east-1", "000000000000"), null);
    }
}

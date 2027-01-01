package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/** The tests of {@link DynamoDbBlockEngineServiceTest}, with the items of {@code v2} in files. */
class DynamoDbItemsOnDiskServiceTest {

    @TempDir
    Path directory;

    @Nested
    class Service extends DynamoDbServiceTest {
        @Override
        DynamoDbService newService() {
            return newServiceOnDisk();
        }
    }

    @Nested
    class JsonHandler extends NativeDynamoDbJsonHandlerTest {
        @Override
        DynamoDbService newService() {
            return newServiceOnDisk();
        }
    }

    private DynamoDbService newServiceOnDisk() {
        return new DynamoDbService(new DynamoDbItemsOnDisk(directory), new InMemoryStorage<>(), null,
                new RegionResolver("us-east-1", "000000000000"), null);
    }
}

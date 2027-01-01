package io.floci.aws.services.dynamodb;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;

import java.util.Map;
import java.util.UUID;

/** The tests of {@link DynamoDbBlockEngineFeaturesIntegrationTest}, with the items of {@code v2} in files. */
@QuarkusTest
@TestProfile(DynamoDbItemsOnDiskFeaturesIntegrationTest.FilesProfile.class)
class DynamoDbItemsOnDiskFeaturesIntegrationTest extends DynamoDbBlockEngineFeaturesIntegrationTest {

    public static final class FilesProfile implements QuarkusTestProfile {

        /** A new one for each run, because the tables of the last run would still be there. */
        private static final String DIRECTORY = "target/dynamodb-on-disk-features-" + UUID.randomUUID();

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.dynamodb.native-engine", "v2",
                    "floci.storage.services.dynamodb.mode", "persistent",
                    "floci.storage.persistent-path", DIRECTORY);
        }
    }
}

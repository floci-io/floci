package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbItemsOnDiskFeaturesIntegrationTest.FilesProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

import java.util.HashMap;
import java.util.Map;

/** {@link DynamoDbPartitionLimitIntegrationTest} with the items of {@code v2} in files. */
@QuarkusTest
@TestProfile(DynamoDbItemsOnDiskPartitionLimitIntegrationTest.LimitedFilesProfile.class)
class DynamoDbItemsOnDiskPartitionLimitIntegrationTest extends DynamoDbPartitionLimitIntegrationTest {

    /**
     * IAM enforcement is for the classes that share this: {@link DynamoDbItemsOnDiskKinesisUpdateIamIntegrationTest} and
     * {@link DynamoDbItemsOnDiskStreamPolicyIamIntegrationTest}.
     */
    public static class LimitedFilesProfile extends LimitedProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(super.getConfigOverrides());
            settings.putAll(new FilesProfile().getConfigOverrides());
            settings.put("floci.services.iam.enforcement-enabled", "true");
            return settings;
        }
    }
}

package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbItemsOnDiskFeaturesIntegrationTest.FilesProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** {@link DynamoDbBlockEngineTtlVisibilityIntegrationTest} with the items in files. */
@QuarkusTest
@TestProfile(FilesProfile.class)
class DynamoDbItemsOnDiskTtlVisibilityIntegrationTest extends DynamoDbBlockEngineTtlVisibilityIntegrationTest {
}

package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbItemsOnDiskPartitionLimitIntegrationTest.LimitedFilesProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** {@link DynamoDbKinesisUpdateIamIntegrationTest} with the items of {@code v2} in files. */
@QuarkusTest
@TestProfile(LimitedFilesProfile.class)
class DynamoDbItemsOnDiskKinesisUpdateIamIntegrationTest extends DynamoDbKinesisUpdateIamIntegrationTest {
}

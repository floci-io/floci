package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbItemsOnDiskIntegrationTest.OnDiskProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** {@link DynamoDbPointInTimeHistorySizeIntegrationTest} with the items of {@code v2} in files. */
@QuarkusTest
@TestProfile(OnDiskProfile.class)
class DynamoDbItemsOnDiskPointInTimeHistorySizeIntegrationTest extends DynamoDbPointInTimeHistorySizeIntegrationTest {
}

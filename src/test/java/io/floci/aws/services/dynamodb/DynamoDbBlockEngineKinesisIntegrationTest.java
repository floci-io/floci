package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbBlockEngineIntegrationTest.BlockEngineProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/**
 * The Kinesis streaming of {@link DynamoDbKinesisStreamingIntegrationTest} with the {@code v2} engine. It is not in
 * {@link DynamoDbBlockEngineFeaturesIntegrationTest}, because Quarkus injects nothing into a nested class.
 */
@QuarkusTest
@TestProfile(BlockEngineProfile.class)
class DynamoDbBlockEngineKinesisIntegrationTest extends DynamoDbKinesisStreamingIntegrationTest {
}

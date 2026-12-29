package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbBlockEngineIntegrationTest.BlockEngineProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** {@link DynamoDbTtlVisibilityIntegrationTest} with the {@code v2} engine. */
@QuarkusTest
@TestProfile(BlockEngineProfile.class)
class DynamoDbBlockEngineTtlVisibilityIntegrationTest extends DynamoDbTtlVisibilityIntegrationTest {
}

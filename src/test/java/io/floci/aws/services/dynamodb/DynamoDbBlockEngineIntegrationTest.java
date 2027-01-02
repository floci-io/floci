package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.DynamoDbServiceConfig.NativeEngine;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The requests of {@link DynamoDbIntegrationTest}, answered by the {@code v2} engine. */
@QuarkusTest
@TestProfile(DynamoDbBlockEngineIntegrationTest.BlockEngineProfile.class)
class DynamoDbBlockEngineIntegrationTest extends DynamoDbIntegrationTest {

    @Inject
    EmulatorConfig config;

    @Test
    void theSettingSelectsTheEngine() {
        assertEquals(NativeEngine.V2, config.services().dynamodb().nativeEngine());
    }

    public static class BlockEngineProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.dynamodb.native-engine", "v2");
        }
    }
}

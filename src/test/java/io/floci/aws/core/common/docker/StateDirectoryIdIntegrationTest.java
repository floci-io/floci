package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.PersistentStorageProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** The start gives the data directory its ID, what Floci creates in Docker carries it, and a state reset leaves it. */
@QuarkusTest
@TestProfile(PersistentStorageProfile.class)
class StateDirectoryIdIntegrationTest {

    @Inject
    EmulatorConfig config;

    @Test
    void theDataDirectoryKeepsTheIdTheLabelsCarry() throws IOException {
        String id = ContainerStorageHelper.defaultLabels(config).get(ContainerStorageHelper.STATE_LABEL);
        assertNotNull(id);

        given().when().post("/_floci/state/reset").then().statusCode(200);

        assertEquals("{\"id\":\"" + id + "\"}",
                Files.readString(Path.of(PersistentStorageProfile.STORAGE_DIR, StateDirectoryId.FILE)));
    }
}

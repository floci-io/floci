package io.floci.aws.lifecycle;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.vertx.http.HttpServerStart;
import io.vertx.core.http.HttpServerConfig;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks that this emulator's own hook settings and lifecycle reach floci-core's hook runner. What the runner does
 * with the scripts, such as their order, a failure or a timeout, is tested in floci-core.
 */
@QuarkusTest
@TestProfile(InitHooksIntegrationTest.HooksProfile.class)
@DisabledOnOs(OS.WINDOWS)
class InitHooksIntegrationTest {

    /** The configured HTTP port, which the lifecycle compares with; the test server listens on {@code test-port}. */
    private static final int PORT = 4566;

    @Inject
    EmulatorLifecycle lifecycle;

    @Test
    void runsTheScriptsOfThePhaseDirectoriesAndReportsThem() throws IOException {
        assertEquals(List.of("boot"), Files.readAllLines(HooksProfile.OUTPUT));

        // The test server listens on another port than the emulator's, so its own start event is ignored.
        lifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(PORT)));

        assertEquals(List.of("boot", "start", "ready"), Files.readAllLines(HooksProfile.OUTPUT));
        given()
            .when().get("/_floci/init")
            .then()
                .statusCode(200)
                .body("completed.boot", equalTo(true))
                .body("completed.start", equalTo(true))
                .body("completed.ready", equalTo(true))
                .body("scripts.boot.state", contains("successful"))
                .body("scripts.start.state", contains("successful"))
                .body("scripts.ready.state", contains("successful"));
    }

    public static final class HooksProfile implements QuarkusTestProfile {

        private static final Path ROOT = Path.of("target", "init-hooks-test").toAbsolutePath();
        static final Path OUTPUT = ROOT.resolve("output.txt");

        @Override
        public Map<String, String> getConfigOverrides() {
            try {
                Files.deleteIfExists(OUTPUT);
                for (String phase : List.of("boot", "start", "ready")) {
                    Path directory = Files.createDirectories(ROOT.resolve(phase + ".d"));
                    Files.writeString(directory.resolve("10-record.sh"), "echo " + phase + " >> '" + OUTPUT + "'\n");
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return Map.of(
                    "floci.init-hooks.dir", ROOT.toString(),
                    "quarkus.http.port", String.valueOf(PORT));
        }
    }
}

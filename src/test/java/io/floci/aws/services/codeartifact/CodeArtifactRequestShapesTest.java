package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.ParameterWindows;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The vendored {@code aws/codeartifact-request-shapes.json} gives the values botocore's model documents for
 * GetAuthorizationToken's {@code durationSeconds}, "0 and any number between 900 (15 minutes) and 43200 (12 hours)",
 * and the user guide's "default period of 12 hours".
 */
class CodeArtifactRequestShapesTest {

    @Test
    void aTokenTakesZeroAloneAndFifteenMinutesToTwelveHoursAndLastsTwelveHoursByDefault() {
        ParameterWindows.Window window = CodeArtifactRequestShapes.window("GetAuthorizationToken",
                "durationSeconds");

        assertEquals(new ParameterWindows.Window(List.of(0L), 900, 43200, 43200), window);
        assertTrue(window.takes(0));
        assertTrue(window.takes(900));
        assertTrue(window.takes(43200));
        assertFalse(window.takes(1));
        assertFalse(window.takes(899));
        assertFalse(window.takes(43201));
    }

    @Test
    void aMemberWithoutAWindowIsRefused() {
        assertThrows(IllegalStateException.class,
                () -> CodeArtifactRequestShapes.window("GetAuthorizationToken", "domain"));
        assertThrows(IllegalStateException.class, () -> CodeArtifactRequestShapes.window("ListDomains", "maxResults"));
    }
}

package io.floci.aws.core.common;

import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A secret string that is not JSON is treated as missing credentials, without its text in the log. */
class DatabaseSecretCredentialsLogTest {

    @Test
    void aSecretThatIsNotJsonIsNeverQuotedInTheLog() {
        String password = "hunter2SECRETVALUE";
        Optional<?>[] parsed = new Optional<?>[1];

        List<String> logged = LogCapture.captureFromThisThread(DatabaseSecretCredentials.class,
                () -> parsed[0] = DatabaseSecretCredentials.parse(password)).stream()
                .map(LogCapture::formatted).toList();

        assertTrue(parsed[0].isEmpty());
        assertFalse(logged.isEmpty(), "the failure is logged");
        assertTrue(logged.stream().noneMatch(line -> line.contains(password)), logged.toString());
    }
}

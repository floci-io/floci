package io.floci.aws.testing;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A classpath file listing the recorded answers a test knows Floci gives otherwise, one {@code id<TAB>reason} per line,
 * comment and blank lines skipped, as the tests replaying AWS's answers ({@link ResourcePolicyCapture}, the S3 policy
 * recordings) read it.
 */
public final class GapsFile {

    private GapsFile() {
    }

    /** The gaps {@code resource} lists, by id; none for a file that is not there. */
    public static Map<String, String> read(String resource) {
        Map<String, String> gaps = new LinkedHashMap<>();
        try (InputStream input = GapsFile.class.getResourceAsStream(resource)) {
            if (input == null) {
                return gaps;
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] fields = line.split("\t", 2);
                assertEquals(2, fields.length, resource + ": " + line);
                assertFalse(fields[1].isBlank(), resource + ": a gap needs a reason: " + line);
                assertNull(gaps.put(fields[0], fields[1]), resource + ": listed twice: " + fields[0]);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return gaps;
    }
}

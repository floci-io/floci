package io.floci.aws.services.s3;

import io.restassured.path.xml.XmlPath;

import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The timestamps of S3's XML responses, as S3 writes them: to the second with milliseconds. */
final class S3XmlTimestamps {

    // 2009-10-12T17:50:30.000Z, as in the API Reference's examples.
    private static final Pattern S3_TIMESTAMP = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.000Z");

    private S3XmlTimestamps() {
    }

    /**
     * Asserts that the response holds a timestamp at the path and that each one there is in S3's form. The path is
     * read as a list, so one element and several are read alike.
     */
    static void assertS3Timestamps(String xml, String path) {
        List<String> timestamps = XmlPath.from(xml).getList(path, String.class);
        assertFalse(timestamps.isEmpty(), "no timestamp at " + path);
        for (String timestamp : timestamps) {
            assertTrue(S3_TIMESTAMP.matcher(timestamp).matches(), path + " is " + timestamp);
        }
    }
}

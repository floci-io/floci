package io.floci.aws.core.common;

import io.floci.aws.testing.PublishedBodies;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpRequest.BodyPublisher;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MultipartFormBodyTest {

    @TempDir
    Path tempDir;

    @Test
    void aWrittenBodyReadsBackAsExactlyItsParts() throws Exception {
        byte[] content = {0x50, 0x4B, '\r', '\n', '-', '-', 0x00, (byte) 0xFF};
        Path staged = Files.write(tempDir.resolve("staged"), content);
        MultipartFormBody form = new MultipartFormBody()
                .field(":action", "file_upload")
                .file("gpg_signature", "pkg-1.0.tar.gz.asc", "signature".getBytes(StandardCharsets.UTF_8));

        BodyPublisher publisher = form.endingWith("content", "pkg-1.0.tar.gz", staged);
        byte[] body = PublishedBodies.bytesOf(publisher);

        assertEquals(body.length, publisher.contentLength());
        Path destination = tempDir.resolve("extracted");
        MultipartFormParser.ExtractedForm read = MultipartFormParser.extractFilePart(
                Files.write(tempDir.resolve("body"), body),
                MultipartFormParser.extractBoundary(form.contentType()).orElseThrow(), destination,
                MultipartFormParser.FileChoice.lastOf("content", Set.of("gpg_signature")));
        assertEquals(Map.of(":action", "file_upload"), read.fields());
        assertEquals("pkg-1.0.tar.gz", read.file().orElseThrow().filename());
        assertArrayEquals(content, Files.readAllBytes(destination));
        assertEquals("pkg-1.0.tar.gz.asc", read.smallFiles().get("gpg_signature").filename());
        assertEquals("signature", new String(read.smallFiles().get("gpg_signature").content(),
                StandardCharsets.UTF_8));
    }

    @Test
    void eachBodyHasItsOwnBoundary() {
        assertNotEquals(new MultipartFormBody().contentType(), new MultipartFormBody().contentType());
    }

    @Test
    void endingWithRefusesAFilenameWithAQuoteBackslashOrLineBreak() throws IOException {
        Path staged = Files.write(tempDir.resolve("staged"), new byte[0]);

        for (String filename : new String[] {"a\"b", "a\\b", "a\r\nb"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new MultipartFormBody().endingWith("content", filename, staged), filename);
        }
    }
}

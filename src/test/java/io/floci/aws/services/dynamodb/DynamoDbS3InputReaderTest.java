package io.floci.aws.services.dynamodb;

import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.GzipFixtures;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class DynamoDbS3InputReaderTest {

    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);

    @Test
    void aLineAtTheRecordBoundIsReadAndALongerOneThrows() throws IOException {
        String atBound = "x".repeat(DynamoDbS3InputReader.MAX_RECORD_BYTES);
        InputStream in = utf8(atBound + "\r\nnext");
        assertEquals(atBound, read(in));
        assertEquals("next", read(in));
        assertNull(read(in));

        InputStream tooLong = utf8(atBound + "y\n");
        IOException e = assertThrows(IOException.class, () -> read(tooLong));
        assertTrue(e.getMessage().contains("maximum record size"), e.getMessage());
    }

    @Test
    void aLineThatIsNotUtf8ThrowsForItselfAlone() throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes("first\n".getBytes(StandardCharsets.UTF_8));
        body.writeBytes("ba".getBytes(StandardCharsets.UTF_8));
        body.write(0xff);
        body.writeBytes("d\nlast é\n".getBytes(StandardCharsets.UTF_8));
        InputStream in = new ByteArrayInputStream(body.toByteArray());

        assertEquals("first", read(in));
        assertThrows(CharacterCodingException.class, () -> read(in));
        assertEquals("last é", read(in));
        assertNull(read(in));
    }

    @Test
    void closingAGzipObjectClosesItsDecompressor() throws IOException {
        byte[] gz = GzipFixtures.gzip("first\nsecond\n".getBytes(StandardCharsets.UTF_8));
        S3Object object = new S3Object("bucket", "data.json.gz", gz.length, "application/gzip", "etag");
        DynamoDbS3InputReader.ObjectLines lines = new DynamoDbS3InputReader.ObjectLines(
                new S3Service.ObjectRead(object, new ByteArrayInputStream(gz)), true);
        assertEquals("first", lines.next());

        lines.close();

        // The body here ignores close, so only a closed decompressor chain can refuse the next read.
        IOException e = assertThrows(IOException.class, lines::next);
        assertTrue(e.getMessage().contains("closed"), e.getMessage());
    }

    private String read(InputStream in) throws IOException {
        return DynamoDbS3InputReader.readLine(in, line, decoder);
    }

    private static InputStream utf8(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}

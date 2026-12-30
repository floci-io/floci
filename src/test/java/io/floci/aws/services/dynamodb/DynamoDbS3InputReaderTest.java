package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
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
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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

    /**
     * The snapshot opened is the one decided, before anything else is read of it, as S3's GetObject decides the key
     * of the version it serves; a refusal closes it.
     */
    @Test
    void theSnapshotOpenedIsDecidedFirstAndClosedWhenRefused() {
        S3Object object = new S3Object("bucket", "data.json", 4, "application/json", "etag");
        List<String> closed = new ArrayList<>();
        S3Service s3 = mock(S3Service.class);
        when(s3.openObject("bucket", "data.json", null)).thenReturn(new S3Service.ObjectRead(object,
                new ByteArrayInputStream("{}\n".getBytes(StandardCharsets.UTF_8)) {
                    @Override
                    public void close() {
                        closed.add("data.json");
                    }
                }));
        List<S3Object> decided = new ArrayList<>();

        AwsException refused = assertThrows(AwsException.class, () -> new DynamoDbS3InputReader(s3)
                .open("bucket", "data.json", false, snapshot -> {
                    decided.add(snapshot);
                    throw new AwsException("AccessDenied", "not authorized to perform: kms:Decrypt", 403);
                }));

        assertEquals("not authorized to perform: kms:Decrypt", refused.getMessage());
        assertSame(object, decided.getFirst());
        assertEquals(List.of("data.json"), closed);
        verify(s3, never()).requireArchivedObjectReadable(any());
    }

    private String read(InputStream in) throws IOException {
        return DynamoDbS3InputReader.readLine(in, line, decoder);
    }

    private static InputStream utf8(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}

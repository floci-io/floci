package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.EventStreamMessages;
import io.floci.aws.testing.EventStreamMessages.Message;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongFunction;

import static io.floci.aws.testing.EventStreamMessages.records;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SelectObjectContent over CSV and JSON read a record at a time, with the result written as it is
 * produced, so neither the object nor the result is held in memory.
 */
class S3SelectStreamingTest {

    private static final String CSV_USE = "<CSV><FileHeaderInfo>USE</FileHeaderInfo></CSV>";
    private static final String CSV_NONE = "<CSV><FileHeaderInfo>NONE</FileHeaderInfo></CSV>";
    private static final String JSON_IN = "<JSON/>";
    private static final String CSV_OUT = "<CSV/>";
    private static final S3SelectService.DuckCredential AS_DEFAULT_ACCOUNT =
            S3SelectService.DuckCredential.account("000000000000");

    private S3SelectService service;

    @BeforeEach
    void setUp() {
        FlociDuckClient duck = mock(FlociDuckClient.class);
        when(duck.isAvailable()).thenReturn(false);
        service = new S3SelectService(JacksonConfig.jsonMapper(), duck);
    }

    @ParameterizedTest
    @ValueSource(strings = {",", "\t"})
    void aCsvSelectStopsReadingAnEndlessObjectAtItsLimit(String delimiter) {
        InputStream body = endless(i -> i == 0 ? "name" + delimiter + "age\n" : "name" + i + delimiter + i + "\n");

        List<Message> events = assertTimeoutPreemptively(Duration.ofSeconds(30),
                () -> select(body, "SELECT name FROM S3Object WHERE age > 5 LIMIT 3", csvInput("USE", delimiter),
                        CSV_OUT));

        assertEquals("name6\nname7\nname8\n", records(events));
    }

    @Test
    void aJsonLinesSelectStopsReadingAnEndlessObjectAtItsLimit() {
        InputStream body = endless(i -> "{\"id\":" + i + "}\n");

        List<Message> events = assertTimeoutPreemptively(Duration.ofSeconds(30),
                () -> select(body, "SELECT id FROM S3Object WHERE id >= 10 LIMIT 2", JSON_IN, CSV_OUT));

        assertEquals("10\n11\n", records(events));
    }

    @Test
    void aJsonArrayIsReadAnElementAtATime() {
        InputStream body = endless(i -> (i == 0 ? "[" : ",") + "{\"id\":" + i + "}");

        List<Message> events = assertTimeoutPreemptively(Duration.ofSeconds(30),
                () -> select(body, "SELECT * FROM S3Object LIMIT 2", JSON_IN, "<JSON/>"));

        assertEquals("{\"id\":0}\n{\"id\":1}\n", records(events));
    }

    @Test
    void aMalformedJsonArrayReturnsTheRecordsBeforeIt() throws IOException {
        List<Message> events = select(bytes("[{\"id\":1},{\"id\":2},{\"id\":"), "SELECT id FROM S3Object",
                JSON_IN, CSV_OUT);

        assertEquals("1\n2\n", records(events));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\t", "&#9;", "&#x9;", "<![CDATA[\t]]>"})
    void aTabIsTheOutputDelimiterHoweverTheRequestWritesIt(String tab) throws IOException {
        List<Message> events = select(bytes("Alice,30\n"), "SELECT * FROM S3Object", CSV_NONE,
                "<CSV><FieldDelimiter>" + tab + "</FieldDelimiter></CSV>");

        assertEquals("Alice\t30\n", records(events));
    }

    /** The object holds a comma, a tab, a quote and a semicolon inside its values. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "SELECT * FROM S3Object | <CSV/> | ~\"a,b\",c\td\n\"e\"\"f\",g;h\n~",
        "SELECT * FROM S3Object | <CSV><FieldDelimiter/><RecordDelimiter/></CSV>"
                + " | ~\"a,b\",c\td\n\"e\"\"f\",g;h\n~",
        "SELECT * FROM S3Object | <CSV><FieldDelimiter>\t</FieldDelimiter></CSV>"
                + " | ~a,b\t\"c\td\"\n\"e\"\"f\"\tg;h\n~",
        "SELECT * FROM S3Object | <CSV><FieldDelimiter>::</FieldDelimiter></CSV>"
                + " | ~a,b::c\td\n\"e\"\"f\"::g;h\n~",
        "SELECT * FROM S3Object | <CSV><RecordDelimiter>;</RecordDelimiter></CSV>"
                + " | ~\"a,b\",c\td;\"e\"\"f\",\"g;h\";~",
        "SELECT COUNT(*), MAX(s.one) FROM S3Object s | <CSV><FieldDelimiter>\t</FieldDelimiter></CSV>"
                + " | ~2\t\"e\"\"f\"\n~"
    })
    void aValueIsQuotedForTheDelimitersTheOutputUses(String expression, String output, String expected)
            throws IOException {
        String csv = "one,two\n\"a,b\",c\td\n\"e\"\"f\",g;h\n";
        String json = "{\"one\":\"a,b\",\"two\":\"c\\td\"}\n{\"one\":\"e\\\"f\",\"two\":\"g;h\"}\n";

        assertEquals(expected, records(select(bytes(csv), expression, CSV_USE, output)));
        assertEquals(expected, records(select(bytes(json), expression, JSON_IN, output)));
    }

    /**
     * A tab separated object with a comma and a tab inside its values, an empty last column and a record of empty
     * fields only, written with another delimiter than it is read with.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "USE | SELECT * FROM S3Object | ~a,b;c\td\ne;\n;\n~",
        "USE | SELECT s.two FROM S3Object s WHERE s.one = 'a,b' | ~c\td\n~",
        "IGNORE | SELECT _2, _1 FROM S3Object | ~c\td;a,b\n;e\n;\n~",
        "NONE | SELECT * FROM S3Object | ~one;two\na,b;c\td\ne;\n;\n~"
    })
    void anObjectIsReadWithTheInputsFieldDelimiter(String fileHeaderInfo, String expression, String expected)
            throws IOException {
        String object = "one\ttwo\na,b\t\"c\td\"\ne\t\n\t\n";
        String output = "<CSV><FieldDelimiter>;</FieldDelimiter></CSV>";

        for (String lines : List.of(object, object.replace("\n", "\r\n"))) {
            assertEquals(expected, records(select(bytes(lines), expression, csvInput(fileHeaderInfo, "\t"), output)));
        }
    }

    /** Each object is of two gzip members or bzip2 streams, the second starting inside a record. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "<CSV><FileHeaderInfo>USE</FileHeaderInfo></CSV> | ~name,city\nA,x\nB~ | ~,y\n~",
        "<CSV><FileHeaderInfo>IGNORE</FileHeaderInfo></CSV> | ~name,city\nA,x\nB~ | ~,y\n~",
        "<JSON><Type>LINES</Type></JSON> | ~{\"name\":\"A\",\"city\":\"x\"}\n{\"name\":~ | ~\"B\",\"city\":\"y\"}\n~",
        "<JSON><Type>DOCUMENT</Type></JSON> | ~[{\"name\":\"A\",\"city\":\"x\"},\n{\"name\":~ | ~\"B\",\"city\":\"y\"}]~"
    })
    void aCompressedObjectIsReadAsItsUncompressedRecords(String format, String first, String second)
            throws IOException {
        for (String compressionType : List.of("NONE", "GZIP", "BZIP2")) {
            byte[] object = S3SelectRequests.compress(compressionType, first, second);

            List<Message> events = select(object, "SELECT * FROM S3Object",
                    S3SelectRequests.compressed(compressionType, format), CSV_OUT);

            assertEquals("A,x\nB,y\n", records(events), compressionType);
            assertEquals(object.length, stat(events, "BytesScanned"), compressionType);
            assertEquals(first.length() + second.length(), stat(events, "BytesProcessed"), compressionType);
        }
    }

    @ParameterizedTest
    @CsvSource({"GZIP, <CSV/>", "GZIP, <JSON/>", "BZIP2, <CSV/>", "BZIP2, <JSON/>"})
    void aCompressedObjectCutShortEndsTheStreamWithTruncatedInput(String compressionType, String format)
            throws IOException {
        byte[] whole = S3SelectRequests.compress(compressionType, "[1,2]\n");
        byte[] cut = Arrays.copyOf(whole, whole.length - 5);

        List<Message> events = select(cut, "SELECT COUNT(*) FROM S3Object",
                S3SelectRequests.compressed(compressionType, format), CSV_OUT);

        assertErrorAfter("", "TruncatedInput", "Object decompression failed. Check that the object is properly "
                + "compressed using the format specified in the request.", events);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GZIP", "BZIP2"})
    void aFailureToReadACompressedObjectIsNotADecompressionError(String compressionType) throws IOException {
        byte[] object = S3SelectRequests.compress(compressionType, "a,b\n");
        IOException failure = new IOException("disk");
        InputStream body = new SequenceInputStream(new ByteArrayInputStream(object, 0, object.length - 5),
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw failure;
                    }
                });

        IOException thrown = assertThrows(IOException.class, () -> select(body, "SELECT * FROM S3Object",
                S3SelectRequests.compressed(compressionType, CSV_NONE), CSV_OUT));

        assertSame(failure, thrown);
    }

    @Test
    void theInputDelimitersAreNotTheOutputs() throws IOException {
        String commas = "<CSV><RecordDelimiter>\n</RecordDelimiter><FieldDelimiter>,</FieldDelimiter></CSV>";
        String pipes = "<CSV><RecordDelimiter>;</RecordDelimiter><FieldDelimiter>|</FieldDelimiter></CSV>";

        assertEquals("Alice|30;", records(select(bytes("Alice,30\n"), "SELECT * FROM S3Object", commas, pipes)));
        assertEquals(S3SelectOutput.of("CSV"),
                S3SelectOutput.of("CSV", S3SelectRequests.body("SELECT * FROM S3Object", pipes, CSV_OUT)));
    }

    @Test
    void aLargeResultIsWrittenAsSeveralRecordsEventsOfWholeRecords() throws IOException {
        StringBuilder csv = new StringBuilder();
        for (int i = 0; i < 20_000; i++) {
            csv.append("row").append(i).append(',').append(i).append('\n');
        }

        List<Message> events = select(bytes(csv.toString()), "SELECT * FROM S3Object", CSV_NONE, CSV_OUT);

        List<Message> recordEvents = events.stream().filter(event -> "Records".equals(event.type())).toList();
        assertTrue(recordEvents.size() > 1, "a result of " + csv.length() + " bytes in one event");
        for (Message event : recordEvents) {
            assertTrue(new String(event.payload(), StandardCharsets.UTF_8).endsWith("\n"), "a record split across events");
        }
        assertEquals(csv.toString(), records(events));
        assertEquals(List.of("Stats", "End"), events.subList(events.size() - 2, events.size()).stream()
                .map(Message::type).toList());
        String stats = new String(events.get(events.size() - 2).payload(), StandardCharsets.UTF_8);
        assertTrue(stats.contains("<BytesReturned>" + csv.length() + "</BytesReturned>"), stats);
        assertTrue(stats.contains("<BytesScanned>" + csv.length() + "</BytesScanned>"), stats);
    }

    @Test
    void aResultWithNoRecordsStillHasARecordsEvent() throws IOException {
        List<Message> events = select(bytes("Alice,30\nBob,25\n"), "SELECT * FROM S3Object WHERE _2 > 99",
                CSV_NONE, CSV_OUT);

        assertEquals(List.of("Records", "Stats", "End"), events.stream().map(Message::type).toList());
        assertEquals(0, events.get(0).payload().length);
    }

    @Test
    void anInputFormatTheEvaluatorDoesNotReadReturnsTheObjectAsItIs() throws IOException {
        byte[] object = new byte[200_000];
        for (int i = 0; i < object.length; i++) {
            object[i] = (byte) ('a' + i % 26);
        }

        List<Message> events = select(object, "SELECT * FROM S3Object", "", CSV_OUT);

        ByteArrayOutputStream returned = new ByteArrayOutputStream();
        events.stream().filter(event -> "Records".equals(event.type()))
                .forEach(event -> returned.writeBytes(event.payload()));
        assertArrayEquals(object, returned.toByteArray());
    }

    @Test
    void aStatementOutsideTheGrammarFailsBeforeTheObjectIsReadAndClosesIt() {
        TrackedStream body = new TrackedStream(bytes("Alice,30\n"));

        AwsException error = assertThrows(AwsException.class, () -> service.select(read(body, 9), AS_DEFAULT_ACCOUNT,
                S3SelectRequests.body("DESCRIBE S3Object", CSV_NONE, CSV_OUT)));

        assertEquals("UnsupportedSqlOperation", error.getErrorCode());
        assertFalse(body.read, "the object was read");
        assertTrue(body.closed, "the object was left open");
    }

    @Test
    void aStatementTheEvaluatorDoesNotRunFailsBeforeTheObjectIsReadAndClosesIt() {
        TrackedStream body = new TrackedStream(bytes("Alice,30\n"));

        AwsException error = assertThrows(AwsException.class, () -> service.select(read(body, 9), AS_DEFAULT_ACCOUNT,
                S3SelectRequests.body("SELECT * FROM S3Object s WHERE TO_TIMESTAMP(s._2) > UTCNOW()", CSV_NONE,
                        CSV_OUT)));

        assertEquals("NotImplemented", error.getErrorCode());
        assertEquals(501, error.getHttpStatus());
        assertFalse(body.read, "the object was read");
        assertTrue(body.closed, "the object was left open");
    }

    @Test
    void theObjectIsClosedOnceTheResponseIsWritten() throws IOException {
        TrackedStream body = new TrackedStream(bytes("Alice,30\n"));

        S3SelectService.EventStream events = service.select(read(body, 9), AS_DEFAULT_ACCOUNT,
                S3SelectRequests.body("SELECT * FROM S3Object", CSV_NONE, CSV_OUT));
        assertFalse(body.closed, "closed before the response was written");
        events.writeTo(new ByteArrayOutputStream());

        assertTrue(body.closed);
    }

    @Test
    void aLimitThatStopsEarlyReportsTheBytesItRead() throws IOException {
        StringBuilder csv = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            csv.append("row").append(i).append(',').append(i).append('\n');
        }

        List<Message> events = select(bytes(csv.toString()), "SELECT * FROM S3Object LIMIT 1", CSV_NONE, CSV_OUT);

        assertEquals("row0,0\n", records(events));
        long scanned = stat(events, "BytesScanned");
        assertTrue(scanned > 0 && scanned < csv.length(), "scanned " + scanned + " of " + csv.length());
        assertEquals(scanned, stat(events, "BytesProcessed"));
    }

    @Test
    void aLineOfExactlyTheRecordLimitIsARecord() throws IOException {
        String line = "x".repeat(S3SelectEvaluator.MAX_RECORD_CHARS);

        List<Message> events = select(bytes(line + "\r\nend\n"), "SELECT * FROM S3Object", CSV_NONE, CSV_OUT);

        assertEquals(line + "\nend\n", records(events));
    }

    @Test
    void aCsvLineOverTheRecordLimitEndsTheStreamWithOverMaxRecordSize() throws IOException {
        String tooLong = "x".repeat(S3SelectEvaluator.MAX_RECORD_CHARS + 1);

        List<Message> events = select(bytes("a,1\n" + tooLong + "\nb,2\n"), "SELECT * FROM S3Object",
                CSV_NONE, CSV_OUT);

        assertOverMaxRecordSizeAfter("a,1\n", events);
    }

    @Test
    void anEndlessLineEndsTheStreamWithoutBeingHeld() {
        List<Message> events = assertTimeoutPreemptively(Duration.ofSeconds(30),
                () -> select(endless(i -> "xxxxxxxxxxxxxxxx"), "SELECT * FROM S3Object", CSV_NONE, CSV_OUT));

        assertOverMaxRecordSizeAfter("", events);
    }

    @Test
    void aJsonArrayElementOverTheRecordLimitEndsTheStream() throws IOException {
        String element = "{\"id\":\"" + "x".repeat(S3SelectEvaluator.MAX_RECORD_CHARS) + "\"}";

        List<Message> events = select(bytes("[{\"id\":1}," + element + ",{\"id\":3}]"),
                "SELECT id FROM S3Object", JSON_IN, CSV_OUT);

        assertOverMaxRecordSizeAfter("1\n", events);
    }

    @Test
    void whitespaceBetweenJsonArrayElementsIsNotPartOfARecord() throws IOException {
        String gap = " \n".repeat(S3SelectEvaluator.MAX_RECORD_CHARS);

        List<Message> events = select(bytes("[{\"id\":1}," + gap + "{\"id\":2}" + gap + "]"),
                "SELECT id FROM S3Object", JSON_IN, CSV_OUT);

        assertEquals("1\n2\n", records(events));
        assertEquals("End", events.get(events.size() - 1).type());
    }

    @Test
    void aNumericJsonArrayElementOverTheRecordLimitEndsTheStream() throws IOException {
        // The parser reads a number whole and then gives up on its own length limit. The element is
        // counted only to within what the parser has buffered ahead, so this one is over the record
        // limit by more than that.
        String number = "9".repeat(S3SelectEvaluator.MAX_RECORD_CHARS + 32 * 1024);

        List<Message> events = select(bytes("[1," + number + ",3]"), "SELECT * FROM S3Object", JSON_IN, "<JSON/>");

        assertOverMaxRecordSizeAfter("1\n", events);
    }

    @Test
    void anEndlessNumericJsonArrayElementEndsTheStreamWithoutBeingHeld() {
        InputStream body = endless(i -> i == 0 ? "[1,9" : "9999999999999999");

        List<Message> events = assertTimeoutPreemptively(Duration.ofSeconds(30),
                () -> select(body, "SELECT * FROM S3Object", JSON_IN, "<JSON/>"));

        assertOverMaxRecordSizeAfter("1\n", events);
    }

    @Test
    void anEndlessJsonArrayElementEndsTheStreamWithoutBeingHeld() {
        InputStream body = endless(i -> i == 0 ? "[{\"id\":\"" : "xxxxxxxxxxxxxxxx");

        List<Message> events = assertTimeoutPreemptively(Duration.ofSeconds(30),
                () -> select(body, "SELECT * FROM S3Object", JSON_IN, "<JSON/>"));

        assertOverMaxRecordSizeAfter("", events);
    }

    @Test
    void aResultRecordOverTheRecordLimitEndsTheStream() throws IOException {
        // Each input line is under the limit; the JSON record made of the header and the value is not.
        String column = "c".repeat(600_000);
        String value = "v".repeat(500_000);

        List<Message> events = select(bytes(column + "\n" + value + "\n"), "SELECT * FROM S3Object",
                CSV_USE, "<JSON/>");

        assertOverMaxRecordSizeAfter("", events);
    }

    private static String csvInput(String fileHeaderInfo, String fieldDelimiter) {
        return "<CSV><FileHeaderInfo>" + fileHeaderInfo + "</FileHeaderInfo><FieldDelimiter>" + fieldDelimiter
                + "</FieldDelimiter></CSV>";
    }

    private List<Message> select(byte[] object, String expression, String input, String output) throws IOException {
        return select(new ByteArrayInputStream(object), object.length, expression, input, output);
    }

    private List<Message> select(InputStream object, String expression, String input, String output)
            throws IOException {
        return select(object, Long.MAX_VALUE, expression, input, output);
    }

    private List<Message> select(InputStream object, long size, String expression, String input, String output)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.select(read(object, size), AS_DEFAULT_ACCOUNT, S3SelectRequests.body(expression, input, output))
                .writeTo(out);
        return EventStreamMessages.decode(out.toByteArray());
    }

    private static S3Service.ObjectRead read(InputStream body, long size) {
        return new S3Service.ObjectRead(new S3Object("bucket", "data", size, "text/plain", "\"etag\""), body);
    }

    private static void assertOverMaxRecordSizeAfter(String records, List<Message> events) {
        assertErrorAfter(records, "OverMaxRecordSize", "The length of a record in the input or result is greater than "
                + "the maxCharsPerRecord limit of 1 MB.", events);
    }

    private static void assertErrorAfter(String records, String code, String message, List<Message> events) {
        Message last = events.get(events.size() - 1);
        assertEquals("error", last.type(), "the stream does not end with an error message");
        assertEquals(code, last.headers().get(":error-code"));
        assertEquals(message, last.headers().get(":error-message"));
        assertEquals(0, last.payload().length);
        assertEquals(records, records(events));
        assertTrue(events.stream().noneMatch(event -> "Stats".equals(event.type()) || "End".equals(event.type())),
                "an errored stream has no Stats or End");
    }

    private static long stat(List<Message> events, String name) {
        String stats = events.stream().filter(event -> "Stats".equals(event.type())).findFirst().orElseThrow().text();
        int start = stats.indexOf("<" + name + ">") + name.length() + 2;
        return Long.parseLong(stats.substring(start, stats.indexOf("</" + name + ">")));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** {@code next.apply(0)}, {@code next.apply(1)}, ... encoded as UTF-8, without end. */
    private static InputStream endless(LongFunction<String> next) {
        return new InputStream() {
            private long index;
            private byte[] current = new byte[0];
            private int position;

            @Override
            public int read() {
                if (position == current.length) {
                    current = next.apply(index++).getBytes(StandardCharsets.UTF_8);
                    position = 0;
                }
                return current[position++] & 0xFF;
            }
        };
    }

    /** A body that records whether it was read or closed. */
    private static final class TrackedStream extends ByteArrayInputStream {
        private boolean read;
        private boolean closed;

        TrackedStream(byte[] data) {
            super(data);
        }

        @Override
        public synchronized int read() {
            read = true;
            return super.read();
        }

        @Override
        public synchronized int read(byte[] buffer, int offset, int length) {
            read = true;
            return super.read(buffer, offset, length);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }
}

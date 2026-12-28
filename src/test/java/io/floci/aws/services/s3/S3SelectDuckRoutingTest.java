package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.EventStreamMessages;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What S3 Select hands floci-duck: a statement written from an expression S3 Select's grammar accepts, over exactly
 * the object queried, read with the credential the request settled on.
 */
class S3SelectDuckRoutingTest {

    private static final String OWNER = "111111111111";
    private static final S3SelectService.DuckCredential AS_OWNER = S3SelectService.DuckCredential.account(OWNER);
    private static final String JSON_IN = "<JSON/>";
    private static final String CSV_USE = csvUse("");
    private static final String JSON_OUT = "<JSON/>";

    private FlociDuckClient duck;
    private S3SelectService service;

    @BeforeEach
    void setUp() {
        duck = mock(FlociDuckClient.class);
        when(duck.isAvailable()).thenReturn(true);
        when(duck.query(any(), any(), any(), any(), any())).thenReturn(List.of(Map.of("name", "Alice")));
        service = new S3SelectService(JacksonConfig.jsonMapper(), duck);
    }

    @Test
    void duckDbSqlOutsideTheGrammarNeverReachesTheSidecar() {
        AwsException fromAFile = assertThrows(AwsException.class,
                () -> select("data.json", "SELECT * FROM read_text('/etc/passwd')", JSON_IN));
        AwsException aFileFunction = assertThrows(AwsException.class,
                () -> select("data.parquet", "SELECT read_text('/etc/passwd') FROM S3Object", JSON_IN));

        assertEquals("ParseUnsupportedSyntax", fromAFile.getErrorCode());
        assertEquals("UnsupportedFunction", aFileFunction.getErrorCode());
        // A Parquet query starts the sidecar on its first call, so the refusal comes before any.
        verify(duck, never()).query(any(), any(), any(), any(), any());
    }

    @Test
    void theKeyIsReadAsWrittenWithTheRequestsCredential() throws IOException {
        S3SelectService.DuckCredential signed = new S3SelectService.DuckCredential("AKIAEXAMPLE", "secret", "token");

        select("it's a*b?.json", "SELECT s.name FROM S3Object s WHERE s.age > 30", JSON_IN, AS_OWNER);
        select("it's [1].csv", "SELECT name FROM S3Object", CSV_USE, AS_OWNER);
        select("it's.parquet", "SELECT * FROM S3Object", JSON_IN, signed);

        verify(duck).query("SELECT s3object.\"name\" FROM read_json_auto('s3://bucket/it''s a*b?.json') AS s3object"
                + " WHERE (s3object.\"age\" > 30)", S3SelectService.KEYS_AS_WRITTEN, OWNER, null, null);
        verify(duck).query("SELECT s3object.\"name\" FROM read_csv('s3://bucket/it''s [1].csv', header=true,"
                + " null_padding=true) AS s3object", S3SelectService.KEYS_AS_WRITTEN, OWNER, null, null);
        verify(duck).query("SELECT * FROM read_parquet('s3://bucket/it''s.parquet') AS s3object",
                S3SelectService.KEYS_AS_WRITTEN, "AKIAEXAMPLE", "secret", "token");
    }

    /** The delimiter is a DuckDB string literal, so a quote in it cannot end the option. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "~~ | ~~",
        "<FieldDelimiter/> | ~~",
        "<FieldDelimiter>&#9;</FieldDelimiter> | ~, delim='\t'~",
        "<FieldDelimiter>,</FieldDelimiter> | ~, delim=','~",
        "<FieldDelimiter>'</FieldDelimiter> | ~, delim=''''~",
        "<FieldDelimiter>\\</FieldDelimiter> | ~, delim='\\'~",
        "<FieldDelimiter>$</FieldDelimiter> | ~, delim='$'~",
        "<FieldDelimiter>\uD83D\uDE00</FieldDelimiter> | ~, delim='\uD83D\uDE00'~"
    })
    void duckDbReadsACsvObjectWithTheDelimiterTheRequestNames(String delimiter, String option) throws IOException {
        select("data.csv", "SELECT * FROM S3Object", csvUse(delimiter));

        verify(duck).query("SELECT * FROM read_csv('s3://bucket/data.csv', header=true, null_padding=true" + option
                + ") AS s3object", S3SelectService.KEYS_AS_WRITTEN, OWNER, null, null);
    }

    /** DuckDB takes a delimiter of up to 4 bytes, and reads a backslash and a t as a tab. */
    @ParameterizedTest
    @ValueSource(strings = {"', header=false) --", "::", "\\t"})
    void aDelimiterOfSeveralCharactersIsNeverHandedToDuckDb(String delimiter) throws IOException {
        String input = csvUse("<FieldDelimiter>" + delimiter + "</FieldDelimiter>");

        byte[] stream = select("data.csv", "SELECT s.b FROM S3Object s", input, "<CSV/>", AS_OWNER,
                "a" + delimiter + "b\n1" + delimiter + "2\n");

        assertEquals("2\n", EventStreamMessages.records(EventStreamMessages.decode(stream)));
        verify(duck, never()).query(any(), any(), any(), any(), any());
    }

    @Test
    void onlyAStatementWithTimestampsLoadsIcu() throws IOException {
        select("data.json", "SELECT DATE_ADD(year, 1, TO_TIMESTAMP(s.joined)) FROM S3Object s", JSON_IN);

        verify(duck).query(any(), eq(S3SelectService.KEYS_AS_WRITTEN + "\n" + S3SelectService.LOAD_ICU), eq(OWNER),
                eq(null), eq(null));
    }

    @Test
    void aKeyWithADotSegmentIsNeverHandedToDuckDb() throws IOException {
        AwsException json = assertThrows(AwsException.class,
                () -> select("../other/data.json", "SELECT name FROM S3Object", JSON_IN));
        AwsException parquet = assertThrows(AwsException.class,
                () -> select("a/./data.parquet", "SELECT * FROM S3Object", JSON_IN));
        when(duck.isAvailable()).thenReturn(false);
        String evaluated = select("../other/data.json", "SELECT name FROM S3Object", JSON_IN);

        assertEquals("NotImplemented", json.getErrorCode());
        assertEquals(501, json.getHttpStatus());
        assertEquals("NotImplemented", parquet.getErrorCode());
        assertTrue(evaluated.contains("{\"name\":\"Bob\"}"), evaluated);
        verify(duck, never()).query(any(), any(), any(), any(), any());
    }

    @Test
    void anExpressionOverS3SelectsLimitIsRefusedByEitherEngine() throws IOException {
        String prefix = "SELECT * FROM S3Object s WHERE s.name = '";
        // The limit is in bytes: at two bytes a character, these hold about half as many characters.
        int room = S3SelectSql.MAX_EXPRESSION_BYTES - prefix.length() - 1;
        String atTheLimit = prefix + "é".repeat(room / 2) + "a".repeat(room % 2) + "'";
        String overTheLimit = prefix + "é".repeat(room / 2 + 1) + "'";
        assertEquals(S3SelectSql.MAX_EXPRESSION_BYTES, atTheLimit.getBytes(StandardCharsets.UTF_8).length);

        select("data.json", atTheLimit, JSON_IN);
        AwsException throughDuckDb = assertThrows(AwsException.class,
                () -> select("data.json", overTheLimit, JSON_IN));
        when(duck.isAvailable()).thenReturn(false);
        AwsException evaluated = assertThrows(AwsException.class,
                () -> select("data.json", overTheLimit, JSON_IN));

        assertEquals("ExpressionTooLong", throughDuckDb.getErrorCode());
        assertEquals("The SQL expression is too long. The maximum byte-length for an SQL expression is 256 KB.",
                throughDuckDb.getMessage());
        assertEquals(400, throughDuckDb.getHttpStatus());
        assertEquals("ExpressionTooLong", evaluated.getErrorCode());
        verify(duck).query(any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "data.parquet | <CSV/> | ~\"a,b\",c\td\n1,\n~",
        "data.parquet | <CSV><FieldDelimiter>&#9;</FieldDelimiter></CSV> | ~a,b\t\"c\td\"\n1\t\n~",
        "data.json | <CSV><FieldDelimiter>&#9;</FieldDelimiter></CSV> | ~a,b\t\"c\td\"\n1\t\n~",
        "data.json | <CSV><RecordDelimiter>;</RecordDelimiter></CSV> | ~\"a,b\",c\td;1,;~"
    })
    void theRowsOfDuckDbAreWrittenWithTheOutputsDelimiters(String key, String output, String expected)
            throws IOException {
        Map<String, Object> nulls = new LinkedHashMap<>();
        nulls.put("one", 1);
        nulls.put("two", null);
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("one", "a,b");
        text.put("two", "c\td");
        when(duck.query(any(), any(), any(), any(), any())).thenReturn(List.of(text, nulls));

        byte[] stream = select(key, "SELECT * FROM S3Object", JSON_IN, output, AS_OWNER);

        assertEquals(expected, EventStreamMessages.records(EventStreamMessages.decode(stream)));
    }

    private static String csvUse(String delimiter) {
        return "<CSV><FileHeaderInfo>USE</FileHeaderInfo>" + delimiter + "</CSV>";
    }

    private String select(String key, String expression, String input) throws IOException {
        return select(key, expression, input, AS_OWNER);
    }

    private String select(String key, String expression, String input, S3SelectService.DuckCredential credential)
            throws IOException {
        return new String(select(key, expression, input, JSON_OUT, credential), StandardCharsets.UTF_8);
    }

    private byte[] select(String key, String expression, String input, String output,
                          S3SelectService.DuckCredential credential) throws IOException {
        return select(key, expression, input, output, credential, "{\"name\":\"Bob\"}\n");
    }

    private byte[] select(String key, String expression, String input, String output,
                          S3SelectService.DuckCredential credential, String content) throws IOException {
        byte[] body = content.getBytes(StandardCharsets.UTF_8);
        S3Object object = new S3Object("bucket", key, body.length, "application/octet-stream", "\"etag\"");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.select(new S3Service.ObjectRead(object, new ByteArrayInputStream(body)), credential,
                S3SelectRequests.body(expression, input, output)).writeTo(out);
        return out.toByteArray();
    }
}

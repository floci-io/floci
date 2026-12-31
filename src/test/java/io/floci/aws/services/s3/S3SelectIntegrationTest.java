package io.floci.aws.services.s3;

import io.floci.aws.testing.EventStreamMessages;
import io.floci.aws.testing.EventStreamMessages.Message;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class S3SelectIntegrationTest {

    // ── helpers ───────────────────────────────────────────────────────────

    private static void createBucketAndPut(String bucket, String key, String body) {
        createBucketAndPut(bucket, key, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void createBucketAndPut(String bucket, String key, byte[] body) {
        given().header("Host", bucket + ".localhost").when().put("/").then().statusCode(200);
        given().header("Host", bucket + ".localhost").contentType("application/octet-stream").body(body)
                .when().put("/" + key).then().statusCode(200);
    }

    private static ValidatableResponse select(
            String bucket, String key, String expression,
            String inputSerialization, String outputSerialization) {
        return selectExpectingStatus(bucket, key, expression, inputSerialization, outputSerialization, 200);
    }
    
    private static ValidatableResponse selectExpectingStatus(
            String bucket,
            String key,
            String expression,
            String inputSerialization,
            String outputSerialization,
            int expectedStatus) {
        return given()
                .header("Host", bucket + ".localhost")
                .queryParam("select", "")
                .queryParam("select-type", "2")
                .body(S3SelectRequests.body(expression, inputSerialization, outputSerialization))
                .when().post("/" + key)
                .then().statusCode(expectedStatus);
    }

    private static final String CSV_OUT = "<CSV/>";
    private static final String JSON_OUT = "<JSON/>";
    private static final String CSV_USE = "<CSV><FileHeaderInfo>USE</FileHeaderInfo></CSV>";
    private static final String CSV_NONE = "<CSV><FileHeaderInfo>NONE</FileHeaderInfo></CSV>";
    private static final String CSV_IGNORE = "<CSV><FileHeaderInfo>IGNORE</FileHeaderInfo></CSV>";
    private static final String JSON_IN = "<JSON/>";

    // ── Streamed responses ────────────────────────────────────────────────

    @Test
    void select_largeResultArrivesAsSeveralRecordsEvents() {
        String bucket = "sel-streamed-result";
        StringBuilder csv = new StringBuilder();
        for (int i = 0; i < 20_000; i++) {
            csv.append("row").append(i).append(',').append(i).append('\n');
        }
        createBucketAndPut(bucket, "big.csv", csv.toString());

        byte[] response = select(bucket, "big.csv", "SELECT * FROM S3Object", CSV_NONE, CSV_OUT)
                .contentType("application/octet-stream")
                .extract().asByteArray();

        List<Message> messages = EventStreamMessages.decode(response);
        List<Message> records = messages.stream().filter(message -> "Records".equals(message.type())).toList();
        assertTrue(records.size() > 1, "one Records event for a result of " + csv.length() + " bytes");
        assertEquals(csv.toString(), String.join("", records.stream().map(Message::text).toList()));
        assertEquals(List.of("Stats", "End"), messages.subList(messages.size() - 2, messages.size()).stream()
                .map(Message::type).toList());
        assertTrue(messages.get(messages.size() - 2).text().contains("<BytesReturned>" + csv.length() + "</BytesReturned>"));
    }

    @Test
    void select_recordOverTheLimitEndsTheStreamWithAnErrorMessage() {
        String bucket = "sel-record-limit";
        createBucketAndPut(bucket, "wide.csv", "a,1\n" + "x".repeat(S3SelectEvaluator.MAX_RECORD_CHARS + 1) + "\nb,2\n");

        byte[] response = select(bucket, "wide.csv", "SELECT * FROM S3Object", CSV_NONE, CSV_OUT)
                .extract().asByteArray();

        List<Message> messages = EventStreamMessages.decode(response);
        assertEquals(List.of("Records", "error"), messages.stream().map(Message::type).toList());
        assertEquals("a,1\n", messages.get(0).text());
        assertEquals("OverMaxRecordSize", messages.get(1).headers().get(":error-code"));
    }

    // ── Existing tests (preserved) ────────────────────────────────────────

    @Test
    void select_castReadsAFieldAsTheTypeItNames() {
        String bucket = "sel-cast";
        createBucketAndPut(bucket, "d.csv", "Alice,30\nBob,25\nCharlie,35");

        select(bucket, "d.csv", "SELECT * FROM S3Object s WHERE CAST(s._2 AS INTEGER) > 25", CSV_NONE, CSV_OUT)
                .body(containsString("Alice,30"))
                .body(containsString("Charlie,35"))
                .body(not(containsString("Bob")));
    }

    @Test
    void select_fromClauseAliasWrittenWithAs() {
        String bucket = "sel-as-alias";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25");

        assertEquals("Alice\n", records(select(bucket, "d.csv", "SELECT s.name FROM S3Object AS s WHERE s.age > 26",
                CSV_USE, CSV_OUT)));
    }

    @Test
    void select_countStarCountsTheRecords() {
        String bucket = "sel-count";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");

        assertEquals("3\n", records(select(bucket, "d.csv", "SELECT COUNT(*) FROM S3Object", CSV_USE, CSV_OUT)));
    }

    private static String records(ValidatableResponse response) {
        return EventStreamMessages.records(EventStreamMessages.decode(response.extract().asByteArray()));
    }

    @Test
    void select_statementOutsideTheGrammarGetsS3sError() {
        String bucket = "sel-grammar";
        createBucketAndPut(bucket, "d.csv", "Alice,30\nBob,25");

        selectExpectingStatus(bucket, "d.csv", "SELECT * FROM S3Object s JOIN S3Object t", CSV_NONE, CSV_OUT, 400)
                .body(containsString("<Code>ParseMalformedJoin</Code>"));
    }
    
    @Test
    void select_withWhereClause() {
        String bucket = "select-bucket";
        createBucketAndPut(bucket, "data.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        select(bucket, "data.csv", "SELECT * FROM S3Object s WHERE s.age > 30", CSV_USE, CSV_OUT)
                .body(containsString("Charlie,35"))
                .body(not(containsString("Alice,30")))
                .body(not(containsString("Bob,25")));
    }

    @Test
    void select_withProjection() {
        String bucket = "select-bucket-proj";
        createBucketAndPut(bucket, "data.csv", "name,age,city\nAlice,30,New York\nBob,25,London");
        select(bucket, "data.csv", "SELECT name, city FROM S3Object", CSV_USE, CSV_OUT)
                .body(containsString("Alice,New York"))
                .body(containsString("Bob,London"))
                .body(not(containsString("30")))
                .body(not(containsString("25")));
    }

    @Test
    void select_withLimit() {
        String bucket = "select-bucket-limit";
        createBucketAndPut(bucket, "data.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        select(bucket, "data.csv", "SELECT * FROM S3Object LIMIT 2", CSV_USE, CSV_OUT)
                .body(containsString("Alice,30"))
                .body(containsString("Bob,25"))
                .body(not(containsString("Charlie,35")));
    }

    // ── A: String literal / toUpperCase fix ───────────────────────────────

    @Test
    void select_whereStringEquality() {
        String bucket = "sel-str-eq";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE name = 'Alice'", CSV_USE, CSV_OUT)
                .body(containsString("Alice,30"))
                .body(not(containsString("Bob")))
                .body(not(containsString("Charlie")));
    }

    @Test
    void select_whereStringEquality_caseSensitive() {
        String bucket = "sel-str-case";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25");
        // 'alice' (lowercase) must NOT match 'Alice' — S3 Select = is case-sensitive
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE name = 'alice'", CSV_USE, CSV_OUT)
                .body(not(containsString("Alice")))
                .body(not(containsString("Bob")));
    }

    // ── B: FileHeaderInfo ─────────────────────────────────────────────────

    @Test
    void select_fileHeaderInfoNone() {
        String bucket = "sel-hdr-none";
        // With NONE, the first line is treated as data, positional refs must be used
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25");
        select(bucket, "d.csv", "SELECT _1 FROM S3Object", CSV_NONE, CSV_OUT)
                // header line itself appears as a data row
                .body(containsString("name"))
                .body(containsString("Alice"))
                .body(containsString("Bob"));
    }

    @Test
    void select_fileHeaderInfoIgnore() {
        String bucket = "sel-hdr-ignore";
        // With IGNORE, header row is skipped from output; positional refs work for data rows
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25");
        select(bucket, "d.csv", "SELECT _1 FROM S3Object", CSV_IGNORE, CSV_OUT)
                .body(containsString("Alice"))
                .body(containsString("Bob"))
                .body(not(containsString("name"))); // header row excluded
    }

    // ── C: Quoted CSV fields ──────────────────────────────────────────────

    @Test
    void select_quotedCsvField() {
        String bucket = "sel-quoted";
        // "Smith, John" contains a comma inside quotes — must not be split
        createBucketAndPut(bucket, "d.csv", "name,age\n\"Smith, John\",35\n\"Doe, Jane\",22");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE age > 30", CSV_USE, CSV_OUT)
                .body(containsString("Smith, John"))
                .body(not(containsString("Doe, Jane")));
    }

    // ── D: Enhanced WHERE operators ───────────────────────────────────────

    @Test
    void select_whereAnd() {
        String bucket = "sel-and";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,20\nCharlie,35");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE age > 20 AND age < 35", CSV_USE, CSV_OUT)
                .body(containsString("Alice,30"))
                .body(not(containsString("Bob")))
                .body(not(containsString("Charlie")));
    }

    @Test
    void select_whereOr() {
        String bucket = "sel-or";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE name = 'Alice' OR name = 'Charlie'", CSV_USE, CSV_OUT)
                .body(containsString("Alice"))
                .body(containsString("Charlie"))
                .body(not(containsString("Bob")));
    }

    @Test
    void select_whereNot() {
        String bucket = "sel-not";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE NOT age = 30", CSV_USE, CSV_OUT)
                .body(not(containsString("Alice")))
                .body(containsString("Bob,25"))
                .body(containsString("Charlie,35"));
    }

    @Test
    void select_whereLike() {
        String bucket = "sel-like";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25\nAlex,28");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE name LIKE 'Al%'", CSV_USE, CSV_OUT)
                .body(containsString("Alice"))
                .body(containsString("Alex"))
                .body(not(containsString("Bob")));
    }

    @Test
    void select_whereIsNull() {
        String bucket = "sel-isnull";
        // Bob's row has no city field → city IS NULL
        createBucketAndPut(bucket, "d.csv", "name,age,city\nAlice,30,NY\nBob,25");
        select(bucket, "d.csv", "SELECT name FROM S3Object WHERE city IS NULL", CSV_USE, CSV_OUT)
                .body(containsString("Bob"))
                .body(not(containsString("Alice")));
    }

    @Test
    void select_whereBetween() {
        String bucket = "sel-between";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,20\nCharlie,25");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE age BETWEEN 25 AND 30", CSV_USE, CSV_OUT)
                .body(containsString("Alice,30"))
                .body(containsString("Charlie,25"))
                .body(not(containsString("Bob,20")));
    }

    @Test
    void select_whereIn() {
        String bucket = "sel-in";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE name IN ('Alice', 'Charlie')", CSV_USE, CSV_OUT)
                .body(containsString("Alice"))
                .body(containsString("Charlie"))
                .body(not(containsString("Bob")));
    }

    @Test
    void select_whereGreaterOrEqual() {
        String bucket = "sel-gte";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE age >= 30", CSV_USE, CSV_OUT)
                .body(containsString("Alice,30"))   // exactly 30 must be included
                .body(containsString("Charlie,35"))
                .body(not(containsString("Bob,25")));
    }

    @Test
    void select_whereLessOrEqual() {
        String bucket = "sel-lte";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE age <= 25", CSV_USE, CSV_OUT)
                .body(containsString("Bob,25"))     // exactly 25 must be included
                .body(not(containsString("Alice,30")))
                .body(not(containsString("Charlie,35")));
    }

    // ── E: JSON input evaluation ──────────────────────────────────────────

    @Test
    void select_jsonLinesWithWhere() {
        String bucket = "sel-json-where";
        String jsonLines = "{\"name\":\"Alice\",\"age\":30}\n{\"name\":\"Bob\",\"age\":25}\n{\"name\":\"Charlie\",\"age\":35}";
        createBucketAndPut(bucket, "d.json", jsonLines);
        select(bucket, "d.json", "SELECT * FROM S3Object WHERE age > 30", JSON_IN, JSON_OUT)
                .body(containsString("Charlie"))
                .body(not(containsString("Alice")))
                .body(not(containsString("Bob")));
    }

    @Test
    void select_jsonLinesWithProjection() {
        String bucket = "sel-json-proj";
        String jsonLines = "{\"name\":\"Alice\",\"age\":30,\"city\":\"NY\"}\n{\"name\":\"Bob\",\"age\":25,\"city\":\"LA\"}";
        createBucketAndPut(bucket, "d.json", jsonLines);
        select(bucket, "d.json", "SELECT name FROM S3Object", JSON_IN, JSON_OUT)
                .body(containsString("Alice"))
                .body(containsString("Bob"))
                // check JSON key absence rather than raw substring to avoid binary CRC false-positives
                .body(not(containsString("\"age\":")))
                .body(not(containsString("\"city\":")));
    }

    @Test
    void select_jsonArrayWithWhere() {
        String bucket = "sel-json-arr";
        String jsonArray = "[{\"name\":\"Alice\",\"age\":30},{\"name\":\"Bob\",\"age\":25}]";
        createBucketAndPut(bucket, "d.json", jsonArray);
        select(bucket, "d.json", "SELECT * FROM S3Object WHERE age < 30", JSON_IN, JSON_OUT)
                .body(containsString("Bob"))
                .body(not(containsString("Alice")));
    }

    @Test
    void select_jsonLinesIsNull() {
        String bucket = "sel-json-null";
        String jsonLines = "{\"name\":\"Alice\",\"age\":30,\"city\":\"NY\"}\n{\"name\":\"Bob\",\"age\":25}";
        createBucketAndPut(bucket, "d.json", jsonLines);
        select(bucket, "d.json", "SELECT name FROM S3Object WHERE city IS NULL", JSON_IN, JSON_OUT)
                .body(containsString("Bob"))
                .body(not(containsString("Alice")));
    }

    // ── F: Output format ──────────────────────────────────────────────────

    @Test
    void select_csvInputJsonOutput() {
        String bucket = "sel-csv-json-out";
        createBucketAndPut(bucket, "d.csv", "name,age\nAlice,30\nBob,25");
        select(bucket, "d.csv", "SELECT * FROM S3Object", CSV_USE, JSON_OUT)
                .body(containsString("\"name\""))
                .body(containsString("\"Alice\""))
                .body(containsString("\"Bob\""));
    }

    @Test
    void select_jsonInputCsvOutput() {
        String bucket = "sel-json-csv-out";
        String jsonLines = "{\"name\":\"Alice\",\"age\":30}\n{\"name\":\"Bob\",\"age\":25}";
        createBucketAndPut(bucket, "d.json", jsonLines);
        select(bucket, "d.json", "SELECT name, age FROM S3Object", JSON_IN, CSV_OUT)
                .body(containsString("Alice,30"))
                .body(containsString("Bob,25"));
    }

    @Test
    void select_csvOutputIsWrittenWithItsOwnDelimiters() {
        String bucket = "sel-output-delimiters";
        createBucketAndPut(bucket, "d.csv", "\"Smith, John\",35\n\"tab\there\",22\n");

        assertEquals("Smith, John\t35;\"tab\there\"\t22;", records(select(bucket, "d.csv", "SELECT * FROM S3Object",
                "<CSV><FileHeaderInfo>NONE</FileHeaderInfo><FieldDelimiter>,</FieldDelimiter></CSV>",
                "<CSV><FieldDelimiter>&#9;</FieldDelimiter><RecordDelimiter>;</RecordDelimiter></CSV>")));
    }

    // ── Compressed objects ────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({"GZIP, GZIP", "BZIP2, BZIP2", "GZIP, BZIP2", "BZIP2, GZIP"})
    void select_compressionTypeSaysHowTheObjectIsCompressed(String compressionType, String actual)
            throws IOException {
        String bucket = "sel-" + compressionType.toLowerCase(Locale.ROOT) + "-" + actual.toLowerCase(Locale.ROOT);
        createBucketAndPut(bucket, "d.csv", S3SelectRequests.compress(actual, "Alice,30\n", "Bob,25\n"));
        String input = S3SelectRequests.compressed(compressionType, CSV_NONE);

        if (compressionType.equals(actual)) {
            assertEquals("Alice,30\nBob,25\n",
                    records(select(bucket, "d.csv", "SELECT * FROM S3Object", input, CSV_OUT)));
        } else {
            selectExpectingStatus(bucket, "d.csv", "SELECT * FROM S3Object", input, CSV_OUT, 400)
                    .body(containsString("<Code>InvalidCompressionFormat</Code>"))
                    .body(containsString("<Message>" + compressionType + " is not applicable to the queried object. "
                            + "Please correct the request and try again.</Message>"));
        }
    }

    // ── G: Real stats bytes ───────────────────────────────────────────────

    @Test
    void select_statsReflectsActualBytes() {
        String bucket = "sel-stats";
        String csvData = "name,age\nAlice,30\nBob,25\nCharlie,35";
        createBucketAndPut(bucket, "d.csv", csvData);
        // WHERE filters out 2 of 3 rows, so BytesReturned < BytesScanned
        select(bucket, "d.csv", "SELECT * FROM S3Object WHERE age > 30", CSV_USE, CSV_OUT)
                // Stats XML is embedded as UTF-8 in the binary event stream
                .body(containsString("<BytesScanned>"))
                .body(containsString("<BytesReturned>"))
                // Must not be the old hardcoded value
                .body(not(containsString("<BytesScanned>100</BytesScanned>")));
    }

    // Note: Parquet S3 Select tests (group H) require Docker + floci-duck and
    // are covered in compatibility-tests/ where the full stack is available.
}

package io.floci.aws.services.s3;

import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.testing.EventStreamMessages;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * S3 Select through the real floci-duck sidecar: a query reads the object it names and nothing else, whatever its
 * key holds, as the account whose bucket holds it, and the DuckDB statement Floci writes from an expression runs.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class S3SelectDuckDockerNightlyIntegrationTest {

    private static final String OTHER_ACCOUNT =
            "AWS4-HMAC-SHA256 Credential=111111111111/20260215/us-east-1/s3/aws4_request, SignedHeaders=host, "
                    + "Signature=abc";
    private static final String JSON = "<JSON/>";

    @Inject
    FlociDuckClient duck;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final List<Created> created = new ArrayList<>();

    private record Created(String authorization, String path) {}

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void startTheSidecar() {
        // JSON goes to floci-duck only while it runs; a first query starts it.
        duck.query("SELECT 1 AS ok", null);
    }

    @AfterEach
    void deleteObjects() {
        for (int i = created.size() - 1; i >= 0; i--) {
            request(created.get(i).authorization()).delete(created.get(i).path());
        }
    }

    @Test
    void aKeyWithGlobAndQuoteCharactersReadsOnlyItsObject() {
        String bucket = "select-glob-" + suffix;
        createBucket(null, bucket);
        put(null, bucket, "it's a*b?.json", "{\"name\":\"Alice\"}\n");
        put(null, bucket, "it's aZZb?.json", "{\"name\":\"Mallory\"}\n");

        assertEquals("{\"name\":\"Alice\"}\n", select(null, bucket, "it's a*b?.json", "SELECT s.name FROM S3Object s"));
    }

    @Test
    void aKeyWithADotSegmentIsNotReadAsAnotherObject() {
        String bucket = "select-dots-" + suffix;
        createBucket(null, bucket);
        put(null, bucket, "secret.json", "{\"name\":\"secret\"}\n");
        put(null, bucket, "docs/../secret.json", "{\"name\":\"own\"}\n");

        selectRequest(null, bucket, "docs/../secret.json", "SELECT * FROM S3Object")
                .then()
                .statusCode(501)
                .body(containsString("<Code>NotImplemented</Code>"));
    }

    @Test
    void anotherAccountsBucketOfTheSameNameIsNotRead() {
        String bucket = "select-account-" + suffix;
        createBucket(null, bucket);
        put(null, bucket, "rows.json", "{\"name\":\"default account\"}\n");
        createBucket(OTHER_ACCOUNT, bucket);
        put(OTHER_ACCOUNT, bucket, "rows.json", "{\"name\":\"other account\"}\n");

        assertEquals("{\"name\":\"other account\"}\n",
                select(OTHER_ACCOUNT, bucket, "rows.json", "SELECT s.name FROM S3Object s"));
    }

    @Test
    void theStatementWrittenFromAnExpressionRunsOnTheSidecar() {
        String bucket = "select-grammar-" + suffix;
        createBucket(null, bucket);
        put(null, bucket, "people.json", """
                {"name":"Alice","age":35,"joined":"2010-01-15T10:20:30Z","code":"xxAxx","tags":[1,2,3]}
                {"name":"Bob","age":25,"joined":"2012-06-01T00:00:00Z","code":"xBx","tags":[4,5,6]}
                {"name":"Carol","age":45,"joined":"2015-03-01T00:00:00Z","code":"C","tags":[7]}
                """);

        String records = select(null, bucket, "people.json", "SELECT s.name, s.tags[1] AS tag,"
                + " CAST(DATE_ADD(year, 5, CAST(s.joined AS TIMESTAMP)) AS STRING) AS later,"
                + " TRIM(BOTH 'x' FROM s.code) AS code, CASE WHEN s.age > 30 THEN 'over' ELSE 'under' END AS band"
                + " FROM S3Object s WHERE s.name IN ('Alice', 'Bob') AND s.name NOT LIKE 'C%' LIMIT 5");

        assertEquals("""
                {"name":"Alice","tag":2,"later":"2015-01-15 10:20:30+00","code":"A","band":"over"}
                {"name":"Bob","tag":5,"later":"2017-06-01 00:00:00+00","code":"B","band":"under"}
                """, records);
    }

    /** DuckDB detects a delimiter, here the comma each line holds, unless the statement names one. */
    @ParameterizedTest
    @ValueSource(strings = {"\t", ";", "'", "\\"})
    void aCsvObjectIsReadWithTheDelimiterTheRequestNames(String delimiter) {
        String bucket = "select-delimiter-" + suffix;
        createBucket(null, bucket);
        put(null, bucket, "rows.csv", String.join(delimiter, "a,b", "c") + "\n" + String.join(delimiter, "1,2", "3")
                + "\n" + String.join(delimiter, "4,5", "") + "\n");

        String records = select(null, bucket, "rows.csv", "SELECT * FROM S3Object",
                "<CSV><FileHeaderInfo>USE</FileHeaderInfo><FieldDelimiter>" + delimiter + "</FieldDelimiter></CSV>",
                "<CSV><FieldDelimiter>|</FieldDelimiter></CSV>");

        assertEquals("1,2|3\n4,5|\n", records);
    }

    /** DuckDB takes the compression from the key unless the statement names it. */
    @ParameterizedTest
    @CsvSource(quoteCharacter = '~', value = {
        "rows.csv, GZIP, <CSV><FileHeaderInfo>USE</FileHeaderInfo></CSV>, ~name\nAlice\nBob\n~",
        "rows.csv.gz, NONE, <CSV><FileHeaderInfo>USE</FileHeaderInfo></CSV>, ~name\nAlice\nBob\n~",
        "rows.json, GZIP, <JSON/>, ~{\"name\":\"Alice\"}\n{\"name\":\"Bob\"}\n~",
        "rows.json.gz, NONE, <JSON/>, ~{\"name\":\"Alice\"}\n{\"name\":\"Bob\"}\n~"
    })
    void anObjectIsReadWithTheCompressionTheRequestNames(String key, String compressionType, String format,
                                                         String rows) throws IOException {
        String bucket = "select-compression-" + suffix;
        createBucket(null, bucket);
        int half = rows.lastIndexOf('B');
        put(null, bucket, key, S3SelectRequests.compress(compressionType, rows.substring(0, half),
                rows.substring(half)));

        assertEquals("Alice\nBob\n", select(null, bucket, key, "SELECT * FROM S3Object",
                S3SelectRequests.compressed(compressionType, format), "<CSV/>"));
    }

    @Test
    void duckDbSqlIsRefusedWithTheS3SelectError() {
        String bucket = "select-refused-" + suffix;
        createBucket(null, bucket);
        put(null, bucket, "rows.json", "{\"name\":\"Alice\"}\n");

        selectRequest(null, bucket, "rows.json", "SELECT * FROM read_text('/etc/hostname')")
                .then()
                .statusCode(400)
                .body(containsString("<Code>ParseUnsupportedSyntax</Code>"));
    }

    private void createBucket(String authorization, String bucket) {
        request(authorization).put("/" + bucket).then().statusCode(200);
        created.add(new Created(authorization, "/" + bucket));
    }

    private void put(String authorization, String bucket, String key, String body) {
        put(authorization, bucket, key, body.getBytes(StandardCharsets.UTF_8));
    }

    private void put(String authorization, String bucket, String key, byte[] body) {
        String path = "/" + bucket + "/" + encodedKey(key);
        request(authorization).contentType("application/octet-stream").body(body).put(path).then().statusCode(200);
        created.add(new Created(authorization, path));
    }

    private String select(String authorization, String bucket, String key, String expression) {
        return select(authorization, bucket, key, expression, JSON, JSON);
    }

    private String select(String authorization, String bucket, String key, String expression, String input,
                          String output) {
        byte[] stream = selectRequest(authorization, bucket, key, expression, input, output)
                .then().statusCode(200).extract().asByteArray();
        return EventStreamMessages.records(EventStreamMessages.decode(stream));
    }

    private Response selectRequest(String authorization, String bucket, String key, String expression) {
        return selectRequest(authorization, bucket, key, expression, JSON, JSON);
    }

    private Response selectRequest(String authorization, String bucket, String key, String expression, String input,
                                   String output) {
        return request(authorization)
                .queryParam("select", "")
                .queryParam("select-type", "2")
                .body(S3SelectRequests.body(expression, input, output))
                .post("/" + bucket + "/" + encodedKey(key));
    }

    private static RequestSpecification request(String authorization) {
        RequestSpecification request = given().urlEncodingEnabled(false);
        return authorization == null ? request : request.header("Authorization", authorization);
    }

    // Every dot is escaped too, so no client resolves a ".." segment before Floci reads the key.
    private static String encodedKey(String key) {
        StringBuilder encoded = new StringBuilder();
        for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "-_~/".indexOf(c) >= 0) {
                encoded.append(c);
            } else {
                encoded.append('%').append(String.format("%02X", b & 0xff));
            }
        }
        return encoded.toString();
    }
}

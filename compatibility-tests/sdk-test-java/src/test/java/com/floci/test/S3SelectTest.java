package com.floci.test;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.async.SdkPublisher;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.Protocol;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.*;

@DisplayName("S3 SelectObjectContent")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@ResourceLock("floci-duck")
class S3SelectTest {

    private static S3Client s3;
    private static S3AsyncClient s3Async;
    private static final String BUCKET = "compat-select-bucket";

    @BeforeAll
    static void setup() {
        s3 = TestFixtures.s3Client();
        s3Async = S3AsyncClient.builder()
                .endpointOverride(TestFixtures.endpoint())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("test", "test")))
                .forcePathStyle(true)
                .httpClientBuilder(NettyNioAsyncHttpClient.builder().protocol(Protocol.HTTP1_1))
                .build();
        try {
            s3.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());
        } catch (BucketAlreadyOwnedByYouException ignored) {}
    }

    @AfterAll
    static void cleanup() {
        if (s3 == null) return;
        try {
            ListObjectsV2Response list = s3.listObjectsV2(
                    ListObjectsV2Request.builder().bucket(BUCKET).build());
            for (S3Object obj : list.contents()) {
                s3.deleteObject(DeleteObjectRequest.builder()
                        .bucket(BUCKET).key(obj.key()).build());
            }
            s3.deleteBucket(DeleteBucketRequest.builder().bucket(BUCKET).build());
        } catch (Exception ignored) {}
        s3Async.close();
        s3.close();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private void put(String key, String body) {
        put(key, body.getBytes(StandardCharsets.UTF_8));
    }

    private void put(String key, byte[] body) {
        s3.putObject(PutObjectRequest.builder().bucket(BUCKET).key(key).build(), RequestBody.fromBytes(body));
    }

    private static final InputSerialization CSV_USE = InputSerialization.builder()
            .csv(CSVInput.builder().fileHeaderInfo(FileHeaderInfo.USE).build()).build();
    private static final InputSerialization CSV_NONE = InputSerialization.builder()
            .csv(CSVInput.builder().fileHeaderInfo(FileHeaderInfo.NONE).build()).build();
    private static final InputSerialization CSV_IGNORE = InputSerialization.builder()
            .csv(CSVInput.builder().fileHeaderInfo(FileHeaderInfo.IGNORE).build()).build();
    private static final InputSerialization JSON_IN = InputSerialization.builder()
            .json(JSONInput.builder().type(JSONType.LINES).build()).build();
    private static final OutputSerialization CSV_OUT = OutputSerialization.builder()
            .csv(CSVOutput.builder().build()).build();
    private static final OutputSerialization JSON_OUT = OutputSerialization.builder()
            .json(JSONOutput.builder().build()).build();

    private String select(String key, String expression,
                          InputSerialization in, OutputSerialization out) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        CompletableFuture<Void> future = s3Async.selectObjectContent(
                SelectObjectContentRequest.builder()
                        .bucket(BUCKET).key(key)
                        .expression(expression)
                        .expressionType(ExpressionType.SQL)
                        .inputSerialization(in)
                        .outputSerialization(out)
                        .build(),
                SelectObjectContentResponseHandler.builder()
                        .subscriber(SelectObjectContentResponseHandler.Visitor.builder()
                                .onRecords(event -> {
                                    try {
                                        baos.write(event.payload().asByteArray());
                                    } catch (Exception e) {
                                        throw new RuntimeException(e);
                                    }
                                })
                                .build())
                        .build());
        future.join();
        return baos.toString(StandardCharsets.UTF_8);
    }

    // ── CSV WHERE clause ───────────────────────────────────────────────────────

    @Test
    @Order(1)
    @DisplayName("CSV: WHERE with numeric comparison")
    void csvWhereNumeric() {
        put("where-num.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        String result = select("where-num.csv", "SELECT * FROM S3Object WHERE age > 30", CSV_USE, CSV_OUT);
        assertThat(result).contains("Charlie").doesNotContain("Alice").doesNotContain("Bob");
    }

    @Test
    @Order(2)
    @DisplayName("CSV: column projection")
    void csvProjection() {
        put("proj.csv", "name,age,city\nAlice,30,New York\nBob,25,London");
        String result = select("proj.csv", "SELECT name, city FROM S3Object", CSV_USE, CSV_OUT);
        assertThat(result).contains("Alice,New York").contains("Bob,London")
                .doesNotContain("30").doesNotContain("25");
    }

    @Test
    @Order(3)
    @DisplayName("CSV: LIMIT")
    void csvLimit() {
        put("limit.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        String result = select("limit.csv", "SELECT * FROM S3Object LIMIT 2", CSV_USE, CSV_OUT);
        assertThat(result).contains("Alice").contains("Bob").doesNotContain("Charlie");
    }

    // ── String equality / case sensitivity ───────────────────────────────────

    @Test
    @Order(4)
    @DisplayName("CSV: string equality matches exact case")
    void csvStringEquality() {
        put("case.csv", "name,age\nAlice,30\nBob,25");
        String result = select("case.csv", "SELECT * FROM S3Object WHERE name = 'Alice'", CSV_USE, CSV_OUT);
        assertThat(result).contains("Alice").doesNotContain("Bob");
    }

    @Test
    @Order(5)
    @DisplayName("CSV: string equality is case-sensitive")
    void csvStringEqualityCaseSensitive() {
        put("case2.csv", "name,age\nAlice,30\nBob,25");
        String result = select("case2.csv", "SELECT * FROM S3Object WHERE name = 'alice'", CSV_USE, CSV_OUT);
        assertThat(result).doesNotContain("Alice").doesNotContain("Bob");
    }

    // ── FileHeaderInfo modes ──────────────────────────────────────────────────

    @Test
    @Order(6)
    @DisplayName("CSV: FileHeaderInfo=NONE treats header line as data")
    void csvFileHeaderInfoNone() {
        put("none.csv", "name,age\nAlice,30\nBob,25");
        String result = select("none.csv", "SELECT _1 FROM S3Object", CSV_NONE, CSV_OUT);
        assertThat(result).contains("name").contains("Alice").contains("Bob");
    }

    @Test
    @Order(7)
    @DisplayName("CSV: FileHeaderInfo=IGNORE skips header row")
    void csvFileHeaderInfoIgnore() {
        put("ignore.csv", "name,age\nAlice,30\nBob,25");
        String result = select("ignore.csv", "SELECT _1 FROM S3Object", CSV_IGNORE, CSV_OUT);
        assertThat(result).contains("Alice").contains("Bob").doesNotContain("name");
    }

    // ── Quoted fields ─────────────────────────────────────────────────────────

    @Test
    @Order(8)
    @DisplayName("CSV: quoted field with embedded comma is not split")
    void csvQuotedField() {
        put("quoted.csv", "name,age\n\"Smith, John\",35\n\"Doe, Jane\",22");
        String result = select("quoted.csv", "SELECT * FROM S3Object WHERE age > 30", CSV_USE, CSV_OUT);
        assertThat(result).contains("Smith, John").doesNotContain("Doe, Jane");
    }

    // ── Enhanced WHERE operators ──────────────────────────────────────────────

    @Test
    @Order(9)
    @DisplayName("CSV: WHERE AND")
    void csvWhereAnd() {
        put("and.csv", "name,age\nAlice,30\nBob,20\nCharlie,35");
        String result = select("and.csv", "SELECT * FROM S3Object WHERE age > 20 AND age < 35", CSV_USE, CSV_OUT);
        assertThat(result).contains("Alice").doesNotContain("Bob").doesNotContain("Charlie");
    }

    @Test
    @Order(10)
    @DisplayName("CSV: WHERE OR")
    void csvWhereOr() {
        put("or.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        String result = select("or.csv",
                "SELECT * FROM S3Object WHERE name = 'Alice' OR name = 'Charlie'", CSV_USE, CSV_OUT);
        assertThat(result).contains("Alice").contains("Charlie").doesNotContain("Bob");
    }

    @Test
    @Order(11)
    @DisplayName("CSV: WHERE LIKE")
    void csvWhereLike() {
        put("like.csv", "name,age\nAlice,30\nBob,25\nAlex,28");
        String result = select("like.csv", "SELECT * FROM S3Object WHERE name LIKE 'Al%'", CSV_USE, CSV_OUT);
        assertThat(result).contains("Alice").contains("Alex").doesNotContain("Bob");
    }

    @Test
    @Order(12)
    @DisplayName("CSV: WHERE BETWEEN")
    void csvWhereBetween() {
        put("between.csv", "name,age\nAlice,30\nBob,20\nCharlie,25");
        String result = select("between.csv",
                "SELECT * FROM S3Object WHERE age BETWEEN 25 AND 30", CSV_USE, CSV_OUT);
        assertThat(result).contains("Alice").contains("Charlie").doesNotContain("Bob");
    }

    @Test
    @Order(13)
    @DisplayName("CSV: WHERE IN")
    void csvWhereIn() {
        put("in.csv", "name,age\nAlice,30\nBob,25\nCharlie,35");
        String result = select("in.csv",
                "SELECT * FROM S3Object WHERE name IN ('Alice', 'Charlie')", CSV_USE, CSV_OUT);
        assertThat(result).contains("Alice").contains("Charlie").doesNotContain("Bob");
    }

    @Test
    @Order(14)
    @DisplayName("CSV: WHERE IS NULL")
    void csvWhereIsNull() {
        put("isnull.csv", "name,age,city\nAlice,30,NY\nBob,25");
        String result = select("isnull.csv",
                "SELECT name FROM S3Object WHERE city IS NULL", CSV_USE, CSV_OUT);
        assertThat(result).contains("Bob").doesNotContain("Alice");
    }

    // ── JSON input ────────────────────────────────────────────────────────────

    @Test
    @Order(15)
    @DisplayName("JSON Lines: WHERE clause")
    void jsonLinesWhere() {
        put("where.json",
                "{\"name\":\"Alice\",\"age\":30}\n{\"name\":\"Bob\",\"age\":25}\n{\"name\":\"Charlie\",\"age\":35}");
        String result = select("where.json", "SELECT * FROM S3Object WHERE age > 30", JSON_IN, JSON_OUT);
        assertThat(result).contains("Charlie").doesNotContain("Alice").doesNotContain("Bob");
    }

    @Test
    @Order(16)
    @DisplayName("JSON Lines: projection")
    void jsonLinesProjection() {
        put("proj.json",
                "{\"name\":\"Alice\",\"age\":30,\"city\":\"NY\"}\n{\"name\":\"Bob\",\"age\":25,\"city\":\"LA\"}");
        String result = select("proj.json", "SELECT name FROM S3Object", JSON_IN, JSON_OUT);
        assertThat(result).contains("Alice").contains("Bob")
                .doesNotContain("\"age\"").doesNotContain("\"city\"");
    }

    @Test
    @Order(17)
    @DisplayName("JSON Lines: IS NULL")
    void jsonLinesIsNull() {
        put("null.json",
                "{\"name\":\"Alice\",\"age\":30,\"city\":\"NY\"}\n{\"name\":\"Bob\",\"age\":25}");
        String result = select("null.json",
                "SELECT name FROM S3Object WHERE city IS NULL", JSON_IN, JSON_OUT);
        assertThat(result).contains("Bob").doesNotContain("Alice");
    }

    // ── Cross-format output ───────────────────────────────────────────────────

    @Test
    @Order(18)
    @DisplayName("CSV input → JSON output")
    void csvInputJsonOutput() {
        put("xfmt.csv", "name,age\nAlice,30\nBob,25");
        String result = select("xfmt.csv", "SELECT * FROM S3Object", CSV_USE, JSON_OUT);
        assertThat(result).contains("\"name\"").contains("\"Alice\"").contains("\"Bob\"");
    }

    @Test
    @Order(19)
    @DisplayName("JSON input → CSV output")
    void jsonInputCsvOutput() {
        put("xfmt.json", "{\"name\":\"Alice\",\"age\":30}\n{\"name\":\"Bob\",\"age\":25}");
        String result = select("xfmt.json", "SELECT name, age FROM S3Object", JSON_IN, CSV_OUT);
        assertThat(result).contains("Alice").contains("Bob");
    }

    // ── CSV output delimiters ─────────────────────────────────────────────────

    static Stream<Arguments> tabSeparatedResults() {
        String csv = "name,age\n\"Smith, John\",35\n\"tab\there\",22\n";
        String json = "{\"name\":\"Smith, John\",\"age\":35}\n{\"name\":\"tab\\there\",\"age\":22}\n";
        // The input's own delimiter is named too: it is not the output's.
        InputSerialization commas = InputSerialization.builder()
                .csv(CSVInput.builder().fileHeaderInfo(FileHeaderInfo.USE).fieldDelimiter(",").build()).build();
        String rows = "Smith, John\t35\n\"tab\there\"\t22\n";
        return Stream.of(
                Arguments.of("tab-use.csv", csv, commas, "SELECT * FROM S3Object", rows),
                Arguments.of("tab-ignore.csv", csv, CSV_IGNORE, "SELECT _1, _2 FROM S3Object", rows),
                Arguments.of("tab.json", json, JSON_IN, "SELECT s.name, s.age FROM S3Object s", rows),
                Arguments.of("tab-count.csv", csv, commas, "SELECT COUNT(*), MIN(name) FROM S3Object",
                        "2\tSmith, John\n"));
    }

    @ParameterizedTest(name = "{0}: {3}")
    @MethodSource("tabSeparatedResults")
    @Order(20)
    @DisplayName("CSV output: FieldDelimiter separates the fields")
    void csvOutputFieldDelimiter(String key, String object, InputSerialization in, String expression,
                                 String expected) {
        put(key, object);
        OutputSerialization tabs = OutputSerialization.builder()
                .csv(CSVOutput.builder().fieldDelimiter("\t").build()).build();
        assertThat(select(key, expression, in, tabs)).isEqualTo(expected);
    }

    // ── CSV input delimiters ──────────────────────────────────────────────────

    static Stream<Arguments> tabSeparatedObjects() {
        // Every line holds one comma, so a reader that takes or detects a comma as the delimiter splits it there.
        String rows = "Smith, John;NY\n\"semi;colon\";tab\there, too\nDoe, Jane;\n";
        return Stream.of(
                Arguments.of(FileHeaderInfo.USE, "SELECT * FROM S3Object", rows),
                Arguments.of(FileHeaderInfo.USE, "SELECT city FROM S3Object WHERE \"name, first\" = 'Smith, John'",
                        "NY\n"),
                Arguments.of(FileHeaderInfo.IGNORE, "SELECT _1, _2 FROM S3Object", rows),
                Arguments.of(FileHeaderInfo.NONE, "SELECT * FROM S3Object", "name, first;city\n" + rows));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("tabSeparatedObjects")
    @Order(21)
    @DisplayName("CSV input: FieldDelimiter splits the fields")
    void csvInputFieldDelimiter(FileHeaderInfo fileHeaderInfo, String expression, String expected) {
        put("input.tsv", "name, first\tcity\nSmith, John\tNY\nsemi;colon\t\"tab\there, too\"\nDoe, Jane\t\n");
        InputSerialization tabs = InputSerialization.builder()
                .csv(CSVInput.builder().fileHeaderInfo(fileHeaderInfo).fieldDelimiter("\t").build()).build();
        OutputSerialization semicolons = OutputSerialization.builder()
                .csv(CSVOutput.builder().fieldDelimiter(";").build()).build();
        assertThat(select("input.tsv", expression, tabs, semicolons)).isEqualTo(expected);
    }

    // ── Compressed input ──────────────────────────────────────────────────────

    private static final String COMPRESSED_ROWS = "name,city\nAlice,NY\nBob,LA\n";
    // COMPRESSED_ROWS as bzip2, which the JDK does not write.
    private static final byte[] BZIP2_ROWS = Base64.getDecoder().decode("QlpoOTFBWSZTWUnTlskAAAtXgAAQAAQwBQAgOieEICAA"
            + "Iag0Yg09IU0yMTExJVH2GyFD+MJBNuHRafi7kinChIJOnLZI");

    private static byte[] gzipRows() throws IOException {
        ByteArrayOutputStream object = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(object)) {
            gzip.write(COMPRESSED_ROWS.getBytes(StandardCharsets.UTF_8));
        }
        return object.toByteArray();
    }

    private static InputSerialization compressed(CompressionType compressionType, FileHeaderInfo fileHeaderInfo) {
        return InputSerialization.builder().compressionType(compressionType)
                .csv(CSVInput.builder().fileHeaderInfo(fileHeaderInfo).build()).build();
    }

    static Stream<Arguments> compressedObjects() throws IOException {
        byte[] gzip = gzipRows();
        byte[] plain = COMPRESSED_ROWS.getBytes(StandardCharsets.UTF_8);
        return Stream.of(
                Arguments.of("gzip.csv", gzip, CompressionType.GZIP, FileHeaderInfo.USE),
                Arguments.of("gzip.csv.gz", gzip, CompressionType.GZIP, FileHeaderInfo.IGNORE),
                Arguments.of("bzip2.csv", BZIP2_ROWS, CompressionType.BZIP2, FileHeaderInfo.USE),
                Arguments.of("bzip2.csv.bz2", BZIP2_ROWS, CompressionType.BZIP2, FileHeaderInfo.IGNORE),
                Arguments.of("plain.csv.gz", plain, CompressionType.NONE, FileHeaderInfo.USE),
                Arguments.of("plain.csv.gz", plain, null, FileHeaderInfo.USE));
    }

    @ParameterizedTest(name = "{0}: {2}, {3}")
    @MethodSource("compressedObjects")
    @Order(22)
    @DisplayName("Input: CompressionType, not the key, says how the object is compressed")
    void inputCompressionType(String key, byte[] object, CompressionType compressionType,
                              FileHeaderInfo fileHeaderInfo) {
        put(key, object);
        assertThat(select(key, "SELECT * FROM S3Object", compressed(compressionType, fileHeaderInfo), CSV_OUT))
                .isEqualTo("Alice,NY\nBob,LA\n");
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource({"BZIP2, InvalidCompressionFormat", "NONE, InvalidTextEncoding"})
    @Order(23)
    @DisplayName("Input: a gzip object is refused under another CompressionType")
    void inputCompressionTypeMismatch(CompressionType compressionType, String code) throws IOException {
        put("mismatch.csv.gz", gzipRows());
        assertThatThrownBy(() -> select("mismatch.csv.gz", "SELECT * FROM S3Object",
                compressed(compressionType, FileHeaderInfo.USE), CSV_OUT))
                .hasCauseInstanceOf(S3Exception.class)
                .satisfies(error -> {
                    S3Exception refusal = (S3Exception) error.getCause();
                    assertThat(refusal.statusCode()).isEqualTo(400);
                    assertThat(refusal.awsErrorDetails().errorCode()).isEqualTo(code);
                });
    }
}

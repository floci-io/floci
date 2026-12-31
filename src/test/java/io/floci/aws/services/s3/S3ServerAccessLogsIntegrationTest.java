package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static io.floci.aws.testing.S3Listings.keys;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class S3ServerAccessLogsIntegrationTest {

    @Inject
    S3AccessLogs accessLogs;

    @Test
    void aLoggingBucketsRequestsAreDeliveredToItsTargetInTheLogFormat() {
        createBuckets("sal-source", "sal-target");
        enableLogging("sal-source", "sal-target", "logs/", "");

        // Sent as encoded: the log keeps the key and the request URI as the request sent them.
        given().urlEncodingEnabled(false).body("hello").put("/sal-source/dir/a%20b.txt").then().statusCode(200);
        given().urlEncodingEnabled(false).get("/sal-source/dir/a%20b.txt").then().statusCode(200);
        given().get("/sal-source/missing.txt").then().statusCode(404);
        given().urlEncodingEnabled(false).delete("/sal-source/dir/a%20b.txt").then().statusCode(204);
        // Not a request the log names, so not recorded.
        given().queryParam("tagging", "").get("/sal-source");

        List<String> lines = awaitLines("sal-target", "logs/", 4);
        List<String> keys = keys("sal-target", "logs/");
        keys.forEach(key -> assertTrue(key.matches(
                "logs/\\d{4}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-[0-9A-F]{16}"), key));

        String put = matchingRecord(lines, " REST.PUT.OBJECT ");
        // The bucket owner is its canonical user ID, as the guide's example and Floci's ACL owners give it.
        assertTrue(put.matches("[0-9a-f]{64} sal-source \\[\\d{2}/\\w{3}/\\d{4}:\\d{2}:\\d{2}:\\d{2} \\+0000] "
                + "\\S+ - \\S+ REST.PUT.OBJECT dir/a%20b.txt \"PUT /sal-source/dir/a%20b.txt HTTP/1.1\" "
                + "200 - - 5 \\d+ - .*"), put);
        String get = matchingRecord(lines, " REST.GET.OBJECT dir/a%20b.txt ");
        assertTrue(get.contains(" REST.GET.OBJECT dir/a%20b.txt \"GET /sal-source/dir/a%20b.txt HTTP/1.1\" 200 - "),
                get);
        assertTrue(get.contains(" 200 - 5 5 "), get);
        String missing = matchingRecord(lines, " REST.GET.OBJECT missing.txt ");
        assertTrue(missing.contains(" REST.GET.OBJECT missing.txt \"GET /sal-source/missing.txt HTTP/1.1\" 404 "
                + "NoSuchKey "), missing);
        matchingRecord(lines, " REST.DELETE.OBJECT dir/a%20b.txt ");
        lines.forEach(line -> assertEquals(27, fields(line), line));
    }

    @Test
    void aCopyIsRecordedInBothBucketsAndABatchDeleteOncePerObject() {
        createBuckets("sal-copy-src", "sal-copy-dest", "sal-copy-logs");
        enableLogging("sal-copy-src", "sal-copy-logs", "src/", "");
        enableLogging("sal-copy-dest", "sal-copy-logs", "dest/", "");
        given().urlEncodingEnabled(false).body("one").put("/sal-copy-src/a%2Bb.txt").then().statusCode(200);
        given().body("two").put("/sal-copy-dest/b.txt").then().statusCode(200);

        // Flush the setup PUT before the copy so destination records span multiple deliveries.
        matchingRecord(awaitLines("sal-copy-logs", "dest/", 1), " REST.PUT.OBJECT b.txt ");

        // A literal + in the copy source is part of the key, which the log writes encoded.
        given().header("x-amz-copy-source", "/sal-copy-src/a+b.txt").put("/sal-copy-dest/copy.txt")
                .then().statusCode(200);
        // A copy that fails reads nothing from its source, so only the destination records it.
        given().header("x-amz-copy-source", "/sal-copy-src/missing.txt").put("/sal-copy-dest/none.txt")
                .then().statusCode(404);
        // A quiet answer lists none of the objects it deletes, which are recorded all the same.
        given().queryParam("delete", "")
                .body("<Delete><Quiet>true</Quiet><Object><Key>b.txt</Key></Object><Object><Key>copy.txt</Key>"
                        + "</Object></Delete>")
                .post("/sal-copy-dest").then().statusCode(200);

        List<String> source = awaitLines("sal-copy-logs", "src/", 2);
        String copySource = matchingRecord(source, " REST.COPY.OBJECT_GET ");
        assertTrue(copySource.contains(" sal-copy-src ") && copySource.contains(
                " REST.COPY.OBJECT_GET a%2Bb.txt \"PUT /sal-copy-dest/copy.txt HTTP/1.1\" 200 "), copySource);

        List<String> dest = awaitLines("sal-copy-logs", "dest/", 5);
        matchingRecord(dest, " REST.COPY.OBJECT copy.txt ");
        String missing = matchingRecord(dest, " REST.COPY.OBJECT none.txt ");
        assertTrue(missing.contains(" 404 NoSuchKey "), missing);
        String delete = matchingRecord(dest, " BATCH.DELETE.OBJECT b.txt ");
        assertTrue(delete.contains(" BATCH.DELETE.OBJECT b.txt \"POST /sal-copy-dest?delete"), delete);
        String deleteCopy = matchingRecord(dest, " BATCH.DELETE.OBJECT copy.txt ");
        assertTrue(deleteCopy.contains(" BATCH.DELETE.OBJECT copy.txt \"POST /sal-copy-dest?delete"), deleteCopy);
    }

    @Test
    void aPartitionedPrefixDeliversUnderTheSourcesAccountRegionAndBucket() {
        createBuckets("sal-part-source", "sal-part-target");
        enableLogging("sal-part-source", "sal-part-target", "p/",
                "<TargetObjectKeyFormat><PartitionedPrefix><PartitionDateSource>DeliveryTime</PartitionDateSource>"
                        + "</PartitionedPrefix></TargetObjectKeyFormat>");

        given().body("x").put("/sal-part-source/k").then().statusCode(200);
        awaitLines("sal-part-target", "p/", 1);

        String key = only(keys("sal-part-target", "p/"));
        assertTrue(key.matches("p/\\d{12}/us-east-1/sal-part-source/\\d{4}/\\d{2}/\\d{2}/"
                + "\\d{4}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-[0-9A-F]{16}"), key);
    }

    @Test
    void aBucketThatStopsLoggingRecordsNothingMore() {
        createBuckets("sal-off-source", "sal-off-target");
        enableLogging("sal-off-source", "sal-off-target", "logs/", "");
        given().queryParam("logging", "")
                .body("<BucketLoggingStatus xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"/>")
                .put("/sal-off-source").then().statusCode(200);

        given().body("x").put("/sal-off-source/k").then().statusCode(200);
        accessLogs.deliver();

        assertEquals(List.of(), keys("sal-off-target", "logs/"));
    }

    private static void createBuckets(String... buckets) {
        Stream.of(buckets).forEach(bucket -> given().put("/" + bucket).then().statusCode(200));
    }

    private static void enableLogging(String bucket, String target, String prefix, String keyFormat) {
        given().queryParam("logging", "")
                .body("<BucketLoggingStatus xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><LoggingEnabled>"
                        + "<TargetBucket>" + target + "</TargetBucket><TargetPrefix>" + prefix + "</TargetPrefix>"
                        + keyFormat + "</LoggingEnabled></BucketLoggingStatus>")
                .put("/" + bucket).then().statusCode(200);
    }

    private static List<String> lines(String bucket, String key) {
        return given().get("/" + bucket + "/" + key).then().statusCode(200).extract().asString().lines().toList();
    }

    private List<String> awaitLines(String bucket, String prefix, int count) {
        List<String> records = await("access records in " + bucket + "/" + prefix).atMost(Duration.ofSeconds(8))
                .until(() -> {
                    accessLogs.deliver();
                    return deliveredLines(bucket, prefix);
                }, lines -> lines.size() >= count);
        assertEquals(count, records.size(), records.toString());
        return records;
    }

    private static List<String> deliveredLines(String bucket, String prefix) {
        return keys(bucket, prefix).stream().flatMap(key -> lines(bucket, key).stream()).toList();
    }

    private static String matchingRecord(List<String> lines, String operation) {
        List<String> matching = lines.stream().filter(line -> line.contains(operation)).toList();
        assertEquals(1, matching.size(), lines.toString());
        return matching.get(0);
    }

    private static String only(List<String> keys) {
        assertEquals(1, keys.size(), keys.toString());
        return keys.get(0);
    }

    // The fields of a line, counting a quoted field, and the bracketed time, as one even where it holds spaces.
    private static int fields(String line) {
        int count = 0;
        boolean quoted = false;
        boolean bracketed = false;
        boolean inField = false;
        for (char c : line.toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && (c == '[' || c == ']')) {
                bracketed = c == '[';
            }
            if (c == ' ' && !quoted && !bracketed) {
                inField = false;
            } else if (!inField) {
                inField = true;
                count++;
            }
        }
        return count;
    }
}

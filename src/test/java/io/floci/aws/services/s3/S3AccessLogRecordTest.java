package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class S3AccessLogRecordTest {

    private static final Instant TIME = Instant.parse("2019-02-06T00:01:57Z");
    // The bucket owner's canonical user ID, from the guide's example record.
    private static final String OWNER = "79a59df900b949e55d96a1e698fbacedfd6e09d98eacf8f8d5218e7cd47ef2be";

    @Test
    void aRecordIsALineInTheGuidesFieldOrder() {
        S3AccessLogRecord put = new S3AccessLogRecord(OWNER, "amzn-s3-demo-bucket1", TIME, "192.0.2.3",
                "arn:aws:iam::123456789012:user/alice", "DD6CC733AEXAMPLE", "REST.PUT.OBJECT", "s3-dg.pdf",
                "PUT /amzn-s3-demo-bucket1/s3-dg.pdf HTTP/1.1", 200, null, 0L, 4406583L, 41754L, null,
                "S3Console/0.4", null, "s9lzHYrFp76ZVxRcpX9+5cjAnEH2ROuNkd2BHfIa6UkFVdtjf5mKR3=", "SigV4", "AuthHeader",
                "amzn-s3-demo-bucket1.s3.us-west-1.amazonaws.com", null);

        assertEquals(OWNER + " amzn-s3-demo-bucket1 [06/Feb/2019:00:01:57 +0000] 192.0.2.3 "
                + "arn:aws:iam::123456789012:user/alice DD6CC733AEXAMPLE REST.PUT.OBJECT s3-dg.pdf "
                + "\"PUT /amzn-s3-demo-bucket1/s3-dg.pdf HTTP/1.1\" 200 - - 4406583 41754 - \"-\" \"S3Console/0.4\" - "
                + "s9lzHYrFp76ZVxRcpX9+5cjAnEH2ROuNkd2BHfIa6UkFVdtjf5mKR3= SigV4 - AuthHeader "
                + "amzn-s3-demo-bucket1.s3.us-west-1.amazonaws.com - - - -", put.line());
    }

    @Test
    void anUnsignedFailedRequestLeavesWhatItLacksAsDashes() {
        S3AccessLogRecord missing = new S3AccessLogRecord("123456789012", "b", TIME, null, null, null,
                "REST.GET.OBJECT", "a key", "GET /b/a%20key HTTP/1.1", 404, "NoSuchKey", 243L, null, null,
                "http://example.com/\"x\"", null, null, null, null, null, "s3.localhost.floci.io", null);

        assertEquals("123456789012 b [06/Feb/2019:00:01:57 +0000] - - - REST.GET.OBJECT - "
                + "\"GET /b/a%20key HTTP/1.1\" 404 NoSuchKey 243 - - - \"http://example.com/\"x\"\" \"-\" - - - - - "
                + "s3.localhost.floci.io - - - -", missing.line());
    }

    @Test
    void aCopysReadIsRecordedInTheSourceBucketAndABatchDeleteOncePerObject() {
        S3AccessLogRecord copy = new S3AccessLogRecord("123456789012", "dest", TIME, "192.0.2.3", null, "R1",
                "REST.COPY.OBJECT", "copy.txt", "PUT /dest/copy.txt HTTP/1.1", 200, null, 234L, null, 5L, null, null,
                null, null, null, null, null, null);

        S3AccessLogRecord read = copy.inBucket("123456789012", "src", "REST.COPY.OBJECT_GET", "a.txt", "v1");
        assertEquals("src", read.bucket());
        assertEquals("REST.COPY.OBJECT_GET", read.operation());
        assertEquals("a.txt", read.key());
        assertEquals("v1", read.versionId());
        assertEquals("R1", read.requestId());

        S3AccessLogRecord deleted = copy.forObject("BATCH.DELETE.OBJECT", "copy.txt", null);
        assertEquals("BATCH.DELETE.OBJECT", deleted.operation());
        assertEquals(null, deleted.bytesSent());
    }
}

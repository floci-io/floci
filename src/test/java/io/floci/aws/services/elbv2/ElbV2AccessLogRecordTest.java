package io.floci.aws.services.elbv2;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The entry format of the Application Load Balancers guide's "Access log entries" and its examples. */
class ElbV2AccessLogRecordTest {

    private static final Instant TIME = Instant.parse("2018-07-02T22:23:00.186641Z");
    private static final Instant CREATED = Instant.parse("2018-07-02T22:22:48.364Z");

    @Test
    void anHttpEntryWritesTheGuidesFieldsInOrder() {
        ElbV2AccessLogRecord record = new ElbV2AccessLogRecord("http", TIME, "app/my-loadbalancer/50dc6c495c0c9188",
                "192.168.131.39:2817", "10.0.0.1:80", 0.000, 0.001, 0.000, 200, 200, 34, 366,
                "GET http://www.example.com:80/ HTTP/1.1", "curl/7.46.0", null, null,
                "arn:aws:elasticloadbalancing:us-east-2:123456789012:targetgroup/my-targets/73e2d6bc24d8a067",
                "Root=1-58337262-36d228ad5d99923122bbe354", null, null, "0", CREATED, "forward", null, null,
                "TID_1234abcd5678ef90", "10.0.1.15");

        assertEquals("http 2018-07-02T22:23:00.186641Z app/my-loadbalancer/50dc6c495c0c9188 192.168.131.39:2817 "
                + "10.0.0.1:80 0.000 0.001 0.000 200 200 34 366 \"GET http://www.example.com:80/ HTTP/1.1\" "
                + "\"curl/7.46.0\" - - arn:aws:elasticloadbalancing:us-east-2:123456789012:targetgroup/my-targets/"
                + "73e2d6bc24d8a067 \"Root=1-58337262-36d228ad5d99923122bbe354\" \"-\" \"-\" 0 "
                + "2018-07-02T22:22:48.364000Z \"forward\" \"-\" \"-\" \"10.0.0.1:80\" \"200\" \"-\" \"-\" "
                + "TID_1234abcd5678ef90 \"-\" \"-\" \"-\" 10.0.1.15 - -", record.line());
    }

    @Test
    void aFixedResponseHasNoTargetAndUnmeasuredTimes() {
        ElbV2AccessLogRecord record = new ElbV2AccessLogRecord("https", TIME, "app/my-loadbalancer/50dc6c495c0c9188",
                "192.168.131.39:2817", null, ElbV2AccessLogRecord.NOT_MEASURED, ElbV2AccessLogRecord.NOT_MEASURED,
                ElbV2AccessLogRecord.NOT_MEASURED, 503, null, 0, 0, "GET https://www.example.com:443/ HTTP/1.1",
                null, "ECDHE-RSA-AES128-GCM-SHA256", "TLSv1.2", null, "Root=1-58337262-36d228ad5d99923122bbe354",
                "www.example.com",
                "arn:aws:acm:us-east-2:123456789012:certificate/12345678-1234-1234-1234-123456789012", "1", CREATED,
                "fixed-response", null, null, "TID_1234abcd5678ef90", "10.0.1.15");

        String[] fields = record.line().split(" ");
        assertEquals("-", fields[4]);
        assertEquals("-1 -1 -1 503 -", String.join(" ", fields[5], fields[6], fields[7], fields[8], fields[9]));
        assertEquals("ECDHE-RSA-AES128-GCM-SHA256 TLSv1.2 -", String.join(" ", fields[16], fields[17], fields[18]));
        assertEquals("\"www.example.com\"", fields[20]);
        assertEquals("\"-\"", fields[15]);
        assertEquals("\"-\" \"-\"", fields[27] + " " + fields[28]);
    }

    @Test
    void aQuotedFieldEscapesQuotesAndBreaksNoLine() {
        ElbV2AccessLogRecord record = new ElbV2AccessLogRecord("http", TIME, "app/lb/1", "192.0.2.1:1", null,
                0, 0, 0, 400, null, 0, 0, "GET http://h:80/ HTTP/1.1", "say \"hi\"\r\nback\\slash", null, null,
                null, null, null, null, "-", CREATED, "", null, null, "TID_0", "10.0.1.15");

        assertEquals(1, record.line().lines().count());
        assertTrue(record.line().contains(" \"say \\\"hi\\\"  back\\\\slash\" "), record.line());
        // The actions, redirect, error, target, its status and both classification fields.
        assertTrue(record.line().contains(" \"-\" \"-\" \"-\" \"-\" \"-\" \"-\" \"-\" TID_0 "),
                record.line());
    }
}

package io.floci.aws.core.common;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;

/** Raw sockets, as no SDK sends one of these headers twice. */
@QuarkusTest
class RepeatedHeaderIntegrationTest {

    private static final String LIST_TABLES = "DynamoDB_20120810.ListTables";
    private static final String GET_ITEM = "DynamoDB_20120810.GetItem";

    @ParameterizedTest
    @CsvSource({
            "application/x-amz-json-1.0, DynamoDB_20120810.ListTables, DynamoDB_20120810.GetItem",
            "application/x-amz-json-1.0, DynamoDB_20120810.ListTables, DynamoDB_20120810.ListTables",
            "application/x-amz-json-1.1, AmazonSSM.DescribeParameters, AmazonSSM.GetParameter",
            "application/json,           AWSEvents.ListRules,          AWSEvents.PutEvents",
            "application/x-amz-cbor-1.1, Kinesis_20131202.ListStreams, Kinesis_20131202.PutRecord",
    })
    void aTargetSentTwiceIsRefused(String contentType, String first, String second) throws Exception {
        assertRefused("X-Amz-Target", post("/", "Content-Type: " + contentType, "X-Amz-Target: " + first,
                "X-Amz-Target: " + second));
        assertRefused("X-Amz-Target", post("/", "X-Amz-Target: " + first, "Content-Type: " + contentType,
                "x-amz-target: " + second));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Content-Type", "Smithy-Protocol", "X-Amz-Security-Token", "X-Amz-Date",
            "x-amz-content-sha256", "x-amz-copy-source", "X-Amz-Invocation-Type", "X-Amzn-SageMaker-Target-Model",
            "X-SES-SOURCE-ARN"})
    void anyOtherHeaderOfOneValueSentTwiceIsRefused(String header) throws Exception {
        assertRefused(header, post("/", header + ": a", "Accept: */*", header + ": a"));
        assertRefused(header, post("/bucket/key", header + ": a", header + ": b"));
    }

    /** The same signature twice is one signature. Of two different ones nobody can tell which signs the request. */
    @Test
    void anAuthorizationSentTwiceIsServedOnlyWhereBothAreTheSame() throws Exception {
        String signature = "Authorization: AWS4-HMAC-SHA256 Credential=%s/20260101/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=0";
        String[] headers = {"Content-Type: application/x-amz-json-1.0", "X-Amz-Target: " + LIST_TABLES,
                signature.formatted("111122223333"), "Accept: */*", signature.formatted("111122223333")};

        assertThat(post("/", headers), startsWith("HTTP/1.1 200"));
        headers[4] = signature.formatted("444455556666");
        String refused = post("/", headers);
        assertRefused("Authorization", refused);
        assertThat(refused, containsString("IncompleteSignatureException"));
    }

    @Test
    void aTargetSentOnceIsServed() throws Exception {
        assertThat(post("/", "Content-Type: application/x-amz-json-1.0", "X-Amz-Target: " + LIST_TABLES),
                startsWith("HTTP/1.1 200"));
        assertThat(post("/", "Content-Type: application/x-amz-json-1.0",
                "X-Amz-Target: " + LIST_TABLES + ", " + GET_ITEM), startsWith("HTTP/1.1 400"));
    }

    @Test
    void aHeaderThatHoldsAListMayBeSentTwice() throws Exception {
        for (String header : new String[]{"Accept", "If-None-Match", "Cookie", "x-amz-meta-note",
                "x-amz-object-attributes", "x-amz-grant-read", "X-Amzn-Trace-Id", "X-Custom"}) {
            assertThat(header, post("/", "Content-Type: application/x-amz-json-1.0", "X-Amz-Target: " + LIST_TABLES,
                    header + ": a", header + ": b"), startsWith("HTTP/1.1 200"));
        }
    }

    private static void assertRefused(String header, String response) {
        assertThat(header, response, startsWith("HTTP/1.1 400"));
        assertThat(header, response.toLowerCase(), containsString(
                "the header " + header.toLowerCase() + " must be sent once."));
    }

    private static String post(String path, String... headers) throws Exception {
        String request = "POST " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                + String.join("\r\n", headers) + "\r\nContent-Length: 2\r\n\r\n{}";
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            socket.setSoTimeout(30_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

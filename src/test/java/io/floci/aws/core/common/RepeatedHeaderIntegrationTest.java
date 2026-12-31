package io.floci.aws.core.common;

import io.floci.aws.testing.RawHttpResponse;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.cbor.CBORMapper;

import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.QueryRequests.unknownNames;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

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
        String signature = "Authorization: " + auth("111122223333", "dynamodb");
        String[] headers = {"Content-Type: application/x-amz-json-1.0", "X-Amz-Target: " + LIST_TABLES,
                signature, "Accept: */*", signature};

        assertThat(post("/", headers).status(), equalTo(200));
        headers[4] = "Authorization: " + auth("444455556666", "dynamodb");
        RawHttpResponse refused = post("/", headers);
        assertRefused("Authorization", refused);
        assertThat(refused.header("x-amzn-errortype"), equalTo("IncompleteSignatureException"));
    }

    @ParameterizedTest
    @CsvSource({
            "/,                                                            application/x-amz-cbor-1.1",
            "/service/GraniteServiceVersion20100801/operation/ListMetrics, application/cbor",
    })
    void aCborCallerReadsTheRefusalInCbor(String path, String contentType) throws Exception {
        RawHttpResponse refused = post(path, "Content-Type: " + contentType,
                "X-Amz-Target: Kinesis_20131202.ListStreams", "X-Amz-Date: a", "X-Amz-Date: a");

        assertRefused("X-Amz-Date", refused);
        assertThat(refused.header("Content-Type"), equalTo(contentType));
        JsonNode error = new CBORMapper().readTree(refused.body().getBytes(StandardCharsets.ISO_8859_1));
        assertThat(error.path("__type").asString(), equalTo("InvalidRequest"));
        assertThat(error.path("message").asString(), equalTo("The header X-Amz-Date must be sent once."));
    }

    @ParameterizedTest
    @CsvSource({
            "/,                        sqs,        <ErrorResponse><Error><Type>Sender</Type>, IncompleteSignature",
            "/2013-04-01/hostedzone,   route53,    <ErrorResponse><Error><Type>Sender</Type>, IncompleteSignature",
            "/2020-05-31/distribution, cloudfront, <ErrorResponse><Error><Type>Sender</Type>, IncompleteSignature",
            "/,                        ec2,        <Response><Errors><Error>,                 IncompleteSignature",
            "/v20180820/jobs,          s3,         /doc/2018-08-20/\"><Error>,       AuthorizationHeaderMalformed",
            "/bucket/key,              s3,         encoding=\"UTF-8\"?><Error>,      AuthorizationHeaderMalformed",
            "/bucket/key,              s3express,  encoding=\"UTF-8\"?><Error>,      AuthorizationHeaderMalformed",
    })
    void anXmlCallerReadsTheRefusalInItsServicesXml(String path, String service, String envelope, String signatureCode)
            throws Exception {
        String form = "Content-Type: application/x-www-form-urlencoded";
        String signature = "Authorization: " + auth("111122223333", service);
        RawHttpResponse refused = post(path, form, signature, "X-Amz-Date: a", "X-Amz-Date: a");
        RawHttpResponse twoSignatures = post(path, form, signature,
                "Authorization: " + auth("444455556666", service));

        assertRefused("X-Amz-Date", refused);
        assertThat(refused.body(), containsString(envelope + "<Code>InvalidRequest</Code>"));
        assertRefused("Authorization", twoSignatures);
        assertThat(twoSignatures.body(), containsString(envelope + "<Code>" + signatureCode + "</Code>"));
    }

    @Test
    void aQueryCallerReadsTheRefusalInXmlWithTheActionBehindOtherParameters() throws Exception {
        RawHttpResponse refused = RawHttpResponse.exchange(RestAssured.port, "GET /?" + unknownNames(1024)
                + "&Action=ListMetrics&Version=2010-08-01 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                + "X-Amz-Date: a\r\nX-Amz-Date: a\r\n\r\n");

        assertRefused("X-Amz-Date", refused);
        assertThat(refused.body(), containsString("<ErrorResponse><Error><Type>Sender</Type>"));
    }

    @Test
    void aTargetSentOnceIsServed() throws Exception {
        assertThat(post("/", "Content-Type: application/x-amz-json-1.0", "X-Amz-Target: " + LIST_TABLES).status(),
                equalTo(200));
        assertThat(post("/", "Content-Type: application/x-amz-json-1.0",
                "X-Amz-Target: " + LIST_TABLES + ", " + GET_ITEM).status(), equalTo(400));
    }

    @Test
    void aHeaderThatHoldsAListMayBeSentTwice() throws Exception {
        for (String header : new String[]{"Accept", "If-None-Match", "Cookie", "x-amz-meta-note",
                "x-amz-object-attributes", "x-amz-grant-read", "X-Amzn-Trace-Id", "X-Custom"}) {
            assertThat(header, post("/", "Content-Type: application/x-amz-json-1.0", "X-Amz-Target: " + LIST_TABLES,
                    header + ": a", header + ": b").status(), equalTo(200));
        }
    }

    private static void assertRefused(String header, RawHttpResponse response) {
        assertThat(header, response.status(), equalTo(400));
        assertThat(header, response.body().toLowerCase(), containsString(
                "the header " + header.toLowerCase() + " must be sent once."));
    }

    private static RawHttpResponse post(String path, String... headers) throws Exception {
        return RawHttpResponse.exchange(RestAssured.port, "POST " + path
                + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n" + String.join("\r\n", headers)
                + "\r\nContent-Length: 2\r\n\r\n{}");
    }
}

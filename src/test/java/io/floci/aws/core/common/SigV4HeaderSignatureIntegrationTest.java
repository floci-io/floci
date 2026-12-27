package io.floci.aws.core.common;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.ValidateSignaturesProfile;
import io.floci.aws.testutil.AppSyncRequestSigner;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.elasticloadbalancing.ElasticLoadBalancingClient;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code floci.auth.validate-signatures} authenticates every header-signed request, not only S3's:
 * a request signed with the wrong secret is refused in the error vocabulary of the protocol it
 * used, a request signed with the right one is served, and an unsigned request is left alone.
 * Shares {@link ValidateSignaturesProfile} with the S3 signature tests.
 */
@QuarkusTest
@TestProfile(ValidateSignaturesProfile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SigV4HeaderSignatureIntegrationTest {

    private static final String QUEUE = "validate-signatures-queue";
    private static final String JSON_1_0 = "application/x-amz-json-1.0";
    private static final String JSON_1_1 = "application/x-amz-json-1.1";
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String CBOR_1_1 = "application/x-amz-cbor-1.1";

    @Test
    @Order(100)
    void legacyS3HeadersRemainRejectedWhenGlobalSignatureValidationIsEnabled() {
        given().header("Authorization", "AWS 000000000001:local-signature")
                .put("/legacy-signature-rejected")
                .then().statusCode(400).body(containsString("AuthorizationHeaderMalformed"));
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void jsonRequestWithTheRightSecretIsServed() {
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "sqs"))
            .contentType(JSON_1_0)
            .header("X-Amz-Target", "AmazonSQS.CreateQueue")
            .body("{\"QueueName\":\"" + QUEUE + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("QueueUrl", containsString(QUEUE));
    }

    @Test
    @Order(2)
    void jsonRequestWithTheWrongSecretIsRefused() {
        given()
            .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "sqs"))
            .contentType(JSON_1_0)
            .header("X-Amz-Target", "AmazonSQS.ListQueues")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(403)
            .body("__type", equalTo("InvalidSignatureException"));

        given()
            .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "kms"))
            .contentType(JSON_1_1)
            .header("X-Amz-Target", "TrentService.ListKeys")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(403)
            .body("__type", equalTo("InvalidSignatureException"));
    }

    @Test
    void sigV4aHeaderToNonS3ServiceIsRefused() {
        given()
            .header("Authorization", "AWS4-ECDSA-P256-SHA256 Credential=test/20260101/sqs/aws4_request, "
                    + "SignedHeaders=content-type;host;x-amz-date;x-amz-region-set;x-amz-target, "
                    + "Signature=3006020101020101")
            .header("X-Amz-Region-Set", "us-east-1")
            .header("X-Amz-Date", "20260101T000000Z")
            .contentType(JSON_1_0)
            .header("X-Amz-Target", "AmazonSQS.ListQueues")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("IncompleteSignatureException"));
    }

    @Test
    @Order(3)
    void queryRequestWithTheWrongSecretIsRefusedInXml() {
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "iam"))
            .contentType(FORM)
            .body("Action=ListUsers&Version=2010-05-08")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "iam"))
            .contentType(FORM)
            .body("Action=ListUsers&Version=2010-05-08")
        .when()
            .post("/")
        .then()
            .statusCode(403)
            .body("ErrorResponse.Error.Code", equalTo("SignatureDoesNotMatch"));
    }

    @Test
    @Order(4)
    void restJsonRequestWithTheWrongSecretIsRefusedThroughTheErrorTypeHeader() {
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "scheduler"))
        .when()
            .get("/schedule-groups")
        .then()
            .statusCode(200);

        given()
            .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "scheduler"))
        .when()
            .get("/schedule-groups")
        .then()
            .statusCode(403)
            .header("X-Amzn-Errortype", equalTo("InvalidSignatureException"));
    }

    @Test
    void blankContentTypeKeepsTheRestJsonSignatureError() {
        given()
            .config(RestAssured.config().encoderConfig(
                    EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
            .header("Content-Type", "")
            .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "scheduler"))
        .when()
            .get("/schedule-groups")
        .then()
            .statusCode(403)
            .header("X-Amzn-Errortype", equalTo("InvalidSignatureException"));
    }

    @Test
    @Order(5)
    void pathWithEscapesVerifiesDoubleEncoded() {
        // A signature over the double-encoded ARN gets past authentication to Lambda's own 404.
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "lambda"))
            .urlEncodingEnabled(false)
        .when()
            .get("/2015-03-31/functions/arn%3Aaws%3Alambda%3Aus-east-1%3A000000000000%3Afunction%3Amissing")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(6)
    void queueUrlPathIsVerifiedBeforeItIsRewritten() {
        // An SDK v1 Query call posts to the queue URL; the router rewrites the path to / and
        // appends QueueUrl to the body, neither of which the client signed.
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "sqs"))
            .contentType(FORM)
            .body("Action=GetQueueAttributes&AttributeName.1=All&Version=2012-11-05")
        .when()
            .post("/000000000000/" + QUEUE)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(7)
    void cborContentTypeIsVerifiedAsTheClientSentIt() {
        // AwsCborContentTypeFilter rewrites application/x-amz-cbor-1.1 before matching; the client
        // signed the original. An empty CBOR map is the single byte 0xA0.
        byte[] emptyMap = {(byte) 0xA0};
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "kinesis").signingContentType())
            .contentType(CBOR_1_1)
            .header("X-Amz-Target", "Kinesis_20131202.ListStreams")
            .body(emptyMap)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "kinesis").signingContentType())
            .contentType(CBOR_1_1)
            .header("X-Amz-Target", "Kinesis_20131202.ListStreams")
            .body(emptyMap)
        .when()
            .post("/")
        .then()
            .statusCode(403)
            .contentType(containsString("cbor"))
            .header("x-amzn-query-error", startsWith("InvalidSignatureException"));
    }

    @Test
    @Order(8)
    void unknownAccessKeyIsRefused() {
        given()
            .filter(AwsRequestSigner.signedAs("AKIAUNKNOWNACCESSKEY", "some-secret", "sqs"))
            .contentType(JSON_1_0)
            .header("X-Amz-Target", "AmazonSQS.ListQueues")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(403)
            .body("__type", equalTo("UnrecognizedClientException"));

        given()
            .filter(AwsRequestSigner.signedAs("AKIAUNKNOWNACCESSKEY", "some-secret", "sts"))
            .contentType(FORM)
            .body("Action=GetCallerIdentity&Version=2011-06-15")
        .when()
            .post("/")
        .then()
            .statusCode(403)
            .body("ErrorResponse.Error.Code", equalTo("InvalidClientTokenId"));
    }

    @Test
    @Order(9)
    void iamCreatedKeyVerifiesWithItsOwnSecretOnly() throws Exception {
        URI endpoint = URI.create("http://localhost:" + RestAssured.port + "/");
        String userName;
        try (SignedIamUsers.User credentials = SignedIamUsers.createUser(endpoint, "validate-signatures-sqs-")) {
            userName = credentials.name();
            AwsRequestSigner user = credentials.signer("sqs");
            given()
                .filter(user)
                .contentType(JSON_1_0)
                .header("X-Amz-Target", "AmazonSQS.ListQueues")
                .body("{}")
            .when()
                .post("/")
            .then()
                .statusCode(200);

            given()
                .filter(user.withSecret("not-the-secret"))
                .contentType(JSON_1_0)
                .header("X-Amz-Target", "AmazonSQS.ListQueues")
                .body("{}")
            .when()
                .post("/")
            .then()
                .statusCode(403)
                .body("__type", equalTo("InvalidSignatureException"));
        }
        SignedIamUsers.iam(endpoint, "GetUser", Map.of("UserName", userName)).then().statusCode(404);
    }

    @ParameterizedTest
    @CsvSource({"sts, -1200", "sts, 1200", "sts, -840", "sts, 840",
            "sqs, -1200", "sqs, 1200", "sqs, -840", "sqs, 840",
            "lambda, -1200", "lambda, 1200", "lambda, -840", "lambda, 840"})
    @Order(10)
    void signatureClockSkewReportsTheDirectionAndCutoff(String service, long offset) {
        Instant signedAt = Instant.now().plusSeconds(offset).truncatedTo(ChronoUnit.SECONDS);
        boolean query = "sts".equals(service);
        boolean rest = "lambda".equals(service);
        RequestSpecification request = given()
                .filter(AwsRequestSigner.signedAs("test", "test", service).signedAt(signedAt));
        if (query) {
            request.contentType(FORM).body("Action=GetCallerIdentity&Version=2011-06-15");
        } else if (!rest) {
            request.contentType(JSON_1_0).header("X-Amz-Target", "AmazonSQS.ListQueues").body("{}");
        }
        long cutoffOffset = offset > 0 ? 900 : -900;
        Instant before = Instant.now().plusSeconds(cutoffOffset).truncatedTo(ChronoUnit.SECONDS);
        Response response = request.request(rest ? "GET" : "POST", rest ? "/2015-03-31/functions" : "/");
        Instant after = Instant.now().plusSeconds(cutoffOffset).truncatedTo(ChronoUnit.SECONDS);
        if (Math.abs(offset) < 900) {
            response.then().statusCode(200);
            return;
        }
        response.then().statusCode(403);
        String message;
        if (query) {
            response.then().body("ErrorResponse.Error.Code", equalTo("SignatureDoesNotMatch"));
            message = response.xmlPath().getString("ErrorResponse.Error.Message");
        } else {
            response.then().header("X-Amzn-Errortype", equalTo("InvalidSignatureException"));
            message = response.jsonPath().getString("message");
        }
        DateTimeFormatter format = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
        String prefix = offset > 0
                ? "Signature not yet current: " + format.format(signedAt) + " is still later than "
                : "Signature expired: " + format.format(signedAt) + " is now earlier than ";
        assertTrue(message.startsWith(prefix), message);
        Instant cutoff = Instant.from(format.parse(message.substring(prefix.length())));
        assertTrue(!cutoff.isBefore(before) && !cutoff.isAfter(after), message);
    }

    @Test
    @Order(11)
    void malformedAuthorizationHeaderIsIncomplete() {
        given()
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260101/us-east-1/sqs/aws4_request")
            .contentType(JSON_1_0)
            .header("X-Amz-Target", "AmazonSQS.ListQueues")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("IncompleteSignatureException"));
    }

    @Test
    @Order(12)
    void credentialScopeNamingAnotherVerifiersServiceIsStillVerified() {
        // Which verifier owns a request is decided by the resource it matched, not by the service
        // the caller wrote into its own credential scope.
        for (String scopeService : new String[]{"s3", "s3express", "execute-api"}) {
            given()
                .filter(AwsRequestSigner.signedAs("test", "not-the-secret", scopeService))
                .contentType(JSON_1_0)
                .header("X-Amz-Target", "AmazonSQS.ListQueues")
                .body("{}")
            .when()
                .post("/")
            .then()
                .statusCode(403)
                .body("__type", equalTo("InvalidSignatureException"));
        }
    }

    @Test
    @Order(13)
    void s3ControlIsVerifiedAndAnswersInXml() {
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "s3"))
            .header("x-amz-account-id", "000000000000")
        .when()
            .get("/v20180820/accesspoint")
        .then()
            .statusCode(200);

        given()
            .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "s3"))
            .header("x-amz-account-id", "000000000000")
        .when()
            .get("/v20180820/accesspoint")
        .then()
            .statusCode(403)
            .contentType(containsString("xml"))
            .body("ErrorResponse.Error.Code", equalTo("SignatureDoesNotMatch"));
    }

    @Test
    @Order(14)
    void restXmlServiceAnswersInXml() {
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "route53"))
        .when()
            .get("/2013-04-01/hostedzone")
        .then()
            .statusCode(200);

        given()
            .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "route53"))
        .when()
            .get("/2013-04-01/hostedzone")
        .then()
            .statusCode(403)
            .contentType(containsString("xml"))
            .body("ErrorResponse.Error.Code", equalTo("SignatureDoesNotMatch"));

        given()
            .filter(AwsRequestSigner.signedAs("AKIAUNKNOWNACCESSKEY", "some-secret", "route53"))
        .when()
            .get("/2013-04-01/hostedzone")
        .then()
            .statusCode(403)
            .body("ErrorResponse.Error.Code", equalTo("InvalidClientTokenId"));
    }

    @Test
    @Order(15)
    void clientSuppliedOriginalContentTypeCannotStandInForTheSignedOne() throws Exception {
        // Signed over one Content-Type, sent with another plus Floci's internal header claiming the
        // signed value. A raw client keeps both headers exactly as written. The internal header is
        // stripped on the way in, so the swap is a mismatch rather than a verified request.
        URI uri = URI.create("http://localhost:" + RestAssured.port + "/");
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> auth = AwsRequestSigner.signedAs("test", "test", "sqs").headersFor("POST", uri,
                Map.of("content-type", JSON_1_0, "x-amz-target", "AmazonSQS.ListQueues"), body);

        assertEquals(200, sendSqsListQueues(uri, auth, JSON_1_0, null, body).statusCode());

        HttpResponse<String> swapped = sendSqsListQueues(uri, auth, JSON_1_0 + "; charset=utf-8", JSON_1_0, body);
        assertEquals(403, swapped.statusCode());
        assertTrue(swapped.body().contains("InvalidSignatureException"), swapped.body());
    }

    @Test
    @Order(16)
    void executeApiRoutesAreLeftToTheirOwnAuthorizer() {
        // A wrong secret on an execute-api path is ExecuteApiSigV4Authorizer's call, per method:
        // here the API does not exist, so the answer is the controller's 404, not this filter's 403.
        for (String path : new String[]{"/execute-api/nope/stage/x", "/_aws/execute-api/nope/stage/x",
                "/restapis/nope/stage/_user_request_/x"}) {
            given()
                .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "execute-api"))
            .when()
                .get(path)
            .then()
                .statusCode(404);
        }
    }

    @Test
    @Order(17)
    void appSyncGraphqlIsLeftToItsOwnIamCheck() throws Exception {
        // The management plane is verified here like any other service; the GraphQL endpoint is
        // AppSync's own, and a wrong secret there gets AppSync's BadRequestException envelope.
        String apiId = given()
            .filter(AwsRequestSigner.signedAs("test", "test", "appsync"))
            .contentType("application/json")
            .body("{\"name\": \"validate-signatures-graphql\", \"authenticationType\": \"AWS_IAM\"}")
        .when()
            .post("/v1/apis")
        .then()
            .statusCode(200)
            .extract().path("graphqlApi.apiId");

        String query = "{\"query\": \"{ __typename }\"}";
        Map<String, String> forged = AppSyncRequestSigner.signedHeaders(apiId, "localhost:" + RestAssured.port,
                query, "test", "not-the-secret", "us-east-1", Instant.now());
        given()
            .headers(forged)
            .contentType("application/json")
            .body(query)
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then()
            .statusCode(400)
            .header("x-amzn-errortype", containsString("BadRequestException"))
            .body("errors[0].errorType", equalTo("BadRequestException"));
    }

    private static HttpResponse<String> sendSqsListQueues(URI uri, Map<String, String> auth, String contentType,
                                                         String claimedOriginal, byte[] body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .version(HttpClient.Version.HTTP_1_1)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .header("Content-Type", contentType)
                .header("X-Amz-Target", "AmazonSQS.ListQueues");
        auth.forEach(request::header);
        if (claimedOriginal != null) {
            request.header(AwsCborContentTypeFilter.ORIGINAL_CONTENT_TYPE_HEADER, claimedOriginal);
        }
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    @Order(18)
    void unsignedRequestIsLeftToIamEnforcement() {
        given()
            .contentType(JSON_1_0)
            .header("X-Amz-Target", "AmazonSQS.ListQueues")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(19)
    void queryGetAuthenticatesTheIssuedKeyBeforeDispatch() throws Exception {
        URI endpoint = URI.create("http://localhost:" + RestAssured.port + "/");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "validate-signatures-query-")) {
            AwsRequestSigner signer = user.signer("elasticloadbalancing");
            given().filter(signer)
                    .queryParam("Action", "DescribeLoadBalancers")
                    .queryParam("Version", "2012-06-01")
                    .get("/").then().statusCode(200)
                    .body(containsString("DescribeLoadBalancersResponse"));
            given().filter(signer.withSecret("not-the-issued-secret"))
                    .queryParam("Action", "DescribeLoadBalancers")
                    .queryParam("Version", "2012-06-01")
                    .get("/").then().statusCode(403)
                    .contentType(containsString("xml"))
                    .body("ErrorResponse.Error.Code", equalTo("SignatureDoesNotMatch"));
        }
    }

    @Test
    @Order(20)
    void presignedQueryGetAuthenticatesTheIssuedKeyBeforeDispatch() throws Exception {
        URI endpoint = URI.create("http://localhost:" + RestAssured.port + "/");
        Map<String, String> query = Map.of(
                "Action", "DescribeLoadBalancers", "Version", "2012-06-01");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "validate-signatures-presigned-"); HttpClient client = HttpClient.newHttpClient()) {
            AwsRequestSigner signer = user.signer("elasticloadbalancing");
            URI signed = signer.presignedUri("GET", endpoint, query, new byte[0]);
            HttpResponse<String> accepted = client.send(HttpRequest.newBuilder(signed).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, accepted.statusCode(), accepted.body());
            assertTrue(accepted.body().contains("DescribeLoadBalancersResponse"), accepted.body());

            URI forged = signer.withSecret("not-the-issued-secret")
                    .presignedUri("GET", endpoint, query, new byte[0]);
            HttpResponse<String> refused = client.send(HttpRequest.newBuilder(forged).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, refused.statusCode(), refused.body());
            assertEquals("SignatureDoesNotMatch",
                    new XmlPath(refused.body()).getString("ErrorResponse.Error.Code"));
        }
    }

    @Test
    @Order(21)
    void queryRequestOnPrefixedQueuePathIsVerifiedBeforeItIsRejectedAsInvalidAddress() {
        // AWS rejects a Query request on a /queue/{region}/ path, but only once the signature checks out.
        String path = "/queue/us-east-1/000000000000/" + QUEUE;
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "sqs"))
            .contentType(FORM)
            .body("Action=GetQueueAttributes&AttributeName.1=All&Version=2012-11-05")
        .when()
            .post(path)
        .then()
            .statusCode(404)
            .body("ErrorResponse.Error.Code", equalTo("InvalidAddress"));

        given()
            .filter(AwsRequestSigner.signedAs("test", "not-the-secret", "sqs"))
            .contentType(FORM)
            .body("Action=GetQueueAttributes&AttributeName.1=All&Version=2012-11-05")
        .when()
            .post(path)
        .then()
            .statusCode(403)
            .body("ErrorResponse.Error.Code", equalTo("SignatureDoesNotMatch"));
    }

    @ParameterizedTest
    @Order(22)
    @CsvSource({"dynamodb, sqs", "dynamodb, dynamo", "kinesis, dynamodb", "scheduler, sqs", "iam, dynamodb"})
    void headerSignedForAnotherServiceIsRefused(String receiver, String signedFor) {
        String message = "Credential should be scoped to correct service: '" + receiver + "'";
        send(receiver, receiver).then().statusCode(200);

        Response refused = send(receiver, signedFor);

        refused.then().statusCode(403);
        switch (receiver) {
            case "iam" -> refused.then()
                    .body("ErrorResponse.Error.Code", equalTo("SignatureDoesNotMatch"))
                    .body("ErrorResponse.Error.Message", equalTo(message));
            case "kinesis" -> refused.then().contentType(containsString("cbor"))
                    .header("x-amzn-query-error", startsWith("InvalidSignatureException"));
            default -> refused.then()
                    .header("X-Amzn-Errortype", equalTo("InvalidSignatureException"))
                    .body("__type", equalTo("InvalidSignatureException"))
                    .body("message", equalTo(message));
        }
    }

    /** One call of {@code receiver}, signed with the right secret for {@code signedFor}. */
    private static Response send(String receiver, String signedFor) {
        AwsRequestSigner signer = AwsRequestSigner.signedAs("test", "test", signedFor);
        return switch (receiver) {
            case "dynamodb" -> given().filter(signer).contentType(JSON_1_0)
                    .header("X-Amz-Target", "DynamoDB_20120810.ListTables").body("{}").post("/");
            case "kinesis" -> given().filter(signer.signingContentType()).contentType(CBOR_1_1)
                    .header("X-Amz-Target", "Kinesis_20131202.ListStreams").body(new byte[]{(byte) 0xA0}).post("/");
            case "scheduler" -> given().filter(signer).get("/schedule-groups");
            case "iam" -> given().filter(signer).contentType(FORM)
                    .body("Action=ListUsers&Version=2010-05-08").post("/");
            default -> throw new IllegalArgumentException(receiver);
        };
    }

    @Test
    @Order(23)
    void sdkClientsOfServicesThatShareASigningNameAreServed() {
        try (ApiGatewayV2Client apis = AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1);
             BedrockClient bedrock = AwsTestClients.create(BedrockClient.builder(), "test", Region.US_EAST_1);
             EventBridgeV2Client buses = AwsTestClients.create(EventBridgeV2Client.builder(), "test", Region.US_EAST_1);
             ElasticLoadBalancingClient classic = AwsTestClients.create(ElasticLoadBalancingClient.builder(), "test",
                     Region.US_EAST_1)) {
            assertEquals(200, apis.getApis().sdkHttpResponse().statusCode());
            assertEquals(200, bedrock.listGuardrails(request -> { }).sdkHttpResponse().statusCode());
            assertEquals(200, buses.listEventBuses(request -> { }).sdkHttpResponse().statusCode());
            assertEquals(200, classic.describeLoadBalancers().sdkHttpResponse().statusCode());
        }
    }

    /** Each answer is the service's own, so the request got past the signature check. */
    @ParameterizedTest
    @Order(24)
    @ValueSource(booleans = {false, true})
    void servicesThatShareASigningNameAreServedUnderIt(boolean presigned) throws Exception {
        Map<String, String> none = Map.of();
        signed(presigned, "apigateway", "POST", "/", Map.of("Content-Type", JSON_1_1,
                "X-Amz-Target", "AmazonApiGatewayV2.GetApis"), "{}").then().statusCode(200);
        signed(presigned, "bedrock", "GET", "/guardrails", none, "").then().statusCode(200);
        signed(presigned, "events", "POST", "/service/AWSEventsV2/operation/ListEventBuses", Map.of(
                "Content-Type", "application/cbor", "Smithy-Protocol", "rpc-v2-cbor"), "").then().statusCode(200);
        signed(presigned, "elasticloadbalancing", "POST", "/", Map.of("Content-Type", FORM),
                "Action=DescribeLoadBalancers&Version=2012-06-01").then().statusCode(200);
        signed(presigned, "rds", "POST", "/", Map.of("Content-Type", FORM),
                "Action=DescribeDBClusters&Version=2014-10-31").then().statusCode(200);
        signed(presigned, "appconfig", "GET", "/configuration?configuration_token=unknown", none, "")
                .then().statusCode(400).body("message", equalTo("Invalid configuration token"));
        signed(presigned, "bedrock-agentcore", "POST", "/runtimes/unknown/invocations",
                Map.of("Content-Type", "application/json"), "{}")
                .then().statusCode(200).body("output", equalTo("yes"));
    }

    /** Sends the request signed with the right secret for {@code service}, in the header or the query string. */
    private static Response signed(boolean presigned, String service, String method, String pathAndQuery,
                                   Map<String, String> headers, String body) throws Exception {
        AwsRequestSigner signer = AwsRequestSigner.signedAs("test", "test", service);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String endpoint = "http://localhost:" + RestAssured.port;
        RequestSpecification request = given().urlEncodingEnabled(false).headers(headers);
        if (!body.isEmpty()) {
            request.body(body);
        }
        if (!presigned) {
            URI uri = URI.create(endpoint + pathAndQuery);
            return request.headers(signer.headersFor(method, uri, Map.of(), bytes)).request(method, uri);
        }
        int question = pathAndQuery.indexOf('?');
        Map<String, String> query = new HashMap<>();
        if (question >= 0) {
            String[] parameter = pathAndQuery.substring(question + 1).split("=");
            query.put(parameter[0], parameter[1]);
        }
        String path = question < 0 ? pathAndQuery : pathAndQuery.substring(0, question);
        return request.request(method, signer.presignedUri(method, URI.create(endpoint + path), query, bytes));
    }

    @Test
    @Order(25)
    void sharedTagRouteIsNotComparedWithTheSignedService() {
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "sqs"))
            .urlEncodingEnabled(false)
        .when()
            .get("/tags/arn%3Aaws%3Ascheduler%3Aus-east-1%3A000000000000%3Aschedule-group%2Fdefault")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(26)
    void operationFlociDoesNotServeKeepsItsAnswerOnACollidingRoute() {
        // AppSync's ListApis is GET /v2/apis too, which only API Gateway V2 serves.
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "appsync"))
        .when()
            .get("/v2/apis")
        .then()
            .statusCode(404)
            .body("__type", equalTo("UnknownOperationException"));
    }

    @Test
    @Order(27)
    void queryActionNoServiceDefinesIsLeftToTheDispatcher() {
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "lambda"))
            .contentType(FORM)
            .body("Action=NoServiceDefinesThis&Version=2010-05-08")
        .when()
            .post("/")
        .then()
            .body("ErrorResponse.Error.Code", not(equalTo("SignatureDoesNotMatch")));
    }

    @Test
    @Order(28)
    void queryRequestSignedForAnotherQueryServiceIsAnsweredByThatService() {
        // Floci has no host to read the service from, so the signature names it, and SQS has no ListUsers.
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "sqs"))
            .contentType(FORM)
            .body("Action=ListUsers&Version=2010-05-08")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("UnsupportedOperation"));
    }
}

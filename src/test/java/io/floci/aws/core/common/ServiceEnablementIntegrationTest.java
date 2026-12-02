package io.floci.aws.core.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.cbor.CBORFactory;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.ServicesOffSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(ServicesOffSettingsProfile.class)
class ServiceEnablementIntegrationTest {

    private static final ObjectMapper CBOR_MAPPER = new ObjectMapper(new CBORFactory());

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void acmTargetedRequestsAreRejected() {
        given()
            .contentType("application/x-amz-json-1.1")
            .header("X-Amz-Target", "CertificateManager.ListCertificates")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service acm is not enabled."));
    }

    @Test
    void aTargetedRequestWithAnUnrecognisedSmithyProtocolIsStillRejected() {
        // No protocol claims it, so it is served as its route is: as a call to acm, which is disabled.
        given()
            .contentType("application/x-amz-json-1.1")
            .header("X-Amz-Target", "CertificateManager.ListCertificates")
            .header("smithy-protocol", "unrecognised")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service acm is not enabled."));
    }

    @Test
    void ecsTargetedRequestsAreRejected() {
        given()
            .contentType("application/x-amz-json-1.1")
            .header("X-Amz-Target", "AmazonEC2ContainerServiceV20141113.ListClusters")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service ecs is not enabled."));
    }

    @Test
    void legacySwfJsonRequestsAreRejectedWhenServiceDisabled() {
        given()
            .contentType("application/json; charset=UTF-8")
            .header("X-Amz-Target", "com.amazonaws.swf.service.model.SimpleWorkflowService.ListDomains")
            .body("{\"registrationStatus\":\"REGISTERED\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service swf is not enabled."));
    }

    @Test
    void sqsQueueUrlJsonRequestsAreRejectedWhenServiceDisabled() {
        given()
            .contentType("application/x-amz-json-1.0")
            .header("X-Amz-Target", "AmazonSQS.GetQueueAttributes")
            .body("""
                {"QueueUrl":"http://localhost:4566/000000000000/disabled-queue","AttributeNames":["All"]}
                """)
        .when()
            .post("/000000000000/disabled-queue")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service sqs is not enabled."));
    }

    /**
     * CloudWatch's Prometheus-compatible PromQL routes are in the {@code monitoring} descriptor's resource-class set, so
     * a disabled metrics service refuses them before they read any stored metrics.
     */
    @Test
    void promQlRequestsAreRejectedWhenMetricsAreDisabled() {
        given().header("Authorization", authorization("monitoring"))
                .queryParam("match[]", "{\"m\"}").queryParam("start", 0).queryParam("end", 60)
                .get("/api/v1/series").then().statusCode(400)
                .body(containsString("ServiceNotAvailableException"));
        given().header("Authorization", authorization("monitoring"))
                .get("/api/v1/label/__name__/values").then().statusCode(400)
                .body(containsString("ServiceNotAvailableException"));
    }

    @Test
    void sqsQueryRequestsReturnXmlWhenServiceDisabled() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", authorization("sqs"))
            .formParam("Action", "ListQueues")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .contentType("application/xml")
            .body(containsString("<Code>ServiceNotAvailableException</Code>"))
            .body(containsString("<Message>Service sqs is not enabled.</Message>"));
    }

    @Test
    void signedQueryGetIsRejectedWhenItsServiceIsDisabled() {
        given().header("Authorization", authorization("sqs"))
                .queryParam("Action", "ListQueues").queryParam("Version", "2012-11-05")
                .get("/").then().statusCode(400)
                .contentType("application/xml")
                .body(containsString("<Code>ServiceNotAvailableException</Code>"))
                .body(containsString("<Message>Service sqs is not enabled.</Message>"));
    }

    @Test
    void dynamodbTargetedCborRequestsReturnCborErrors() throws Exception {
        JsonNode body = cborBody(
                given()
                    .contentType("application/cbor")
                    .accept("application/cbor")
                    .header("X-Amz-Target", "DynamoDB_20120810.ListTables")
                    .body(CBOR_MAPPER.writeValueAsBytes(Map.of()))
                .when()
                    .post("/")
                .then()
                    .statusCode(400)
                    .contentType("application/cbor")
                    .extract().asByteArray()
        );

        assertEquals("ServiceNotAvailableException", body.get("__type").asText());
        assertEquals("Service dynamodb is not enabled.", body.get("message").asText());
    }

    @Test
    void anAmzCborRequestGetsItsErrorInTheMediaTypeItSent() throws Exception {
        JsonNode body = cborBody(
                given()
                    .contentType("application/x-amz-cbor-1.1")
                    .accept("application/x-amz-cbor-1.1")
                    .header("X-Amz-Target", "DynamoDB_20120810.ListTables")
                    .body(CBOR_MAPPER.writeValueAsBytes(Map.of()))
                .when()
                    .post("/")
                .then()
                    .statusCode(400)
                    .contentType("application/x-amz-cbor-1.1")
                    .header("x-amzn-query-error", "ServiceNotAvailableException;Sender")
                    .extract().asByteArray()
        );

        assertEquals("ServiceNotAvailableException", body.get("__type").asText());
        assertEquals("Service dynamodb is not enabled.", body.get("message").asText());
    }

    @Test
    void dynamodbSmithyCborRequestsReturnCborErrors() throws Exception {
        JsonNode body = cborBody(
                given()
                    .contentType("application/cbor")
                    .accept("application/cbor")
                    .header("Authorization", authorization("dynamodb"))
                    .body(CBOR_MAPPER.writeValueAsBytes(Map.of()))
                .when()
                    .post("/service/DynamoDB/operation/ListTables")
                .then()
                    .statusCode(400)
                    .contentType("application/cbor")
                    .extract().asByteArray()
        );

        assertEquals("ServiceNotAvailableException", body.get("__type").asText());
        assertEquals("Service dynamodb is not enabled.", body.get("message").asText());
    }

    @Test
    void anRpcV2CallWithAnUnrecognisedSmithyProtocolIsStillRejected() throws Exception {
        // Unsigned, so only the path it is routed by names the service.
        JsonNode body = cborBody(
                given()
                    .contentType("application/cbor")
                    .accept("application/cbor")
                    .header("smithy-protocol", "unrecognised")
                    .body(CBOR_MAPPER.writeValueAsBytes(Map.of()))
                .when()
                    .post("/service/DynamoDB/operation/ListTables")
                .then()
                    .statusCode(400)
                    .contentType("application/cbor")
                    .extract().asByteArray()
        );

        assertEquals("ServiceNotAvailableException", body.get("__type").asText());
        assertEquals("Service dynamodb is not enabled.", body.get("message").asText());
    }

    @Test
    void signedLambdaGetRequestsReturnJsonWhenServiceDisabled() {
        given()
            .header("Authorization", authorization("lambda"))
        .when()
            .get("/2015-03-31/functions")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service lambda is not enabled."));
    }

    @Test
    void signedOpenSearchGetRequestsReturnJsonWhenServiceDisabled() {
        given()
            .header("Authorization", authorization("es"))
        .when()
            .get("/2021-01-01/domain")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service es is not enabled."));
    }

    @Test
    void signedFisGetRequestsReturnJsonWhenServiceDisabled() {
        given()
            .header("Authorization", authorization("fis"))
        .when()
            .get("/actions")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .header("X-Amzn-Errortype", "ServiceNotAvailableException")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service fis is not enabled."));
    }

    /**
     * {@code CodeArtifactMavenController} and {@code CodeArtifactPypiController} serve a real
     * package-manager wire protocol, not a CodeArtifact JSON API action, so nothing about a
     * request to either carries a SigV4 signature or an {@code X-Amz-Target} for
     * {@code ServiceEnabledFilter} to resolve a service from the normal ways. Both must still be
     * registered in the {@code codeartifact} descriptor's own resource-class set, matched by JAX-RS
     * routing alone: without that registration a disabled codeartifact service does not stop
     * either from reaching its own token check and responding with a 401 instead of ever saying
     * the service itself is unavailable. Caught after CodeArtifactPypiController needed the exact
     * same registration CodeArtifactMavenController had been missing.
     */
    @Test
    void mavenWireProtocolRequestsAreRejectedWhenServiceDisabled() {
        given()
            .header("Authorization", "Bearer whatever")
        .when()
            .get("/codeartifact/maven/some-domain/some-repo/some/path/1.0/file.jar")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .header("X-Amzn-Errortype", "ServiceNotAvailableException")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service codeartifact is not enabled."));
    }

    @Test
    void pypiWireProtocolRequestsAreRejectedWhenServiceDisabled() {
        // Not the bare "/simple/" root: AWS doesn't support that path either (only
        // /simple/<project>/ is), so Floci has no route for it at all, and a request to a
        // genuinely unrouted path 404s before this filter ever runs. "/simple/<project>/" is a
        // real, routed endpoint, so it still demonstrates the service-disabled rejection.
        given()
            .header("Authorization", "Bearer whatever")
        .when()
            .get("/codeartifact/pypi/some-domain/some-repo/simple/some-pkg/")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .header("X-Amzn-Errortype", "ServiceNotAvailableException")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service codeartifact is not enabled."));
    }

    @Test
    void signedRdsDataExecuteRequestsReturnJsonWhenServiceDisabled() {
        given()
            .contentType("application/json")
            .header("Authorization", authorization("rds-data"))
            .body("""
                {"resourceArn":"arn:aws:rds:us-east-1:000000000000:cluster:db","secretArn":"arn","database":"app","sql":"select 1"}
                """)
        .when()
            .post("/Execute")
        .then()
            .statusCode(400)
            .contentType("application/json")
            .header("X-Amzn-Errortype", "ServiceNotAvailableException")
            .header("x-amzn-query-error", "ServiceNotAvailableException;Sender")
            .body("__type", equalTo("ServiceNotAvailableException"))
            .body("message", equalTo("Service rds-data is not enabled."));
    }

    private static JsonNode cborBody(byte[] body) throws Exception {
        return CBOR_MAPPER.readTree(body);
    }

    private static String authorization(String service) {
        return "AWS4-HMAC-SHA256 Credential=test/20260411/us-east-1/" + service
                + "/aws4_request, SignedHeaders=host;x-amz-date, Signature=deadbeef";
    }
}

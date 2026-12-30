package io.floci.aws.services.elbv2;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * End-to-end test for the ALB (ELBv2) → Lambda target data plane.
 * Sends a real HTTP request to the listener port and verifies the
 * Lambda's response shape (statusCode, headers, body) is returned
 * to the HTTP client. Guards against regressions such as blocking
 * the Vert.x event loop while invoking Lambda, which would deadlock
 * against the Lambda Runtime API and surface as a function timeout.
 *
 * The default test profile mocks the ELBv2 data plane, so this test
 * disables that override to exercise the real listener.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ElbV2LambdaTargetDataPlaneIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260427/us-east-1/elasticloadbalancing/aws4_request";
    private static final String FN = "alb-target-dataplane-fn";
    private static final int LISTENER_PORT = 7782;

    private static String lbArn;
    private static String lbDnsName;
    private static String tgArn;
    private static String listenerArn;
    private static String functionArn;

    private static RequestSpecification listenerRequest(String host) {
        return given()
                .baseUri("http://127.0.0.1")
                .header("Host", host)
                .port(LISTENER_PORT);
    }

    private static String makeZipBase64() throws Exception {
        // Matches the reproduction script in the bug report (Python 3.11 / index.handler).
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("index.py"));
            zos.write((
                "import json\n" +
                "invocations = 0\n" +
                "def handler(event, context):\n" +
                "    global invocations\n" +
                "    invocations += 1\n" +
                "    if event.get(\"path\") == \"/invocation-count\":\n" +
                "        return {\"statusCode\": 200, \"body\": str(invocations)}\n" +
                "    if event.get(\"path\") == \"/response-at-limit\":\n" +
                "        return {\"statusCode\": 200, \"body\": \"x\" * (1024 * 1024)}\n" +
                "    if event.get(\"path\") == \"/response-oversized\":\n" +
                "        return {\"statusCode\": 200, \"headers\": {\"Content-Length\": \"1048577\"}, \"body\": \"x\" * (1024 * 1024 + 1)}\n" +
                "    if event.get(\"path\") == \"/forwarded-headers\":\n" +
                "        names = [\"x-forwarded-for\", \"x-forwarded-proto\", \"x-forwarded-port\"]\n" +
                "        return {\"statusCode\": 200, \"body\": \"|\".join(event[\"headers\"].get(n, \"\") for n in names)}\n" +
                "    if event.get(\"path\") == \"/multi-value-response\":\n" +
                "        return {\"statusCode\": 200, " +
                "\"headers\": {\"X-Repeat\": \"single\", \"X-Single-Only\": \"kept\"}, " +
                "\"multiValueHeaders\": {\"Set-Cookie\": [\"a=1\", \"b=2\"], " +
                "\"X-Repeat\": [\"first\", \"second\"]}}\n" +
                "    if event.get(\"path\") == \"/event\":\n" +
                "        return {\"statusCode\": 200, \"body\": json.dumps(event)}\n" +
                "    return {\"statusCode\": 200, \"body\": \"ok\"}\n"
            ).getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    @Test
    @Order(1)
    void createLambdaFunctionWithCode() throws Exception {
        String zipB64 = makeZipBase64();
        functionArn = given()
            .contentType("application/json")
            .body("""
                {
                    "FunctionName": "%s",
                    "Runtime": "python3.14",
                    "Role": "arn:aws:iam::000000000000:role/lambda-role",
                    "Handler": "index.handler",
                    "Timeout": 30,
                    "Code": {
                        "ZipFile": "%s"
                    }
                }
                """.formatted(FN, zipB64))
        .when()
            .post("/2015-03-31/functions")
        .then()
            .statusCode(201)
            .body("FunctionName", equalTo(FN))
            .extract()
            .path("FunctionArn");
    }

    @Test
    @Order(2)
    void createLoadBalancer() {
        Response response = given()
                .formParam("Action", "CreateLoadBalancer")
                .formParam("Name", "alb-dataplane-lb")
                .formParam("Type", "application")
                .formParam("Subnets.member.1", Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"))
                .formParam("Subnets.member.2", Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000"))
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .response();
        lbArn = response.path("CreateLoadBalancerResponse.CreateLoadBalancerResult.LoadBalancers.member.LoadBalancerArn");
        lbDnsName = response.path("CreateLoadBalancerResponse.CreateLoadBalancerResult.LoadBalancers.member.DNSName");
    }

    @Test
    @Order(3)
    void createTargetGroupAndRegisterLambda() {
        tgArn = given()
                .formParam("Action", "CreateTargetGroup")
                .formParam("Name", "alb-dataplane-tg")
                .formParam("TargetType", "lambda")
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");

        given()
                .formParam("Action", "RegisterTargets")
                .formParam("TargetGroupArn", tgArn)
                .formParam("Targets.member.1.Id", functionArn)
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    @Test
    @Order(4)
    void createListener() {
        listenerArn = given()
                .formParam("Action", "CreateListener")
                .formParam("LoadBalancerArn", lbArn)
                .formParam("Protocol", "HTTP")
                .formParam("Port", String.valueOf(LISTENER_PORT))
                .formParam("DefaultActions.member.1.Type", "fixed-response")
                .formParam("DefaultActions.member.1.FixedResponseConfig.StatusCode", "421")
                .formParam("DefaultActions.member.1.FixedResponseConfig.ContentType", "text/plain")
                .formParam("DefaultActions.member.1.FixedResponseConfig.MessageBody", "unexpected host")
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateListenerResponse.CreateListenerResult.Listeners.member.ListenerArn");

        given()
                .formParam("Action", "CreateRule")
                .formParam("ListenerArn", listenerArn)
                .formParam("Priority", "1")
                .formParam("Conditions.member.1.Field", "host-header")
                .formParam("Conditions.member.1.HostHeaderConfig.Values.member.1", lbDnsName)
                .formParam("Actions.member.1.Type", "forward")
                .formParam("Actions.member.1.TargetGroupArn", tgArn)
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    /**
     * The actual regression test: an HTTP request that hits the listener port
     * must be forwarded to the Lambda and the Lambda's response must be returned
     * to the HTTP client. If `invokeLambdaTarget` blocks the Vert.x event loop
     * (the pre-fix behaviour), the Lambda Runtime API hosted on the same event
     * loop is starved and the function times out: this assertion catches that.
     */
    @Test
    @Order(5)
    void httpRequestThroughListenerInvokesLambda() {
        listenerRequest(lbDnsName)
                .contentType("text/plain")
                .body("hello")
            .when()
                .post("/check")
            .then()
                .statusCode(200)
                .body(equalTo("ok"));
    }

    @Test
    @Order(6)
    void requestBodyAtOneMiBIsAccepted() {
        byte[] exactLimit = new byte[1024 * 1024];

        listenerRequest(lbDnsName)
                .contentType("application/octet-stream")
                .body(exactLimit)
            .when()
                .post("/exact")
            .then()
                .statusCode(200)
                .body(equalTo("ok"));
    }

    @Test
    @Order(7)
    void oversizedRequestBodyIsRejectedBeforeLambdaInvocation() {
        byte[] oversized = new byte[1024 * 1024 + 1];
        int invocationCountBefore = Integer.parseInt(listenerRequest(lbDnsName)
            .when()
                .get("/invocation-count")
            .then()
                .statusCode(200)
                .extract()
                .asString());

        listenerRequest(lbDnsName)
                .contentType("application/octet-stream")
                .body(oversized)
            .when()
                .post("/oversized")
            .then()
                .statusCode(413);

        int invocationCountAfter = Integer.parseInt(listenerRequest(lbDnsName)
            .when()
                .get("/invocation-count")
            .then()
                .statusCode(200)
                .extract()
                .asString());
        assertEquals(invocationCountBefore + 1, invocationCountAfter);
    }

    @Test
    @Order(8)
    void lambdaResponseBodyAtOneMiBIsAccepted() {
        listenerRequest(lbDnsName)
            .when()
                .get("/response-at-limit")
            .then()
                .statusCode(200)
                .body(Matchers.hasLength(1024 * 1024));
    }

    @Test
    @Order(9)
    void oversizedLambdaResponseIsRejected() {
        Response response = listenerRequest(lbDnsName)
            .when()
                .get("/response-oversized");

        response.then().statusCode(502);
        assertNotEquals("1048577", response.getHeader("Content-Length"));
    }

    @Test
    @Order(10)
    void listenerRejectsUnexpectedHost() {
        listenerRequest("unmatched.example.test")
            .when()
                .get("/check")
            .then()
                .statusCode(421)
                .body(equalTo("unexpected host"));
    }

    @Test
    @Order(11)
    void eventCarriesTheForwardedHeaders() {
        listenerRequest(lbDnsName)
                .header("X-Forwarded-For", "198.51.100.7")
            .when()
                .get("/forwarded-headers")
            .then()
                .statusCode(200)
                .body(equalTo("198.51.100.7, 127.0.0.1|http|" + LISTENER_PORT));
    }

    private static JsonPath eventOfARepeatedQueryParameter() {
        return JsonPath.from(listenerRequest(lbDnsName)
                .queryParam("k", "a", "b")
            .when()
                .get("/event")
            .then()
                .statusCode(200)
                .extract()
                .asString());
    }

    private static Response multiValueResponse() {
        return listenerRequest(lbDnsName)
            .when()
                .get("/multi-value-response")
            .then()
                .statusCode(200)
                .extract().response();
    }

    private static ValidatableResponse setMultiValueHeadersAttribute(String value) {
        return given()
                .formParam("Action", "ModifyTargetGroupAttributes")
                .formParam("TargetGroupArn", tgArn)
                .formParam("Attributes.member.1.Key", "lambda.multi_value_headers.enabled")
                .formParam("Attributes.member.1.Value", value)
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then();
    }

    @Test
    @Order(12)
    void eventUsesTheSingleValueFieldsByDefault() {
        JsonPath event = eventOfARepeatedQueryParameter();

        assertEquals(Map.of("k", "b"), event.getMap("queryStringParameters"));
        assertEquals(String.valueOf(LISTENER_PORT), event.getMap("headers").get("x-forwarded-port"));
        Map<String, Object> fields = event.getMap("$");
        assertFalse(fields.containsKey("multiValueQueryStringParameters"));
        assertFalse(fields.containsKey("multiValueHeaders"));
    }

    @Test
    @Order(13)
    void responseHeadersComeFromTheHeadersFieldByDefault() {
        Response response = multiValueResponse();

        assertEquals(List.of("single"), response.getHeaders().getValues("X-Repeat"));
        assertEquals(List.of("kept"), response.getHeaders().getValues("X-Single-Only"));
        assertEquals(List.of(), response.getHeaders().getValues("Set-Cookie"));
    }

    @Test
    @Order(14)
    void multiValueHeadersAttributeRefusesAValueThatIsNotABoolean() {
        setMultiValueHeadersAttribute("yes")
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("The value of 'lambda.multi_value_headers.enabled'"
                        + " must be 'true' or 'false', but was 'yes'"));

        assertFalse(eventOfARepeatedQueryParameter().getMap("$").containsKey("multiValueHeaders"));
    }

    @Test
    @Order(15)
    void lambdaMultiValueResponsePreservesAllHeaderValues() {
        setMultiValueHeadersAttribute("true").statusCode(200);

        Response response = multiValueResponse();

        assertEquals(List.of("a=1", "b=2"), response.getHeaders().getValues("Set-Cookie"));
        assertEquals(List.of("first", "second"), response.getHeaders().getValues("X-Repeat"));
        assertEquals(List.of(), response.getHeaders().getValues("X-Single-Only"));
    }

    @Test
    @Order(16)
    void eventUsesTheMultiValueFieldsOnceTheAttributeIsEnabled() {
        JsonPath event = eventOfARepeatedQueryParameter();

        assertEquals(Map.of("k", List.of("a", "b")), event.getMap("multiValueQueryStringParameters"));
        assertEquals(List.of(String.valueOf(LISTENER_PORT)),
                event.getMap("multiValueHeaders").get("x-forwarded-port"));
        Map<String, Object> fields = event.getMap("$");
        assertFalse(fields.containsKey("queryStringParameters"));
        assertFalse(fields.containsKey("headers"));
    }

    /**
     * Cleanup. Lives as the highest-ordered @Test rather than {@code @AfterAll} because
     * Quarkus tears the test endpoint down before JUnit's @AfterAll runs, so HTTP-based
     * cleanup must happen inside the test phase. JUnit 5 still runs subsequent @Test
     * methods after a failed one, so this executes even when earlier steps fail; null
     * guards keep it safe when a resource was never created.
     */
    @Test
    @Order(Integer.MAX_VALUE)
    void cleanup() {
        if (listenerArn != null) {
            given()
                    .formParam("Action", "DeleteListener")
                    .formParam("ListenerArn", listenerArn)
                    .header("Authorization", AUTH)
                .when()
                    .post("/")
                .then()
                    .statusCode(anyOf(equalTo(200), equalTo(204)));
        }
        if (lbArn != null) {
            given()
                    .formParam("Action", "DeleteLoadBalancer")
                    .formParam("LoadBalancerArn", lbArn)
                    .header("Authorization", AUTH)
                .when()
                    .post("/")
                .then()
                    .statusCode(anyOf(equalTo(200), equalTo(204)));
        }
        given()
            .delete("/2015-03-31/functions/" + FN)
        .then()
            .statusCode(anyOf(equalTo(200), equalTo(204), equalTo(404)));
    }
}

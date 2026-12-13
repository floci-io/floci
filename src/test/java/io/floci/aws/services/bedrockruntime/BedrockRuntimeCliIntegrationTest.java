package io.floci.aws.services.bedrockruntime;

import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

import static io.floci.aws.testing.ProcessAssertions.assertProcessGone;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * Bedrock Runtime with {@code backend=cli}, end to end over HTTP: configuration, routing, error
 * mapping and caller disconnects, against the fixture command in {@code bedrock-runtime/cli-fixture.sh}.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
@DisabledOnOs(OS.WINDOWS)
class BedrockRuntimeCliIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/bedrock/aws4_request";
    private static final String REQUEST = """
            {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
            """;
    private static final String CLAUDE_SYSTEM_PROFILE = "us.anthropic.claude-sonnet-4-5-20250929-v1:0";
    private static final String ANTHROPIC_REQUEST = """
            {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 64,
             "messages": [{"role": "user", "content": "hi"}]}
            """;

    @Test
    void converse_returnsTheCommandsAnswer() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/cli-text/converse")
        .then()
            .statusCode(200)
            .body("output.message.content[0].text", equalTo("Hello from the cli backend"))
            .body("stopReason", equalTo("end_turn"))
            .body("usage.inputTokens", equalTo(3))
            .body("usage.outputTokens", equalTo(5))
            .body("usage.totalTokens", equalTo(8));
    }

    @Test
    void converseStream_forwardsTheCommandsEvents() {
        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/cli-text/converse-stream")
        .then()
            .statusCode(200)
            .header("Content-Type", containsString("application/vnd.amazon.eventstream"))
            .extract().body().asString();

        assertThat(body, containsString("messageStart"));
        assertThat(body, containsString("Hello from the cli backend"));
        assertThat(body, containsString("messageStop"));
        assertThat(body, containsString("metadata"));
    }

    @Test
    void converse_mapsAnErrorEventToItsHttpError() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/cli-throttled/converse")
        .then()
            .statusCode(429)
            .header("Retry-After", nullValue())
            .header("x-amz-retry-after", nullValue())
            .body("__type", equalTo("ThrottlingException"));
    }

    @Test
    void converse_sendsBothRetryHeadersWhenTheCommandGivesADelay() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/cli-throttled-retry/converse")
        .then()
            .statusCode(429)
            .header("Retry-After", equalTo("7"))
            .header("x-amz-retry-after", equalTo("7000"))
            .header("X-Amzn-Errortype", equalTo("ThrottlingException"))
            .contentType(containsString("application/json"))
            .body("__type", equalTo("ThrottlingException"))
            .body("message", equalTo("Usage limit reached"));
    }

    @Test
    void converseStream_sendsBothRetryHeadersWhenTheCommandGivesADelayBeforeTheFirstContent() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/cli-throttled-retry/converse-stream")
        .then()
            .statusCode(429)
            .header("Retry-After", equalTo("7"))
            .header("x-amz-retry-after", equalTo("7000"))
            .body("__type", equalTo("ThrottlingException"))
            .body("message", equalTo("Usage limit reached"));
    }

    @Test
    void converseStream_returnsAnHttpErrorForAnErrorBeforeTheFirstContent() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/cli-throttled/converse-stream")
        .then()
            .statusCode(429)
            .header("Retry-After", nullValue())
            .header("x-amz-retry-after", nullValue())
            .body("__type", equalTo("ThrottlingException"));
    }

    @Test
    void converse_returnsStderrOutsideTheMessageWhenTheCommandFails() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/cli-crash/converse")
        .then()
            .statusCode(424)
            .body("__type", equalTo("ModelErrorException"))
            .body("message", containsString("code 2"))
            .body("message", not(containsString("session expired")))
            .body("stderr", equalTo("session expired"));
    }

    @Test
    void invokeModel_answersAnAnthropicMessagesBody() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/anthropic.cli-text/invoke")
        .then()
            .statusCode(200)
            .body("type", equalTo("message"))
            .body("role", equalTo("assistant"))
            .body("model", equalTo("anthropic.cli-text"))
            .body("content[0].type", equalTo("text"))
            .body("content[0].text", equalTo("Hello from the cli backend"))
            .body("stop_reason", equalTo("end_turn"))
            .body("usage.input_tokens", equalTo(3))
            .body("usage.output_tokens", equalTo(5));
    }

    @Test
    void invokeModel_picksTheFormatByModelNotByBody() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/cli-text/invoke")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void invokeModel_resolvesAnApplicationInferenceProfileThroughTheControlPlane() {
        String systemProfileArn = systemProfileArn();
        String profileArn = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                    {"inferenceProfileName": "cli-invoke-%s", "modelSource": {"copyFrom": "%s"}}
                    """.formatted(UUID.randomUUID(), systemProfileArn))
        .when()
            .post("/inference-profiles")
        .then()
            .statusCode(201)
            .extract().path("inferenceProfileArn");

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + profileArn + "/invoke")
        .then()
            .statusCode(200)
            .body("type", equalTo("message"))
            .body("model", equalTo(profileArn))
            .body("content[0].text", equalTo("Hello from the cli backend"));
    }

    @Test
    void invokeModel_returnsNotFoundForAnUnknownApplicationInferenceProfile() {
        String systemProfileArn = systemProfileArn();
        String unknown = systemProfileArn.replace(":inference-profile/" + CLAUDE_SYSTEM_PROFILE,
                ":application-inference-profile/doesnotexist");

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + unknown + "/invoke")
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void invokeModel_answersAnOpenAiChatCompletionsBody() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                    {"messages": [{"role": "user", "content": "hi"}], "max_completion_tokens": 64}
                    """)
        .when()
            .post("/model/openai.cli-text/invoke")
        .then()
            .statusCode(200)
            .body("object", equalTo("chat.completion"))
            .body("choices[0].message.content", equalTo("Hello from the cli backend"))
            .body("choices[0].finish_reason", equalTo("stop"))
            .body("usage.total_tokens", equalTo(8));
    }

    @Test
    void invokeModel_mapsAnErrorEventToItsHttpError() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/anthropic.cli-throttled/invoke")
        .then()
            .statusCode(429)
            .body("__type", equalTo("ThrottlingException"));
    }

    @Test
    void invokeModel_rejectsABodyOfAnotherFormat() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{\"inputText\": \"hi\"}")
        .when()
            .post("/model/amazon.titan-text-express-v1/invoke")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", containsString("Anthropic Claude Messages"));
    }

    @Test
    void converseStream_stopsTheCommandWhenTheCallerDisconnects() throws Exception {
        Files.createDirectories(ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE.getParent());
        Files.deleteIfExists(ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE);
        byte[] body = REQUEST.getBytes(StandardCharsets.UTF_8);
        String head = "POST /model/cli-slow/converse-stream HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + RestAssured.port + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Authorization: " + AUTH_HEADER + "\r\n"
                + "Content-Length: " + body.length + "\r\n\r\n";

        try (Socket socket = new Socket("127.0.0.1", RestAssured.port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
            readUntil(socket.getInputStream(), "contentBlockDelta");
        }

        assertProcessGone(ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE);
    }

    private static String systemProfileArn() {
        return given()
            .header("Authorization", AUTH_HEADER)
        .when()
            .get("/inference-profiles/" + CLAUDE_SYSTEM_PROFILE)
        .then()
            .statusCode(200)
            .extract().path("inferenceProfileArn");
    }

    private static void readUntil(InputStream in, String marker) throws IOException {
        StringBuilder seen = new StringBuilder();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) != -1) {
            seen.append(new String(buffer, 0, read, StandardCharsets.ISO_8859_1));
            if (seen.indexOf(marker) >= 0) {
                return;
            }
        }
        throw new IOException("The response ended before " + marker + ": " + seen);
    }
}

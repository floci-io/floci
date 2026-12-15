package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelStreamEvents;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.ValidationException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.ProcessAssertions.assertProcessGone;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Bedrock Runtime with {@code backend=cli}, end to end over HTTP: configuration, routing, error
 * mapping and caller disconnects, against the fixture command in {@code bedrock-runtime/cli-fixture.sh}.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
@DisabledOnOs(OS.WINDOWS)
class BedrockRuntimeCliIntegrationTest {

    private static final String ACCESS_KEY = "AKID";
    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY + "/20260101/us-east-1/bedrock/aws4_request";
    /** Signed for another Region than the one {@link #createClaudeApplicationProfile} creates the profile in. */
    private static final String OTHER_REGION_AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY + "/20260101/us-west-2/bedrock/aws4_request";
    /** What AWS answers for an application inference profile it does not hold in the request's account and Region. */
    private static final String INVALID_MODEL_IDENTIFIER = "The provided model identifier is invalid.";
    private static final String REQUEST = """
            {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
            """;
    private static final String CLAUDE_MODEL = "anthropic.claude-sonnet-4-5-20250929-v1:0";
    private static final String CLAUDE_SYSTEM_PROFILE = "us." + CLAUDE_MODEL;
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
        String profileArn = createClaudeApplicationProfile();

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
            .body("content[0].text", equalTo(claudeProfileAnswer()));
    }

    @Test
    void invokeModel_returnsInvalidModelIdentifierForAnUnknownApplicationInferenceProfile() {
        String unknown = unknownApplicationProfileArn();

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + unknown + "/invoke")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(INVALID_MODEL_IDENTIFIER));
    }

    @Test
    void invokeModel_returnsInvalidModelIdentifierForAProfileOfAnotherRegion() {
        String profileArn = createClaudeApplicationProfile();

        given()
            .contentType("application/json")
            .header("Authorization", OTHER_REGION_AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + profileArn + "/invoke")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(INVALID_MODEL_IDENTIFIER));
    }

    @Test
    void invokeModelWithResponseStream_returnsInvalidModelIdentifierForAProfileOfAnotherRegion() {
        String profileArn = createClaudeApplicationProfile();

        given()
            .contentType("application/json")
            .header("Authorization", OTHER_REGION_AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + profileArn + "/invoke-with-response-stream")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(INVALID_MODEL_IDENTIFIER));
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
    void invokeModelWithResponseStream_streamsAnthropicMessagesEventsInChunks() {
        byte[] body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/anthropic.cli-text/invoke-with-response-stream")
        .then()
            .statusCode(200)
            .header("Content-Type", containsString("application/vnd.amazon.eventstream"))
            .header("X-Amzn-Bedrock-Content-Type", equalTo("application/json"))
            .extract().body().asByteArray();

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(body);
        assertThat(InvokeModelStreamEvents.types(chunks), contains("message_start", "content_block_start",
                "content_block_delta", "content_block_stop", "message_delta", "message_stop"));
        assertThat(chunks.get(0).path("message").path("model").stringValue(), equalTo("anthropic.cli-text"));
        assertThat(chunks.get(2).path("delta").path("text").stringValue(), equalTo("Hello from the cli backend"));
        assertThat(chunks.get(4).path("delta").path("stop_reason").stringValue(), equalTo("end_turn"));
        assertThat(chunks.get(4).path("usage").path("output_tokens").intValue(), equalTo(5));
        assertThat(chunks.get(5).path("amazon-bedrock-invocationMetrics").path("inputTokenCount").intValue(),
                equalTo(3));
    }

    @Test
    void invokeModelWithResponseStream_streamsChatCompletionChunksForAnOpenAiModel() {
        byte[] body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                    {"messages": [{"role": "user", "content": "hi"}], "stream": true}
                    """)
        .when()
            .post("/model/openai.cli-text/invoke-with-response-stream")
        .then()
            .statusCode(200)
            .header("Content-Type", containsString("application/vnd.amazon.eventstream"))
            .extract().body().asByteArray();

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(body);
        assertThat(chunks.get(0).path("object").stringValue(), equalTo("chat.completion.chunk"));
        assertThat(chunks.get(1).path("choices").path(0).path("delta").path("content").stringValue(),
                equalTo("Hello from the cli backend"));
        JsonNode last = chunks.get(chunks.size() - 1);
        assertThat(last.path("choices").path(0).path("finish_reason").stringValue(), equalTo("stop"));
        assertThat(last.path("amazon-bedrock-invocationMetrics").path("outputTokenCount").intValue(), equalTo(5));
    }

    @Test
    void invokeModelWithResponseStream_resolvesAnApplicationInferenceProfileThroughTheControlPlane() {
        String profileArn = createClaudeApplicationProfile();

        byte[] body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + profileArn + "/invoke-with-response-stream")
        .then()
            .statusCode(200)
            .extract().body().asByteArray();

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(body);
        assertThat(chunks.get(0).path("message").path("model").stringValue(), equalTo(profileArn));
        assertThat(chunks.get(2).path("delta").path("text").stringValue(), equalTo(claudeProfileAnswer()));
    }

    @Test
    void invokeModelWithResponseStream_returnsAnHttpErrorForAnErrorBeforeTheFirstContent() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/anthropic.cli-throttled/invoke-with-response-stream")
        .then()
            .statusCode(429)
            .body("__type", equalTo("ThrottlingException"));
    }

    @Test
    void invokeModelWithResponseStream_rejectsABodyOfAnotherFormat() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{\"inputText\": \"hi\"}")
        .when()
            .post("/model/amazon.titan-text-express-v1/invoke-with-response-stream")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", containsString("Anthropic Claude Messages"));
    }

    @Test
    void invokeModelWithResponseStream_stopsTheCommandWhenTheCallerDisconnects() throws Exception {
        Files.createDirectories(ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE.getParent());
        Files.deleteIfExists(ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE);

        try (Socket socket = sendRaw("/model/anthropic.cli-slow/invoke-with-response-stream", ANTHROPIC_REQUEST)) {
            // The first chunk is written only after the command printed its first content event.
            readUntil(socket.getInputStream(), "chunk");
        }

        assertProcessGone(ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE);
    }

    @Test
    void converseStream_stopsTheCommandWhenTheCallerDisconnects() throws Exception {
        Files.createDirectories(ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE.getParent());
        Files.deleteIfExists(ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE);

        try (Socket socket = sendRaw("/model/cli-slow/converse-stream", REQUEST)) {
            readUntil(socket.getInputStream(), "contentBlockDelta");
        }

        assertProcessGone(ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE);
    }

    @Test
    void converse_sendsTheModelIdsOfAnApplicationInferenceProfileToTheCommand() {
        String profileArn = createClaudeApplicationProfile();

        try (BedrockRuntimeClient client = bedrockRuntime(Region.US_EAST_1)) {
            ConverseResponse response = client.converse(request -> request.modelId(profileArn)
                    .messages(Message.builder().role(ConversationRole.USER)
                            .content(ContentBlock.fromText("hi")).build()));

            assertEquals(claudeProfileAnswer(), response.output().message().content().get(0).text());
        }
    }

    @Test
    void converse_returnsInvalidModelIdentifierForAnUnknownApplicationInferenceProfile() {
        String unknown = unknownApplicationProfileArn();

        try (BedrockRuntimeClient client = bedrockRuntime(Region.US_EAST_1)) {
            ValidationException error = assertThrows(ValidationException.class,
                    () -> client.converse(request -> request.modelId(unknown)
                            .messages(Message.builder().role(ConversationRole.USER)
                                    .content(ContentBlock.fromText("hi")).build())));

            assertEquals(400, error.statusCode());
            assertEquals(INVALID_MODEL_IDENTIFIER, error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void converse_returnsInvalidModelIdentifierForAProfileOfAnotherRegion() {
        String profileArn = createClaudeApplicationProfile();

        try (BedrockRuntimeClient client = bedrockRuntime(Region.US_WEST_2)) {
            ValidationException error = assertThrows(ValidationException.class,
                    () -> client.converse(request -> request.modelId(profileArn)
                            .messages(Message.builder().role(ConversationRole.USER)
                                    .content(ContentBlock.fromText("hi")).build())));

            assertEquals(400, error.statusCode());
            assertEquals(INVALID_MODEL_IDENTIFIER, error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void converseStream_sendsTheModelIdsOfAnApplicationInferenceProfileToTheCommand() {
        String profileArn = createClaudeApplicationProfile();

        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/" + profileArn + "/converse-stream")
        .then()
            .statusCode(200)
            .extract().body().asString();

        assertThat(body, containsString(claudeProfileAnswer()));
    }

    @Test
    void converseStream_returnsInvalidModelIdentifierForAnUnknownApplicationInferenceProfile() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/" + unknownApplicationProfileArn() + "/converse-stream")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(INVALID_MODEL_IDENTIFIER));
    }

    @Test
    void converseStream_returnsInvalidModelIdentifierForAProfileOfAnotherRegion() {
        given()
            .contentType("application/json")
            .header("Authorization", OTHER_REGION_AUTH_HEADER)
            .body(REQUEST)
        .when()
            .post("/model/" + createClaudeApplicationProfile() + "/converse-stream")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(INVALID_MODEL_IDENTIFIER));
    }

    private static BedrockRuntimeClient bedrockRuntime(Region region) {
        return AwsTestClients.create(BedrockRuntimeClient.builder(), ACCESS_KEY, "test", region);
    }

    /** An application inference profile ARN in this account and Region that names no profile. */
    private static String unknownApplicationProfileArn() {
        return systemProfileArn().replace(":inference-profile/" + CLAUDE_SYSTEM_PROFILE,
                ":application-inference-profile/doesnotexist");
    }

    /** Creates an application inference profile that copies from a Claude system profile, and returns its ARN. */
    private static String createClaudeApplicationProfile() {
        String systemProfileArn = systemProfileArn();
        return given()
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
    }

    /** Sends a POST over a raw socket, so the test can disconnect in the middle of the response. */
    private static Socket sendRaw(String path, String request) throws IOException {
        byte[] body = request.getBytes(StandardCharsets.UTF_8);
        String head = "POST " + path + " HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + RestAssured.port + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Authorization: " + AUTH_HEADER + "\r\n"
                + "Content-Length: " + body.length + "\r\n\r\n";
        Socket socket = new Socket("127.0.0.1", RestAssured.port);
        try {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /**
     * What the fixture answers for an application inference profile copying {@link #CLAUDE_SYSTEM_PROFILE}:
     * the model id once per Region the system profile lists, as Floci sends them.
     */
    private static String claudeProfileAnswer() {
        List<String> modelArns = given()
            .header("Authorization", AUTH_HEADER)
        .when()
            .get("/inference-profiles/" + CLAUDE_SYSTEM_PROFILE)
        .then()
            .statusCode(200)
            .extract().path("models.modelArn");
        assertThat(modelArns.size(), greaterThan(1));
        return "profileModelIds=" + modelArns.stream()
                .map(modelArn -> AwsArnUtils.parse(modelArn).resourceId())
                .collect(Collectors.joining(","));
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

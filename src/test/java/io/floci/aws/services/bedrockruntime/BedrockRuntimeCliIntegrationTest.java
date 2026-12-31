package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelStreamEvents;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockDeltaEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockStartEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockStopEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelWithResponseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.MessageStopEvent;
import software.amazon.awssdk.services.bedrockruntime.model.PayloadPart;
import software.amazon.awssdk.services.bedrockruntime.model.ResponseStream;
import software.amazon.awssdk.services.bedrockruntime.model.StopReason;
import software.amazon.awssdk.services.bedrockruntime.model.Tool;
import software.amazon.awssdk.services.bedrockruntime.model.ToolConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.ToolInputSchema;
import software.amazon.awssdk.services.bedrockruntime.model.ToolResultBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ToolResultContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ToolResultStatus;
import software.amazon.awssdk.services.bedrockruntime.model.ToolSpecification;
import software.amazon.awssdk.services.bedrockruntime.model.ToolUseBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ValidationException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.floci.aws.testing.ProcessAssertions.assertProcessGone;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Bedrock Runtime with {@code backend=cli}, end to end over HTTP: configuration, routing, tool use,
 * error mapping and caller disconnects, against the fixture command in {@code bedrock-runtime/cli-fixture.sh}.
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
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The model for which the fixture calls {@link #WEATHER_TOOL}, or answers once a turn carries its result. */
    private static final String TOOL_MODEL = "cli-tool";
    private static final String WEATHER_TOOL = "get_weather";
    /** The model for which the fixture stops on a stop sequence and reports it with unrequested fields. */
    private static final String STOP_SEQUENCE_MODEL = "cli-stop-sequence";
    private static final String WEATHER_TOOL_USE_ID = "tooluse_fixture_1";
    /** Where the fixture keeps the request of a {@link #TOOL_MODEL} turn that carries a tool result. */
    private static final Path TOOL_RESULT_REQUEST_FILE =
            ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE.resolveSibling("tool-result-request.json");
    /** The fixture answers this model with a throttling error, so a 400 means the command never ran. */
    private static final String THROTTLED_MODEL = "anthropic.cli-throttled";
    private static final String GUARDRAIL_ID = "abcdefghijkl";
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
    void invokeModel_setsTheTokenCountAndLatencyHeadersFromTheCommandsAnswer() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/anthropic.cli-text/invoke")
        .then()
            .statusCode(200)
            .header("X-Amzn-Bedrock-Input-Token-Count", equalTo("3"))
            .header("X-Amzn-Bedrock-Output-Token-Count", equalTo("5"))
            .header("X-Amzn-Bedrock-Cache-Read-Input-Token-Count", equalTo("0"))
            .header("X-Amzn-Bedrock-Cache-Write-Input-Token-Count", equalTo("0"))
            .header("X-Amzn-Bedrock-Invocation-Latency", matchesPattern("\\d+"));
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
    void invokeModel_refusesATraceOutsideItsEnumThroughTheSdkBeforeTheCommandRuns() {
        try (BedrockRuntimeClient client = bedrockRuntime(Region.US_EAST_1)) {
            ValidationException error = assertThrows(ValidationException.class,
                    () -> client.invokeModel(request -> request.modelId(THROTTLED_MODEL)
                            .contentType("application/json")
                            .trace("VERBOSE")
                            .guardrailIdentifier(GUARDRAIL_ID)
                            .guardrailVersion("DRAFT")
                            .body(SdkBytes.fromUtf8String(ANTHROPIC_REQUEST))));

            assertEquals(400, error.statusCode());
            assertEquals(InvokeModelRequestShapesTest.VERBOSE_TRACE_REFUSED, error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void invokeModelWithResponseStream_refusesATraceOutsideItsEnumThroughTheSdkBeforeTheStreamOpens() {
        List<ResponseStream> events = new CopyOnWriteArrayList<>();
        InvokeModelWithResponseStreamResponseHandler handler = InvokeModelWithResponseStreamResponseHandler.builder()
                .subscriber(events::add)
                .build();

        try (BedrockRuntimeAsyncClient client = AwsTestClients.createAsync(BedrockRuntimeAsyncClient.builder(),
                ACCESS_KEY, Region.US_EAST_1)) {
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> client.invokeModelWithResponseStream(request -> request.modelId(THROTTLED_MODEL)
                            .contentType("application/json")
                            .trace("VERBOSE")
                            .guardrailIdentifier(GUARDRAIL_ID)
                            .guardrailVersion("DRAFT")
                            .body(SdkBytes.fromUtf8String(ANTHROPIC_REQUEST)), handler)
                            .get(30, TimeUnit.SECONDS));

            ValidationException error = assertInstanceOf(ValidationException.class, failure.getCause());
            assertEquals(400, error.statusCode());
            assertEquals(InvokeModelRequestShapesTest.VERBOSE_TRACE_REFUSED, error.awsErrorDetails().errorMessage());
        }
        assertEquals(List.of(), events);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ENABLED", "ENABLED_FULL", "DISABLED"})
    void invokeModel_answersWithEachTraceOfItsEnumThroughTheSdk(String trace) {
        try (BedrockRuntimeClient client = bedrockRuntime(Region.US_EAST_1)) {
            InvokeModelResponse response = client.invokeModel(request -> request.modelId("anthropic.cli-text")
                    .contentType("application/json")
                    .trace(trace)
                    .body(SdkBytes.fromUtf8String(ANTHROPIC_REQUEST)));

            JsonNode answer = MAPPER.readTree(response.body().asByteArray());
            assertEquals("Hello from the cli backend", answer.path("content").path(0).path("text").stringValue());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ENABLED", "ENABLED_FULL", "DISABLED"})
    void invokeModelWithResponseStream_streamsATurnForEachTraceOfItsEnumThroughTheSdk(String trace)
            throws Exception {
        List<ResponseStream> events = new CopyOnWriteArrayList<>();
        InvokeModelWithResponseStreamResponseHandler handler = InvokeModelWithResponseStreamResponseHandler.builder()
                .subscriber(events::add)
                .build();

        try (BedrockRuntimeAsyncClient client = AwsTestClients.createAsync(BedrockRuntimeAsyncClient.builder(),
                ACCESS_KEY, Region.US_EAST_1)) {
            client.invokeModelWithResponseStream(request -> request.modelId("anthropic.cli-text")
                    .contentType("application/json")
                    .trace(trace)
                    .body(SdkBytes.fromUtf8String(ANTHROPIC_REQUEST)), handler)
                    .get(30, TimeUnit.SECONDS);
        }

        List<String> types = events.stream()
                .map(event -> MAPPER.readTree(((PayloadPart) event).bytes().asByteArray()).path("type").stringValue())
                .toList();
        assertThat(types, contains("message_start", "content_block_start", "content_block_delta",
                "content_block_stop", "message_delta", "message_stop"));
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

        assertConverseInvalidModelIdentifier(Region.US_EAST_1, unknown);
    }

    @Test
    void converse_returnsInvalidModelIdentifierForAProfileOfAnotherRegion() {
        String profileArn = createClaudeApplicationProfile();

        assertConverseInvalidModelIdentifier(Region.US_WEST_2, profileArn);
    }

    @Test
    void converse_returnsTheCommandsToolUseThroughTheSdk() {
        try (BedrockRuntimeClient client = bedrockRuntime(Region.US_EAST_1)) {
            ConverseResponse response = client.converse(request -> request.modelId(TOOL_MODEL)
                    .toolConfig(weatherToolConfig())
                    .messages(weatherQuestion()));

            assertEquals(StopReason.TOOL_USE, response.stopReason());
            List<ContentBlock> content = response.output().message().content();
            assertEquals(1, content.size());
            ToolUseBlock toolUse = content.get(0).toolUse();
            assertEquals(WEATHER_TOOL_USE_ID, toolUse.toolUseId());
            assertEquals(WEATHER_TOOL, toolUse.name());
            assertEquals(Document.mapBuilder().putString("city", "Taipei").build(), toolUse.input());
            assertEquals(7, response.usage().inputTokens());
            assertEquals(4, response.usage().outputTokens());
        }
    }

    @Test
    void converseStream_forwardsTheCommandsToolUseEventsThroughTheSdk() throws Exception {
        List<ConverseStreamOutput> events = ConverseStreamEvents.collect(ACCESS_KEY, request -> request.modelId(TOOL_MODEL)
                .toolConfig(weatherToolConfig())
                .messages(weatherQuestion()));

        assertThat(events.stream().map(ConverseStreamOutput::sdkEventType).toList(), contains(
                ConverseStreamOutput.EventType.MESSAGE_START,
                ConverseStreamOutput.EventType.CONTENT_BLOCK_START,
                ConverseStreamOutput.EventType.CONTENT_BLOCK_DELTA,
                ConverseStreamOutput.EventType.CONTENT_BLOCK_DELTA,
                ConverseStreamOutput.EventType.CONTENT_BLOCK_STOP,
                ConverseStreamOutput.EventType.MESSAGE_STOP,
                ConverseStreamOutput.EventType.METADATA));
        ContentBlockStartEvent start = (ContentBlockStartEvent) events.get(1);
        assertEquals(0, start.contentBlockIndex());
        assertEquals(WEATHER_TOOL_USE_ID, start.start().toolUse().toolUseId());
        assertEquals(WEATHER_TOOL, start.start().toolUse().name());
        String input = events.stream()
                .filter(ContentBlockDeltaEvent.class::isInstance)
                .map(event -> ((ContentBlockDeltaEvent) event).delta().toolUse().input())
                .collect(Collectors.joining());
        assertEquals("{\"city\":\"Taipei\"}", input);
        assertEquals(0, ((ContentBlockStopEvent) events.get(4)).contentBlockIndex());
        assertEquals(StopReason.TOOL_USE, ((MessageStopEvent) events.get(5)).stopReason());
    }

    @Test
    void converse_sendsTheToolConfigToolUseAndToolResultOfTheNextTurnToTheCommand() throws Exception {
        Files.createDirectories(TOOL_RESULT_REQUEST_FILE.getParent());
        Files.deleteIfExists(TOOL_RESULT_REQUEST_FILE);

        try (BedrockRuntimeClient client = bedrockRuntime(Region.US_EAST_1)) {
            Message question = weatherQuestion();
            Message toolCall = client.converse(request -> request.modelId(TOOL_MODEL)
                    .toolConfig(weatherToolConfig())
                    .messages(question)).output().message();
            Message toolResult = Message.builder().role(ConversationRole.USER)
                    .content(ContentBlock.fromToolResult(ToolResultBlock.builder()
                            .toolUseId(WEATHER_TOOL_USE_ID)
                            .status(ToolResultStatus.SUCCESS)
                            .content(ToolResultContentBlock.fromJson(Document.mapBuilder()
                                    .putNumber("temperature", 22)
                                    .putString("conditions", "sunny")
                                    .build()))
                            .build()))
                    .build();

            ConverseResponse answer = client.converse(request -> request.modelId(TOOL_MODEL)
                    .toolConfig(weatherToolConfig())
                    .messages(question, toolCall, toolResult));

            assertEquals(StopReason.END_TURN, answer.stopReason());
            assertEquals("It is sunny in Taipei.", answer.output().message().content().get(0).text());
        }

        JsonNode sent = MAPPER.readTree(TOOL_RESULT_REQUEST_FILE.toFile());
        assertEquals(1, sent.path("protocolVersion").intValue());
        assertEquals("Converse", sent.path("operation").stringValue());
        assertEquals(TOOL_MODEL, sent.path("modelId").stringValue());
        assertThat(sent.path("request").path("toolConfig"), equalTo(MAPPER.readTree("""
                {"tools": [{"toolSpec": {"name": "get_weather", "description": "Current weather in a city.",
                  "inputSchema": {"json": {"type": "object",
                    "properties": {"city": {"type": "string"}}, "required": ["city"]}}}}]}
                """)));
        assertThat(sent.path("request").path("messages"), equalTo(MAPPER.readTree("""
                [{"role": "user", "content": [{"text": "What is the weather in Taipei?"}]},
                 {"role": "assistant", "content": [{"toolUse": {"toolUseId": "tooluse_fixture_1",
                   "name": "get_weather", "input": {"city": "Taipei"}}}]},
                 {"role": "user", "content": [{"toolResult": {"toolUseId": "tooluse_fixture_1",
                   "content": [{"json": {"temperature": 22, "conditions": "sunny"}}], "status": "success"}}]}]
                """)));
    }

    @Test
    void converse_returnsOnlyTheRequestedResponseFieldsThroughTheSdk() {
        ConverseResponse response = converseAsking(STOP_SEQUENCE_MODEL, "/usage/output_tokens", "/stop_sequence");

        assertEquals(StopReason.STOP_SEQUENCE, response.stopReason());
        assertEquals(Document.mapBuilder()
                .putDocument("usage", Document.mapBuilder().putNumber("output_tokens", 5).build())
                .putString("stop_sequence", "###")
                .build(), response.additionalModelResponseFields());
    }

    @Test
    void converse_returnsNoResponseFieldsUnlessARequestedOneIsInTheAnswer() {
        assertThat(converseAsking(STOP_SEQUENCE_MODEL).additionalModelResponseFields(), nullValue());
        assertThat(converseAsking(STOP_SEQUENCE_MODEL, "/stop_reason").additionalModelResponseFields(), nullValue());
    }

    @Test
    void converse_answersARequestedStopSequenceTheCommandDidNotReportAsNull() {
        assertEquals(Document.mapBuilder().putNull("stop_sequence").build(),
                converseAsking("cli-text", "/stop_sequence").additionalModelResponseFields());
    }

    @Test
    void converseStream_keepsTheRequestedResponseFieldsButNotTheStopSequenceThroughTheSdk() throws Exception {
        List<ConverseStreamOutput> events = ConverseStreamEvents.collect(ACCESS_KEY, request -> request.modelId(STOP_SEQUENCE_MODEL)
                .messages(weatherQuestion())
                .additionalModelResponseFieldPaths("/usage/output_tokens", "/stop_sequence"));

        MessageStopEvent stop = events.stream().filter(MessageStopEvent.class::isInstance)
                .map(MessageStopEvent.class::cast).findFirst().orElseThrow();
        assertEquals(StopReason.STOP_SEQUENCE, stop.stopReason());
        assertEquals(Document.mapBuilder()
                .putDocument("usage", Document.mapBuilder().putNumber("output_tokens", 5).build())
                .build(), stop.additionalModelResponseFields());
    }

    @Test
    void converse_rejectsAResponseFieldPathThatIsNotAJsonPointer() {
        try (BedrockRuntimeClient client = bedrockRuntime(Region.US_EAST_1)) {
            ValidationException error = assertThrows(ValidationException.class,
                    () -> client.converse(request -> request.modelId(STOP_SEQUENCE_MODEL)
                            .messages(weatherQuestion())
                            .additionalModelResponseFieldPaths("/no_such_field", "no_such_field")));

            assertEquals(400, error.statusCode());
            assertEquals(invalidPointer(1), error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void converseStream_rejectsAResponseFieldPathThatIsNotAJsonPointer() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}],
                 "additionalModelResponseFieldPaths": ["stop_sequence"]}
                """)
        .when()
            .post("/model/" + STOP_SEQUENCE_MODEL + "/converse-stream")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(invalidPointer(0)));
    }

    @Test
    void invokeModel_returnsTheStopSequenceTheCommandReports() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/anthropic." + STOP_SEQUENCE_MODEL + "/invoke")
        .then()
            .statusCode(200)
            .body("stop_reason", equalTo("stop_sequence"))
            .body("stop_sequence", equalTo("###"));
    }

    private static ConverseResponse converseAsking(String modelId, String... paths) {
        try (BedrockRuntimeClient client = bedrockRuntime(Region.US_EAST_1)) {
            return client.converse(request -> request.modelId(modelId)
                    .messages(weatherQuestion())
                    .additionalModelResponseFieldPaths(paths));
        }
    }

    private static String invalidPointer(int index) {
        return "The additionalModelResponseFieldPaths field contains an invalid JSON pointer at index " + index
                + ". Correct the JSON pointer at index " + index + " and try again.";
    }

    /**
     * Converse through the AWS SDK in {@code region} answers {@code modelId} with Bedrock's invalid
     * model identifier.
     */
    private static void assertConverseInvalidModelIdentifier(Region region, String modelId) {
        try (BedrockRuntimeClient client = bedrockRuntime(region)) {
            ValidationException error = assertThrows(ValidationException.class,
                    () -> client.converse(request -> request.modelId(modelId)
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

    private static ToolConfiguration weatherToolConfig() {
        Document schema = Document.mapBuilder()
                .putString("type", "object")
                .putDocument("properties", Document.mapBuilder()
                        .putDocument("city", Document.mapBuilder().putString("type", "string").build())
                        .build())
                .putList("required", list -> list.addString("city"))
                .build();
        return ToolConfiguration.builder()
                .tools(Tool.fromToolSpec(ToolSpecification.builder()
                        .name(WEATHER_TOOL)
                        .description("Current weather in a city.")
                        .inputSchema(ToolInputSchema.fromJson(schema))
                        .build()))
                .build();
    }

    private static Message weatherQuestion() {
        return Message.builder().role(ConversationRole.USER)
                .content(ContentBlock.fromText("What is the weather in Taipei?")).build();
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

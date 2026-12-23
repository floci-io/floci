package io.floci.aws.services.bedrockruntime;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.SystemContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ValidationException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.SidecarContainersProfile.BEDROCK_PROXY_MAPPED_MODEL_ID;
import static io.floci.aws.testing.SidecarContainersProfile.BEDROCK_PROXY_PORT;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the Bedrock Runtime {@code proxy} backend translates Converse requests to
 * OpenAI Chat Completions and translates the response back to the Bedrock shape,
 * against a real (mock) OpenAI-compatible backend.
 *
 * <p>The backend, its URL, the API key and the model mapping come from
 * {@link SidecarContainersProfile}, which this class shares with the other proxy classes that
 * talk to a stand-in. That profile also turns passthrough on, which no test here reaches, since
 * every call names the mapped model id. The case with no mapping, no default model and no
 * passthrough is in {@code BedrockProxyTimeoutIntegrationTest}, where passthrough stays off.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class BedrockProxyIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/bedrock/aws4_request";

    @Inject
    ObjectMapper objectMapper;

    private HttpServer backend;
    private final AtomicReference<String> nextResponseBody = new AtomicReference<>();
    private final AtomicReference<Integer> nextResponseStatus = new AtomicReference<>(200);
    private final AtomicReference<RecordedRequest> received = new AtomicReference<>();

    private record RecordedRequest(String path, Headers headers, byte[] body) {}

    @BeforeEach
    void setUp() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", BEDROCK_PROXY_PORT), 0);
        backend.createContext("/v1/chat/completions", exchange -> {
            byte[] reqBody = exchange.getRequestBody().readAllBytes();
            received.set(new RecordedRequest(exchange.getRequestURI().getPath(), exchange.getRequestHeaders(), reqBody));

            byte[] resp = nextResponseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(nextResponseStatus.get(), resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        backend.start();
    }

    @AfterEach
    void tearDown() {
        backend.stop(0);
    }

    @Test
    void converse_basicTextResponse() {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "Hello from the proxy backend!"}
              }],
              "usage": {"prompt_tokens": 7, "completion_tokens": 9, "total_tokens": 16}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200)
            .body("output.message.role", equalTo("assistant"))
            .body("output.message.content[0].text", equalTo("Hello from the proxy backend!"))
            .body("stopReason", equalTo("end_turn"))
            .body("usage.inputTokens", equalTo(7))
            .body("usage.outputTokens", equalTo(9))
            .body("usage.totalTokens", equalTo(16));
    }

    @ParameterizedTest
    @ValueSource(strings = {"low", "medium", "high", "xhigh", "max"})
    void effortReachesProxyWithAndWithoutTextFormat(String effort) throws IOException {
        for (String operation : new String[]{"converse", "converse-stream"}) {
            nextResponseBody.set(operation.equals("converse")
                    ? """
                        {"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}
                        """
                    : """
                        data: {"choices":[{"delta":{"content":"{}"},"finish_reason":"stop"}]}

                        data: [DONE]
                        """);
            for (boolean withTextFormat : new boolean[]{false, true}) {
                ObjectNode request = (ObjectNode) objectMapper.readTree("""
                    {"messages":[{"role":"user","content":[{"text":"Return a label"}]}]}
                    """);
                ObjectNode outputConfig = request.putObject("outputConfig").put("effort", effort);
                if (withTextFormat) {
                    outputConfig.putObject("textFormat").put("type", "json_schema")
                            .putObject("structure").putObject("jsonSchema").put("schema", "{\"type\":\"object\"}");
                }
                given()
                    .contentType("application/json")
                    .header("Authorization", AUTH_HEADER)
                    .body(request.toString())
                .when()
                    .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/" + operation)
                .then()
                    .statusCode(200);
                JsonNode sent = objectMapper.readTree(received.get().body());
                assertEquals(effort, sent.path("reasoning_effort").asString());
                assertEquals(withTextFormat, sent.has("response_format"));
                assertFalse(sent.has("outputConfig"));
                assertFalse(sent.has("effort"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"converse", "converse-stream"})
    void structuredOutputSchemaReachesProxy(String operation) throws IOException {
        nextResponseBody.set(operation.equals("converse")
                ? """
                    {"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}
                    """
                : """
                    data: {"choices":[{"delta":{"content":"{}"},"finish_reason":"stop"}]}

                    data: [DONE]
                    """);
        ObjectNode request = (ObjectNode) objectMapper.readTree("""
            {"messages":[{"role":"user","content":[{"text":"Extract a label"}]}]}
            """);
        JsonNode schema = objectMapper.readTree("""
            {"type":"object","properties":{"label":{"$ref":"#/$defs/label"}},
             "additionalProperties":false,
             "$defs":{"label":{"type":"string","enum":["ready","pending"]}}}
            """);
        ObjectNode definition = request.putObject("outputConfig").putObject("textFormat")
                .put("type", "json_schema").putObject("structure").putObject("jsonSchema");
        definition.put("name", "label_response");
        definition.put("description", "A readiness label");
        definition.put("schema", schema.toString());

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(request.toString())
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/" + operation)
        .then()
            .statusCode(200);

        JsonNode responseFormat = objectMapper.readTree(received.get().body()).path("response_format");
        assertEquals("json_schema", responseFormat.path("type").asString());
        JsonNode forwarded = responseFormat.path("json_schema");
        assertEquals("label_response", forwarded.path("name").asString());
        assertEquals("A readiness label", forwarded.path("description").asString());
        assertFalse(forwarded.has("strict"), "Bedrock schemas must not acquire OpenAI-only strict restrictions");
        assertEquals(schema, forwarded.path("schema"));
    }

    @Test
    void structuredOutputPreservesDecimalConstraints() throws IOException {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}
            """);
        ObjectNode request = (ObjectNode) objectMapper.readTree("""
            {"messages":[{"role":"user","content":[{"text":"Return a number"}]}]}
            """);
        String schema = """
            {"type":"object","properties":{"value":{"const":0.1234567890123456789}}}
            """;
        request.putObject("outputConfig").putObject("textFormat").put("type", "json_schema")
                .putObject("structure").putObject("jsonSchema").put("schema", schema);
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(request.toString())
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);
        JsonNode sent = objectMapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .readTree(received.get().body());
        assertEquals("0.1234567890123456789", sent.path("response_format").path("json_schema")
                .path("schema").path("properties").path("value").path("const").asString());
    }

    @Test
    void structuredOutputMetadataIsOptional() throws IOException {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}
            """);
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages":[{"role":"user","content":[{"text":"hi"}]}],
                 "outputConfig":{"textFormat":{"type":"json_schema","structure":{
                    "jsonSchema":{"schema":"{\\"type\\":\\"object\\"}"}}}}}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);
        JsonNode format = objectMapper.readTree(received.get().body()).path("response_format").path("json_schema");
        assertEquals("response", format.path("name").asString());
        assertFalse(format.has("description"));
        assertEquals("object", format.path("schema").path("type").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"outputConfig\":{}}"})
    void absentTextFormatDoesNotConstrainResponse(String extras) throws IOException {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"hi"}}]}
            """);
        ObjectNode request = (ObjectNode) objectMapper.readTree(extras);
        request.set("messages", objectMapper.readTree("""
            [{"role":"user","content":[{"text":"hi"}]}]
            """));
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(request.toString())
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);
        JsonNode sent = objectMapper.readTree(received.get().body());
        assertFalse(sent.has("response_format"));
        assertFalse(sent.has("reasoning_effort"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "null", "[]", "{\"effort\":null}", "{\"effort\":42}", "{\"effort\":{}}",
        "{\"effort\":\"\"}", "{\"effort\":\"unknown\"}", "{\"textFormat\":null}", "{\"textFormat\":{}}",
        "{\"textFormat\":{\"type\":\"json_object\",\"structure\":{\"jsonSchema\":{\"schema\":\"{}\"}}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{\"jsonSchema\":{}}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{\"jsonSchema\":{\"schema\":{}}}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{\"jsonSchema\":{\"schema\":\"\"}}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{\"jsonSchema\":{\"schema\":\"not json\"}}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{\"jsonSchema\":{\"schema\":\"[]\"}}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{\"jsonSchema\":{\"schema\":\"true\"}}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{\"jsonSchema\":{\"schema\":\"{} {}\"}}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{\"jsonSchema\":{\"schema\":\"{}\",\"name\":42}}}}",
        "{\"textFormat\":{\"type\":\"json_schema\",\"structure\":{\"jsonSchema\":{\"schema\":\"{}\",\"description\":false}}}}"
    })
    void invalidOutputConfigFailsBeforeCallingProxy(String outputConfig) {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"unexpected"}}]}
            """);
        for (String operation : new String[]{"converse", "converse-stream"}) {
            given()
                .contentType("application/json")
                .header("Authorization", AUTH_HEADER)
                .body("""
                    {"messages":[{"role":"user","content":[{"text":"hi"}]}],"outputConfig":%s}
                    """.formatted(outputConfig))
            .when()
                .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/" + operation)
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
            assertNull(received.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void guardedTextReachesProxyWithoutGuardrailConfig(boolean stream) {
        sendPrompt(stream, ContentBlock.builder().guardContent(guard -> guard.text(t -> t.text("the tide"))).build());

        JsonNode sent = objectMapper.readTree(received.get().body());
        assertEquals(stream, sent.path("stream").asBoolean());
        assertEquals(objectMapper.readTree("""
                [{"role":"system","content":"Use short sentences."},
                 {"role":"user","content":"Explain\\nthe tide"}]
                """), sent.path("messages"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cachePointsLeaveSystemAndMessageTextIntact(boolean stream) {
        List<SystemContentBlock> system = List.of(SystemContentBlock.fromText("Keep it brief."),
                SystemContentBlock.fromCachePoint(cache -> cache.type("default")));
        Message message = Message.builder().role("user").content(ContentBlock.fromText("Compare"),
                ContentBlock.fromCachePoint(cache -> cache.type("default")),
                ContentBlock.fromGuardContent(guard -> guard.text(t -> t.text("the two forecasts")))).build();

        sendPrompt(stream, system, message);

        JsonNode sent = objectMapper.readTree(received.get().body());
        assertEquals(stream, sent.path("stream").asBoolean());
        assertEquals(objectMapper.readTree("""
                [{"role":"system","content":"Keep it brief."},
                 {"role":"user","content":"Compare\\nthe two forecasts"}]
                """), sent.path("messages"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void documentsFailBeforeCallingProxy(boolean stream) {
        ContentBlock document = ContentBlock.builder().document(d -> d.name("Brief").format("txt")
                .source(source -> source.bytes(SdkBytes.fromUtf8String("Tide tables")))).build();

        CompletionException failure = assertThrows(CompletionException.class, () -> sendPrompt(stream, document));
        ValidationException error = assertInstanceOf(ValidationException.class, failure.getCause());
        assertEquals(400, error.statusCode());
        assertEquals("ValidationException", error.awsErrorDetails().errorCode());
        assertEquals("The proxy does not support this content block.", error.awsErrorDetails().errorMessage());
        assertNull(received.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"guardContent\":{\"image\":{\"format\":\"png\",\"source\":{\"bytes\":\"AQID\"}}}}",
        "{\"guardContent\":{\"text\":{\"text\":42}}}",
        "{\"guardContent\":{\"text\":{\"text\":\"keep\"},\"image\":{}}}",
        "{\"cachePoint\":{\"type\":\"default\"},\"document\":{}}",
        "{\"text\":\"keep\",\"document\":{}}"
    })
    void unsupportedOrAmbiguousBlocksNeverReachProxy(String block) {
        nextResponseBody.set("{}");
        for (String operation : new String[]{"converse", "converse-stream"}) {
            given()
                .contentType("application/json")
                .header("Authorization", AUTH_HEADER)
                .body("""
                    {"messages":[{"role":"user","content":[{"text":"Read"},%s]}]}
                    """.formatted(block))
            .when()
                .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/" + operation)
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("The proxy does not support this content block."));
            assertNull(received.get());
        }
    }

    private void sendPrompt(boolean stream, ContentBlock block) {
        SystemContentBlock system = SystemContentBlock.builder()
                .guardContent(guard -> guard.text(t -> t.text("Use short sentences."))).build();
        Message message = Message.builder().role("user").content(ContentBlock.fromText("Explain"), block).build();
        sendPrompt(stream, List.of(system), message);
    }

    private void sendPrompt(boolean stream, List<SystemContentBlock> system, Message message) {
        nextResponseBody.set(stream ? """
                data: {"choices":[{"delta":{"content":"OK"},"finish_reason":"stop"}]}

                data: [DONE]

                """ : """
                {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"OK"}}]}
                """);
        try (BedrockRuntimeAsyncClient client = AwsTestClients.createAsync(BedrockRuntimeAsyncClient.builder(),
                "test", Region.US_EAST_1)) {
            if (stream) {
                client.converseStream(r -> r.modelId(BEDROCK_PROXY_MAPPED_MODEL_ID).system(system).messages(message),
                        ConverseStreamResponseHandler.builder().subscriber(event -> {}).build()).join();
            } else {
                client.converse(r -> r.modelId(BEDROCK_PROXY_MAPPED_MODEL_ID).system(system).messages(message)).join();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"converse", "converse-stream"})
    void imagesAndTextReachProxyInOriginalOrder(String operation) throws IOException {
        nextResponseBody.set(operation.equals("converse")
                ? """
                    {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"two images"}}]}
                    """
                : """
                    data: {"choices":[{"delta":{"content":"two images"},"finish_reason":"stop"}]}

                    data: [DONE]
                    """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages":[{"role":"user","content":[
                    {"text":"First"},
                    {"image":{"format":"png","source":{"bytes":"AQID"}}},
                    {"text":"Second"},
                    {"image":{"format":"jpeg","source":{"bytes":"BAUG"}}},
                    {"text":"Compare them"}
                ]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/" + operation)
        .then()
            .statusCode(200);

        JsonNode sent = objectMapper.readTree(received.get().body());
        assertEquals(operation.equals("converse-stream"), sent.path("stream").asBoolean());
        assertEquals(objectMapper.readTree("""
            [{"type":"text","text":"First"},
             {"type":"image_url","image_url":{"url":"data:image/png;base64,AQID"}},
             {"type":"text","text":"Second"},
             {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,BAUG"}},
             {"type":"text","text":"Compare them"}]
            """), sent.path("messages").get(0).path("content"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"png", "jpeg", "gif", "webp"})
    void imageOnlyMessagesReachProxy(String format) throws IOException {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"image received"}}]}
            """);
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages":[{"role":"user","content":[
                    {"image":{"format":"%s","source":{"bytes":"AQID"}}}
                ]}]}
                """.formatted(format))
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode messages = objectMapper.readTree(received.get().body()).path("messages");
        assertEquals(1, messages.size());
        assertEquals("data:image/" + format + ";base64,AQID",
                messages.get(0).path("content").get(0).path("image_url").path("url").asString());
    }

    @ParameterizedTest
    @ValueSource(ints = {6143, 6144, 6145, 12288})
    void largerImagesKeepTheirExactEncoding(int byteCount) throws IOException {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"image received"}}]}
            """);
        String encoded = Base64.getEncoder().encodeToString(new byte[byteCount]);
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages":[{"role":"user","content":[
                    {"image":{"format":"png","source":{"bytes":"%s"}}}
                ]}]}
                """.formatted(encoded))
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);
        assertEquals("data:image/png;base64," + encoded, objectMapper.readTree(received.get().body())
                .path("messages").get(0).path("content").get(0).path("image_url").path("url").asString());
    }

    @Test
    void imagePaddingBeforeTheLastChunkIsRejected() {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"unexpected"}}]}
            """);
        String encoded = Base64.getEncoder().encodeToString(new byte[6143]) + "AQID";
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages":[{"role":"user","content":[
                    {"image":{"format":"png","source":{"bytes":"%s"}}}
                ]}]}
                """.formatted(encoded))
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
        assertNull(received.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "null",
        "{}",
        "{\"format\":\"bmp\",\"source\":{\"bytes\":\"AQID\"}}",
        "{\"format\":\"png\",\"source\":{\"s3Location\":{\"uri\":\"s3://bucket/image.png\"}}}",
        "{\"format\":\"png\",\"source\":{\"bytes\":\"AQID\",\"s3Location\":{\"uri\":\"s3://bucket/image.png\"}}}",
        "{\"format\":\"png\",\"source\":{\"bytes\":\"\"}}",
        "{\"format\":\"png\",\"source\":{\"bytes\":123}}",
        "{\"format\":\"png\",\"source\":{\"bytes\":\"not base64!\"}}"
    })
    void invalidImagesFailBeforeCallingProxy(String image) {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"unexpected"}}]}
            """);
        for (String operation : new String[]{"converse", "converse-stream"}) {
            given()
                .contentType("application/json")
                .header("Authorization", AUTH_HEADER)
                .body("""
                    {"messages":[{"role":"user","content":[{"text":"Describe"},{"image":%s}]}]}
                    """.formatted(image))
            .when()
                .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/" + operation)
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
            assertNull(received.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[{\"image\":{\"format\":\"png\",\"source\":{\"bytes\":\"AQID\"}}}]",
        "[{\"text\":\"result\"},{\"image\":{\"format\":\"png\",\"source\":{\"bytes\":\"AQID\"}}},{\"json\":{\"ok\":true}}]",
        "[{\"image\":{\"format\":\"png\",\"source\":{\"s3Location\":{\"uri\":\"s3://bucket/image.png\"}}}}]",
        "[{\"document\":{\"format\":\"txt\",\"name\":\"note\",\"source\":{\"bytes\":\"AQID\"}}}]",
        "[{\"video\":{\"format\":\"mp4\",\"source\":{\"bytes\":\"AQID\"}}}]",
        "[{\"searchResult\":{\"source\":\"https://example.com\",\"title\":\"result\",\"content\":[{\"text\":\"result\"}]}}]",
        "[{\"futureMember\":{}}]",
        "[{}]",
        "[null]",
        "[{\"text\":\"result\",\"json\":{\"ok\":true}}]"
    })
    void unsupportedToolResultContentFailsBeforeCallingProxy(String content) {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"unexpected"}}]}
            """);
        for (String operation : new String[]{"converse", "converse-stream"}) {
            given()
                .contentType("application/json")
                .header("Authorization", AUTH_HEADER)
                .body("""
                    {"toolConfig":{"tools":[{"toolSpec":{"name":"get_image","inputSchema":{"json":{"type":"object"}}}}]},
                     "messages":[
                        {"role":"assistant","content":[{"toolUse":{"toolUseId":"call_1","name":"get_image","input":{}}}]},
                        {"role":"user","content":[{"toolResult":{"toolUseId":"call_1","content":%s}}]}
                    ]}
                    """.formatted(content))
            .when()
                .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/" + operation)
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("toolResult"));
            assertNull(received.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"converse", "converse-stream"})
    void textAndJsonToolResultsReachProxy(String operation) throws IOException {
        nextResponseBody.set(operation.equals("converse")
                ? """
                    {"choices":[{"finish_reason":"stop","message":{"content":"result received"}}]}
                    """
                : """
                    data: {"choices":[{"delta":{"content":"result received"},"finish_reason":"stop"}]}

                    data: [DONE]
                    """);
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"toolConfig":{"tools":[{"toolSpec":{"name":"get_result","inputSchema":{"json":{"type":"object"}}}}]},
                "messages":[
                    {"role":"assistant","content":[{"toolUse":{"toolUseId":"call_1","name":"get_result","input":{}}}]},
                    {"role":"user","content":[{"toolResult":{"toolUseId":"call_1","content":[
                        {"text":"result"},{"json":{"ok":true}},{"text":"done"}
                    ]}}]}
                ]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/" + operation)
        .then()
            .statusCode(200);
        JsonNode toolMessage = objectMapper.readTree(received.get().body()).path("messages").get(1);
        assertEquals("tool", toolMessage.path("role").asString());
        assertEquals("call_1", toolMessage.path("tool_call_id").asString());
        assertEquals("result\n{\"ok\":true}\ndone", toolMessage.path("content").asString());
    }

    @Test
    void converse_toolCallsTranslateToToolUse() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "tool_calls",
                "message": {
                  "role": "assistant",
                  "tool_calls": [{
                    "id": "call_abc123",
                    "type": "function",
                    "function": {
                      "name": "get_weather",
                      "arguments": "{\\"city\\":\\"Berlin\\"}"
                    }
                  }]
                }
              }],
              "usage": {"prompt_tokens": 5, "completion_tokens": 8, "total_tokens": 13}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "weather in Berlin?"}]}],
                  "toolConfig": {
                    "tools": [{
                      "toolSpec": {
                        "name": "get_weather",
                        "description": "Get current weather for a city",
                        "inputSchema": {"json": {"type": "object", "properties": {"city": {"type": "string"}}}}
                      }
                    }]
                  }
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200)
            .body("output.message.role", equalTo("assistant"))
            .body("output.message.content[0].toolUse.toolUseId", equalTo("call_abc123"))
            .body("output.message.content[0].toolUse.name", equalTo("get_weather"))
            .body("output.message.content[0].toolUse.input.city", equalTo("Berlin"))
            .body("stopReason", equalTo("tool_use"))
            .body("usage.inputTokens", equalTo(5))
            .body("usage.outputTokens", equalTo(8));

        RecordedRequest r = received.get();
        assertNotNull(r);
        assertEquals("Bearer test-key", r.headers().getFirst("Authorization"));
        JsonNode sentRequest = objectMapper.readTree(r.body());
        assertEquals("claude-3-haiku", sentRequest.path("model").asString());
        assertEquals("get_weather", sentRequest.path("tools").get(0).path("function").path("name").asString());
        assertEquals("object", sentRequest.path("tools").get(0).path("function").path("parameters").path("type").asString());
    }

    @Test
    void converse_mixedTextAndToolCallsPreservesBothBlocks() {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "tool_calls",
                "message": {
                  "role": "assistant",
                  "content": "Let me check the weather for you.",
                  "tool_calls": [{
                    "id": "call_abc123",
                    "type": "function",
                    "function": {
                      "name": "get_weather",
                      "arguments": "{\\"city\\":\\"Kyiv\\"}"
                    }
                  }]
                }
              }],
              "usage": {"prompt_tokens": 5, "completion_tokens": 8, "total_tokens": 13}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "weather in Kyiv?"}]}],
                  "toolConfig": {
                    "tools": [{
                      "toolSpec": {
                        "name": "get_weather",
                        "description": "Get current weather for a city",
                        "inputSchema": {"json": {"type": "object", "properties": {"city": {"type": "string"}}}}
                      }
                    }]
                  }
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200)
            .body("output.message.content[0].text", equalTo("Let me check the weather for you."))
            .body("output.message.content[1].toolUse.toolUseId", equalTo("call_abc123"))
            .body("output.message.content[1].toolUse.name", equalTo("get_weather"))
            .body("output.message.content[1].toolUse.input.city", equalTo("Kyiv"))
            .body("stopReason", equalTo("tool_use"));
    }

    @Test
    void converse_toolCallsFinishReasonWithoutArray_fallsBackToText() {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "tool_calls",
                "message": {"role": "assistant"}
              }],
              "usage": {"prompt_tokens": 2, "completion_tokens": 2, "total_tokens": 4}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200)
            .body("stopReason", equalTo("end_turn"))
            .body("output.message.content[0].text", equalTo(""));
    }

    @Test
    void converse_arrayContentResponse_extractsText() {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": [{"type": "text", "text": "array-shaped reply"}]}
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200)
            .body("output.message.content[0].text", equalTo("array-shaped reply"));
    }

    @Test
    void converse_multiTurnToolResult_forwardsAsOpenAiToolMessage() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "it is 18C and sunny"}
              }],
              "usage": {"prompt_tokens": 3, "completion_tokens": 3, "total_tokens": 6}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "toolConfig": {"tools": [{"toolSpec": {"name": "get_weather", "inputSchema": {"json": {"type": "object"}}}}]},
                  "messages": [
                    {"role": "user", "content": [{"text": "weather in Berlin?"}]},
                    {"role": "assistant", "content": [{"toolUse": {"toolUseId": "call_1", "name": "get_weather", "input": {"city": "Berlin"}}}]},
                    {"role": "user", "content": [{"toolResult": {"toolUseId": "call_1", "content": [{"text": "18C sunny"}], "status": "success"}}]}
                  ]
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentMessages = objectMapper.readTree(received.get().body()).path("messages");
        boolean hasAssistantToolCall = false;
        boolean hasToolResultMessage = false;
        for (JsonNode m : sentMessages) {
            if ("assistant".equals(m.path("role").asString()) && m.path("tool_calls").isArray()
                    && "get_weather".equals(m.path("tool_calls").get(0).path("function").path("name").asString())) {
                hasAssistantToolCall = true;
            }
            if ("tool".equals(m.path("role").asString()) && "call_1".equals(m.path("tool_call_id").asString())
                    && m.path("content").asString().contains("18C sunny")) {
                hasToolResultMessage = true;
            }
        }
        assertTrue(hasAssistantToolCall, "expected an assistant message with tool_calls forwarded");
        assertTrue(hasToolResultMessage, "expected a tool-role message with the toolResult content forwarded");
    }

    @Test
    void converse_assistantToolCallOnlyMessageHasNullContent() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "ok"}
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "toolConfig": {"tools": [{"toolSpec": {"name": "get_weather", "inputSchema": {"json": {"type": "object"}}}}]},
                  "messages": [
                    {"role": "user", "content": [{"text": "weather in Berlin?"}]},
                    {"role": "assistant", "content": [{"toolUse": {"toolUseId": "call_1", "name": "get_weather", "input": {"city": "Berlin"}}}]}
                  ]
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentMessages = objectMapper.readTree(received.get().body()).path("messages");
        JsonNode assistantMessage = null;
        for (JsonNode m : sentMessages) {
            if ("assistant".equals(m.path("role").asString())) {
                assistantMessage = m;
            }
        }
        assertNotNull(assistantMessage, "expected an assistant message with the tool call");
        assertTrue(assistantMessage.path("content").isNull(),
                "content should be null (not empty string) when the message has only tool calls");
    }

    @Test
    void converse_proxyErrorBodyIsTruncated() {
        nextResponseBody.set("x".repeat(1000));
        nextResponseStatus.set(500);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(424)
            .body("message", Matchers.allOf(
                    Matchers.containsString("…"),
                    Matchers.not(Matchers.containsString("x".repeat(1000)))));
    }

    @Test
    void converse_noChoicesInResponse_returns424InsteadOfFakeSuccess() {
        // A 2xx response with no "choices" at all (e.g. an error object returned with a
        // success status) must not be translated into a fake successful empty completion.
        nextResponseBody.set("""
            {"error": {"message": "model not found"}}
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(424)
            .body("__type", equalTo("ModelErrorException"));
    }

    @Test
    void converse_omitsToolsWhenNoToolConfig() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "no tools here"}
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentRequest = objectMapper.readTree(received.get().body());
        assertTrue(sentRequest.path("tools").isMissingNode());
    }

    @Test
    void converse_forwardsForcedToolChoice() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "tool_calls",
                "message": {
                  "role": "assistant",
                  "tool_calls": [{
                    "id": "call_1",
                    "type": "function",
                    "function": {"name": "get_weather", "arguments": "{\\"city\\":\\"Berlin\\"}"}
                  }]
                }
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "weather in Berlin?"}]}],
                  "toolConfig": {
                    "tools": [{
                      "toolSpec": {
                        "name": "get_weather",
                        "inputSchema": {"json": {"type": "object", "properties": {"city": {"type": "string"}}}}
                      }
                    }],
                    "toolChoice": {"tool": {"name": "get_weather"}}
                  }
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentRequest = objectMapper.readTree(received.get().body());
        assertEquals("function", sentRequest.path("tool_choice").path("type").asString());
        assertEquals("get_weather", sentRequest.path("tool_choice").path("function").path("name").asString());
    }

    @Test
    void converse_forwardsAnyToolChoiceAsRequired() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "ok"}
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "hi"}]}],
                  "toolConfig": {
                    "tools": [{
                      "toolSpec": {
                        "name": "get_weather",
                        "inputSchema": {"json": {"type": "object", "properties": {"city": {"type": "string"}}}}
                      }
                    }],
                    "toolChoice": {"any": {}}
                  }
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentRequest = objectMapper.readTree(received.get().body());
        assertEquals("required", sentRequest.path("tool_choice").asString());
    }

    @Test
    void converse_omitsToolChoiceWhenNotSpecified() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "ok"}
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "hi"}]}],
                  "toolConfig": {
                    "tools": [{
                      "toolSpec": {
                        "name": "get_weather",
                        "inputSchema": {"json": {"type": "object", "properties": {"city": {"type": "string"}}}}
                      }
                    }]
                  }
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentRequest = objectMapper.readTree(received.get().body());
        assertFalse(sentRequest.has("tool_choice"));
    }

    @Test
    void converse_forwardsInferenceConfig() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "ok"}
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "hi"}]}],
                  "inferenceConfig": {"maxTokens": 100, "temperature": 0.3, "topP": 0.9}
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentRequest = objectMapper.readTree(received.get().body());
        assertEquals(100, sentRequest.path("max_tokens").asInt());
        assertEquals(0.3, sentRequest.path("temperature").asDouble());
        assertEquals(0.9, sentRequest.path("top_p").asDouble());
    }

    @Test
    void converse_omitsInferenceConfigFieldsWhenAbsent() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "ok"}
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentRequest = objectMapper.readTree(received.get().body());
        assertFalse(sentRequest.has("max_tokens"));
        assertFalse(sentRequest.has("temperature"));
        assertFalse(sentRequest.has("top_p"));
    }

    @Test
    void converse_nullOrWrongTypeInferenceConfigFieldsAreSkipped() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "ok"}
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "hi"}]}],
                  "inferenceConfig": {"maxTokens": null, "temperature": "high", "topP": true}
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentRequest = objectMapper.readTree(received.get().body());
        assertFalse(sentRequest.has("max_tokens"));
        assertFalse(sentRequest.has("temperature"));
        assertFalse(sentRequest.has("top_p"));
    }

    @Test
    void converse_forwardsStopSequences() throws IOException {
        nextResponseBody.set("""
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "ok"}
              }],
              "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
            }
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "hi"}]}],
                  "inferenceConfig": {"stopSequences": ["</tool>", "STOP"]}
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(200);

        JsonNode sentRequest = objectMapper.readTree(received.get().body());
        assertEquals("</tool>", sentRequest.path("stop").get(0).asString());
        assertEquals("STOP", sentRequest.path("stop").get(1).asString());
    }

    @Test
    void converse_toolChoiceToolWithoutNameIsRefused() {
        nextResponseBody.set("""
            {"choices":[{"finish_reason":"stop","message":{"content":"unexpected"}}]}
            """);

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "hi"}]}],
                  "toolConfig": {
                    "tools": [{
                      "toolSpec": {
                        "name": "get_weather",
                        "inputSchema": {"json": {"type": "object", "properties": {"city": {"type": "string"}}}}
                      }
                    }],
                    "toolChoice": {"tool": {}}
                  }
                }
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        assertNull(received.get());
    }

    @Test
    void converseStream_basicTextResponse_translatesSseToEventStream() throws IOException {
        nextResponseBody.set("""
            data: {"choices":[{"delta":{"role":"assistant"}}]}

            data: {"choices":[{"delta":{"content":"Hello"}}]}

            data: {"choices":[{"delta":{"content":" world"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":7,"completion_tokens":9,"total_tokens":16}}

            data: [DONE]
            """);

        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse-stream")
        .then()
            .statusCode(200)
            .header("Content-Type", containsString("application/vnd.amazon.eventstream"))
            .extract().body().asString();

        assertThat(body, containsString("messageStart"));
        assertThat(body, containsString("Hello"));
        assertThat(body, containsString(" world"));
        assertThat(body, containsString("contentBlockStop"));
        assertThat(body, containsString("messageStop"));
        assertThat(body, containsString("end_turn"));
        assertThat(body, containsString("metadata"));

        JsonNode sentRequest = objectMapper.readTree(received.get().body());
        assertTrue(sentRequest.path("stream").asBoolean());
        assertEquals("claude-3-haiku", sentRequest.path("model").asString());
    }

    @Test
    void converseStream_toolCallsTranslateToToolUseContentBlock() {
        nextResponseBody.set("""
            data: {"choices":[{"delta":{"role":"assistant"}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_abc123","function":{"name":"get_weather","arguments":"{\\"city\\":"}}]}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"Berlin\\"}"}}]}}]}

            data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":5,"completion_tokens":8,"total_tokens":13}}

            data: [DONE]
            """);

        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "weather in Berlin?"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse-stream")
        .then()
            .statusCode(200)
            .extract().body().asString();

        assertThat(body, containsString("contentBlockStart"));
        assertThat(body, containsString("call_abc123"));
        assertThat(body, containsString("get_weather"));
        assertThat(body, containsString("Berlin"));
        assertThat(body, containsString("tool_use"));
    }

    @Test
    void converseStream_toolCallWithEmptyArguments_emitsToolUse() {
        nextResponseBody.set("""
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"now","arguments":""}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "what time is it?"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse-stream")
        .then()
            .statusCode(200)
            .extract().body().asString();

        assertThat(body, containsString("call_1"));
        assertThat(body, containsString("toolUse"));
        assertThat(body, containsString("\"input\":\"{}\""));
        assertThat(body, containsString("tool_use"));
    }

    @Test
    void converseStream_noUsableSseChunks_emitsInBandStreamError() {
        // A 2xx response with a body that isn't SSE-shaped at all (e.g. a plain JSON error
        // object) never reaches a finish_reason or "[DONE]". The HTTP status is already 200 by
        // the time messageStart is written, so the failure surfaces as an in-band
        // modelStreamErrorException event rather than an HTTP error status.
        nextResponseBody.set("""
            {"error": {"message": "model not found"}}
            """);

        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse-stream")
        .then()
            .statusCode(200)
            .header("Content-Type", containsString("application/vnd.amazon.eventstream"))
            .extract().body().asString();

        assertThat(body, containsString("messageStart"));
        assertThat(body, containsString("modelStreamErrorException"));
        assertThat(body, Matchers.not(containsString("messageStop")));
    }

    @Test
    void converseStream_completedWithNoContent_isValidEmptyCompletion() {
        // A role-only chunk, then a bare finish_reason with no text or tool_calls, then [DONE].
        // The stream properly completed (finish_reason and "[DONE]" were both seen) - real
        // Bedrock delivers this as a legitimate empty message, not an error.
        nextResponseBody.set("""
            data: {"choices":[{"delta":{"role":"assistant"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":0,"total_tokens":3}}

            data: [DONE]
            """);

        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse-stream")
        .then()
            .statusCode(200)
            .extract().body().asString();

        assertThat(body, containsString("messageStart"));
        assertThat(body, containsString("messageStop"));
        assertThat(body, containsString("end_turn"));
        assertThat(body, containsString("metadata"));
        assertThat(body, Matchers.not(containsString("modelStreamErrorException")));
        assertThat(body, Matchers.not(containsString("contentBlockDelta")));
    }

    @Test
    void converseStream_truncatedTextWithNoFinishReason_emitsInBandStreamErrorAfterPartialText() {
        // A real text delta arrives, but the stream ends (EOF, no [DONE], no finish_reason) -
        // e.g. the upstream connection dropped mid-generation. The already-streamed text and the
        // 200 status can't be undone, so the truncation is reported as a trailing in-band
        // modelStreamErrorException event instead of a clean messageStop.
        nextResponseBody.set("""
            data: {"choices":[{"delta":{"role":"assistant"}}]}

            data: {"choices":[{"delta":{"content":"Hello"}}]}
            """);

        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse-stream")
        .then()
            .statusCode(200)
            .extract().body().asString();

        assertThat(body, containsString("messageStart"));
        assertThat(body, containsString("Hello"));
        assertThat(body, containsString("modelStreamErrorException"));
        assertThat(body, Matchers.not(containsString("messageStop")));
    }

    @Test
    void converseStream_incompleteToolCallFragment_dropsFragmentAndCompletesNormally() {
        // The tool_calls delta never carries a "name" and its arguments never close into valid
        // JSON - a partial/corrupted fragment, not a usable tool_use block. It's dropped rather
        // than surfacing as a toolUse block with empty identity fields; since the stream did
        // reach "[DONE]"/finish_reason, it still completes normally (as an empty message).
        nextResponseBody.set("""
            data: {"choices":[{"delta":{"role":"assistant"}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"arguments":"{\\"city\\":"}}]}}]}

            data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}

            data: [DONE]
            """);

        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "weather?"}]}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/converse-stream")
        .then()
            .statusCode(200)
            .extract().body().asString();

        assertThat(body, containsString("messageStop"));
        assertThat(body, containsString("end_turn"));
        assertThat(body, Matchers.not(containsString("call_1")));
        assertThat(body, Matchers.not(containsString("toolUse")));
        assertThat(body, Matchers.not(containsString("modelStreamErrorException")));
    }

    @Test
    void invokeModel_notSupportedByProxyBackend_returns400() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/invoke")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void invokeModelWithResponseStream_notSupportedByProxyBackend_returns501() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 64,
                 "messages": [{"role": "user", "content": "hi"}]}
                """)
        .when()
            .post("/model/" + BEDROCK_PROXY_MAPPED_MODEL_ID + "/invoke-with-response-stream")
        .then()
            .statusCode(501)
            .body("__type", equalTo("UnsupportedOperationException"));
    }
}

package io.floci.aws.services.bedrockruntime;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelStreamEvents;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.BedrockBackendRoutingProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.model.GuardrailSensitiveInformationAction;
import software.amazon.awssdk.services.bedrock.model.GuardrailWordConfig;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockDeltaEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelWithResponseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.PayloadPart;
import software.amazon.awssdk.services.bedrockruntime.model.ResponseStream;
import software.amazon.awssdk.services.bedrockruntime.model.StopReason;
import software.amazon.awssdk.services.bedrockruntime.model.Trace;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures.BLOCKED_INPUT;
import static io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures.BLOCKED_OUTPUT;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration tests for model-specific Bedrock Runtime backend routing across
 * {@code Converse}, {@code ConverseStream}, {@code InvokeModel}, {@code InvokeModelWithResponseStream},
 * {@code CountTokens}, and guardrails.
 */
@QuarkusTest
@TestProfile(BedrockBackendRoutingProfile.class)
@DisabledOnOs(OS.WINDOWS)
class BedrockRuntimeBackendRoutingIntegrationTest {

    private static final String ACCOUNT = "741623800049";
    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/us-east-1/bedrock/aws4_request";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String CLAUDE_MODEL = "anthropic.claude-sonnet-4-5";
    private static final String CLAUDE_PROFILE = "us.anthropic.claude-sonnet-4-5";
    private static final String CLAUDE_ARN =
            "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.anthropic.claude-sonnet-4-5";
    private static final String LLAMA_MODEL = "meta.llama3-3-70b-instruct-v1:0";
    private static final String GPT_OSS_MODEL = "openai.gpt-oss-120b-1:0";
    private static final String UNKNOWN_MODEL = "amazon.nova-pro-v1:0";
    private static final String OVERLAP_MODEL = "overlap.cli-text";

    private static final String CONVERSE_REQUEST = """
            {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
            """;
    private static final String ANTHROPIC_REQUEST = """
            {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 64,
             "messages": [{"role": "user", "content": "hi"}]}
            """;

    @ConfigProperty(name = "floci.services.bedrock-runtime.proxy.url")
    String proxyUrl;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private HttpServer proxyServer;
    private final AtomicReference<String> nextProxyBody = new AtomicReference<>();
    private final AtomicReference<String> lastProxyModel = new AtomicReference<>();
    private final AtomicInteger proxyCalls = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        proxyCalls.set(0);
        lastProxyModel.set(null);
        nextProxyBody.set("""
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {"role": "assistant", "content": "Hello from the proxy backend"}
                  }],
                  "usage": {"prompt_tokens": 4, "completion_tokens": 6, "total_tokens": 10}
                }
                """);
        int proxyPort = URI.create(proxyUrl).getPort();
        proxyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", proxyPort), 0);
        proxyServer.createContext("/v1/chat/completions", exchange -> {
            byte[] reqBody = exchange.getRequestBody().readAllBytes();
            proxyCalls.incrementAndGet();
            lastProxyModel.set(MAPPER.readTree(reqBody).path("model").stringValue(null));

            byte[] resp = nextProxyBody.get().getBytes(StandardCharsets.UTF_8);
            String contentType = nextProxyBody.get().startsWith("data:") ? "text/event-stream" : "application/json";
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        proxyServer.start();
    }

    @AfterEach
    void tearDown() {
        proxyServer.stop(0);
    }

    @Test
    void converse_routesPerModelPrefixAndFallsBackToStub() {
        // Claude plain id, cross-region profile id, and ARN -> CLI
        for (String modelId : List.of(CLAUDE_MODEL, CLAUDE_PROFILE, CLAUDE_ARN)) {
            given()
                .contentType("application/json")
                .header("Authorization", AUTH_HEADER)
                .body(CONVERSE_REQUEST)
            .when()
                .post("/model/" + modelId + "/converse")
            .then()
                .statusCode(200)
                .body("output.message.content[0].text", equalTo("Hello from the cli backend"));
        }
        assertEquals(0, proxyCalls.get());

        // Llama and GPT-OSS -> Proxy with modelId preserved unchanged
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(CONVERSE_REQUEST)
        .when()
            .post("/model/" + LLAMA_MODEL + "/converse")
        .then()
            .statusCode(200)
            .body("output.message.content[0].text", equalTo("Hello from the proxy backend"));
        assertEquals(LLAMA_MODEL, lastProxyModel.get());

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(CONVERSE_REQUEST)
        .when()
            .post("/model/" + GPT_OSS_MODEL + "/converse")
        .then()
            .statusCode(200)
            .body("output.message.content[0].text", equalTo("Hello from the proxy backend"));
        assertEquals(GPT_OSS_MODEL, lastProxyModel.get());
        assertEquals(2, proxyCalls.get());

        // Unmatched model -> global fallback stub
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(CONVERSE_REQUEST)
        .when()
            .post("/model/" + UNKNOWN_MODEL + "/converse")
        .then()
            .statusCode(200)
            .body("output.message.content[0].text", equalTo("Floci stub response for model=" + UNKNOWN_MODEL));
        assertEquals(2, proxyCalls.get());
    }

    @Test
    void converse_overlappingPrefixesUseFirstConfiguredRoute() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(CONVERSE_REQUEST)
        .when()
            .post("/model/" + OVERLAP_MODEL + "/converse")
        .then()
            .statusCode(200)
            .body("output.message.content[0].text", equalTo("Hello from the proxy backend"));

        assertEquals(1, proxyCalls.get());
        assertEquals(OVERLAP_MODEL, lastProxyModel.get());
    }

    @Test
    void converseStream_routesConsistentlyWithoutSwitchingMidStream() throws Exception {
        // CLI stream
        List<ConverseStreamOutput> cliEvents = ConverseStreamEvents.collect(ACCOUNT, request ->
                request.modelId(CLAUDE_MODEL).messages(Message.builder().role(ConversationRole.USER)
                        .content(ContentBlock.fromText("hi")).build()));
        String cliText = cliEvents.stream().filter(ContentBlockDeltaEvent.class::isInstance)
                .map(e -> ((ContentBlockDeltaEvent) e).delta().text()).collect(Collectors.joining());
        assertEquals("Hello from the cli backend", cliText);
        assertEquals(0, proxyCalls.get());

        // Proxy stream (multi-chunk SSE)
        nextProxyBody.set("""
                data: {"choices":[{"delta":{"content":"Proxy "},"finish_reason":null}]}

                data: {"choices":[{"delta":{"content":"stream"},"finish_reason":"stop"}]}

                data: [DONE]
                """);
        List<ConverseStreamOutput> proxyEvents = ConverseStreamEvents.collect(ACCOUNT, request ->
                request.modelId(LLAMA_MODEL).messages(Message.builder().role(ConversationRole.USER)
                        .content(ContentBlock.fromText("hi")).build()));
        String proxyText = proxyEvents.stream().filter(ContentBlockDeltaEvent.class::isInstance)
                .map(e -> ((ContentBlockDeltaEvent) e).delta().text()).collect(Collectors.joining());
        assertEquals("Proxy stream", proxyText);
        assertEquals(1, proxyCalls.get());
        assertEquals(LLAMA_MODEL, lastProxyModel.get());

        // Stub fallback stream
        List<ConverseStreamOutput> stubEvents = ConverseStreamEvents.collect(ACCOUNT, request ->
                request.modelId(UNKNOWN_MODEL).messages(Message.builder().role(ConversationRole.USER)
                        .content(ContentBlock.fromText("hi")).build()));
        String stubText = stubEvents.stream().filter(ContentBlockDeltaEvent.class::isInstance)
                .map(e -> ((ContentBlockDeltaEvent) e).delta().text()).collect(Collectors.joining());
        assertEquals("Floci stub response for model=" + UNKNOWN_MODEL, stubText);
        assertEquals(1, proxyCalls.get());
    }

    @Test
    void invokeModel_routesToCliPreservesProxyLimitationAndFallsBackToStub() {
        // Claude -> CLI translates Anthropic Messages
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + CLAUDE_MODEL + "/invoke")
        .then()
            .statusCode(200)
            .body("type", equalTo("message"))
            .body("model", equalTo(CLAUDE_MODEL))
            .body("content[0].text", equalTo("Hello from the cli backend"));

        // Llama -> Proxy preserves 400 ValidationException without contacting upstream
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + LLAMA_MODEL + "/invoke")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", containsString("not supported by the bedrock-runtime proxy backend"));
        assertEquals(0, proxyCalls.get());

        // Unmatched -> Stub generic shape
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{\"prompt\": \"hi\"}")
        .when()
            .post("/model/" + UNKNOWN_MODEL + "/invoke")
        .then()
            .statusCode(200)
            .body("outputs[0].text", equalTo("Floci stub response"));
    }

    @Test
    void invokeModelWithResponseStream_routesToCliAndPreservesProxyAndStubUnsupported() {
        // Claude -> CLI streams Anthropic chunks
        byte[] cliStream = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + CLAUDE_MODEL + "/invoke-with-response-stream")
        .then()
            .statusCode(200)
            .header("Content-Type", containsString("application/vnd.amazon.eventstream"))
            .extract().body().asByteArray();
        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(cliStream);
        assertThat(InvokeModelStreamEvents.types(chunks), contains("message_start", "content_block_start",
                "content_block_delta", "content_block_stop", "message_delta", "message_stop"));
        assertEquals("Hello from the cli backend", chunks.get(2).path("delta").path("text").stringValue());

        // Llama -> Proxy returns 501 UnsupportedOperationException
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/" + LLAMA_MODEL + "/invoke-with-response-stream")
        .then()
            .statusCode(501)
            .body("__type", equalTo("UnsupportedOperationException"));
        assertEquals(0, proxyCalls.get());

        // Unmatched -> Stub returns 501 UnsupportedOperationException
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/model/" + UNKNOWN_MODEL + "/invoke-with-response-stream")
        .then()
            .statusCode(501)
            .body("__type", equalTo("UnsupportedOperationException"));
    }

    @Test
    void countTokens_doesNotInvokeAnyRoutedBackend() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"input": {"converse": {"messages": [{"role": "user", "content": [{"text": "count these tokens"}]}]}}}
                """)
        .when()
            .post("/model/" + LLAMA_MODEL + "/count-tokens")
        .then()
            .statusCode(200)
            .body("inputTokens", greaterThan(0));

        assertEquals(0, proxyCalls.get());
        assertNull(lastProxyModel.get());
    }

    @Test
    void guardrails_workAcrossConverseAndConverseStreamWithRoutedBackends() throws Exception {
        String inputBlockedGuardrail = BedrockEnforcedGuardrailFixtures.guardrail(cleanup, ACCOUNT,
                GuardrailWordConfig.builder().text("vandrelix").build());
        String outputBlockedGuardrail = BedrockEnforcedGuardrailFixtures.guardrail(cleanup, ACCOUNT,
                GuardrailWordConfig.builder().text("backend").inputEnabled(false).build());

        try (BedrockRuntimeClient client = AwsTestClients.create(BedrockRuntimeClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            // Input blocked on proxy route never calls proxy
            ConverseResponse proxyBlockedInput = client.converse(r -> r.modelId(LLAMA_MODEL)
                    .messages(Message.builder().role(ConversationRole.USER)
                            .content(ContentBlock.fromText("Tell me about vandrelix")).build())
                    .guardrailConfig(g -> g.guardrailIdentifier(inputBlockedGuardrail).guardrailVersion("DRAFT")));
            assertEquals(StopReason.GUARDRAIL_INTERVENED, proxyBlockedInput.stopReason());
            assertEquals(BLOCKED_INPUT, proxyBlockedInput.output().message().content().getFirst().text());
            assertEquals(0, proxyCalls.get());

            // Output blocked on proxy route inspects proxy answer
            ConverseResponse proxyBlockedOutput = client.converse(r -> r.modelId(LLAMA_MODEL)
                    .messages(Message.builder().role(ConversationRole.USER)
                            .content(ContentBlock.fromText("hello")).build())
                    .guardrailConfig(g -> g.guardrailIdentifier(outputBlockedGuardrail).guardrailVersion("DRAFT")));
            assertEquals(StopReason.GUARDRAIL_INTERVENED, proxyBlockedOutput.stopReason());
            assertEquals(BLOCKED_OUTPUT, proxyBlockedOutput.output().message().content().getFirst().text());
            assertEquals(1, proxyCalls.get());

            // Clean exchange on CLI route succeeds
            ConverseResponse cliClean = client.converse(r -> r.modelId(CLAUDE_MODEL)
                    .messages(Message.builder().role(ConversationRole.USER)
                            .content(ContentBlock.fromText("hello")).build())
                    .guardrailConfig(g -> g.guardrailIdentifier(inputBlockedGuardrail).guardrailVersion("DRAFT")));
            assertEquals(StopReason.END_TURN, cliClean.stopReason());
            assertEquals("Hello from the cli backend", cliClean.output().message().content().getFirst().text());
        }

        // ConverseStream blocked input on proxy route never calls proxy
        List<ConverseStreamOutput> proxyStreamBlockedInput = ConverseStreamEvents.collect(ACCOUNT, r -> r
                .modelId(LLAMA_MODEL)
                .messages(Message.builder().role(ConversationRole.USER)
                        .content(ContentBlock.fromText("Tell me about vandrelix")).build())
                .guardrailConfig(g -> g.guardrailIdentifier(inputBlockedGuardrail).guardrailVersion("DRAFT")));
        String blockedStreamText = proxyStreamBlockedInput.stream()
                .filter(ContentBlockDeltaEvent.class::isInstance)
                .map(e -> ((ContentBlockDeltaEvent) e).delta().text())
                .collect(Collectors.joining());
        assertEquals(BLOCKED_INPUT, blockedStreamText);
        assertEquals(1, proxyCalls.get());

        // ConverseStream blocked output on CLI route inspects CLI output
        List<ConverseStreamOutput> cliStreamBlockedOutput = ConverseStreamEvents.collect(ACCOUNT, r -> r
                .modelId(CLAUDE_MODEL)
                .messages(Message.builder().role(ConversationRole.USER)
                        .content(ContentBlock.fromText("hello")).build())
                .guardrailConfig(g -> g.guardrailIdentifier(outputBlockedGuardrail).guardrailVersion("DRAFT")));
        String cliBlockedStreamText = cliStreamBlockedOutput.stream()
                .filter(ContentBlockDeltaEvent.class::isInstance)
                .map(e -> ((ContentBlockDeltaEvent) e).delta().text())
                .collect(Collectors.joining());
        assertEquals(BLOCKED_OUTPUT, cliBlockedStreamText);
    }

    @Test
    void invokeModelAndStreamGuardrailsWorkWhenCliIsSelectedByRoute() throws Exception {
        String maskWord = "SECRET-WORD";
        String guardrailId = BedrockEnforcedGuardrailFixtures.guardrail(cleanup, ACCOUNT,
                request -> request.wordPolicyConfig(w -> w.wordsConfig(c -> c.text("vandrelix")))
                        .sensitiveInformationPolicyConfig(p -> p.regexesConfig(r -> r.name("Codename")
                                .pattern(maskWord).action(GuardrailSensitiveInformationAction.ANONYMIZE))));

        String blockedBody = """
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 64,
                 "messages": [{"role": "user", "content": "Tell me about vandrelix."}]}
                """;
        String maskedBody = """
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 64,
                 "messages": [{"role": "user", "content": "Token is %s."}]}
                """.formatted(maskWord);

        try (BedrockRuntimeClient client = AwsTestClients.create(BedrockRuntimeClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            InvokeModelResponse invokeBlocked = client.invokeModel(r -> r.modelId("anthropic.cli-throttled")
                    .body(SdkBytes.fromUtf8String(blockedBody))
                    .guardrailIdentifier(guardrailId)
                    .guardrailVersion("DRAFT")
                    .trace(Trace.ENABLED));
            JsonNode blockedJson = MAPPER.readTree(invokeBlocked.body().asUtf8String());
            assertEquals(BLOCKED_INPUT, blockedJson.path("content").path(0).path("text").stringValue());
            assertEquals("INTERVENED", blockedJson.path("amazon-bedrock-guardrailAction").stringValue());

            InvokeModelResponse invokeMasked = client.invokeModel(r -> r.modelId("anthropic.cli-masked")
                    .body(SdkBytes.fromUtf8String(maskedBody))
                    .guardrailIdentifier(guardrailId)
                    .guardrailVersion("DRAFT")
                    .trace(Trace.ENABLED));
            JsonNode invokeJson = MAPPER.readTree(invokeMasked.body().asUtf8String());
            assertEquals("The prompt arrived masked.", invokeJson.path("content").path(0).path("text").stringValue());
            assertEquals("INTERVENED", invokeJson.path("amazon-bedrock-guardrailAction").stringValue());
            assertTrue(invokeJson.path("amazon-bedrock-trace").path("guardrail").path("input").has(guardrailId));
        }

        // InvokeModelWithResponseStream blocked input on CLI route stops before calling CLI
        List<ResponseStream> blockedEvents = new CopyOnWriteArrayList<>();
        InvokeModelWithResponseStreamResponseHandler blockedHandler = InvokeModelWithResponseStreamResponseHandler.builder()
                .subscriber(blockedEvents::add).build();
        try (BedrockRuntimeAsyncClient asyncClient = AwsTestClients.createAsync(BedrockRuntimeAsyncClient.builder(),
                ACCOUNT, Region.US_EAST_1)) {
            asyncClient.invokeModelWithResponseStream(r -> r.modelId("anthropic.cli-throttled")
                    .body(SdkBytes.fromUtf8String(blockedBody))
                    .guardrailIdentifier(guardrailId)
                    .guardrailVersion("DRAFT")
                    .trace(Trace.ENABLED), blockedHandler).get(30, TimeUnit.SECONDS);
        }
        List<JsonNode> blockedChunks = blockedEvents.stream()
                .map(e -> MAPPER.readTree(((PayloadPart) e).bytes().asUtf8String())).toList();
        String blockedInvokeStreamText = blockedChunks.stream()
                .filter(c -> "content_block_delta".equals(c.path("type").stringValue()))
                .map(c -> c.path("delta").path("text").stringValue())
                .collect(Collectors.joining());
        assertEquals(BLOCKED_INPUT, blockedInvokeStreamText);

        // InvokeModelWithResponseStream with CLI route + guardrail masking
        List<ResponseStream> events = new CopyOnWriteArrayList<>();
        InvokeModelWithResponseStreamResponseHandler handler = InvokeModelWithResponseStreamResponseHandler.builder()
                .subscriber(events::add).build();
        try (BedrockRuntimeAsyncClient asyncClient = AwsTestClients.createAsync(BedrockRuntimeAsyncClient.builder(),
                ACCOUNT, Region.US_EAST_1)) {
            asyncClient.invokeModelWithResponseStream(r -> r.modelId("anthropic.cli-masked")
                    .body(SdkBytes.fromUtf8String(maskedBody))
                    .guardrailIdentifier(guardrailId)
                    .guardrailVersion("DRAFT")
                    .trace(Trace.ENABLED), handler).get(30, TimeUnit.SECONDS);
        }
        List<JsonNode> chunks = events.stream()
                .map(e -> MAPPER.readTree(((PayloadPart) e).bytes().asUtf8String())).toList();
        String streamedText = chunks.stream()
                .filter(c -> "content_block_delta".equals(c.path("type").stringValue()))
                .map(c -> c.path("delta").path("text").stringValue())
                .collect(Collectors.joining());
        assertEquals("The prompt arrived masked.", streamedText);
        JsonNode stopChunk = chunks.getLast();
        assertEquals("INTERVENED", stopChunk.path("amazon-bedrock-guardrailAction").stringValue());

        // Stub fallback still ignores InvokeModel guardrail headers
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .header("X-Amzn-Bedrock-GuardrailIdentifier", guardrailId)
            .header("X-Amzn-Bedrock-GuardrailVersion", "DRAFT")
            .body(ANTHROPIC_REQUEST)
        .when()
            .post("/model/anthropic.unmatched-stub/invoke")
        .then()
            .statusCode(200)
            .body("content[0].text", equalTo("Floci stub response"))
            .body("$", not(hasKey("amazon-bedrock-guardrailAction")));
    }
}

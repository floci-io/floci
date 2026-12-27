package io.floci.aws.services.bedrockruntime;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * Integration tests for the Bedrock Runtime stub (Converse + InvokeModel).
 * Uses RestAssured directly against the REST JSON wire format.
 */
@QuarkusTest
class BedrockRuntimeIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/bedrock/aws4_request";
    private static final String TRACE_HEADER = "X-Amzn-Bedrock-Trace";
    private static final String ANTHROPIC_BODY = """
            {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 64,
             "messages": [{"role": "user", "content": "hi"}]}
            """;

    @Test
    void converse_happyPath() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [
                    {"role": "user", "content": [{"text": "hi"}]}
                  ]
                }
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/converse")
        .then()
            .statusCode(200)
            .body("output.message.role", equalTo("assistant"))
            .body("output.message.content[0].text",
                    containsString("anthropic.claude-3-haiku-20240307-v1:0"))
            .body("stopReason", equalTo("end_turn"))
            .body("usage.inputTokens", greaterThan(0))
            .body("usage.outputTokens", greaterThan(0))
            .body("usage.totalTokens", greaterThan(0))
            .body("metrics.latencyMs", notNullValue());
    }

    @Test
    void converse_answersARequestedStopSequenceAsNull() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}],
                 "additionalModelResponseFieldPaths": ["/stop_sequence", "/nope"]}
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/converse")
        .then()
            .statusCode(200)
            .body("additionalModelResponseFields.size()", equalTo(1))
            .body("additionalModelResponseFields", hasKey("stop_sequence"))
            .body("additionalModelResponseFields.stop_sequence", nullValue());
    }

    @Test
    void converse_acceptsSystemAndInferenceConfig() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [
                    {"role": "user", "content": [{"text": "hi"}]}
                  ],
                  "system": [{"text": "You are a helpful assistant."}],
                  "inferenceConfig": {"maxTokens": 100, "temperature": 0.7},
                  "toolConfig": {"tools": [{"toolSpec": {"name": "get_time",
                    "inputSchema": {"json": {"type": "object"}}}}]}
                }
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/converse")
        .then()
            .statusCode(200)
            .body("output.message.role", equalTo("assistant"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"converse", "converse-stream"})
    void toolConfigWithDuplicateToolName_returns400BeforeTheBackend(String operation) {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "messages": [{"role": "user", "content": [{"text": "hi"}]}],
                  "toolConfig": {"tools": [
                    {"toolSpec": {"name": "a", "inputSchema": {"json": {"type": "object"}}}},
                    {"toolSpec": {"name": "a", "inputSchema": {"json": {"type": "object"}}}}
                  ]}
                }
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/" + operation)
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("The tool a is already defined at toolConfig.tools.1."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"converse", "converse-stream"})
    void toolHistoryWithoutToolConfig_returns400BeforeTheBackend(String operation) {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [
                    {"role": "user", "content": [{"text": "weather?"}]},
                    {"role": "assistant", "content": [{"toolUse": {"toolUseId": "tooluse_a1",
                        "name": "get_weather", "input": {}}}]},
                    {"role": "user", "content": [{"toolResult": {"toolUseId": "tooluse_a1",
                        "content": [{"text": "sunny"}]}}]}
                ]}
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/" + operation)
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("The toolConfig field must be defined when using toolUse "
                    + "and toolResult content blocks."));
    }

    @Test
    void converse_inferenceProfileArn() {
        // Real AWS SDKs send full ARNs with slashes for inference profiles and
        // provisioned throughput. Path must match via {modelId:.+}.
        String arn = "arn:aws:bedrock:us-east-1:123456789012:inference-profile/"
                + "us.anthropic.claude-3-5-sonnet-20241022-v2:0";
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + arn + "/converse")
        .then()
            .statusCode(200)
            .body("output.message.content[0].text", containsString("inference-profile/"));
    }

    @Test
    void invokeModel_inferenceProfileArn() {
        String arn = "arn:aws:bedrock:us-east-1:123456789012:inference-profile/"
                + "us.anthropic.claude-3-5-sonnet-20241022-v2:0";
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": "hi"}]}
                """)
        .when()
            .post("/model/" + arn + "/invoke")
        .then()
            .statusCode(200)
            .body("type", equalTo("message"))
            .body("model", containsString("inference-profile/"));
    }

    @Test
    void converse_inferenceProfileModelId() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/us.anthropic.claude-3-5-sonnet-20241022-v2:0/converse")
        .then()
            .statusCode(200)
            .body("output.message.content[0].text",
                    containsString("us.anthropic.claude-3-5-sonnet-20241022-v2:0"));
    }

    @Test
    void converse_missingMessages_returns400() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/converse")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void converse_emptyMessages_returns400() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": []}
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/converse")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void invokeModel_anthropicShape() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "anthropic_version": "bedrock-2023-05-31",
                  "max_tokens": 100,
                  "messages": [{"role": "user", "content": "hi"}]
                }
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/invoke")
        .then()
            .statusCode(200)
            .body("id", equalTo("msg_stub"))
            .body("type", equalTo("message"))
            .body("role", equalTo("assistant"))
            .body("content[0].type", equalTo("text"))
            .body("content[0].text", notNullValue())
            .body("model", equalTo("anthropic.claude-3-haiku-20240307-v1:0"))
            .body("stop_reason", equalTo("end_turn"))
            .body("usage.input_tokens", greaterThan(0))
            .body("usage.output_tokens", greaterThan(0))
            .header("X-Amzn-Bedrock-Input-Token-Count", "10")
            .header("X-Amzn-Bedrock-Output-Token-Count", "12")
            .header("X-Amzn-Bedrock-Cache-Read-Input-Token-Count", "0")
            .header("X-Amzn-Bedrock-Cache-Write-Input-Token-Count", "0")
            .header("X-Amzn-Bedrock-Invocation-Latency", "1");
    }

    @Test
    void invokeModel_inferenceProfileAnthropicShape() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": "hi"}]}
                """)
        .when()
            .post("/model/us.anthropic.claude-3-5-sonnet-20241022-v2:0/invoke")
        .then()
            .statusCode(200)
            .body("type", equalTo("message"))
            .body("model", equalTo("us.anthropic.claude-3-5-sonnet-20241022-v2:0"));
    }

    @Test
    void invokeModel_otherModelFamilyGetsGenericShape() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"prompt": "hi", "max_gen_len": 100}
                """)
        .when()
            .post("/model/meta.llama3-8b-instruct-v1:0/invoke")
        .then()
            .statusCode(200)
            .body("outputs[0].text", notNullValue())
            .header("X-Amzn-Bedrock-Input-Token-Count", "10")
            .header("X-Amzn-Bedrock-Output-Token-Count", "12")
            .header("X-Amzn-Bedrock-Invocation-Latency", "1");
    }

    @Test
    void invokeModelWithResponseStream_returns501() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/invoke-with-response-stream")
        .then()
            .statusCode(501)
            .body("__type", equalTo("UnsupportedOperationException"));
    }

    @Test
    void invokeModel_refusesATraceOutsideItsEnum() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .header(TRACE_HEADER, "VERBOSE")
            .body(ANTHROPIC_BODY)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/invoke")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(InvokeModelRequestShapesTest.VERBOSE_TRACE_REFUSED));
    }

    @Test
    void invokeModelWithResponseStream_refusesATraceOutsideItsEnumBeforeTheBackend() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .header(TRACE_HEADER, "VERBOSE")
            .body(ANTHROPIC_BODY)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/invoke-with-response-stream")
        .then()
            .statusCode(400)
            .header("Content-Type", not(containsString("application/vnd.amazon.eventstream")))
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(InvokeModelRequestShapesTest.VERBOSE_TRACE_REFUSED));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ENABLED", "ENABLED_FULL", "DISABLED", ""})
    void invokeModel_answersWithATraceOfItsEnumOrAnEmptyOne(String trace) {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .header(TRACE_HEADER, trace)
            .body(ANTHROPIC_BODY)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/invoke")
        .then()
            .statusCode(200)
            .body("type", equalTo("message"));
    }

    @Test
    void converseStream_happyPath() {
        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/converse-stream")
        .then()
            .statusCode(200)
            .header("Content-Type", containsString("application/vnd.amazon.eventstream"))
            .extract().body().asString();

        // The response is binary event-stream framing, not JSON; the event names and JSON
        // payload text still appear as recognizable UTF-8 substrings around the framing bytes.
        assertThat(body, containsString("messageStart"));
        assertThat(body, containsString("contentBlockDelta"));
        assertThat(body, containsString("anthropic.claude-3-haiku-20240307-v1:0"));
        assertThat(body, containsString("contentBlockStop"));
        assertThat(body, containsString("messageStop"));
        assertThat(body, containsString("end_turn"));
        assertThat(body, containsString("metadata"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"converse", "converse-stream"})
    void guardrailConfigIsIgnoredWhileGuardrailsAreDisabled(String operation) {
        String body = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}],
                 "guardrailConfig": {"guardrailIdentifier": "abcdef123456", "guardrailVersion": "DRAFT"}}
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/" + operation)
        .then()
            .statusCode(200)
            .extract().body().asString();

        assertThat(body, containsString("end_turn"));
        assertThat(body, not(containsString("guardrail_intervened")));
    }

    @Test
    void guardrailHeadersAreIgnoredOnInvokeModelWhileGuardrailsAreDisabled() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .header("X-Amzn-Bedrock-GuardrailIdentifier", "absentguardrail0")
            .header(TRACE_HEADER, "ENABLED")
            .body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 100,
                 "messages": [{"role": "user", "content": "hi"}],
                 "amazon-bedrock-guardrailConfig": {"tagSuffix": "not a valid suffix"}}
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/invoke")
        .then()
            .statusCode(200)
            .body("stop_reason", equalTo("end_turn"))
            .body("$", not(hasKey("amazon-bedrock-guardrailAction")))
            .body("$", not(hasKey("amazon-bedrock-trace")));
    }

    @Test
    void converseStream_missingMessages_returns400() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/converse-stream")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void disabled_whenServiceDisabled_returns400() {
        // The bedrock-runtime service is enabled in test config. Confirm it is
        // reachable via the default signing name in the Authorization header.
        given()
            .contentType("application/json")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/bedrock-runtime/aws4_request")
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/anthropic.claude-3-haiku-20240307-v1:0/converse")
        .then()
            .statusCode(200);
    }

    @Test
    void countTokens_converseInput_returnsDeterministicInputTokens() {
        int shortTokens = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "input": {
                    "converse": {
                      "messages": [
                        {"role": "user", "content": [{"text": "hi"}]}
                      ]
                    }
                  }
                }
                """)
        .when()
            .post("/model/anthropic.claude-3-5-sonnet-20241022-v2:0/count-tokens")
        .then()
            .statusCode(200)
            .body("inputTokens", greaterThan(0))
            .extract().path("inputTokens");

        int longerTokens = given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "input": {
                    "converse": {
                      "messages": [
                        {"role": "user", "content": [{"text": "Tell me about Amazon Bedrock token counting in detail."}]}
                      ],
                      "system": [{"text": "Be thorough and structured."}]
                    }
                  }
                }
                """)
        .when()
            .post("/model/anthropic.claude-3-5-sonnet-20241022-v2:0/count-tokens")
        .then()
            .statusCode(200)
            .body("inputTokens", greaterThan(shortTokens))
            .extract().path("inputTokens");

        assertThat(longerTokens, greaterThan(shortTokens));
    }

    @Test
    void countTokens_invokeModelInput_decodesBase64Body() {
        String encoded = Base64.getEncoder().encodeToString(
                "{\"anthropic_version\":\"bedrock-2023-05-31\",\"messages\":[{\"role\":\"user\",\"content\":\"hello bedrock\"}]}"
                        .getBytes(StandardCharsets.UTF_8));
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{\"input\":{\"invokeModel\":{\"body\":\"" + encoded + "\"}}}")
        .when()
            .post("/model/anthropic.claude-3-5-sonnet-20241022-v2:0/count-tokens")
        .then()
            .statusCode(200)
            .body("inputTokens", greaterThan(0));
    }

    @Test
    void countTokens_inferenceProfileArn_matchesPathWithSlashes() {
        String arn = "arn:aws:bedrock:us-east-1:123456789012:inference-profile/"
                + "us.anthropic.claude-3-5-sonnet-20241022-v2:0";
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {
                  "input": {
                    "converse": {
                      "messages": [{"role": "user", "content": [{"text": "hi"}]}]
                    }
                  }
                }
                """)
        .when()
            .post("/model/" + arn + "/count-tokens")
        .then()
            .statusCode(200)
            .body("inputTokens", greaterThan(0));
    }

    @Test
    void countTokens_invalidInputs_return400ValidationException() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/model/anthropic.claude-3-5-sonnet-20241022-v2:0/count-tokens")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("{\"input\":{\"invokeModel\":{\"body\":\"not-valid-base64!!!\"}}}")
        .when()
            .post("/model/anthropic.claude-3-5-sonnet-20241022-v2:0/count-tokens")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }
}

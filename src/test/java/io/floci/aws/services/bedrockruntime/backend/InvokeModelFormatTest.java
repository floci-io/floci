package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * How the cli backend reads an InvokeModel body and picks its format from the model.
 */
class InvokeModelFormatTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String PROFILE_PREFIX = "arn:aws:bedrock:us-east-1:123456789012:application-inference-profile/";

    /** The profile model ids of a model ID that is not an application inference profile ARN. */
    private static final List<String> NOT_A_PROFILE = null;

    @ParameterizedTest
    @ValueSource(strings = {
        "anthropic.claude-3-haiku-20240307-v1:0",
        "us.anthropic.claude-sonnet-4-5-20250929-v1:0",
        "global.anthropic.claude-sonnet-4-5-20250929-v1:0",
        "arn:aws:bedrock:us-east-1::foundation-model/anthropic.claude-3-haiku-20240307-v1:0",
        "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.anthropic.claude-3-5-sonnet-20241022-v2:0",
    })
    void select_picksAnthropicMessagesForAnthropicModels(String modelId) {
        assertEquals(InvokeModelFormat.ANTHROPIC_MESSAGES, InvokeModelFormat.select(modelId, NOT_A_PROFILE));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "openai.gpt-oss-20b-1:0",
        "us.openai.gpt-oss-120b-1:0",
        "arn:aws:bedrock:us-west-2::foundation-model/openai.gpt-oss-120b-1:0",
    })
    void select_picksOpenAiChatCompletionsForOpenAiModels(String modelId) {
        assertEquals(InvokeModelFormat.OPENAI_CHAT_COMPLETIONS, InvokeModelFormat.select(modelId, NOT_A_PROFILE));
    }

    @Test
    void select_picksAnthropicMessagesForAProfileThatCopiesAClaudeModel() {
        assertEquals(InvokeModelFormat.ANTHROPIC_MESSAGES,
                InvokeModelFormat.select(PROFILE_PREFIX + "claude",
                        List.of("anthropic.claude-sonnet-4-5-20250929-v1:0")));
    }

    @Test
    void select_picksOpenAiChatCompletionsForAProfileThatCopiesAnOpenAiModel() {
        assertEquals(InvokeModelFormat.OPENAI_CHAT_COMPLETIONS,
                InvokeModelFormat.select(PROFILE_PREFIX + "gptoss", List.of("openai.gpt-oss-120b-1:0")));
    }

    @Test
    void select_rejectsAProfileThatCopiesAModelOfAnotherFamily() {
        AwsException error = assertThrows(AwsException.class,
                () -> InvokeModelFormat.select(PROFILE_PREFIX + "nova", List.of("amazon.nova-micro-v1:0")));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(unsupported(PROFILE_PREFIX + "nova"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"meta.llama3-8b-instruct-v1:0", "my-local-model",
        "arn:aws:bedrock:us-east-1:123456789012:custom-model/anthropic.claude-v2/a1b2c3d4e5f6"})
    void select_rejectsOtherModels(String modelId) {
        AwsException error = assertThrows(AwsException.class, () -> InvokeModelFormat.select(modelId, NOT_A_PROFILE));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(unsupported(modelId), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not json", "[1, 2]", "\"text\"", "{} {}", "{\"messages\": []} garbage"})
    void readBody_rejectsABodyThatIsNotAJsonObject(String body) {
        AwsException error = assertThrows(AwsException.class,
                () -> InvokeModelFormat.readBody(MAPPER, body.getBytes(StandardCharsets.UTF_8)));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("The InvokeModel body must be a JSON object.", error.getMessage());
    }

    private static String unsupported(String modelId) {
        return "The bedrock-runtime cli backend answers InvokeModel only for Anthropic Claude models, with an "
                + "Anthropic Claude Messages body, and OpenAI models, with an OpenAI Chat Completions body; model "
                + modelId + " is neither.";
    }
}

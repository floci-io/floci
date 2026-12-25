package io.floci.aws.services.bedrockruntime;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.bedrock.model.Guardrail;
import io.floci.aws.services.bedrockruntime.backend.CliBackend;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GuardrailSemanticChecksTest {

    private final CliBackend cli = mock(CliBackend.class);

    private GuardrailSemanticChecks checks(String mode, String modelId) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().bedrockRuntime().guardrails().semanticChecks()).thenReturn(mode);
        when(config.services().bedrockRuntime().guardrails().semanticChecksModelId())
                .thenReturn(Optional.ofNullable(modelId));
        return new GuardrailSemanticChecks(config, cli);
    }

    private static Guardrail topicGuardrail() {
        Guardrail guardrail = new Guardrail();
        ObjectNode topic = JsonNodeFactory.instance.objectNode().put("name", "Cooking").put("definition", "Food.");
        topic.putArray("examples").add("Roast a chicken.");
        guardrail.setTopicPolicy(JsonNodeFactory.instance.objectNode().set("topics",
                JsonNodeFactory.instance.arrayNode().add(topic)));
        return guardrail;
    }

    private static ApplyGuardrailService.Content oneText() {
        return new ApplyGuardrailService.Content(List.of("How do I roast a chicken?"), List.of(), List.of(), 25);
    }

    @Test
    void noneIsOffAndNeverReachesTheCommand() {
        GuardrailSemanticChecks checks = checks("none", "judge");

        assertFalse(checks.enabled());
        assertEquals(Optional.empty(), checks.assess(topicGuardrail(), "INPUT", oneText()));
        verifyNoInteractions(cli);
    }

    @Test
    void cliAsksTheCommandOnceForAGuardrailWithATopic() {
        GuardrailSemanticChecks checks = checks("cli", "judge");
        when(cli.converse(eq("judge"), any())).thenReturn(answer("{\"topics\":[{\"name\":\"Cooking\","
                + "\"detected\":true}]}"));

        assertTrue(checks.assess(topicGuardrail(), "INPUT", oneText()).orElseThrow().blocked());
        verify(cli, times(1)).converse(eq("judge"), any());
    }

    private static ObjectNode answer(String text) {
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.putObject("output").putObject("message").putArray("content").addObject().put("text", text);
        response.put("stopReason", "end_turn");
        return response;
    }

    @Test
    void aFailureOfTheCommandNeverCarriesTheCommandsMessage() {
        GuardrailSemanticChecks checks = new GuardrailSemanticChecks("judge", (model, request) -> {
            throw new AwsException("ModelErrorException", "exit 2. The end of its stderr is in the stderr field.", 424);
        });

        AwsException error = assertThrows(AwsException.class,
                () -> checks.classify(JsonNodeFactory.instance.objectNode()));

        assertEquals("InternalServerException", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        assertEquals("The semantic guardrail check failed: the command answered ModelErrorException.",
                error.getMessage());
    }

    @Test
    void anUnexpectedExceptionOfTheCommandIsAnInternalServerError() {
        GuardrailSemanticChecks checks = new GuardrailSemanticChecks("judge", (model, request) -> {
            throw new IllegalStateException("secret detail");
        });

        AwsException error = assertThrows(AwsException.class,
                () -> checks.classify(JsonNodeFactory.instance.objectNode()));

        assertEquals("InternalServerException", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        assertEquals("The semantic guardrail check failed: the command failed.", error.getMessage());
    }

    @Test
    void cliIsOn() {
        assertTrue(checks("cli", "judge").enabled());
    }

    @Test
    void classifyAsksTheConfiguredModelThroughTheCommand() {
        List<String> models = new ArrayList<>();
        ObjectNode answer = JsonNodeFactory.instance.objectNode();
        BiFunction<String, ObjectNode, ObjectNode> converse = (model, request) -> {
            models.add(model);
            return answer;
        };
        GuardrailSemanticChecks checks = new GuardrailSemanticChecks("judge", converse);

        assertSame(answer, checks.classify(JsonNodeFactory.instance.objectNode()));
        assertEquals(List.of("judge"), models);
    }

    @Test
    void offNeverCallsTheCommandEvenWhenAsked() {
        List<String> models = new ArrayList<>();
        GuardrailSemanticChecks off = new GuardrailSemanticChecks(null, (model, request) -> {
            models.add(model);
            return request;
        });

        assertFalse(off.enabled());
        assertThrows(IllegalStateException.class, () -> off.classify(JsonNodeFactory.instance.objectNode()));
        assertEquals(List.of(), models);
    }
}

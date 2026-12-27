package io.floci.aws.services.bedrockruntime;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrockruntime.backend.CliBackend;
import io.floci.aws.services.bedrockruntime.backend.ProxyBackend;
import io.floci.aws.services.bedrockruntime.backend.StubBackend;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.GUARDRAIL_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which InvokeModel calls {@link BedrockRuntimeService} applies a guardrail to, before the cli backend runs them. */
class BedrockRuntimeServiceTest {

    private static final String MODEL = "anthropic.cli-text";
    private static final byte[] BODY = "{}".getBytes(StandardCharsets.UTF_8);
    private static final InvokeModelGuard.Headers HEADERS = new InvokeModelGuard.Headers(GUARDRAIL_ID, "1", null);
    private static final Supplier<String> REGION = () -> "us-east-1";
    /** A region a test must not need: resolving it fails the test. */
    private static final Supplier<String> UNUSED_REGION = () -> {
        throw new AssertionError("the region was resolved for an unguarded request");
    };
    /** Thrown by the mocked translation, to show the guarded path reached it. */
    private static final AwsException TRANSLATED = new AwsException("ValidationException", "translated", 400);

    private final CliBackend cli = mock(CliBackend.class);

    private BedrockRuntimeService service(boolean guardrailsEnabled) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().bedrockRuntime().backend()).thenReturn("cli");
        when(config.services().bedrockRuntime().guardrails().enabled()).thenReturn(guardrailsEnabled);
        when(cli.readInvokeModelBody(BODY)).thenReturn(JacksonConfig.jsonMapper().createObjectNode());
        when(cli.translateInvokeModel(eq(MODEL), any(ObjectNode.class), anyBoolean())).thenThrow(TRANSLATED);
        return new BedrockRuntimeService(config, mock(StubBackend.class), mock(ProxyBackend.class), cli,
                mock(ApplyGuardrailService.class), JacksonConfig.jsonMapper());
    }

    @Test
    void guardrailHeadersAreIgnoredAndTheRegionNotResolvedWhileGuardrailsAreDisabled() {
        BedrockRuntimeService service = service(false);

        service.buildInvokeModelResponse(MODEL, BODY, HEADERS, UNUSED_REGION);
        service.buildInvokeModelWithResponseStreamResponse(MODEL, BODY, HEADERS, UNUSED_REGION);

        verify(cli).invokeModel(MODEL, BODY);
        verify(cli).invokeModelWithResponseStream(MODEL, BODY);
        verify(cli, never()).translateInvokeModel(anyString(), any(), anyBoolean());
    }

    @Test
    void aGuardrailIdentifierHeaderTranslatesTheBodyForTheGuardrailWhenGuardrailsAreEnabled() {
        BedrockRuntimeService service = service(true);

        assertSame(TRANSLATED, assertThrows(AwsException.class,
                () -> service.buildInvokeModelResponse(MODEL, BODY, HEADERS, REGION)));
        assertSame(TRANSLATED, assertThrows(AwsException.class,
                () -> service.buildInvokeModelWithResponseStreamResponse(MODEL, BODY, HEADERS, REGION)));

        verify(cli).translateInvokeModel(eq(MODEL), any(ObjectNode.class), eq(false));
        verify(cli).translateInvokeModel(eq(MODEL), any(ObjectNode.class), eq(true));
        verify(cli, never()).invokeModel(MODEL, BODY);
        verify(cli, never()).invokeModelWithResponseStream(MODEL, BODY);
    }

    @Test
    void aRefusedGuardrailStopsTheRequestBeforeTheBodyIsTranslated() {
        BedrockRuntimeService service = service(true);
        InvokeModelGuard.Headers misshapen = new InvokeModelGuard.Headers("absentguardrail0", "1", null);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.buildInvokeModelWithResponseStreamResponse(MODEL, BODY, misshapen, REGION));

        assertEquals("The provided guardrail identifier is invalid.", refused.getMessage());
        verify(cli, never()).translateInvokeModel(anyString(), any(), anyBoolean());
        verify(cli, never()).invokeModelWithResponseStream(MODEL, BODY);
    }

    @Test
    void anEmptyOrMissingIdentifierNamesNoGuardrail() {
        BedrockRuntimeService service = service(true);

        service.buildInvokeModelResponse(MODEL, BODY, new InvokeModelGuard.Headers("", "1", null), UNUSED_REGION);
        service.buildInvokeModelResponse(MODEL, BODY, new InvokeModelGuard.Headers(null, null, null), UNUSED_REGION);

        verify(cli, never()).translateInvokeModel(anyString(), any(), anyBoolean());
    }
}

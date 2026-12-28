package io.floci.aws.services.bedrockruntime;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsEventStreamDecoder;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrockruntime.backend.CliBackend;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelResult;
import io.floci.aws.services.bedrockruntime.backend.ProxyBackend;
import io.floci.aws.services.bedrockruntime.backend.StubBackend;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.GUARDRAIL_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Routing and guardrail behavior in {@link BedrockRuntimeService}. */
class BedrockRuntimeServiceTest {

    private static final String MODEL = "anthropic.cli-text";
    private static final byte[] BODY = "{}".getBytes(StandardCharsets.UTF_8);
    private static final InvokeModelGuard.Headers HEADERS = new InvokeModelGuard.Headers(GUARDRAIL_ID, "1", null);
    private static final InvokeModelGuard.Headers NO_HEADERS = new InvokeModelGuard.Headers(null, null, null);
    private static final Supplier<String> REGION = () -> "us-east-1";
    /** A region a test must not need: resolving it fails the test. */
    private static final Supplier<String> UNUSED_REGION = () -> {
        throw new AssertionError("the region was resolved for an unguarded request");
    };
    /** Thrown by the mocked translation, to show the guarded path reached it. */
    private static final AwsException TRANSLATED = new AwsException("ValidationException", "translated", 400);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final StubBackend stub = mock(StubBackend.class);
    private final ProxyBackend proxy = mock(ProxyBackend.class);
    private final CliBackend cli = mock(CliBackend.class);

    private BedrockRuntimeService service(boolean guardrailsEnabled) {
        return service("cli", null, guardrailsEnabled);
    }

    private BedrockRuntimeService service(String globalBackend,
            List<EmulatorConfig.BedrockBackendRouteConfig> routes, boolean guardrailsEnabled) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().bedrockRuntime().backend()).thenReturn(globalBackend);
        when(config.services().bedrockRuntime().backendRoutes()).thenReturn(routes);
        when(config.services().bedrockRuntime().guardrails().enabled()).thenReturn(guardrailsEnabled);
        when(cli.readInvokeModelBody(BODY)).thenReturn(MAPPER.createObjectNode());
        when(cli.translateInvokeModel(anyString(), any(ObjectNode.class), anyBoolean())).thenThrow(TRANSLATED);
        when(stub.converse(anyString(), any(ObjectNode.class))).thenAnswer(inv -> MAPPER.createObjectNode());
        when(proxy.converse(anyString(), any(ObjectNode.class))).thenAnswer(inv -> MAPPER.createObjectNode());
        when(cli.converse(anyString(), any(ObjectNode.class))).thenAnswer(inv -> MAPPER.createObjectNode());
        return new BedrockRuntimeService(config, stub, proxy, cli,
                mock(ApplyGuardrailService.class), MAPPER);
    }

    private static EmulatorConfig.BedrockBackendRouteConfig route(String prefix, String backend) {
        EmulatorConfig.BedrockBackendRouteConfig route = mock(EmulatorConfig.BedrockBackendRouteConfig.class);
        when(route.modelPrefix()).thenReturn(Optional.ofNullable(prefix));
        when(route.backend()).thenReturn(Optional.ofNullable(backend));
        return route;
    }

    private static ObjectNode converseRequest() {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("messages").addObject().put("role", "user")
                .putArray("content").addObject().put("text", "hi");
        return request;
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

    @Test
    void noRoutesOrEmptyRoutesUseGlobalBackend() {
        ObjectNode request = converseRequest();
        BedrockRuntimeService noRoutes = service("proxy", null, false);
        BedrockRuntimeService emptyRoutes = service("stub", List.of(), false);

        noRoutes.buildConverseResponse("anthropic.claude-sonnet-4-5", request, "us-east-1");
        emptyRoutes.buildConverseResponse("anthropic.claude-sonnet-4-5", request, "us-east-1");

        verify(proxy).converse("anthropic.claude-sonnet-4-5", request);
        verify(stub).converse("anthropic.claude-sonnet-4-5", request);
        verifyNoInteractions(cli);
    }

    @Test
    void modelPrefixRoutesSelectExpectedBackendsAndFallbackForUnknownModel() {
        List<EmulatorConfig.BedrockBackendRouteConfig> routes = List.of(
                route("anthropic.claude-", "cli"),
                route("meta.llama", "proxy"),
                route("openai.gpt-oss", "proxy"));
        BedrockRuntimeService service = service("stub", routes, false);
        ObjectNode request = converseRequest();

        service.buildConverseResponse("anthropic.claude-sonnet-4-5", request, "us-east-1");
        service.buildConverseResponse("anthropic.claude-opus-4-5", request, "us-east-1");
        service.buildConverseResponse("meta.llama3-3-70b-instruct-v1:0", request, "us-east-1");
        service.buildConverseResponse("openai.gpt-oss-120b-1:0", request, "us-east-1");
        service.buildConverseResponse("amazon.nova-pro-v1:0", request, "us-east-1");

        verify(cli).converse("anthropic.claude-sonnet-4-5", request);
        verify(cli).converse("anthropic.claude-opus-4-5", request);
        verify(proxy).converse("meta.llama3-3-70b-instruct-v1:0", request);
        verify(proxy).converse("openai.gpt-oss-120b-1:0", request);
        verify(stub).converse("amazon.nova-pro-v1:0", request);
    }

    @Test
    void overlappingPrefixesUseFirstMatchingRouteDeterministically() {
        List<EmulatorConfig.BedrockBackendRouteConfig> routes = List.of(
                route("anthropic.", "proxy"),
                route("anthropic.claude-", "cli"));
        BedrockRuntimeService service = service("stub", routes, false);
        ObjectNode request = converseRequest();

        service.buildConverseResponse("anthropic.claude-sonnet-4-5", request, "us-east-1");

        verify(proxy).converse("anthropic.claude-sonnet-4-5", request);
        verifyNoInteractions(cli, stub);
    }

    @Test
    void allInferenceOperationsRouteAndPassModelIdUnchangedWhileCountTokensSkipsBackends() {
        String profileId = "us.anthropic.claude-sonnet-4-5";
        String profileArn = "arn:aws:bedrock:us-east-1:123456789012:inference-profile/" + profileId;
        List<EmulatorConfig.BedrockBackendRouteConfig> routes = List.of(
                route("us.anthropic.", "CLI"),
                route("arn:aws:bedrock:", "Proxy"),
                route("meta.llama", "STUB"));
        BedrockRuntimeService service = service("stub", routes, false);
        ObjectNode request = converseRequest();
        Consumer<OutputStream> cliStream = out -> writeUtf8(out, "cli-stream");
        Consumer<OutputStream> proxyStream = out -> writeUtf8(out, "proxy-stream");
        InvokeModelResult invokeResult = new InvokeModelResult(BODY, new InvokeModelResult.Metrics(1, 1, 0, 0, 1));
        when(cli.converseStream(profileId, request)).thenReturn(cliStream);
        when(cli.invokeModel(profileId, BODY)).thenReturn(invokeResult);
        when(cli.invokeModelWithResponseStream(profileId, BODY)).thenReturn(cliStream);
        when(proxy.converseStream(profileArn, request)).thenReturn(proxyStream);
        when(proxy.invokeModel(profileArn, BODY)).thenReturn(invokeResult);
        when(proxy.invokeModelWithResponseStream(profileArn, BODY)).thenReturn(proxyStream);

        service.buildConverseResponse(profileId, request, "us-east-1");
        assertEquals("cli-stream", drainUtf8(service.buildConverseStreamResponse(profileId, request, "us-east-1")));
        assertSame(invokeResult, service.buildInvokeModelResponse(profileId, BODY, NO_HEADERS, UNUSED_REGION));
        assertSame(cliStream, service.buildInvokeModelWithResponseStreamResponse(profileId, BODY, NO_HEADERS, UNUSED_REGION));

        service.buildConverseResponse(profileArn, request, "us-east-1");
        assertEquals("proxy-stream", drainUtf8(service.buildConverseStreamResponse(profileArn, request, "us-east-1")));
        assertSame(invokeResult, service.buildInvokeModelResponse(profileArn, BODY, NO_HEADERS, UNUSED_REGION));
        assertSame(proxyStream, service.buildInvokeModelWithResponseStreamResponse(profileArn, BODY, NO_HEADERS, UNUSED_REGION));

        ObjectNode countReq = MAPPER.createObjectNode();
        countReq.putObject("input").set("converse", request);
        assertTrue(service.countTokens(profileId, countReq, MAPPER) > 0);

        verify(cli).converse(profileId, request);
        verify(cli).converseStream(profileId, request);
        verify(cli).invokeModel(profileId, BODY);
        verify(cli).invokeModelWithResponseStream(profileId, BODY);
        verify(proxy).converse(profileArn, request);
        verify(proxy).converseStream(profileArn, request);
        verify(proxy).invokeModel(profileArn, BODY);
        verify(proxy).invokeModelWithResponseStream(profileArn, BODY);
        verifyNoInteractions(stub);
    }

    @Test
    void injectedBackendInstancesAreReusedAcrossRequests() {
        List<EmulatorConfig.BedrockBackendRouteConfig> routes = List.of(
                route("anthropic.claude-", "cli"),
                route("meta.llama", "proxy"));
        BedrockRuntimeService service = service("stub", routes, false);
        ObjectNode request = converseRequest();

        service.buildConverseResponse("anthropic.claude-sonnet-4-5", request, "us-east-1");
        service.buildConverseResponse("anthropic.claude-haiku-4-5", request, "us-east-1");
        service.buildConverseResponse("meta.llama3-8b", request, "us-east-1");
        service.buildConverseResponse("meta.llama3-70b", request, "us-east-1");
        service.buildConverseResponse("amazon.titan", request, "us-east-1");

        verify(cli, times(2)).converse(anyString(), eq(request));
        verify(proxy, times(2)).converse(anyString(), eq(request));
        verify(stub, times(1)).converse(anyString(), eq(request));
    }

    @Test
    void invokeModelGuardrailsFollowSelectedBackendAcrossGlobalAndRouteOverrides() {
        // Global=cli, route overrides meta.llama to proxy -> proxy handles InvokeModel without CLI translation.
        BedrockRuntimeService globalCliToProxy = service("cli",
                List.of(route("meta.llama", "proxy")), true);
        globalCliToProxy.buildInvokeModelResponse("meta.llama3-70b", BODY, HEADERS, UNUSED_REGION);
        globalCliToProxy.buildInvokeModelWithResponseStreamResponse("meta.llama3-70b", BODY, HEADERS, UNUSED_REGION);

        verify(proxy).invokeModel("meta.llama3-70b", BODY);
        verify(proxy).invokeModelWithResponseStream("meta.llama3-70b", BODY);
        verify(cli, never()).translateInvokeModel(eq("meta.llama3-70b"), any(), anyBoolean());

        // Global=proxy, route overrides anthropic.cli- to cli -> CLI guardrail translation runs.
        BedrockRuntimeService globalProxyToCli = service("proxy",
                List.of(route("anthropic.cli-", "cli")), true);
        assertSame(TRANSLATED, assertThrows(AwsException.class,
                () -> globalProxyToCli.buildInvokeModelResponse(MODEL, BODY, HEADERS, REGION)));
        assertSame(TRANSLATED, assertThrows(AwsException.class,
                () -> globalProxyToCli.buildInvokeModelWithResponseStreamResponse(MODEL, BODY, HEADERS, REGION)));

        verify(cli).translateInvokeModel(eq(MODEL), any(ObjectNode.class), eq(false));
        verify(cli).translateInvokeModel(eq(MODEL), any(ObjectNode.class), eq(true));
    }

    @Test
    void converseAndConverseStreamGuardrailsWorkAcrossRoutedBackends() {
        ApplyGuardrailService guardrailService = mock(ApplyGuardrailService.class);
        ObjectNode blockVerdict = MAPPER.createObjectNode().put("action", "GUARDRAIL_INTERVENED")
                .put("actionReason", "Blocked.").put("blockedResponse", "Blocked input.");
        blockVerdict.putArray("outputs").addObject().put("text", "Blocked input.");
        blockVerdict.putArray("assessments").addObject().putObject("appliedGuardrailDetails")
                .put("guardrailId", GUARDRAIL_ID).put("guardrailVersion", "DRAFT");
        when(guardrailService.apply(eq("us-east-1"), eq(GUARDRAIL_ID), eq("DRAFT"), any())).thenReturn(blockVerdict);

        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        List<EmulatorConfig.BedrockBackendRouteConfig> routes = List.of(route("meta.llama", "proxy"));
        when(config.services().bedrockRuntime().backend()).thenReturn("cli");
        when(config.services().bedrockRuntime().backendRoutes()).thenReturn(routes);
        when(config.services().bedrockRuntime().guardrails().enabled()).thenReturn(true);

        BedrockRuntimeService service = new BedrockRuntimeService(config, stub, proxy, cli, guardrailService, MAPPER);
        ObjectNode request = converseRequest();
        request.putObject("guardrailConfig").put("guardrailIdentifier", GUARDRAIL_ID).put("guardrailVersion", "DRAFT");

        ObjectNode converseResult = service.buildConverseResponse("meta.llama3-8b", request, "us-east-1");
        assertEquals("guardrail_intervened", converseResult.path("stopReason").stringValue());
        assertEquals("Blocked input.", converseResult.path("output").path("message").path("content").path(0)
                .path("text").stringValue());

        Consumer<OutputStream> streamResult = service.buildConverseStreamResponse("meta.llama3-8b", request, "us-east-1");
        List<AwsEventStreamDecoder.Message> frames = ConverseGuardrailFixture.drain(streamResult);
        assertEquals(List.of("messageStart", "contentBlockDelta", "contentBlockStop", "messageStop", "metadata"),
                ConverseGuardrailFixture.types(frames));
        verifyNoInteractions(proxy, cli, stub);
    }

    @Test
    void invalidRouteDoesNotSilentlyFallBackToStub() {
        BedrockRuntimeService badBackend = service("stub",
                List.of(route("meta.llama", "invalid-backend")), false);
        IllegalStateException backendError = assertThrows(IllegalStateException.class,
                () -> badBackend.buildConverseResponse("meta.llama3", converseRequest(), "us-east-1"));
        assertTrue(backendError.getMessage().contains("invalid-backend"));

        BedrockRuntimeService blankPrefix = service("stub",
                List.of(route("   ", "proxy")), false);
        IllegalStateException prefixError = assertThrows(IllegalStateException.class,
                () -> blankPrefix.buildConverseResponse("meta.llama3", converseRequest(), "us-east-1"));
        assertTrue(prefixError.getMessage().contains("model-prefix"));

        verifyNoInteractions(stub, proxy, cli);
    }

    private static void writeUtf8(OutputStream out, String value) {
        try {
            out.write(value.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String drainUtf8(Consumer<OutputStream> stream) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.accept(out);
        return out.toString(StandardCharsets.UTF_8);
    }
}

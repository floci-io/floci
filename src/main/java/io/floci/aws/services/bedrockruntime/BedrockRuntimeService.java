package io.floci.aws.services.bedrockruntime;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.bedrockruntime.backend.BedrockBackend;
import io.floci.aws.services.bedrockruntime.backend.CliBackend;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelResult;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelTranslation;
import io.floci.aws.services.bedrockruntime.backend.ProxyBackend;
import io.floci.aws.services.bedrockruntime.backend.StubBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Thin orchestration layer for Bedrock Runtime: delegates Converse, ConverseStream, InvokeModel and
 * InvokeModelWithResponseStream to the backend selected by {@code floci.services.bedrock-runtime.backend-routes}
 * (first matching {@code model-prefix}) or the fallback {@code floci.services.bedrock-runtime.backend}, and applies
 * Converse's cross-backend rules (guardrails, {@code additionalModelResponseFieldPaths}) around it.
 */
@ApplicationScoped
public class BedrockRuntimeService {

    private static final Logger LOG = Logger.getLogger(BedrockRuntimeService.class);

    private final EmulatorConfig config;
    private final StubBackend stubBackend;
    private final ProxyBackend proxyBackend;
    private final CliBackend cliBackend;
    private final ApplyGuardrailService guardrails;
    private final ObjectMapper objectMapper;

    @Inject
    public BedrockRuntimeService(EmulatorConfig config, StubBackend stubBackend, ProxyBackend proxyBackend,
            CliBackend cliBackend, ApplyGuardrailService guardrails, ObjectMapper objectMapper) {
        this.config = config;
        this.stubBackend = stubBackend;
        this.proxyBackend = proxyBackend;
        this.cliBackend = cliBackend;
        this.guardrails = guardrails;
        this.objectMapper = objectMapper;
    }

    /** The response fields are selected from the model's answer, before a guardrail reads it. */
    public ObjectNode buildConverseResponse(String modelId, ObjectNode bedrockRequest, String region) {
        ConverseResponseFields fields = ConverseResponseFields.of(bedrockRequest);
        BedrockBackend resolved = backend(modelId);
        UnaryOperator<ObjectNode> model = request -> fields.converse(resolved.converse(modelId, request));
        if (guarded(bedrockRequest)) {
            return new ConverseGuardrail(guardrails, region, objectMapper, bedrockRequest)
                    .converse(bedrockRequest, model);
        }
        return model.apply(bedrockRequest);
    }

    /**
     * With guardrails on and the cli backend, applies the guardrail the headers name around the Converse call the body
     * translates to, as Converse does; {@code region} is resolved only then.
     */
    public InvokeModelResult buildInvokeModelResponse(String modelId, byte[] body, InvokeModelGuard.Headers headers,
            Supplier<String> region) {
        BedrockBackend backend = backend(modelId);
        if (guarded(headers) && backend instanceof CliBackend cli) {
            InvokeModelGuard guard = new InvokeModelGuard(guardrails, region.get(), objectMapper, headers);
            InvokeModelTranslation translation = cli.translateInvokeModel(modelId,
                    guard.prepare(cli.readInvokeModelBody(body)), false);
            InvokeModelGuard.Answer answer = guard.invoke(translation.converseRequest(), translation::converse,
                    translation::toBody);
            return translation.result(answer.body(), answer.converse());
        }
        return backend.invokeModel(modelId, body);
    }

    public Consumer<OutputStream> buildConverseStreamResponse(String modelId, ObjectNode bedrockRequest,
            String region) {
        ConverseResponseFields fields = ConverseResponseFields.of(bedrockRequest);
        BedrockBackend resolved = backend(modelId);
        Function<ObjectNode, Consumer<OutputStream>> model =
                request -> fields.stream(resolved.converseStream(modelId, request), objectMapper);
        if (guarded(bedrockRequest)) {
            return new ConverseGuardrail(guardrails, region, objectMapper, bedrockRequest)
                    .converseStream(bedrockRequest, model);
        }
        return model.apply(bedrockRequest);
    }

    private boolean guarded(ObjectNode bedrockRequest) {
        return guardrailsEnabled() && ConverseGuardrail.requested(bedrockRequest);
    }

    /** An empty identifier header names no guardrail, as AWS documents. */
    private boolean guarded(InvokeModelGuard.Headers headers) {
        return guardrailsEnabled() && headers.identifier() != null && !headers.identifier().isEmpty();
    }

    private boolean guardrailsEnabled() {
        return config.services().bedrockRuntime().guardrails().enabled();
    }

    public int countTokens(String modelId, ObjectNode bedrockRequest, ObjectMapper objectMapper) {
        return BedrockTokenCounter.countTokens(bedrockRequest, objectMapper);
    }

    public Consumer<OutputStream> buildInvokeModelWithResponseStreamResponse(String modelId, byte[] body,
            InvokeModelGuard.Headers headers, Supplier<String> region) {
        BedrockBackend backend = backend(modelId);
        if (guarded(headers) && backend instanceof CliBackend cli) {
            InvokeModelGuard guard = new InvokeModelGuard(guardrails, region.get(), objectMapper, headers);
            InvokeModelTranslation translation = cli.translateInvokeModel(modelId,
                    guard.prepare(cli.readInvokeModelBody(body)), true);
            Consumer<OutputStream> checked = guard.invokeStream(translation.converseRequest(),
                    translation::converseStream);
            return translation.stream(checked, guard::lastChunkFields,
                    guard.inputBlocked() ? InvokeModelGuard.responseId() : null);
        }
        return backend.invokeModelWithResponseStream(modelId, body);
    }

    private BedrockBackend backend(String modelId) {
        EmulatorConfig.BedrockRuntimeServiceConfig runtime = config.services().bedrockRuntime();
        List<EmulatorConfig.BedrockBackendRouteConfig> routes = runtime.backendRoutes();
        BedrockBackend matched = null;
        if (routes != null) {
            for (int i = 0; i < routes.size(); i++) {
                EmulatorConfig.BedrockBackendRouteConfig route = routes.get(i);
                String prefixPath = "floci.services.bedrock-runtime.backend-routes[" + i + "]";
                if (route == null) {
                    throw new IllegalStateException(prefixPath + " must not be null");
                }
                Optional<String> modelPrefix = route.modelPrefix();
                if (modelPrefix == null || modelPrefix.isEmpty() || modelPrefix.get().isBlank()) {
                    throw new IllegalStateException(prefixPath + ".model-prefix is required and must not be blank");
                }
                Optional<String> routeBackend = route.backend();
                if (routeBackend == null || routeBackend.isEmpty() || routeBackend.get().isBlank()) {
                    throw new IllegalStateException(
                            prefixPath + ".backend is required and must be stub, proxy, or cli");
                }
                BedrockBackend resolved = resolveRouteBackend(routeBackend.get(), i);
                if (matched == null && modelId != null && modelId.startsWith(modelPrefix.get())) {
                    matched = resolved;
                }
            }
        }
        return matched != null ? matched : resolveGlobalBackend(runtime.backend());
    }

    private BedrockBackend resolveRouteBackend(String backend, int index) {
        BedrockBackend resolved = resolveKnownBackend(backend);
        if (resolved == null) {
            throw new IllegalStateException(
                    "floci.services.bedrock-runtime.backend-routes[" + index
                            + "].backend must be stub, proxy, or cli, not \"" + backend + "\"");
        }
        return resolved;
    }

    private BedrockBackend resolveGlobalBackend(String backend) {
        BedrockBackend resolved = resolveKnownBackend(backend);
        if (resolved != null) {
            return resolved;
        }
        LOG.warnv("Unrecognized floci.services.bedrock-runtime.backend value \"{0}\"; falling back to stub. "
                + "Expected \"stub\", \"proxy\" or \"cli\".", backend);
        return stubBackend;
    }

    private BedrockBackend resolveKnownBackend(String backend) {
        if ("proxy".equalsIgnoreCase(backend)) {
            return proxyBackend;
        }
        if ("cli".equalsIgnoreCase(backend)) {
            return cliBackend;
        }
        if ("stub".equalsIgnoreCase(backend)) {
            return stubBackend;
        }
        return null;
    }
}
